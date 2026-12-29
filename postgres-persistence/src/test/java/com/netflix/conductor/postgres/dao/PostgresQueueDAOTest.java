/*
 * Copyright 2023 Conductor Authors.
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
package com.netflix.conductor.postgres.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestName;
import org.junit.runner.RunWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit4.SpringRunner;

import com.netflix.conductor.common.config.TestObjectMapperConfiguration;
import com.netflix.conductor.core.events.queue.Message;
import com.netflix.conductor.postgres.config.PostgresConfiguration;
import com.netflix.conductor.postgres.util.Query;

import com.google.common.collect.ImmutableList;
import tools.jackson.databind.ObjectMapper;

import static org.awaitility.Awaitility.await;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

@ContextConfiguration(
        classes = {
            TestObjectMapperConfiguration.class,
            PostgresConfiguration.class,
            FlywayAutoConfiguration.class
        })
@RunWith(SpringRunner.class)
@SpringBootTest(properties = "spring.flyway.clean-disabled=false")
public class PostgresQueueDAOTest {

    private static final Logger LOGGER = LoggerFactory.getLogger(PostgresQueueDAOTest.class);

    @Autowired private PostgresQueueDAO queueDAO;

    @Qualifier("dataSource")
    @Autowired
    private DataSource dataSource;

    @Autowired private ObjectMapper objectMapper;

    @Rule public TestName name = new TestName();

    @Autowired Flyway flyway;

    // clean the database between tests.
    @Before
    public void before() {
        try (Connection conn = dataSource.getConnection()) {
            // Explicitly disable autoCommit to match HikariCP pool configuration
            conn.setAutoCommit(false);
            String[] stmts =
                    new String[] {
                        "truncate table queue restart identity cascade;",
                        "truncate table queue_message restart identity cascade;"
                    };
            for (String stmt : stmts) {
                conn.prepareStatement(stmt).executeUpdate();
            }
            // Commit to ensure truncation is visible across connection pool
            conn.commit();
        } catch (Exception e) {
            e.printStackTrace();
            throw new RuntimeException(e);
        }
    }

    @Test
    public void complexQueueTest() {
        String queueName = "TestQueue";
        long offsetTimeInSecond = 0;

        for (int i = 0; i < 10; i++) {
            String messageId = "msg" + i;
            queueDAO.push(queueName, messageId, offsetTimeInSecond);
        }
        int size = queueDAO.getSize(queueName);
        assertEquals(10, size);
        Map<String, Long> details = queueDAO.queuesDetail();
        assertEquals(1, details.size());
        assertEquals(10L, details.get(queueName).longValue());

        for (int i = 0; i < 10; i++) {
            String messageId = "msg" + i;
            queueDAO.pushIfNotExists(queueName, messageId, offsetTimeInSecond);
        }

        List<String> popped = queueDAO.pop(queueName, 10, 100);
        assertNotNull(popped);
        assertEquals(10, popped.size());

        Map<String, Map<String, Map<String, Long>>> verbose = queueDAO.queuesDetailVerbose();
        assertEquals(1, verbose.size());
        long shardSize = verbose.get(queueName).get("a").get("size");
        long unackedSize = verbose.get(queueName).get("a").get("uacked");
        assertEquals(0, shardSize);
        assertEquals(10, unackedSize);

        popped.forEach(messageId -> queueDAO.ack(queueName, messageId));

        verbose = queueDAO.queuesDetailVerbose();
        assertEquals(1, verbose.size());
        shardSize = verbose.get(queueName).get("a").get("size");
        unackedSize = verbose.get(queueName).get("a").get("uacked");
        assertEquals(0, shardSize);
        assertEquals(0, unackedSize);

        popped = queueDAO.pop(queueName, 10, 100);
        assertNotNull(popped);
        assertEquals(0, popped.size());

        for (int i = 0; i < 10; i++) {
            String messageId = "msg" + i;
            queueDAO.pushIfNotExists(queueName, messageId, offsetTimeInSecond);
        }
        size = queueDAO.getSize(queueName);
        assertEquals(10, size);

        for (int i = 0; i < 10; i++) {
            String messageId = "msg" + i;
            assertTrue(queueDAO.containsMessage(queueName, messageId));
            queueDAO.remove(queueName, messageId);
        }

        size = queueDAO.getSize(queueName);
        assertEquals(0, size);

        for (int i = 0; i < 10; i++) {
            String messageId = "msg" + i;
            queueDAO.pushIfNotExists(queueName, messageId, offsetTimeInSecond);
        }
        queueDAO.flush(queueName);
        size = queueDAO.getSize(queueName);
        assertEquals(0, size);
    }

    /**
     * Test fix for https://github.com/Netflix/conductor/issues/399
     *
     * @since 1.8.2-rc5
     */
    @Test
    public void pollMessagesTest() {
        final List<Message> messages = new ArrayList<>();
        final String queueName = "issue399_testQueue";
        final int totalSize = 10;

        for (int i = 0; i < totalSize; i++) {
            String payload = "{\"id\": " + i + ", \"msg\":\"test " + i + "\"}";
            Message m = new Message("testmsg-" + i, payload, "");
            if (i % 2 == 0) {
                // Set priority on message with pair id
                m.setPriority(99 - i);
            }
            messages.add(m);
        }

        // Populate the queue with our test message batch
        queueDAO.push(queueName, ImmutableList.copyOf(messages));

        // Assert that all messages were persisted and no extras are in there
        assertEquals("Queue size mismatch", totalSize, queueDAO.getSize(queueName));

        List<Message> zeroPoll = queueDAO.pollMessages(queueName, 0, 10_000);
        assertTrue("Zero poll should be empty", zeroPoll.isEmpty());

        final int firstPollSize = 3;
        List<Message> firstPoll = queueDAO.pollMessages(queueName, firstPollSize, 10_000);
        assertNotNull("First poll was null", firstPoll);
        assertFalse("First poll was empty", firstPoll.isEmpty());
        assertEquals("First poll size mismatch", firstPollSize, firstPoll.size());

        final int secondPollSize = 4;
        List<Message> secondPoll = queueDAO.pollMessages(queueName, secondPollSize, 10_000);
        assertNotNull("Second poll was null", secondPoll);
        assertFalse("Second poll was empty", secondPoll.isEmpty());
        assertEquals("Second poll size mismatch", secondPollSize, secondPoll.size());

        // Assert that the total queue size hasn't changed
        assertEquals(
                "Total queue size should have remained the same",
                totalSize,
                queueDAO.getSize(queueName));

        // Assert that our un-popped messages match our expected size
        final long expectedSize = totalSize - firstPollSize - secondPollSize;
        try (Connection c = dataSource.getConnection()) {
            String UNPOPPED =
                    "SELECT COUNT(*) FROM queue_message WHERE queue_name = ? AND popped = false";
            try (Query q = new Query(objectMapper, c, UNPOPPED)) {
                long count = q.addParameter(queueName).executeCount();
                assertEquals("Remaining queue size mismatch", expectedSize, count);
            }
        } catch (Exception ex) {
            fail(ex.getMessage());
        }
    }

    /**
     * Test fix for https://github.com/conductor-oss/conductor/issues/142
     *
     * <p>When fewer than {@code count} messages are available, pollMessages should return as soon
     * as at least one message is available rather than blocking for the full timeout waiting to
     * fill the whole batch.
     */
    @Test
    public void pollMessagesReturnsPromptlyWhenFewerThanCountAvailable() {
        final String queueName = "issue142_testQueue";
        // Only one message in the queue...
        queueDAO.push(queueName, "issue142-msg-0", 0);
        assertEquals("Queue size mismatch", 1, queueDAO.getSize(queueName));

        // ...but poll asking for a much larger batch with a long timeout.
        final int requestedCount = 5;
        final int timeoutMs = 10_000;

        long start = System.currentTimeMillis();
        List<Message> polled = queueDAO.pollMessages(queueName, requestedCount, timeoutMs);
        long elapsed = System.currentTimeMillis() - start;

        assertNotNull("Poll was null", polled);
        assertEquals("Should return the one available message", 1, polled.size());
        assertTrue(
                "pollMessages blocked for " + elapsed + "ms; should have returned promptly",
                elapsed < timeoutMs / 2);
    }

    /**
     * Companion to {@link #pollMessagesReturnsPromptlyWhenFewerThanCountAvailable()} for
     * https://github.com/conductor-oss/conductor/issues/142
     *
     * <p>A poll for zero messages must return immediately with an empty result rather than blocking
     * for the full timeout. The long-poll loop only waits while nothing has been popped, so a
     * {@code count == 0} request (which can never pop anything) has to short-circuit up front --
     * even when the queue has messages waiting.
     */
    @Test
    public void pollMessagesReturnsImmediatelyWhenCountIsZero() {
        final String queueName = "issue142_zeroCountQueue";
        queueDAO.push(queueName, "issue142-msg-0", 0);
        assertEquals("Queue size mismatch", 1, queueDAO.getSize(queueName));

        final int timeoutMs = 10_000;

        long start = System.currentTimeMillis();
        List<Message> polled = queueDAO.pollMessages(queueName, 0, timeoutMs);
        long elapsed = System.currentTimeMillis() - start;

        assertNotNull("Poll was null", polled);
        assertTrue("Zero-count poll should return no messages", polled.isEmpty());
        assertTrue(
                "pollMessages blocked for " + elapsed + "ms; should have returned immediately",
                elapsed < timeoutMs / 2);
    }

    /**
     * Test fix for https://github.com/conductor-oss/conductor/issues/369
     *
     * <p>Confirms that the queue is taken into account when popping messages from the queue.
     */
    @Test
    public void pollMessagesDuplicatePopsTest() throws InterruptedException {
        final List<Message> messages = new ArrayList<>();
        final String queueName1 = "issue369_testQueue_1";
        final String queueName2 = "issue369_testQueue_2";
        final int totalSize = 10;

        for (int i = 0; i < totalSize; i++) {
            String payload = "{\"id\": " + i + ", \"msg\":\"test " + i + "\"}";
            Message m = new Message("testmsg-" + i, payload, "");
            if (i % 2 == 0) {
                // Set priority on message with pair id
                m.setPriority(99 - i);
            }
            messages.add(m);
        }

        // Populate the queue with our test message batch
        queueDAO.push(queueName1, ImmutableList.copyOf(messages));

        // Add same messages for queue 2, to make sure that the message_id is duplicated across
        // queues
        queueDAO.push(queueName2, ImmutableList.copyOf(messages));

        // Assert that all messages were persisted and no extras are in there
        assertEquals("Queue size mismatch", totalSize, queueDAO.getSize(queueName1));
        assertEquals("Queue size mismatch", totalSize, queueDAO.getSize(queueName2));

        List<Message> zeroPoll = queueDAO.pollMessages(queueName1, 0, 10_000);
        assertTrue("Zero poll should be empty", zeroPoll.isEmpty());

        final int firstPollSize = 3;
        List<Message> firstPoll = queueDAO.pollMessages(queueName1, firstPollSize, 10_000);
        assertNotNull("First poll was null", firstPoll);
        assertFalse("First poll was empty", firstPoll.isEmpty());
        assertEquals("First poll size mismatch", firstPollSize, firstPoll.size());

        final int secondPollSize = 4;
        List<Message> secondPoll = queueDAO.pollMessages(queueName1, secondPollSize, 10_000);
        assertNotNull("Second poll was null", secondPoll);
        assertFalse("Second poll was empty", secondPoll.isEmpty());
        assertEquals("Second poll size mismatch", secondPollSize, secondPoll.size());

        // Assert that the total queue 1 size hasn't changed
        assertEquals(
                "Total queue 1 size should have remained the same",
                totalSize,
                queueDAO.getSize(queueName1));

        // Assert that the total queue 2 size hasn't changed
        assertEquals(
                "Total queue 2 size should have remained the same",
                totalSize,
                queueDAO.getSize(queueName2));

        // Assert that our un-popped messages match our expected size
        final long expectedSize = totalSize - firstPollSize - secondPollSize;
        try (Connection c = dataSource.getConnection()) {
            String UNPOPPED =
                    "SELECT COUNT(*) FROM queue_message WHERE queue_name = ? AND popped = false";
            try (Query q = new Query(objectMapper, c, UNPOPPED)) {
                long count = q.addParameter(queueName1).executeCount();
                assertEquals("Remaining queue 1 size mismatch", expectedSize, count);
            }

            try (Query q = new Query(objectMapper, c, UNPOPPED)) {
                long count = q.addParameter(queueName2).executeCount();
                assertEquals("Remaining queue 2 size mismatch", totalSize, count);
            }
        } catch (Exception ex) {
            fail(ex.getMessage());
        }
    }

    /** Test fix for https://github.com/Netflix/conductor/issues/1892 */
    @Test
    public void containsMessageTest() {
        String queueName = "TestQueue";
        long offsetTimeInSecond = 0;

        for (int i = 0; i < 10; i++) {
            String messageId = "msg" + i;
            queueDAO.push(queueName, messageId, offsetTimeInSecond);
        }
        int size = queueDAO.getSize(queueName);
        assertEquals(10, size);

        for (int i = 0; i < 10; i++) {
            String messageId = "msg" + i;
            assertTrue(queueDAO.containsMessage(queueName, messageId));
            queueDAO.remove(queueName, messageId);
        }
        for (int i = 0; i < 10; i++) {
            String messageId = "msg" + i;
            assertFalse(queueDAO.containsMessage(queueName, messageId));
        }
    }

    /**
     * Test fix for https://github.com/Netflix/conductor/issues/448
     *
     * @since 1.8.2-rc5
     */
    @Test
    public void pollDeferredMessagesTest() {
        final List<Message> messages = new ArrayList<>();
        final String queueName = "issue448_testQueue";
        final int totalSize = 10;

        for (int i = 0; i < totalSize; i++) {
            int offset = 0;
            if (i < 5) {
                offset = 0;
            } else if (i == 6 || i == 7) {
                // Purposefully skipping id:5 to test out of order deliveries
                // Set id:6 and id:7 for a 2s delay to be picked up in the second polling batch
                offset = 5;
            } else {
                // Set all other queue messages to have enough of a delay that they won't
                // accidentally
                // be picked up.
                offset = 10_000 + i;
            }

            String payload = "{\"id\": " + i + ",\"offset_time_seconds\":" + offset + "}";
            Message m = new Message("testmsg-" + i, payload, "");
            messages.add(m);
            queueDAO.push(queueName, "testmsg-" + i, offset);
        }

        // Assert that all messages were persisted and no extras are in there
        assertEquals("Queue size mismatch", totalSize, queueDAO.getSize(queueName));

        final int firstPollSize = 4;
        List<Message> firstPoll = queueDAO.pollMessages(queueName, firstPollSize, 100);
        assertNotNull("First poll was null", firstPoll);
        assertFalse("First poll was empty", firstPoll.isEmpty());
        assertEquals("First poll size mismatch", firstPollSize, firstPoll.size());

        List<String> firstPollMessageIds =
                messages.stream()
                        .map(Message::getId)
                        .collect(Collectors.toList())
                        .subList(0, firstPollSize + 1);

        for (int i = 0; i < firstPollSize; i++) {
            String actual = firstPoll.get(i).getId();
            assertTrue("Unexpected Id: " + actual, firstPollMessageIds.contains(actual));
        }

        final int secondPollSize = 3;

        // Wait for delayed messages to become available for polling
        final String COUNT_READY =
                "SELECT COUNT(*) FROM queue_message WHERE queue_name = ? AND popped = false AND deliver_on <= current_timestamp";
        await().atMost(10, TimeUnit.SECONDS)
                .pollInterval(500, TimeUnit.MILLISECONDS)
                .until(
                        () -> {
                            try (Connection c = dataSource.getConnection()) {
                                try (Query q = new Query(objectMapper, c, COUNT_READY)) {
                                    return q.addParameter(queueName).executeCount()
                                            >= secondPollSize;
                                }
                            }
                        });

        // Poll for many more messages than expected
        List<Message> secondPoll = queueDAO.pollMessages(queueName, secondPollSize + 10, 100);
        assertNotNull("Second poll was null", secondPoll);
        assertFalse("Second poll was empty", secondPoll.isEmpty());
        assertEquals("Second poll size mismatch", secondPollSize, secondPoll.size());

        List<String> expectedIds = Arrays.asList("testmsg-4", "testmsg-6", "testmsg-7");
        for (int i = 0; i < secondPollSize; i++) {
            String actual = secondPoll.get(i).getId();
            assertTrue("Unexpected Id: " + actual, expectedIds.contains(actual));
        }

        // Assert that the total queue size hasn't changed
        assertEquals(
                "Total queue size should have remained the same",
                totalSize,
                queueDAO.getSize(queueName));

        // Assert that our un-popped messages match our expected size
        final long expectedSize = totalSize - firstPollSize - secondPollSize;
        try (Connection c = dataSource.getConnection()) {
            String UNPOPPED =
                    "SELECT COUNT(*) FROM queue_message WHERE queue_name = ? AND popped = false";
            try (Query q = new Query(objectMapper, c, UNPOPPED)) {
                long count = q.addParameter(queueName).executeCount();
                assertEquals("Remaining queue size mismatch", expectedSize, count);
            }
        } catch (Exception ex) {
            fail(ex.getMessage());
        }
    }

    /**
     * An unack timeout of N on a popped message makes it due again after N seconds, as on the Redis
     * queue, not when processAllUnacks next finds it more than 60 s past due.
     */
    @Test
    public void aPoppedMessageIsDueAgainWhenItsUnackTimeoutRunsOut() {
        queueDAO.push("unack_timeout", "msg-1", 0);
        assertEquals(List.of("msg-1"), queueDAO.pop("unack_timeout", 1, 100));

        // two seconds: a deliver_on stored to the whole second (MySQL) is at least one ahead
        assertTrue(queueDAO.setUnackTimeout("unack_timeout", "msg-1", 2_000));
        assertEquals(List.of(), queueDAO.pop("unack_timeout", 1, 100));

        await().atMost(6, TimeUnit.SECONDS)
                .until(() -> queueDAO.pop("unack_timeout", 1, 100).equals(List.of("msg-1")));
    }

    @Test
    public void setUnackTimeoutIfShorterShortensDueTime() {
        String queueName = "setUnackIfShorter_shorten";
        String messageId = "msg-shorten";

        // Push with a 1-hour delay so it is not immediately poppable
        queueDAO.push(queueName, messageId, 3600L);
        assertEquals(0, queueDAO.pop(queueName, 1, 100).size());

        // Shorten delivery to now (0 s) — should succeed and return true
        boolean shortened = queueDAO.setUnackTimeoutIfShorter(queueName, messageId, 0L);
        assertTrue(
                "setUnackTimeoutIfShorter should return true when it actually shortens", shortened);

        // Message must now be immediately poppable
        List<String> popped = queueDAO.pop(queueName, 1, 100);
        assertEquals(1, popped.size());
        assertEquals(messageId, popped.get(0));
    }

    /**
     * A message that was taken is due again when its unack lease ends, a minute after it was taken:
     * a shorter time must apply to it. The sweeper takes a workflow's decider message to look at
     * the workflow; a worker that then polls a task with a 5 second response timeout shortens the
     * next look to 5 seconds, and it has to be looked at then, not when the lease is found to be
     * over.
     */
    @Test
    public void setUnackTimeoutIfShorterShortensAMessageThatWasTaken() {
        String queueName = "setUnackIfShorter_taken";
        String messageId = "msg-taken";

        queueDAO.push(queueName, messageId, 0L);
        assertEquals(List.of(messageId), queueDAO.pop(queueName, 1, 100));
        assertEquals(0, queueDAO.pop(queueName, 1, 100).size());

        assertTrue(
                "a taken message is due in a minute: one second is shorter",
                queueDAO.setUnackTimeoutIfShorter(queueName, messageId, 1_000L));
        await().atMost(5, TimeUnit.SECONDS)
                .until(() -> queueDAO.pop(queueName, 1, 100).equals(List.of(messageId)));

        // taken again: an hour is not shorter than the minute its lease has left
        assertFalse(
                "a time after the lease ends must not extend it",
                queueDAO.setUnackTimeoutIfShorter(queueName, messageId, 3_600_000L));
    }

    @Test
    public void setUnackTimeoutIfShorterDoesNotExtend() {
        String queueName = "setUnackIfShorter_noextend";
        String messageId = "msg-noextend";

        // Push with offset 0 so it is immediately available
        queueDAO.push(queueName, messageId, 0L);

        // Try to push deliver_on far into the future — must be rejected
        boolean extended = queueDAO.setUnackTimeoutIfShorter(queueName, messageId, 3_600_000L);
        assertFalse(
                "setUnackTimeoutIfShorter must not extend an already-closer delivery time",
                extended);

        // Message must still be immediately poppable
        List<String> popped = queueDAO.pop(queueName, 1, 100);
        assertEquals(1, popped.size());
        assertEquals(messageId, popped.get(0));
    }

    @Test
    public void setUnackTimeoutIfShorterReturnsFalseForNonExistent() {
        String queueName = "setUnackIfShorter_nonexistent";
        boolean updated = queueDAO.setUnackTimeoutIfShorter(queueName, "no-such-message", 0L);
        assertFalse(
                "setUnackTimeoutIfShorter must return false for a non-existent message", updated);
    }

    /**
     * Boundary: when the new timeout would result in the same delivery time as the current one, the
     * message is NOT shorter — method must return false and leave deliver_on unchanged.
     */
    @Test
    public void setUnackTimeoutIfShorterReturnsFalseWhenEqualTimeout() {
        String queueName = "setUnackIfShorter_equal";
        String messageId = "msg-equal";

        // Push with offset 0 so deliver_on ≈ now
        queueDAO.push(queueName, messageId, 0L);

        // Try to set unack timeout to 0 again — deliver_on = LEAST(≈now, ≈now+0) = no change
        // The WHERE condition `deliver_on > now + 0` is false, so returns false
        boolean result = queueDAO.setUnackTimeoutIfShorter(queueName, messageId, 0L);
        assertFalse("Equal timeout must not update deliver_on — returns false", result);

        // Message remains immediately poppable (deliver_on unchanged)
        List<String> popped = queueDAO.pop(queueName, 1, 100);
        assertEquals(1, popped.size());
        assertEquals(messageId, popped.get(0));
    }

    /**
     * Boundary: a very large timeout (1 hour) is correctly rejected when message is already
     * overdue, and a subsequent shortened call (0 ms) is accepted.
     */
    @Test
    public void setUnackTimeoutIfShorterRejectsExtensionThenAcceptsShortening() {
        String queueName = "setUnackIfShorter_reject_then_accept";
        String messageId = "msg-reject-accept";

        queueDAO.push(queueName, messageId, 3600L); // 1 hour delay

        // Try to extend to 2 hours — must be rejected
        boolean extended = queueDAO.setUnackTimeoutIfShorter(queueName, messageId, 7_200_000L);
        assertFalse("Extending an already-future deliver_on must return false", extended);

        // Shorten to immediate — must be accepted
        boolean shortened = queueDAO.setUnackTimeoutIfShorter(queueName, messageId, 0L);
        assertTrue("Shortening to now must return true", shortened);

        List<String> popped = queueDAO.pop(queueName, 1, 100);
        assertEquals(1, popped.size());
        assertEquals(messageId, popped.get(0));
    }

    @Test
    public void popOfAnAlreadyDueMessageIsNotReleasedByTheUnackSweep() throws Exception {
        String queueName = "pop_resets_ready_time";
        String messageId = "already-due";

        queueDAO.push(queueName, messageId, 0);
        setDeliverOnMinutesAgo(queueName, messageId);

        List<String> taken = queueDAO.pop(queueName, 1, 0);
        assertEquals(1, taken.size());
        assertEquals(messageId, taken.get(0));

        queueDAO.processAllUnacks();

        List<String> again = queueDAO.pop(queueName, 1, 0);
        assertTrue(
                "a take of a message that had already been waiting must not be handed out again",
                again.isEmpty());
    }

    @Test
    public void unackSweepReleasesATakeOlderThanSixtySeconds() throws Exception {
        String queueName = "stale_take_is_released";
        String messageId = "stale-take";

        queueDAO.push(queueName, messageId, 0);
        List<String> taken = queueDAO.pop(queueName, 1, 0);
        assertEquals(1, taken.size());

        setDeliverOnMinutesAgo(queueName, messageId);
        queueDAO.processAllUnacks();

        List<String> again = queueDAO.pop(queueName, 1, 0);
        assertEquals(1, again.size());
        assertEquals(messageId, again.get(0));
    }

    private void setDeliverOnMinutesAgo(String queueName, String messageId) throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement statement =
                    conn.prepareStatement(
                            "UPDATE queue_message SET deliver_on = current_timestamp - interval '2 minutes' WHERE queue_name = ? AND message_id = ?")) {
                statement.setString(1, queueName);
                statement.setString(2, messageId);
                assertEquals(1, statement.executeUpdate());
            }
            conn.commit();
        }
    }

    @Test
    public void pushPoppedMessageResetsPoppedStateAndMakesImmediatelyAvailable() {
        String queueName = "requeue_popped_test";
        String messageId = "requeue-msg-1";

        // Push a message 'requeue-msg-1' with offset 0
        queueDAO.push(queueName, messageId, 0L);

        // Pop the message
        List<String> popped = queueDAO.pop(queueName, 1, 100);
        assertEquals(1, popped.size());
        assertEquals(messageId, popped.get(0));

        // Assert directly via query on table queue_message that popped = true
        assertTrue(
                "popped column in queue_message should be true after message was popped",
                getPoppedState(queueName, messageId));

        // Re-push the message
        queueDAO.push(queueName, messageId, 0L);

        // Assert directly via query on table queue_message that popped = false
        assertFalse(
                "popped column in queue_message should be reset to false after re-push",
                getPoppedState(queueName, messageId));

        // Pop again: assert message is returned immediately
        List<String> repopped = queueDAO.pop(queueName, 1, 100);
        assertEquals(1, repopped.size());
        assertEquals(messageId, repopped.get(0));
    }

    private boolean getPoppedState(String queueName, String messageId) {
        try (Connection conn = dataSource.getConnection();
                PreparedStatement stmt =
                        conn.prepareStatement(
                                "SELECT popped FROM queue_message WHERE queue_name = ? AND message_id = ?")) {
            stmt.setString(1, queueName);
            stmt.setString(2, messageId);
            try (ResultSet rs = stmt.executeQuery()) {
                assertTrue("Message record must exist in queue_message", rs.next());
                return rs.getBoolean("popped");
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    // @Test
    public void processUnacksTest() {
        processUnacks(
                () -> {
                    // Process unacks
                    queueDAO.processUnacks("process_unacks_test");
                },
                "process_unacks_test");
    }

    /**
     * One failed processAllUnacks run must not stop later runs. The database is made to fail for
     * real by hiding queue_message, and the same work is scheduled twice the way the DAO schedules
     * it: once raw, once through runScheduledProcessAllUnacks. The raw schedule is cancelled by its
     * first failure; the guarded one keeps running and un-pops the message once the table is back.
     */
    @Test
    public void scheduledProcessAllUnacksSurvivesAFailedRun() throws Exception {
        String queueName = "unack_survives_failed_run";
        queueDAO.push(queueName, "m1", 0);
        assertEquals(1, queueDAO.pollMessages(queueName, 1, 1_000).size());
        // processAllUnacks only un-pops messages whose deliver_on is more than 60 s in the past.
        executeSql(
                "UPDATE queue_message SET deliver_on = current_timestamp - interval '2 minutes'"
                        + " WHERE queue_name = '"
                        + queueName
                        + "'");
        assertEquals(1L, poppedCount(queueName));

        ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2);
        try {
            ScheduledFuture<?> unguarded;
            ScheduledFuture<?> guarded;
            executeSql("ALTER TABLE queue_message RENAME TO queue_message_hidden");
            try {
                unguarded =
                        scheduler.scheduleAtFixedRate(
                                queueDAO::processAllUnacks, 0, 50, TimeUnit.MILLISECONDS);
                guarded =
                        scheduler.scheduleAtFixedRate(
                                queueDAO::runScheduledProcessAllUnacks,
                                0,
                                50,
                                TimeUnit.MILLISECONDS);
                await().atMost(10, TimeUnit.SECONDS).until(unguarded::isDone);
            } finally {
                executeSql("ALTER TABLE queue_message_hidden RENAME TO queue_message");
            }

            // Without the guard, the first failure ends the schedule for good.
            assertThrows(ExecutionException.class, unguarded::get);

            // With it, a later run un-pops the message once the database is back.
            await().atMost(10, TimeUnit.SECONDS).until(() -> poppedCount(queueName) == 0L);
            assertFalse(guarded.isDone());
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    public void pollIndexReplacesComboIndex() throws SQLException {
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps =
                        conn.prepareStatement(
                                "SELECT c.relname, i.indisvalid, pg_get_indexdef(i.indexrelid)"
                                        + " FROM pg_index i"
                                        + " JOIN pg_class c ON c.oid = i.indexrelid"
                                        + " WHERE i.indrelid = 'queue_message'::regclass")) {
            Map<String, String> definitions = new HashMap<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    assertTrue(rs.getString(1) + " is not valid", rs.getBoolean(2));
                    definitions.put(rs.getString(1), rs.getString(3));
                }
            }
            assertFalse(
                    "combo_queue_message should be dropped",
                    definitions.containsKey("combo_queue_message"));
            String pollIndex = definitions.get("queue_message_poll_idx");
            assertNotNull("queue_message_poll_idx should exist", pollIndex);
            // V23 creates queue_message_poll_idx with columns ordered for the poll query.
            // Key columns: (queue_name, popped, deliver_on, priority DESC, created_on)
            // Included column: message_id
            assertTrue(
                    pollIndex,
                    pollIndex.contains(
                            "(queue_name, popped, deliver_on, priority DESC, created_on)"
                                    + " INCLUDE (message_id)"));
        }
    }

    /**
     * The poll must read ready messages in index order. A Sort node means the index no longer
     * matches the ORDER BY, and every poll would read and sort the whole queue.
     */
    @Test
    public void pollUsesPopIndexWithoutSort() throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                // An empty test table makes a sequential scan the cheapest plan; switch it off so
                // the planner shows which index the query can use.
                conn.prepareStatement("SET LOCAL enable_seqscan = off").execute();
                conn.prepareStatement("SET LOCAL enable_bitmapscan = off").execute();
                StringBuilder plan = new StringBuilder();
                try (PreparedStatement ps =
                                conn.prepareStatement(
                                        "EXPLAIN SELECT queue_name, message_id FROM queue_message"
                                                + " WHERE queue_name = 'pop_index_queue'"
                                                + " AND popped = false"
                                                + " AND deliver_on <= (current_timestamp"
                                                + " + (1000 || ' microseconds')::interval)"
                                                + " ORDER BY deliver_on, priority DESC, created_on"
                                                + " LIMIT 10");
                        ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        plan.append(rs.getString(1)).append('\n');
                    }
                }
                assertTrue(plan.toString(), plan.toString().contains("queue_message_poll_idx"));
                assertFalse(plan.toString(), plan.toString().contains("Sort"));
            } finally {
                conn.rollback();
            }
        }
    }

    private void executeSql(String sql) {
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            conn.prepareStatement(sql).executeUpdate();
            conn.commit();
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    private long poppedCount(String queueName) {
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps =
                        conn.prepareStatement(
                                "SELECT count(*) FROM queue_message WHERE queue_name = ? AND popped")) {
            ps.setString(1, queueName);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    // @Test
    public void processAllUnacksTest() {
        processUnacks(
                () -> {
                    // Process all unacks
                    queueDAO.processAllUnacks();
                },
                "process_unacks_test");
    }

    private void processUnacks(Runnable unack, String queueName) {
        // Count of messages in the queue(s)
        final int count = 10;
        // Number of messages to process acks for
        final int unackedCount = 4;
        // A secondary queue to make sure we don't accidentally process other queues
        final String otherQueueName = "process_unacks_test_other_queue";

        // Create testing queue with some messages (but not all) that will be popped/acked.
        for (int i = 0; i < count; i++) {
            int offset = 0;
            if (i >= unackedCount) {
                offset = 1_000_000;
            }

            queueDAO.push(queueName, "unack-" + i, offset);
        }

        // Create a second queue to make sure that unacks don't occur for it
        for (int i = 0; i < count; i++) {
            queueDAO.push(otherQueueName, "other-" + i, 0);
        }

        // Poll for first batch of messages (should be equal to unackedCount)
        List<Message> polled = queueDAO.pollMessages(queueName, 100, 10_000);
        assertNotNull(polled);
        assertFalse(polled.isEmpty());
        assertEquals(unackedCount, polled.size());

        // Poll messages from the other queue so we know they don't get unacked later
        queueDAO.pollMessages(otherQueueName, 100, 10_000);

        // Ack one of the polled messages
        assertTrue(queueDAO.ack(queueName, "unack-1"));

        // Should have one less un-acked popped message in the queue
        Long uacked = queueDAO.queuesDetailVerbose().get(queueName).get("a").get("uacked");
        assertNotNull(uacked);
        assertEquals(uacked.longValue(), unackedCount - 1);

        unack.run();

        // Check uacks for both queues after processing
        Map<String, Map<String, Map<String, Long>>> details = queueDAO.queuesDetailVerbose();
        uacked = details.get(queueName).get("a").get("uacked");
        assertNotNull(uacked);
        assertEquals(
                "The messages that were polled should be unacked still",
                uacked.longValue(),
                unackedCount - 1);

        Long otherUacked = details.get(otherQueueName).get("a").get("uacked");
        assertNotNull(otherUacked);
        assertEquals(
                "Other queue should have all unacked messages", otherUacked.longValue(), count);

        Long size = queueDAO.queuesDetail().get(queueName);
        assertNotNull(size);
        assertEquals(size.longValue(), count - unackedCount);
    }
}
