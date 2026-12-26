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
package com.netflix.conductor.redis.dao;

import java.util.Map;

import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.model.WorkflowMessage;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.core.config.WorkflowMessageQueueProperties;
import com.netflix.conductor.redis.config.RedisProperties;
import com.netflix.conductor.redis.jedis.JedisProxy;
import com.netflix.conductor.redis.jedis.JedisStandalone;

import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;

import static org.junit.Assert.assertEquals;

/** The TTL of a workflow's queue, on a real Redis. */
public class RedisWorkflowMessageQueueDAOTtlTest {

    private static final String WF = "wf-ttl";

    private static final GenericContainer<?> redis =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

    private static JedisPool pool;

    @BeforeClass
    public static void start() {
        redis.start();
        pool = new JedisPool(redis.getHost(), redis.getFirstMappedPort());
    }

    @AfterClass
    public static void stop() {
        if (pool != null) {
            pool.close();
        }
        redis.stop();
    }

    @Before
    public void flush() {
        try (Jedis jedis = pool.getResource()) {
            jedis.flushAll();
        }
    }

    private static RedisWorkflowMessageQueueDAO dao(long ttlSeconds) {
        WorkflowMessageQueueProperties wmq = new WorkflowMessageQueueProperties();
        wmq.setTtlSeconds(ttlSeconds);
        ConductorProperties conductorProperties = new ConductorProperties();
        return new RedisWorkflowMessageQueueDAO(
                new JedisProxy(new JedisStandalone(pool)),
                new ObjectMapperProvider().getObjectMapper(),
                conductorProperties,
                new RedisProperties(conductorProperties),
                wmq);
    }

    private static void push(RedisWorkflowMessageQueueDAO dao, String id) {
        dao.push(WF, new WorkflowMessage(id, WF, Map.of("n", id), "now"));
    }

    @Test
    public void withoutATtlTheMessagesAreKept() {
        RedisWorkflowMessageQueueDAO dao = dao(0);
        push(dao, "a");
        push(dao, "b");
        assertEquals(2, dao.size(WF));
    }

    /** A queue that a TTL was set on keeps no TTL once the TTL is set to 0. */
    @Test
    public void aTtlOfZeroRemovesTheTtlOfAnExistingQueue() {
        push(dao(60), "a");
        push(dao(0), "b");
        try (Jedis jedis = pool.getResource()) {
            String key = jedis.keys("*").iterator().next();
            assertEquals(-1, (long) jedis.ttl(key));
        }
        assertEquals(2, dao(0).size(WF));
    }

    @Test
    public void aTtlExpiresTheQueue() {
        RedisWorkflowMessageQueueDAO dao = dao(1);
        push(dao, "a");
        assertEquals(1, dao.size(WF));
        try (Jedis jedis = pool.getResource()) {
            assertEquals(1, jedis.keys("*").stream().filter(k -> jedis.ttl(k) > 0).count());
        }
    }
}
