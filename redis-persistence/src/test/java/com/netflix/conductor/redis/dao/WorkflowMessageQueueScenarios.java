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
package com.netflix.conductor.redis.dao;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import com.netflix.conductor.common.model.WorkflowMessage;
import com.netflix.conductor.dao.WorkflowMessageQueueDAO;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Scenarios that the tests of the Redis workflow message queue run on more than one store. */
final class WorkflowMessageQueueScenarios {

    private WorkflowMessageQueueScenarios() {}

    static WorkflowMessage message(String id, String workflowId) {
        return new WorkflowMessage(id, workflowId, Map.of("id", id), "now");
    }

    static List<String> ids(List<WorkflowMessage> messages) {
        return messages.stream().map(WorkflowMessage::getId).toList();
    }

    /**
     * Many runs claim from one workflow's queue at the same time, through every server in {@code
     * servers}, while a producer pushes. The runs of one claimant use the same ordinal and then
     * higher ordinals. Each message must reach exactly one ordinal of exactly one claimant, every
     * run of that ordinal must get the same messages, and each claimant must get its messages in
     * the order they were pushed.
     */
    static void concurrentRunsGiveEachMessageToOneOrdinal(
            List<? extends WorkflowMessageQueueDAO> servers,
            String workflowId,
            List<String> claimants,
            int messageCount)
            throws Exception {
        int batch = 7;
        int runsPerClaimant = 6;
        Map<String, AtomicLong> ordinals = new ConcurrentHashMap<>();
        // claimant -> ordinal -> the distinct non-empty results the runs of that ordinal got
        Map<String, Map<Long, Set<List<String>>>> results = new ConcurrentHashMap<>();
        for (String claimant : claimants) {
            ordinals.put(claimant, new AtomicLong(1));
            results.put(claimant, new ConcurrentHashMap<>());
        }
        AtomicBoolean pushed = new AtomicBoolean();
        AtomicLong delivered = new AtomicLong();
        // a lost message would keep the runs claiming for ever
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        ExecutorService pool = Executors.newFixedThreadPool(claimants.size() * runsPerClaimant + 1);
        try {
            List<Future<?>> futures = new ArrayList<>();
            futures.add(
                    pool.submit(
                            () -> {
                                for (int i = 0; i < messageCount; i++) {
                                    servers.get(i % servers.size())
                                            .push(workflowId, message(id(i), workflowId));
                                }
                                pushed.set(true);
                                return null;
                            }));
            for (int c = 0; c < claimants.size(); c++) {
                String claimant = claimants.get(c);
                for (int r = 0; r < runsPerClaimant; r++) {
                    WorkflowMessageQueueDAO server = servers.get((c + r) % servers.size());
                    futures.add(
                            pool.submit(
                                    () -> {
                                        AtomicLong current = ordinals.get(claimant);
                                        while ((!pushed.get() || delivered.get() < messageCount)
                                                && System.nanoTime() < deadline) {
                                            long ordinal = current.get();
                                            List<String> got =
                                                    ids(
                                                            server.claim(
                                                                    workflowId,
                                                                    batch,
                                                                    claimant,
                                                                    ordinal));
                                            if (!got.isEmpty()) {
                                                boolean first =
                                                        results.get(claimant)
                                                                .computeIfAbsent(
                                                                        ordinal,
                                                                        o ->
                                                                                ConcurrentHashMap
                                                                                        .newKeySet())
                                                                .add(got);
                                                if (first) {
                                                    delivered.addAndGet(got.size());
                                                }
                                            }
                                            // the loop goes on: sometimes after a result, sometimes
                                            // while other runs of this ordinal are still claiming
                                            if (ThreadLocalRandom.current().nextInt(3) == 0) {
                                                current.compareAndSet(ordinal, ordinal + 1);
                                            }
                                        }
                                        return null;
                                    }));
                }
            }
            for (Future<?> future : futures) {
                future.get(120, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        Map<String, String> ownerOfMessage = new TreeMap<>();
        for (String claimant : claimants) {
            List<String> inOrdinalOrder = new ArrayList<>();
            for (Map.Entry<Long, Set<List<String>>> perOrdinal :
                    new TreeMap<>(results.get(claimant)).entrySet()) {
                String owner = claimant + "#" + perOrdinal.getKey();
                assertEquals(
                        "runs of " + owner + " got different messages: " + perOrdinal.getValue(),
                        1,
                        perOrdinal.getValue().size());
                for (String id : perOrdinal.getValue().iterator().next()) {
                    String other = ownerOfMessage.put(id, owner);
                    assertTrue(
                            "message " + id + " was given to " + other + " and to " + owner,
                            other == null);
                    inOrdinalOrder.add(id);
                }
            }
            List<String> sorted = new ArrayList<>(inOrdinalOrder);
            sorted.sort(null);
            assertEquals(claimant + " got messages out of order", sorted, inOrdinalOrder);
        }
        List<String> all = new ArrayList<>();
        for (int i = 0; i < messageCount; i++) {
            all.add(id(i));
        }
        assertEquals("messages given to a run", all, new ArrayList<>(ownerOfMessage.keySet()));
        assertEquals(0, servers.get(0).size(workflowId));
    }

    private static String id(int i) {
        return String.format("m%05d", i);
    }
}
