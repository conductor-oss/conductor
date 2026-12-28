/*
 * Copyright 2026 Conductor Authors.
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
package com.netflix.conductor.dao;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.Test;

import com.netflix.conductor.common.model.WorkflowMessage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The claim rules of {@link WorkflowMessageQueueDAO#claim(String, int, String, long)}, for a queue
 * that supports claims. A subclass gives a store whose maximum queue size is {@code maxQueueSize}.
 */
public abstract class WorkflowMessageQueueClaimContract {

    /** A store with an empty queue for every workflow this test uses. */
    protected abstract WorkflowMessageQueueDAO dao(int maxQueueSize);

    private static WorkflowMessage message(String id, String workflowId) {
        return new WorkflowMessage(id, workflowId, java.util.Map.of("id", id), "now");
    }

    private static List<String> ids(List<WorkflowMessage> messages) {
        return messages.stream().map(WorkflowMessage::getId).toList();
    }

    @Test
    public void supportsClaims() {
        assertTrue(dao(100).supportsClaims());
    }

    /**
     * A pull that runs again, because its server died mid-run or two servers ran it at once, gets
     * the messages the first run claimed. The next iteration of the same pull deletes them.
     */
    @Test
    public void claimsAreRepeatableAndDeletedByTheNextIterationOfThePull() {
        WorkflowMessageQueueDAO dao = dao(100);
        dao.push("wf", message("a", "wf"));
        dao.push("wf", message("b", "wf"));
        dao.push("wf", message("c", "wf"));

        assertEquals(List.of("a", "b"), ids(dao.claim("wf", 2, "pull", 1)));
        // the same run again: same messages, nothing new claimed, nothing lost
        assertEquals(List.of("a", "b"), ids(dao.claim("wf", 2, "pull", 1)));
        // claimed messages are delivered: only c is still queued
        assertEquals(1, dao.size("wf"));

        // the next iteration deletes a and b, and claims c
        assertEquals(List.of("c"), ids(dao.claim("wf", 2, "pull", 2)));
        assertEquals(0, dao.size("wf"));
        assertTrue(dao.claim("wf", 2, "pull", 3).isEmpty());
    }

    /**
     * A stale run of an older iteration, resumed after a pause, takes no new messages once a later
     * iteration of the same pull has claimed: no task would record them.
     */
    @Test
    public void aStaleRunOfAPullTakesNoNewMessages() {
        WorkflowMessageQueueDAO dao = dao(100);
        dao.push("wf", message("a", "wf"));
        assertEquals(List.of("a"), ids(dao.claim("wf", 5, "pull", 10)));
        assertTrue(dao.claim("wf", 5, "pull", 11).isEmpty()); // deletes a
        dao.push("wf", message("close", "wf"));
        // the stale run of iteration 10 resumes: it must not take the new message
        assertTrue(dao.claim("wf", 5, "pull", 10).isEmpty());
        assertEquals(List.of("close"), ids(dao.claim("wf", 5, "pull", 11)));
        // after the execution ends its fences are gone, so a restart starts from iteration 1
        dao.delete("wf");
        dao.push("wf", message("again", "wf"));
        assertEquals(List.of("again"), ids(dao.claim("wf", 5, "pull", 1)));
    }

    /** The iteration of one pull says nothing about another pull. */
    @Test
    public void aPullAfterALoopOrInASecondLoopGetsMessages() {
        WorkflowMessageQueueDAO dao = dao(100);
        dao.push("wf", message("a", "wf"));
        assertEquals(List.of("a"), ids(dao.claim("wf", 5, "loop_pull", 3)));
        dao.push("wf", message("b", "wf"));
        dao.push("wf", message("c", "wf"));

        assertEquals(List.of("b"), ids(dao.claim("wf", 1, "final_pull", 0)));
        assertEquals(List.of("c"), ids(dao.claim("wf", 1, "second_loop_pull", 1)));
    }

    /** Two pulls in parallel branches keep their claims: a re-run of either gets its own again. */
    @Test
    public void aClaimLeavesTheClaimsOfOtherPulls() {
        WorkflowMessageQueueDAO dao = dao(100);
        dao.push("wf", message("a", "wf"));
        dao.push("wf", message("b", "wf"));
        dao.push("wf", message("c", "wf"));

        assertEquals(List.of("a"), ids(dao.claim("wf", 1, "pull_a", 0)));
        assertEquals(List.of("b"), ids(dao.claim("wf", 1, "pull_b", 0)));
        assertEquals(List.of("a"), ids(dao.claim("wf", 1, "pull_a", 0)));
        assertEquals(List.of("b"), ids(dao.claim("wf", 1, "pull_b", 0)));
        assertEquals(1, dao.size("wf")); // only c is still queued
    }

    /** Claimed messages are delivered: they leave room in the queue for new ones. */
    @Test
    public void claimedMessagesDoNotCountTowardTheMaximum() {
        WorkflowMessageQueueDAO dao = dao(2);
        dao.push("wf", message("a", "wf"));
        dao.push("wf", message("b", "wf"));
        assertEquals(List.of("a", "b"), ids(dao.claim("wf", 5, "pull", 0)));

        dao.push("wf", message("c", "wf"));
        assertEquals(1, dao.size("wf"));
    }

    /** Deleting a workflow's queue deletes its claims too. */
    @Test
    public void deleteRemovesTheClaims() {
        WorkflowMessageQueueDAO dao = dao(100);
        dao.push("wf", message("a", "wf"));
        assertEquals(List.of("a"), ids(dao.claim("wf", 5, "pull", 4)));
        dao.delete("wf");
        assertTrue(dao.claim("wf", 5, "pull", 4).isEmpty());
        assertEquals(0, dao.size("wf"));
    }

    /**
     * Two runs of the same pull at once, as when the worker that holds an execution and another
     * worker both take its handler run: both get the same messages, and no message is lost or
     * claimed twice.
     */
    @Test
    public void concurrentRunsOfOnePullGetTheSameMessages() throws Exception {
        WorkflowMessageQueueDAO dao = dao(1000);
        for (int i = 0; i < 300; i++) {
            dao.push("wf", message("m" + i, "wf"));
        }
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Set<String> seen = new HashSet<>();
            for (int ordinal = 1; ordinal <= 30; ordinal++) {
                long o = ordinal;
                CountDownLatch start = new CountDownLatch(1);
                List<Future<List<String>>> runs = new ArrayList<>();
                for (int r = 0; r < 2; r++) {
                    runs.add(
                            pool.submit(
                                    () -> {
                                        start.await();
                                        return ids(dao.claim("wf", 10, "handlers", o));
                                    }));
                }
                start.countDown();
                List<String> first = runs.get(0).get();
                List<String> second = runs.get(1).get();
                assertEquals("ordinal " + o, first, second);
                assertEquals("ordinal " + o, 10, first.size());
                for (String id : first) {
                    assertTrue("claimed twice: " + id, seen.add(id));
                }
            }
            assertEquals(300, seen.size());
            assertEquals(0, dao.size("wf"));
        } finally {
            pool.shutdownNow();
        }
    }
}
