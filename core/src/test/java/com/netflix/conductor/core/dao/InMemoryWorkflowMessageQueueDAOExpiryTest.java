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
package com.netflix.conductor.core.dao;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

import com.netflix.conductor.common.model.WorkflowMessage;
import com.netflix.conductor.core.config.WorkflowMessageQueueProperties;

import static org.junit.Assert.assertEquals;

/**
 * The in-memory store drops a workflow's queue and claims once they have been idle for the TTL, as
 * Redis expires its keys: a claim that came after a delete is then not kept for ever.
 */
public class InMemoryWorkflowMessageQueueDAOExpiryTest {

    private final AtomicLong now = new AtomicLong(1_000_000);

    private InMemoryWorkflowMessageQueueDAO dao(long ttlSeconds) {
        WorkflowMessageQueueProperties properties = new WorkflowMessageQueueProperties();
        properties.setTtlSeconds(ttlSeconds);
        return new InMemoryWorkflowMessageQueueDAO(properties, now::get);
    }

    private static WorkflowMessage message(String id, String workflowId) {
        return new WorkflowMessage(id, workflowId, Map.of(), Instant.EPOCH.toString());
    }

    @Test
    public void aClaimAfterADeleteIsDroppedOnceIdleForTheTtl() {
        InMemoryWorkflowMessageQueueDAO dao = dao(60);
        dao.push("ended", message("a", "ended"));
        dao.delete("ended");
        dao.claim("ended", 5, "pull", 3); // a stale claim after the end
        assertEquals(1, dao.workflowsHeld());

        now.addAndGet(61_000);
        dao.push("other", message("b", "other")); // any write drops what has been idle too long
        assertEquals(1, dao.workflowsHeld());
    }

    /** Its own next use finds an idle workflow gone, as Redis finds an expired key. */
    @Test
    public void anExpiredClaimDoesNotFenceTheNextPull() {
        InMemoryWorkflowMessageQueueDAO dao = dao(60);
        dao.claim("wf", 5, "pull", 3);

        now.addAndGet(61_000);
        dao.push("wf", message("a", "wf"));
        assertEquals(
                List.of("a"),
                dao.claim("wf", 5, "pull", 1).stream().map(WorkflowMessage::getId).toList());
    }

    @Test
    public void aWorkflowInUseIsKept() {
        InMemoryWorkflowMessageQueueDAO dao = dao(60);
        dao.push("wf", message("a", "wf"));
        assertEquals(1, dao.claim("wf", 5, "pull", 1).size());
        now.addAndGet(50_000);
        dao.claim("wf", 5, "pull", 1); // read again: still in use
        now.addAndGet(50_000);
        dao.push("other", message("b", "other"));
        assertEquals(
                List.of("a"),
                dao.claim("wf", 5, "pull", 1).stream().map(WorkflowMessage::getId).toList());
    }

    @Test
    public void withoutATtlNothingExpires() {
        InMemoryWorkflowMessageQueueDAO dao = dao(0);
        dao.push("wf", message("a", "wf"));
        now.addAndGet(365L * 24 * 3600 * 1000);
        dao.push("other", message("b", "other"));
        assertEquals(1, dao.size("wf"));
    }
}
