/*
 * Copyright 2025 Conductor Authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 * <p>
 * http://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */
package com.netflix.conductor.sqlite.dao;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.springframework.core.retry.RetryTemplate;

import com.netflix.conductor.core.events.queue.Message;
import com.netflix.conductor.dao.QueueDAO;
import com.netflix.conductor.sqlite.config.SqliteProperties;
import com.netflix.conductor.sqlite.util.ExecutorsUtil;
import com.netflix.conductor.sqlite.util.Query;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Maps;
import com.google.common.util.concurrent.Uninterruptibles;
import jakarta.annotation.PreDestroy;
import tools.jackson.databind.ObjectMapper;

public class SqliteQueueDAO extends SqliteBaseDAO implements QueueDAO {

    private static final Long UNACK_SCHEDULE_MS = 60_000L;

    /** How long a waiting poll goes without checking the table: the fallback when nothing rings. */
    private static final long RECHECK_MS = 100;

    private final ScheduledExecutorService scheduledExecutorService;

    /**
     * A doorbell per queue: the polls waiting on a queue wait on its future, and a push in this
     * process that makes a message due completes it, so they check the table at once rather than at
     * their next recheck. A poll takes the future before it checks the table, so a push between the
     * check and the wait is not missed. A push from another server, or a delayed message becoming
     * due, is found by the recheck.
     */
    private final ConcurrentHashMap<String, CompletableFuture<Void>> doorbells =
            new ConcurrentHashMap<>();

    public SqliteQueueDAO(
            RetryTemplate retryTemplate,
            ObjectMapper objectMapper,
            DataSource dataSource,
            SqliteProperties properties) {
        super(retryTemplate, objectMapper, dataSource);

        this.scheduledExecutorService =
                Executors.newSingleThreadScheduledExecutor(
                        ExecutorsUtil.newNamedThreadFactory("sqlite-queue-"));
        this.scheduledExecutorService.scheduleAtFixedRate(
                this::processAllUnacks,
                UNACK_SCHEDULE_MS,
                UNACK_SCHEDULE_MS,
                TimeUnit.MILLISECONDS);
        logger.debug("{} is ready to serve", SqliteQueueDAO.class.getName());
    }

