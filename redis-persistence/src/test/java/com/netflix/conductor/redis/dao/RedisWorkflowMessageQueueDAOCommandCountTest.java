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
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.core.config.WorkflowMessageQueueProperties;
import com.netflix.conductor.redis.config.RedisProperties;
import com.netflix.conductor.redis.jedis.JedisProxy;
import com.netflix.conductor.redis.jedis.JedisStandalone;

import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;

import static com.netflix.conductor.redis.dao.WorkflowMessageQueueScenarios.ids;
import static com.netflix.conductor.redis.dao.WorkflowMessageQueueScenarios.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * What a claim and a pop cost on a real Redis: the commands the server sends (round trips), and the
 * commands Redis runs for them, read from {@code INFO commandstats}. A blocking pull claims again
 * each second while its queue is empty, so that claim must be one command that writes nothing.
 */
public class RedisWorkflowMessageQueueDAOCommandCountTest {

    /** The commands of {@code INFO commandstats} that change no key. */
    private static final Set<String> READS =
            Set.of(
                    "evalsha", "eval", "get", "hget", "hmget", "lrange", "llen", "ttl", "pttl",
                    "exists");

    private static final GenericContainer<?> redis =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

    private static JedisPool pool;
    private InterceptingJedisCommands interceptor;
    private RedisWorkflowMessageQueueDAO dao;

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
    public void setUp() {
        try (Jedis jedis = pool.getResource()) {
            jedis.flushAll();
        }
        interceptor = InterceptingJedisCommands.of(new JedisStandalone(pool));
        WorkflowMessageQueueProperties wmq = new WorkflowMessageQueueProperties();
        wmq.setTtlSeconds(3600);
        ConductorProperties conductorProperties = new ConductorProperties();
        dao =
                new RedisWorkflowMessageQueueDAO(
                        new JedisProxy(interceptor.commands()),
                        new ObjectMapperProvider().getObjectMapper(),
                        conductorProperties,
                        new RedisProperties(conductorProperties),
                        wmq);
        // a server that has claimed and popped before: its scripts, if any, are loaded
        dao.claim("warm-up", 1, "pull", 1);
        dao.pop("warm-up", 1);
    }

    private void startCounting() {
        try (Jedis jedis = pool.getResource()) {
            jedis.configResetStat();
        }
        interceptor.start(null);
    }

    /** The commands Redis ran since {@link #startCounting} that change keys, with their counts. */
    private Map<String, Long> writesRunByRedis() {
        Map<String, Long> writes = new TreeMap<>();
        try (Jedis jedis = pool.getResource()) {
            for (String line : jedis.info("commandstats").split("\r?\n")) {
                if (!line.startsWith("cmdstat_")) {
                    continue;
                }
                String command = line.substring("cmdstat_".length(), line.indexOf(':'));
                long calls = Long.parseLong(line.replaceAll(".*:calls=(\\d+),.*", "$1"));
                boolean ofThisTest = command.startsWith("config") || command.equals("info");
                if (!ofThisTest && !READS.contains(command)) {
                    writes.put(command, calls);
                }
            }
        }
        return writes;
    }

    @Test
    public void aClaimOnAnEmptyQueueIsOneCommand() {
        startCounting();
        assertTrue(dao.claim("wf", 5, "pull", 1).isEmpty());
        assertEquals("commands sent: " + interceptor.sent(), 1, interceptor.sent().size());
    }

    /** The claim of a blocking pull that polls: the same ordinal again, still no message. */
    @Test
    public void aRepeatedClaimOnAnEmptyQueueIsOneCommandAndWritesNothing() {
        assertTrue(dao.claim("wf", 5, "pull", 1).isEmpty());
        startCounting();
        for (int poll = 0; poll < 10; poll++) {
            assertTrue(dao.claim("wf", 5, "pull", 1).isEmpty());
        }
        assertEquals("commands sent: " + interceptor.sent(), 10, interceptor.sent().size());
        assertEquals("write commands Redis ran", Map.of(), writesRunByRedis());
    }

    @Test
    public void aClaimWithMessagesIsOneCommand() {
        dao.push("wf", message("a", "wf"));
        dao.push("wf", message("b", "wf"));
        dao.push("wf", message("c", "wf"));
        startCounting();
        assertEquals(List.of("a", "b"), ids(dao.claim("wf", 2, "pull", 1)));
        assertEquals("commands sent: " + interceptor.sent(), 1, interceptor.sent().size());
    }

    /** A second run of a handler run: the same messages, nothing to write. */
    @Test
    public void aRepeatedClaimWithMessagesIsOneCommandAndWritesNothing() {
        dao.push("wf", message("a", "wf"));
        dao.push("wf", message("b", "wf"));
        assertEquals(List.of("a", "b"), ids(dao.claim("wf", 2, "pull", 1)));
        startCounting();
        assertEquals(List.of("a", "b"), ids(dao.claim("wf", 2, "pull", 1)));
        assertEquals("commands sent: " + interceptor.sent(), 1, interceptor.sent().size());
        assertEquals("write commands Redis ran", Map.of(), writesRunByRedis());
    }

    /** The queue and its claims go in one step, so no claim runs between the two. */
    @Test
    public void aDeleteIsOneCommand() {
        dao.push("wf", message("a", "wf"));
        dao.push("wf", message("b", "wf"));
        assertEquals(List.of("a"), ids(dao.claim("wf", 1, "pull", 1)));
        dao.delete("warm-up");
        startCounting();
        dao.delete("wf");
        assertEquals("commands sent: " + interceptor.sent(), 1, interceptor.sent().size());
        try (Jedis jedis = pool.getResource()) {
            assertEquals(Set.of(), jedis.keys("*wf*"));
        }
    }

    @Test
    public void aPopIsOneCommand() {
        dao.push("wf", message("a", "wf"));
        dao.push("wf", message("b", "wf"));
        startCounting();
        assertEquals(List.of("a", "b"), ids(dao.pop("wf", 5)));
        assertEquals("commands sent: " + interceptor.sent(), 1, interceptor.sent().size());

        startCounting();
        assertTrue(dao.pop("wf", 5).isEmpty());
        assertEquals("commands sent: " + interceptor.sent(), 1, interceptor.sent().size());
        assertEquals("write commands Redis ran", Map.of(), writesRunByRedis());
    }
}
