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
package com.netflix.conductor.core.dao;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.function.LongSupplier;

import com.netflix.conductor.common.model.WorkflowMessage;
import com.netflix.conductor.core.config.WorkflowMessageQueueProperties;
import com.netflix.conductor.dao.WorkflowMessageQueueDAO;

/**
 * In-memory implementation of {@link WorkflowMessageQueueDAO} backed by a {@link HashMap} of
 * bounded {@link LinkedList} queues, with all access serialized via {@code synchronized}.
 *
 * <p>Used as the default DAO when no Redis-backed implementation is available (e.g. when {@code
 * conductor.db.type} is not a Redis variant). Not durable across server restarts.
 *
 * <p>A claim moves messages from the head of the queue to the claimant's claim, so a second run of
 * the same claimant gets them again. Claimed messages do not count in {@link #size} or toward the
 * maximum queue size.
 *
 * <p>As Redis expires its keys, a workflow's queue and claims are dropped once neither has been
 * pushed to or claimed from for {@code ttlSeconds}: a claim that another server makes after the
 * workflow ended and its queue was deleted is then not kept for ever.
 */
public class InMemoryWorkflowMessageQueueDAO implements WorkflowMessageQueueDAO {

    private final Map<String, Queue<WorkflowMessage>> queues = new HashMap<>();

    /** Per workflow, each claimant's claim. */
    private final Map<String, Map<String, Claim>> claimsByWorkflowId = new HashMap<>();

    /** A claimant's claim: the ordinal it claimed with and the messages it got. */
    private record Claim(long ordinal, List<WorkflowMessage> messages) {}

    private final int maxQueueSize;

    /** The idle time after which a workflow is dropped; 0 or less keeps it for ever. */
    private final long ttlMillis;

    private final LongSupplier clock;

    /** When each workflow's queue or claims were last pushed to or claimed from. */
    private final Map<String, Long> lastUsed = new HashMap<>();

    private long nextExpiry;

    public InMemoryWorkflowMessageQueueDAO(WorkflowMessageQueueProperties properties) {
        this(properties, System::currentTimeMillis);
    }

    InMemoryWorkflowMessageQueueDAO(WorkflowMessageQueueProperties properties, LongSupplier clock) {
        this.maxQueueSize = properties.getMaxQueueSize();
        this.ttlMillis = properties.getTtlSeconds() * 1000;
        this.clock = clock;
    }

    /** Marks {@code workflowId} in use, and drops the workflows idle for the TTL. */
    private void used(String workflowId) {
        long now = clock.getAsLong();
        Long last = lastUsed.put(workflowId, now);
        if (ttlMillis > 0 && last != null && now - last > ttlMillis) {
            // idle for the TTL before this use: gone, as an expired Redis key is
            queues.remove(workflowId);
            claimsByWorkflowId.remove(workflowId);
        }
        if (ttlMillis > 0 && now >= nextExpiry) {
            nextExpiry = now + ttlMillis / 2;
            lastUsed.entrySet()
                    .removeIf(
                            e -> {
                                boolean idle = now - e.getValue() > ttlMillis;
                                if (idle) {
                                    queues.remove(e.getKey());
                                    claimsByWorkflowId.remove(e.getKey());
                                }
                                return idle;
                            });
        }
    }

    /** The number of workflows with a queue or claims. */
    synchronized int workflowsHeld() {
        Set<String> held = new HashSet<>(queues.keySet());
        held.addAll(claimsByWorkflowId.keySet());
        return held.size();
    }

    @Override
    public synchronized void push(String workflowId, WorkflowMessage message) {
        used(workflowId);
        Queue<WorkflowMessage> queue = queues.computeIfAbsent(workflowId, k -> new LinkedList<>());
        if (queue.size() >= maxQueueSize) {
            throw new IllegalStateException(
                    "Workflow message queue for workflowId="
                            + workflowId
                            + " has reached the maximum size of "
                            + maxQueueSize);
        }
        queue.add(message);
    }

    @Override
    public synchronized List<WorkflowMessage> pop(String workflowId, int maxCount) {
        Queue<WorkflowMessage> queue = queues.get(workflowId);
        if (queue == null || queue.isEmpty()) {
            return Collections.emptyList();
        }
        List<WorkflowMessage> result = new ArrayList<>(maxCount);
        for (int i = 0; i < maxCount && !queue.isEmpty(); i++) {
            result.add(queue.poll());
        }
        return result;
    }

    @Override
    public synchronized List<WorkflowMessage> claim(
            String workflowId, int maxCount, String claimant, long ordinal) {
        used(workflowId);
        Map<String, Claim> mine =
                claimsByWorkflowId.computeIfAbsent(workflowId, k -> new HashMap<>());
        Claim current = mine.get(claimant);
        if (current != null && ordinal < current.ordinal()) {
            // a later run of this pull has claimed: this run is stale, takes nothing new
            return Collections.emptyList();
        }
        if (current != null && ordinal == current.ordinal() && !current.messages().isEmpty()) {
            return current.messages();
        }
        // an earlier iteration's claim is replaced: the loop only came here after it recorded its
        // result. Claims of other pulls stay.
        List<WorkflowMessage> claimed = List.copyOf(pop(workflowId, maxCount));
        mine.put(claimant, new Claim(ordinal, claimed));
        return claimed;
    }

    @Override
    public boolean supportsClaims() {
        return true;
    }

    @Override
    public synchronized long size(String workflowId) {
        Queue<WorkflowMessage> queue = queues.get(workflowId);
        return queue == null ? 0 : queue.size();
    }

    @Override
    public synchronized void delete(String workflowId) {
        queues.remove(workflowId);
        claimsByWorkflowId.remove(workflowId);
        lastUsed.remove(workflowId);
    }
}