    @PreDestroy
    public void destroy() {
        try {
            this.scheduledExecutorService.shutdown();
            if (scheduledExecutorService.awaitTermination(30, TimeUnit.SECONDS)) {
                logger.debug("tasks completed, shutting down");
            } else {
                logger.warn("Forcing shutdown after waiting for 30 seconds");
                scheduledExecutorService.shutdownNow();
            }
        } catch (InterruptedException ie) {
            logger.warn(
                    "Shutdown interrupted, invoking shutdownNow on scheduledExecutorService for processAllUnacks",
                    ie);
            scheduledExecutorService.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void push(String queueName, String id, long offsetTimeInSecond) {
        push(queueName, id, 0, offsetTimeInSecond);
    }

    @Override
    public void push(String queueName, String id, int priority, long offsetTimeInSecond) {
        withTransaction(tx -> pushMessage(tx, queueName, id, null, priority, offsetTimeInSecond));
        if (offsetTimeInSecond <= 0) {
            ring(queueName);
        }
    }

    @Override
    public void push(String queueName, List<Message> messages) {
        withTransaction(
                tx ->
                        messages.forEach(
                                message ->
                                        pushMessage(
                                                tx,
                                                queueName,
                                                message.getId(),
                                                message.getPayload(),
                                                message.getPriority(),
                                                0)));
        if (!messages.isEmpty()) {
            ring(queueName);
        }
    }

    /** The future the polls waiting on a queue wait on, until a push completes it. */
    private CompletableFuture<Void> doorbell(String queueName) {
        return doorbells.computeIfAbsent(queueName, queue -> new CompletableFuture<>());
    }

    /** Wakes the polls waiting on a queue: a message became due there, and is committed. */
    private void ring(String queueName) {
        CompletableFuture<Void> waiting = doorbells.remove(queueName);
        if (waiting != null) {
            waiting.complete(null);
        }
    }

    @Override
    public boolean pushIfNotExists(String queueName, String id, long offsetTimeInSecond) {
        return pushIfNotExists(queueName, id, 0, offsetTimeInSecond);
    }

    @Override
    public boolean pushIfNotExists(
            String queueName, String id, int priority, long offsetTimeInSecond) {
        boolean pushed =
                getWithRetriedWriteTransactions(
                        tx -> {
                            if (!existsMessage(tx, queueName, id)) {
                                pushMessage(tx, queueName, id, null, priority, offsetTimeInSecond);
                                return true;
                            }
                            return false;
                        });
        if (pushed && offsetTimeInSecond <= 0) {
            ring(queueName);
        }
        return pushed;
    }

    @Override
    public List<String> pop(String queueName, int count, int timeout) {
        return pollMessages(queueName, count, timeout).stream()
                .map(Message::getId)
                .collect(Collectors.toList());
    }

    @Override
    public List<String> peekFirstIds(String queueName, int count) {
        final String SQL =
                "SELECT message_id FROM queue_message "
                        + "WHERE queue_name = ? AND popped = false "
                        + "ORDER BY deliver_on, priority DESC, created_on LIMIT ?";
        return queryWithTransaction(
                SQL,
                q -> q.addParameter(queueName).addParameter(count).executeScalarList(String.class));
    }

    @Override
    public List<Message> pollMessages(String queueName, int count, int timeout) {
        // A zero- (or negative-) count poll can never pop a message, so return immediately.
        // Otherwise the long-poll loop below would block for the full timeout waiting on a message
        // it would never accept. This preserves the immediate empty return that callers relied on
        // before issue #142 moved the loop guard onto what was actually popped.
        if (count <= 0) {
            return new ArrayList<>();
        }
        if (timeout < 1) {
            List<Message> messages =
                    getWithTransactionWithOutErrorPropagation(
                            tx -> popMessages(tx, queueName, count, timeout));
            if (messages == null) {
                return new ArrayList<>();
            }
            return messages;
        }

        long start = System.currentTimeMillis();

        while (true) {
            // taken before the table is checked: a push after the check completes it
            CompletableFuture<Void> doorbell = doorbell(queueName);
            List<Message> messagesSlice =
                    getWithTransactionWithOutErrorPropagation(
                            tx -> popMessages(tx, queueName, count, timeout));
            if (messagesSlice == null) {
                logger.warn(
                        "Unable to poll {} messages from {} due to tx conflict", count, queueName);
                return new ArrayList<>();
            }

            // Long-poll semantics: return as soon as at least one message is available (up to
            // count), rather than blocking for the full timeout waiting to fill the whole batch.
            // The retry is still needed to keep waiting while the queue is empty; there is no
            // partial batch to accumulate because we return on the first non-empty poll. This
            // matches the Redis queue behavior and keeps tail latency low under low activity.
            if (!messagesSlice.isEmpty() || ((System.currentTimeMillis() - start) > timeout)) {
                return messagesSlice;
            }
            // until a push to this queue in this process rings, or the recheck is due
            try {
                Uninterruptibles.getUninterruptibly(doorbell, RECHECK_MS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException | ExecutionException e) {
                // the recheck: a push from another server, or a delayed message now due
            }
        }
    }

    @Override
    public void remove(String queueName, String messageId) {
        withTransaction(tx -> removeMessage(tx, queueName, messageId));
    }

    @Override
    public int getSize(String queueName) {
        final String GET_QUEUE_SIZE = "SELECT COUNT(*) FROM queue_message WHERE queue_name = ?";
        return queryWithTransaction(
                GET_QUEUE_SIZE, q -> ((Long) q.addParameter(queueName).executeCount()).intValue());
    }

    @Override
    public boolean ack(String queueName, String messageId) {
        return getWithRetriedTransactions(tx -> removeMessage(tx, queueName, messageId));
    }

    @Override
    public boolean setUnackTimeout(String queueName, String messageId, long unackTimeout) {
        long updatedOffsetTimeInSecond = unackTimeout / 1000;

        // popped = false: the message is due again at exactly the new time, through the normal
        // pop, rather than when processAllUnacks next finds it more than 60 s past due.
        final String UPDATE_UNACK_TIMEOUT =
                "UPDATE queue_message SET popped = false, offset_time_seconds = ?, deliver_on = strftime('%Y-%m-%d %H:%M:%f', 'now', '+' || ? || ' seconds') WHERE queue_name = ? AND message_id = ?";

        boolean updated =
                queryWithTransaction(
                                UPDATE_UNACK_TIMEOUT,
                                q ->
                                        q.addParameter(updatedOffsetTimeInSecond)
                                                .addParameter(updatedOffsetTimeInSecond)
                                                .addParameter(queueName)
                                                .addParameter(messageId)
                                                .executeUpdate())
                        == 1;
        return ringIfDue(queueName, updated, updatedOffsetTimeInSecond);
    }

    @Override
    public boolean setUnackTimeoutIfShorter(String queueName, String messageId, long unackTimeout) {
        long updatedOffsetTimeInSecond = unackTimeout / 1000;

        // Only update when the proposed deliver_on is earlier than what is already set,
        // mirroring the ZADD LT semantics used by the Redis implementation.
        // popped = false: the message is due again at exactly the new time, through the normal
        // pop, rather than when processAllUnacks next finds it more than 60 s past due.
        final String UPDATE_UNACK_TIMEOUT_IF_SHORTER =
                "UPDATE queue_message SET popped = false, offset_time_seconds = ?, deliver_on = strftime('%Y-%m-%d %H:%M:%f', 'now', '+' || ? || ' seconds')"
                        + " WHERE queue_name = ? AND message_id = ? AND deliver_on > strftime('%Y-%m-%d %H:%M:%f', 'now', '+' || ? || ' seconds')";

        boolean updated =
                queryWithTransaction(
                                UPDATE_UNACK_TIMEOUT_IF_SHORTER,
                                q ->
                                        q.addParameter(updatedOffsetTimeInSecond)
                                                .addParameter(updatedOffsetTimeInSecond)
                                                .addParameter(queueName)
                                                .addParameter(messageId)
                                                .addParameter(updatedOffsetTimeInSecond)
                                                .executeUpdate())
                        == 1;
        return ringIfDue(queueName, updated, updatedOffsetTimeInSecond);
    }

    @Override
    public void flush(String queueName) {
        final String FLUSH_QUEUE = "DELETE FROM queue_message WHERE queue_name = ?";
        executeWithTransaction(FLUSH_QUEUE, q -> q.addParameter(queueName).executeDelete());
    }

    @Override
    public Map<String, Long> queuesDetail() {
        final String GET_QUEUES_DETAIL =
                "SELECT queue_name, (SELECT count(*) FROM queue_message WHERE popped = false AND queue_name = q.queue_name) AS size FROM queue q";
        return queryWithTransaction(
                GET_QUEUES_DETAIL,
                q ->
                        q.executeAndFetch(
                                rs -> {
                                    Map<String, Long> detail = Maps.newHashMap();
                                    while (rs.next()) {
                                        String queueName = rs.getString("queue_name");
                                        Long size = rs.getLong("size");
                                        detail.put(queueName, size);
                                    }
                                    return detail;
                                }));
    }

    @Override
    public Map<String, Map<String, Map<String, Long>>> queuesDetailVerbose() {
        // @formatter:off
        final String GET_QUEUES_DETAIL_VERBOSE =
                "SELECT queue_name, \n"
                        + "       (SELECT count(*) FROM queue_message WHERE popped = false AND queue_name = q.queue_name) AS size,\n"
                        + "       (SELECT count(*) FROM queue_message WHERE popped = true AND queue_name = q.queue_name) AS uacked \n"
                        + "FROM queue q";
        // @formatter:on

        return queryWithTransaction(
                GET_QUEUES_DETAIL_VERBOSE,
                q ->
                        q.executeAndFetch(
                                rs -> {
                                    Map<String, Map<String, Map<String, Long>>> result =
                                            Maps.newHashMap();
                                    while (rs.next()) {
                                        String queueName = rs.getString("queue_name");
                                        Long size = rs.getLong("size");
                                        Long queueUnacked = rs.getLong("uacked");
                                        result.put(
                                                queueName,
                                                ImmutableMap.of(
                                                        "a",
                                                        ImmutableMap
                                                                .of( // sharding not implemented,
                                                                        // returning only
                                                                        // one shard with all the
                                                                        // info
                                                                        "size",
                                                                        size,
                                                                        "uacked",
                                                                        queueUnacked)));
                                    }
                                    return result;
                                }));
    }

    public void processAllUnacks() {
        logger.trace("processAllUnacks started");

        getWithRetriedWriteTransactions(
                tx -> {
                    String LOCK_TASKS =
                            "SELECT queue_name, message_id FROM queue_message WHERE popped = true AND strftime('%Y-%m-%d %H:%M:%f', deliver_on, '+60 seconds') < strftime('%Y-%m-%d %H:%M:%f', 'now') limit 1000";

                    List<QueueMessage> messages =
                            query(
                                    tx,
                                    LOCK_TASKS,
                                    p ->
                                            p.executeAndFetch(
                                                    rs -> {
                                                        List<QueueMessage> results =
                                                                new ArrayList<QueueMessage>();
                                                        while (rs.next()) {
                                                            QueueMessage qm = new QueueMessage();
                                                            qm.queueName =
                                                                    rs.getString("queue_name");
                                                            qm.messageId =
                                                                    rs.getString("message_id");
                                                            results.add(qm);
                                                        }
                                                        return results;
                                                    }));

                    if (messages.size() == 0) {
                        return 0;
                    }

                    Map<String, List<String>> queueMessageMap = new HashMap<String, List<String>>();
                    for (QueueMessage qm : messages) {
                        if (!queueMessageMap.containsKey(qm.queueName)) {
                            queueMessageMap.put(qm.queueName, new ArrayList<String>());
                        }
                        queueMessageMap.get(qm.queueName).add(qm.messageId);
                    }

                    int totalUnacked = 0;
                    for (String queueName : queueMessageMap.keySet()) {
                        Integer unacked = 0;
                        try {
                            final List<String> msgIds = queueMessageMap.get(queueName);
                            final String UPDATE_POPPED =
                                    String.format(
                                            "UPDATE queue_message SET popped = false WHERE queue_name = ? and message_id IN (%s)",
                                            Query.generateInBindings(msgIds.size()));

                            unacked =
                                    query(
                                            tx,
                                            UPDATE_POPPED,
                                            q ->
                                                    q.addParameter(queueName)
                                                            .addParameters(msgIds)
                                                            .executeUpdate());
                        } catch (Exception e) {
                            e.printStackTrace();
                        }
                        totalUnacked += unacked;
                        logger.debug("Unacked {} messages from all queues", unacked);
                    }

                    if (totalUnacked > 0) {
                        logger.debug("Unacked {} messages from all queues", totalUnacked);
                    }
                    return totalUnacked;
                });
    }

    @Override
    public void processUnacks(String queueName) {
        final String PROCESS_UNACKS =
                "UPDATE queue_message SET popped = false WHERE queue_name = ? AND popped = true AND strftime('%Y-%m-%d %H:%M:%f', 'now', '-60 seconds') > deliver_on";
        executeWithTransaction(PROCESS_UNACKS, q -> q.addParameter(queueName).executeUpdate());
    }

    @Override
    public boolean resetOffsetTime(String queueName, String id) {
        long offsetTimeInSecond = 0; // Reset to 0
        final String SET_OFFSET_TIME =
                "UPDATE queue_message SET offset_time_seconds = ?, deliver_on = strftime('%Y-%m-%d %H:%M:%f', 'now', '+' || ? || ' seconds') "
                        + "WHERE queue_name = ? AND message_id = ?";

        boolean updated =
                queryWithTransaction(
                        SET_OFFSET_TIME,
                        q ->
                                q.addParameter(offsetTimeInSecond)
                                                .addParameter(offsetTimeInSecond)
                                                .addParameter(queueName)
                                                .addParameter(id)
                                                .executeUpdate()
                                        == 1);
        return ringIfDue(queueName, updated, offsetTimeInSecond);
    }

    /** A message updated to be due now rings its queue's doorbell. */
    private boolean ringIfDue(String queueName, boolean updated, long offsetTimeInSecond) {
        if (updated && offsetTimeInSecond <= 0) {
            ring(queueName);
        }
        return updated;
    }

    /**
     * Postpones the message in one transaction, so a crash cannot drop it. The row is updated in
     * place, and the message is inserted only when there is no row to update. The payload is
     * cleared.
     */
    @Override
    public boolean postpone(
            String queueName, String messageId, int priority, long postponeDurationInSeconds) {
        final String POSTPONE_MESSAGE =
                "UPDATE queue_message SET payload = NULL, priority = ?, offset_time_seconds = ?, deliver_on = strftime('%Y-%m-%d %H:%M:%f', 'now', '+' || ? || ' seconds'), popped = false WHERE queue_name = ? AND message_id = ?";
        withTransaction(
                tx -> {
                    int rowsUpdated =
                            query(
                                    tx,
                                    POSTPONE_MESSAGE,
                                    q ->
                                            q.addParameter(priority)
                                                    .addParameter(postponeDurationInSeconds)
                                                    .addParameter(postponeDurationInSeconds)
                                                    .addParameter(queueName)
                                                    .addParameter(messageId)
                                                    .executeUpdate());
                    if (rowsUpdated == 0) {
                        pushMessage(
                                tx,
                                queueName,
                                messageId,
                                null,
                                priority,
                                postponeDurationInSeconds);
                    }
                });
        return true;
    }

    private boolean existsMessage(Connection connection, String queueName, String messageId) {
        final String EXISTS_MESSAGE =
                "SELECT EXISTS(SELECT 1 FROM queue_message WHERE queue_name = ? AND message_id = ?)";
        return query(
                connection,
                EXISTS_MESSAGE,
                q -> q.addParameter(queueName).addParameter(messageId).exists());
    }

    private void pushMessage(
            Connection connection,
            String queueName,
            String messageId,
            String payload,
            Integer priority,
            long offsetTimeInSecond) {

        createQueueIfNotExists(connection, queueName);

        String UPDATE_MESSAGE =
                "UPDATE queue_message SET payload=?, deliver_on=strftime('%Y-%m-%d %H:%M:%f', 'now', '+' || ? || ' seconds'), popped=false WHERE queue_name = ? AND message_id = ?";
        int rowsUpdated =
                query(
                        connection,
                        UPDATE_MESSAGE,
                        q ->
                                q.addParameter(payload)
                                        .addParameter(offsetTimeInSecond)
                                        .addParameter(queueName)
                                        .addParameter(messageId)
                                        .executeUpdate());

        if (rowsUpdated == 0) {
            String PUSH_MESSAGE =
                    "INSERT INTO queue_message (deliver_on, queue_name, message_id, priority, offset_time_seconds, payload) VALUES (strftime('%Y-%m-%d %H:%M:%f', 'now', '+' || ? || ' seconds'), ?,?,?,?,?) ON CONFLICT (queue_name,message_id) DO UPDATE SET payload=excluded.payload, deliver_on=excluded.deliver_on, popped=false";
            execute(
                    connection,
                    PUSH_MESSAGE,
                    q ->
                            q.addParameter(offsetTimeInSecond)
                                    .addParameter(queueName)
                                    .addParameter(messageId)
                                    .addParameter(priority)
                                    .addParameter(offsetTimeInSecond)
                                    .addParameter(payload)
                                    .executeUpdate());
        }
    }

    private boolean removeMessage(Connection connection, String queueName, String messageId) {
        final String REMOVE_MESSAGE =
                "DELETE FROM queue_message WHERE queue_name = ? AND message_id = ?";
        return query(
                connection,
                REMOVE_MESSAGE,
                q -> q.addParameter(queueName).addParameter(messageId).executeDelete());
    }

    private List<Message> popMessages(
            Connection connection, String queueName, int count, int timeout) {

        // The queue is named on the update too, not only where the ids are chosen: a message id
        // is unique within a queue (the table's key), and the same id may wait on another queue,
        // which this pop must neither take nor return.
        // deliver_on is the time the row was taken. Reset it with the take,
        // or the unack sweep hands the message out again when it had already
        // been waiting for more than 60 seconds.
        String POP_QUERY =
                "UPDATE queue_message SET popped = true, deliver_on = strftime('%Y-%m-%d %H:%M:%f', 'now') WHERE queue_name = ? AND message_id IN ("
                        + "SELECT message_id FROM queue_message WHERE queue_name = ? AND popped = false AND "
                        + "deliver_on <= strftime('%Y-%m-%d %H:%M:%f', 'now') "
                        + "ORDER BY priority DESC, deliver_on, created_on LIMIT ?"
                        + ") RETURNING message_id, priority, payload";

        return query(
                connection,
                POP_QUERY,
                p ->
                        p.addParameter(queueName)
                                .addParameter(queueName)
                                .addParameter(count)
                                .executeAndFetch(
                                        rs -> {
                                            List<Message> results = new ArrayList<>();
                                            while (rs.next()) {
                                                Message m = new Message();
                                                m.setId(rs.getString("message_id"));
                                                m.setPriority(rs.getInt("priority"));
                                                m.setPayload(rs.getString("payload"));
                                                results.add(m);
                                            }
                                            return results;
                                        }));
    }

    @Override
    public boolean containsMessage(String queueName, String messageId) {
        return getWithRetriedTransactions(tx -> existsMessage(tx, queueName, messageId));
    }

    private void createQueueIfNotExists(Connection connection, String queueName) {
        logger.trace("Creating new queue '{}'", queueName);
        final String EXISTS_QUEUE = "SELECT EXISTS(SELECT 1 FROM queue WHERE queue_name = ?)";
        boolean exists = query(connection, EXISTS_QUEUE, q -> q.addParameter(queueName).exists());
        if (!exists) {
            final String CREATE_QUEUE =
                    "INSERT INTO queue (queue_name) VALUES (?) ON CONFLICT (queue_name) DO NOTHING";
            execute(connection, CREATE_QUEUE, q -> q.addParameter(queueName).executeUpdate());
        }
    }

    private class QueueMessage {
        public String queueName;
        public String messageId;
    }
}
