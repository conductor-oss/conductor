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

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.core.config.WorkflowMessageQueueProperties;
import com.netflix.conductor.dao.WorkflowMessageQueueClaimContract;
import com.netflix.conductor.dao.WorkflowMessageQueueDAO;
import com.netflix.conductor.redis.config.RedisProperties;
import com.netflix.conductor.redis.jedis.JedisProxy;
import com.netflix.conductor.redis.jedis.JedisStandalone;

import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;

/** Runs the claim rules against a real Redis container. */
public class RedisWorkflowMessageQueueDAOClaimTest extends WorkflowMessageQueueClaimContract {

    private static final GenericContainer<?> redis =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

    private static JedisPool jedisPool;

    @BeforeClass
    public static void start() {
        redis.start();
        JedisPoolConfig config = new JedisPoolConfig();
        config.setMaxTotal(10);
        jedisPool = new JedisPool(config, redis.getHost(), redis.getFirstMappedPort());
    }

    @AfterClass
    public static void stop() {
        if (jedisPool != null) {
            jedisPool.close();
        }
        redis.stop();
    }

    @Override
    protected WorkflowMessageQueueDAO dao(int maxQueueSize) {
        JedisProxy jedisProxy = new JedisProxy(new JedisStandalone(jedisPool));
        // each test starts from an empty store
        try (var jedis = jedisPool.getResource()) {
            jedis.flushAll();
        }
        WorkflowMessageQueueProperties wmq = new WorkflowMessageQueueProperties();
        wmq.setMaxQueueSize(maxQueueSize);
        wmq.setTtlSeconds(3600);
        ConductorProperties conductorProperties = new ConductorProperties();
        return new RedisWorkflowMessageQueueDAO(
                jedisProxy,
                new ObjectMapperProvider().getObjectMapper(),
                conductorProperties,
                new RedisProperties(conductorProperties),
                wmq);
    }
}
