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

import java.util.List;

import org.junit.Test;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.core.config.WorkflowMessageQueueProperties;
import com.netflix.conductor.dao.WorkflowMessageQueueClaimContract;
import com.netflix.conductor.dao.WorkflowMessageQueueDAO;
import com.netflix.conductor.redis.config.RedisProperties;
import com.netflix.conductor.redis.jedis.InMemoryJedisCommands;
import com.netflix.conductor.redis.jedis.JedisCommands;
import com.netflix.conductor.redis.jedis.JedisProxy;

import static com.netflix.conductor.redis.dao.WorkflowMessageQueueScenarios.ids;
import static com.netflix.conductor.redis.dao.WorkflowMessageQueueScenarios.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Runs the claim rules on the store of {@code conductor.db.type=memory}: the Redis DAO on {@link
 * InMemoryJedisCommands}, which runs no scripts.
 */
public class RedisWorkflowMessageQueueDAOInMemoryTest extends WorkflowMessageQueueClaimContract {

    @Override
    protected WorkflowMessageQueueDAO dao(int maxQueueSize) {
        return dao(new InMemoryJedisCommands(), maxQueueSize);
    }

    private static RedisWorkflowMessageQueueDAO dao(JedisCommands commands, int maxQueueSize) {
        WorkflowMessageQueueProperties wmq = new WorkflowMessageQueueProperties();
        wmq.setMaxQueueSize(maxQueueSize);
        wmq.setTtlSeconds(3600);
        ConductorProperties conductorProperties = new ConductorProperties();
        return new RedisWorkflowMessageQueueDAO(
                new JedisProxy(commands),
                new ObjectMapperProvider().getObjectMapper(),
                conductorProperties,
                new RedisProperties(conductorProperties),
                wmq);
    }

    @Test
    public void popTakesFromTheHead() {
        WorkflowMessageQueueDAO dao = dao(100);
        dao.push("wf", message("a", "wf"));
        dao.push("wf", message("b", "wf"));
        dao.push("wf", message("c", "wf"));

        assertEquals(List.of("a", "b"), ids(dao.pop("wf", 2)));
        assertEquals(List.of("c"), ids(dao.pop("wf", 2)));
        assertTrue(dao.pop("wf", 2).isEmpty());
    }

    /** A workflow that ends leaves no queued message for an execution with the same id. */
    @Test
    public void deleteRemovesTheQueuedMessages() {
        WorkflowMessageQueueDAO dao = dao(100);
        dao.push("wf", message("a", "wf"));
        dao.push("wf", message("b", "wf"));
        assertEquals(List.of("a"), ids(dao.claim("wf", 1, "pull", 1)));

        dao.delete("wf");

        assertEquals(0, dao.size("wf"));
        assertTrue(dao.claim("wf", 5, "pull", 1).isEmpty());
        assertTrue(dao.pop("wf", 5).isEmpty());
    }

    /** Many runs claim while a producer pushes: the store is one JVM, the threads are many. */
    @Test
    public void concurrentRunsGiveEachMessageToOneOrdinal() throws Exception {
        JedisCommands commands = new InMemoryJedisCommands();
        WorkflowMessageQueueScenarios.concurrentRunsGiveEachMessageToOneOrdinal(
                List.of(dao(commands, 100_000), dao(commands, 100_000)),
                "wf",
                List.of("pull_a", "pull_b", "handlers"),
                3000);
    }
}
