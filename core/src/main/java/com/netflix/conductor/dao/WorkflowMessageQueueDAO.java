/*
 * Copyright 2024 Conductor Authors.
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

import java.util.List;

import com.netflix.conductor.common.model.WorkflowMessage;

/**
 * DAO for the per-workflow message queue used by the Workflow Message Queue (WMQ) feature.
 *
 * <p>Each workflow has at most one queue, identified by its workflow ID. Messages are ordered FIFO.
 * Implementations must guarantee that {@link #pop} is atomic — concurrent callers must not receive
 * overlapping messages.
 */
public interface WorkflowMessageQueueDAO {

    /**
     * Append a message to the tail of the workflow's queue.
     *
     * @param workflowId the target workflow instance ID
     * @param message the message to enqueue
     * @throws IllegalStateException if the queue has reached the configured maximum size
     */
    void push(String workflowId, WorkflowMessage message);

    /**
     * Atomically remove and return up to {@code maxCount} messages from the head of the queue.
     *
     * <p>Returns an empty list (never null) if the queue is empty.
     *
     * @param workflowId the target workflow instance ID
     * @param maxCount maximum number of messages to return; must be &gt;= 1
     * @return dequeued messages, oldest first
     */
    List<WorkflowMessage> pop(String workflowId, int maxCount);

    /**
     * Return the current number of messages in the queue without removing any.
     *
     * @param workflowId the target workflow instance ID
     * @return queue depth, or 0 if the queue does not exist
     */
    long size(String workflowId);

    /**
     * Delete the entire queue for the given workflow. Called on workflow termination. Safe to call
     * if no queue exists (no-op).
     *
     * @param workflowId the workflow instance ID whose queue should be removed
     */
    void delete(String workflowId);

    /**
     * Returns up to {@code maxCount} messages for {@code claimant}, without losing them if the
     * caller fails before recording them. The first call claims messages from the head of the
     * queue; a repeated call with the same claimant returns the same messages. Claims of other
     * claimants stay. A PULL_WORKFLOW_MESSAGES task claims under its reference name, so a re-run of
     * the task, after its server died mid-run or when two servers run it at once, gets the same
     * messages instead of losing some.
     *
     * <p>The default pops, for queues without claims.
     */
    default List<WorkflowMessage> claim(String workflowId, int maxCount, String claimant) {
        return claim(workflowId, maxCount, claimant, 0);
    }

    /**
     * As {@link #claim(String, int, String)}, for a claimant that runs more than once.
     *
     * <p>{@code claimant} names the pull and is the same for every run of it: for a task in a loop,
     * the reference name without the iteration. {@code ordinal} tells the runs apart and only
     * grows: the loop iteration. A claim with a higher ordinal deletes what the same claimant
     * claimed with a lower one, because the loop only continues after that result was recorded.
     * Once a higher ordinal has claimed, a run with a lower one gets only what it claimed before,
     * never new messages: a stale run, resumed after a pause, would otherwise take messages that no
     * task records.
     */
    default List<WorkflowMessage> claim(
            String workflowId, int maxCount, String claimant, long ordinal) {
        return pop(workflowId, maxCount);
    }

    /** Whether {@link #claim} can be repeated safely. */
    default boolean supportsClaims() {
        return false;
    }
}
