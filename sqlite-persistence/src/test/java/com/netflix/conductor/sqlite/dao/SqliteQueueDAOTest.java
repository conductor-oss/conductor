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
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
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
import com.netflix.conductor.sqlite.config.SqliteConfiguration;
import com.netflix.conductor.sqlite.util.Query;

import com.google.common.collect.ImmutableList;
import tools.jackson.databind.ObjectMapper;

import static org.awaitility.Awaitility.await;
import static org.junit.Assert.*;
import static org.junit.Assert.assertNotNull;

@ContextConfiguration(
        classes = {
            TestObjectMapperConfiguration.class,
            SqliteConfiguration.class,
            FlywayAutoConfiguration.class
        })
@RunWith(SpringRunner.class)
@SpringBootTest(properties = "spring.flyway.clean-disabled=false")
public class SqliteQueueDAOTest {

    private static final Logger LOGGER = LoggerFactory.getLogger(SqliteQueueDAOTest.class);

    @Autowired private SqliteQueueDAO queueDAO;

    @Qualifier("dataSource")
    @Autowired
    private DataSource dataSource;

    @Autowired private ObjectMapper objectMapper;

    @Rule public TestName name = new TestName();

    @Autowired Flyway flyway;

    @Before
    public void before() {
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(true);
            String[] stmts = new String[] {"delete from queue;", "delete from queue_message;"};
            for (String stmt : stmts) {
                conn.prepareStatement(stmt).executeUpdate();
            }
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
     * Test fix for https://github.com/conductor-oss/conductor/issues/142
     *
     * <p>When fewer than {@code count} messages are available, pollMessages should return as soon
     * as at least one message is available rather than blocking for the full timeout waiting to
     * fill the whole batch.
     */
    /**
     * A message id is unique within a queue, not across queues: a native workflow's continuation is
     * offered on the queue of the worker that holds the execution and, as a fallback, on the shared
     * queue, under the same id. A pop takes it from the queue polled and from no other.
     */
    /**
     * A poll waiting on an empty queue returns as soon as a message is pushed in this process, not
     * at its next recheck: the push rings the queue's doorbell. A push that is not due yet does not
     * wake it early.
     */
    @Test
    public void aWaitingPollReturnsAsSoonAsAMessageIsPushed() throws Exception {
        String queueName = "pushWakesPoll";
        queueDAO.flush(queueName);
        for (int i = 0; i < 5; i++) {
            String id = "m" + i;
            Thread pusher =
                    new Thread(
                            () -> {
                                sleepMillis(30);
                                queueDAO.push(queueName, id, 0);
                            });
            long start = System.nanoTime();
            pusher.start();
            List<String> popped = queueDAO.pop(queueName, 1, 2000);
            long tookMillis = (System.nanoTime() - start) / 1_000_000;
            pusher.join();
            assertEquals(List.of(id), popped);
            // pushed at about 30 ms; a recheck every 100 ms would find it at about 100 ms
            assertTrue("popped after " + tookMillis + " ms", tookMillis < 80);
        }

        // a delayed message is found when it is due, by the recheck
        queueDAO.push(queueName, "later", 1);
        long start = System.nanoTime();
        List<String> popped = queueDAO.pop(queueName, 1, 3000);
        long tookMillis = (System.nanoTime() - start) / 1_000_000;
        assertEquals(List.of("later"), popped);
        assertTrue("popped after " + tookMillis + " ms", tookMillis >= 500);
    }

    private static void sleepMillis(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    public void popTakesAMessageFromTheQueuePolledOnly() {
        queueDAO.push("pin-a:code", "msg-1", 0);
        queueDAO.push("code", "msg-1", 0);

        assertEquals(List.of("msg-1"), queueDAO.pop("pin-a:code", 10, 100));

        // still on the other queue, to be taken once
        assertEquals(List.of("msg-1"), queueDAO.pop("code", 10, 100));
        assertEquals(List.of(), queueDAO.pop("code", 10, 100));
    }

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
                "SELECT COUNT(*) FROM queue_message WHERE queue_name = ? AND popped = false AND deliver_on <= strftime('%Y-%m-%d %H:%M:%f', 'now')";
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

    @Test
    public void setUnackTimeoutIfShorterReturnsFalseWhenEqualTimeout() {
        String queueName = "setUnackIfShorter_equal";
        String messageId = "msg-equal";
        queueDAO.push(queueName, messageId, 0L);

        boolean result = queueDAO.setUnackTimeoutIfShorter(queueName, messageId, 0L);
        assertFalse("Equal timeout must not update deliver_on — returns false", result);

        List<String> popped = queueDAO.pop(queueName, 1, 100);
        assertEquals(1, popped.size());
        assertEquals(messageId, popped.get(0));
    }

    @Test
    public void setUnackTimeoutIfShorterRejectsExtensionThenAcceptsShortening() {
        String queueName = "setUnackIfShorter_reject_then_accept";
        String messageId = "msg-reject-accept";
        queueDAO.push(queueName, messageId, 3600L);

        boolean extended = queueDAO.setUnackTimeoutIfShorter(queueName, messageId, 7_200_000L);
        assertFalse("Extending must return false", extended);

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
            conn.setAutoCommit(true);
            try (PreparedStatement statement =
                    conn.prepareStatement(
                            "UPDATE queue_message SET deliver_on = strftime('%Y-%m-%d %H:%M:%f', 'now', '-2 minutes') WHERE queue_name = ? AND message_id = ?")) {
                statement.setString(1, queueName);
                statement.setString(2, messageId);
                assertEquals(1, statement.executeUpdate());
            }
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

    /**
     * A Duration push keeps its milliseconds: retry jitter (backoffJitterMs) is sub-second, and
     * cutting it to whole seconds made every jittered retry due at the same time.
     */
    @Test
    public void pushWithDurationKeepsMilliseconds() throws Exception {
        String queueName = "duration_ms_queue";
        queueDAO.push(queueName, "a", 0, Duration.ofMillis(1000));
        queueDAO.push(queueName, "b", 0, Duration.ofMillis(1900));

        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps =
                        conn.prepareStatement(
                                "SELECT CAST(round((julianday(b.deliver_on) - julianday(a.deliver_on)) * 86400000) AS INTEGER)"
                                        + " FROM queue_message a, queue_message b"
                                        + " WHERE a.queue_name = ? AND a.message_id = 'a'"
                                        + " AND b.queue_name = ? AND b.message_id = 'b'")) {
            ps.setString(1, queueName);
            ps.setString(2, queueName);
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                long gapMs = rs.getLong(1);
                assertTrue(
                        "deliver_on of the 1900ms push should be ~900ms after the 1000ms push, was "
                                + gapMs
                                + "ms",
                        gapMs >= 700);
            }
        }
    }

    /**
     * Guards against sub-second {@code backoffJitterMs} retries colliding: two delays that truncate
     * to the same whole second (100ms and 900ms) must still become due 900ms apart, not at the same
     * instant. Without the fix, {@code deliver_on} drops the milliseconds and both messages are due
     * together, so "late" would already be poppable alongside "early".
     */
    @Test
    public void subSecondDurationDelaysSurviveRounding() throws Exception {
        String queueName = "sub_second_rounding_queue";
        queueDAO.push(queueName, "early", 0, Duration.ofMillis(100));
        queueDAO.push(queueName, "late", 0, Duration.ofMillis(900));

        Thread.sleep(400);
        List<String> firstPop = queueDAO.pop(queueName, 10, 100);
        assertTrue("early should be due after 400ms", firstPop.contains("early"));
        assertFalse(
                "late (900ms delay) must not be due yet after only 400ms; its millisecond delay"
                        + " must not have been truncated away",
                firstPop.contains("late"));

        Thread.sleep(600);
        List<String> secondPop = queueDAO.pop(queueName, 10, 100);
        assertTrue(
                "late should be due once its 900ms delay has passed", secondPop.contains("late"));
    }
}
