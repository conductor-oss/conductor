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

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.core.config.WorkflowMessageQueueProperties;
import com.netflix.conductor.dao.WorkflowMessageQueueClaimContract;
import com.netflix.conductor.dao.WorkflowMessageQueueDAO;
import com.netflix.conductor.redis.config.RedisProperties;
import com.netflix.conductor.redis.jedis.JedisCommands;
import com.netflix.conductor.redis.jedis.JedisProxy;
import com.netflix.conductor.redis.jedis.RetryingJedisCommands;
import com.netflix.conductor.redis.jedis.UnifiedJedisCommands;

import redis.clients.jedis.JedisPooled;

import static com.netflix.conductor.redis.dao.WorkflowMessageQueueScenarios.ids;
import static com.netflix.conductor.redis.dao.WorkflowMessageQueueScenarios.message;

import static org.junit.Assert.assertEquals;

/**
 * Runs the claim rules through the client that {@code conductor.db.type=redis_standalone} and
 * {@code redis_sentinel} use: {@link UnifiedJedisCommands} behind {@link RetryingJedisCommands}.
 */
public class RedisWorkflowMessageQueueDAOUnifiedClientTest
        extends WorkflowMessageQueueClaimContract {

    private static final GenericContainer<?> redis =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

    private static JedisPooled jedis;

    @BeforeClass
    public static void start() {
        redis.start();
        jedis = new JedisPooled(redis.getHost(), redis.getFirstMappedPort());
    }

    @AfterClass
    public static void stop() {
        if (jedis != null) {
            jedis.close();
        }
        redis.stop();
    }

    @Override
    protected WorkflowMessageQueueDAO dao(int maxQueueSize) {
        jedis.flushAll();
        WorkflowMessageQueueProperties wmq = new WorkflowMessageQueueProperties();
        wmq.setMaxQueueSize(maxQueueSize);
        wmq.setTtlSeconds(3600);
        ConductorProperties conductorProperties = new ConductorProperties();
        RedisProperties redisProperties = new RedisProperties(conductorProperties);
        redisProperties.setMaxRetryAttempts(2);
        JedisCommands commands =
                RetryingJedisCommands.wrap(new UnifiedJedisCommands(jedis), redisProperties);
        return new RedisWorkflowMessageQueueDAO(
                new JedisProxy(commands),
                new ObjectMapperProvider().getObjectMapper(),
                conductorProperties,
                redisProperties,
                wmq);
    }

    /** The error for a script that Redis lost passes the retries, and the DAO loads the script. */
    @Test
    public void aClaimAndAPopWorkAfterRedisLostItsScripts() {
        WorkflowMessageQueueDAO dao = dao(100);
        for (String id : List.of("a", "b", "c", "d")) {
            dao.push("wf", message(id, "wf"));
        }
        assertEquals(List.of("a"), ids(dao.claim("wf", 1, "pull", 1)));
        assertEquals(List.of("b"), ids(dao.pop("wf", 1)));

        jedis.scriptFlush();

        assertEquals(List.of("a"), ids(dao.claim("wf", 1, "pull", 1)));
        assertEquals(List.of("c"), ids(dao.claim("wf", 1, "pull", 2)));
        assertEquals(List.of("d"), ids(dao.pop("wf", 1)));
        dao.delete("wf");
        assertEquals(0, jedis.keys("*").size());
    }
}
