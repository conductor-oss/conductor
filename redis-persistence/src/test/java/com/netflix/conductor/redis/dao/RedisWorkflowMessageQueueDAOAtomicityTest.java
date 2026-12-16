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
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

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
import com.netflix.conductor.redis.jedis.JedisCommands;
import com.netflix.conductor.redis.jedis.JedisProxy;
import com.netflix.conductor.redis.jedis.JedisStandalone;

import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;
import redis.clients.jedis.exceptions.JedisConnectionException;

import static com.netflix.conductor.redis.dao.WorkflowMessageQueueScenarios.ids;
import static com.netflix.conductor.redis.dao.WorkflowMessageQueueScenarios.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * A claim and a pop are one step for every other client of a real Redis: a command that fails, a
 * server that stalls, a second server and a server of an older version must not make a message
 * reach two runs or no run.
 */
public class RedisWorkflowMessageQueueDAOAtomicityTest {

    private static final String WF = "5f0c2b9e-6f0b-4f55-9d57-0f6f3f0f8f11";

    private static final GenericContainer<?> redis =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

    private static JedisPool poolA;
    private static JedisPool poolB;

    @BeforeClass
    public static void start() {
        redis.start();
        poolA = pool();
        poolB = pool();
    }

    @AfterClass
    public static void stop() {
        if (poolA != null) {
            poolA.close();
        }
        if (poolB != null) {
            poolB.close();
        }
        redis.stop();
    }

    private static JedisPool pool() {
        JedisPoolConfig config = new JedisPoolConfig();
        config.setMaxTotal(32);
        return new JedisPool(config, redis.getHost(), redis.getFirstMappedPort());
    }

    @Before
    public void flush() {
        try (Jedis jedis = poolA.getResource()) {
            jedis.flushAll();
        }
    }

    private static RedisWorkflowMessageQueueDAO dao(JedisCommands commands) {
        WorkflowMessageQueueProperties wmq = new WorkflowMessageQueueProperties();
        wmq.setMaxQueueSize(100_000);
        wmq.setTtlSeconds(3600);
        ConductorProperties conductorProperties = new ConductorProperties();
        return new RedisWorkflowMessageQueueDAO(
                new JedisProxy(commands),
                new ObjectMapperProvider().getObjectMapper(),
                conductorProperties,
                new RedisProperties(conductorProperties),
                wmq);
    }

    private static void push(RedisWorkflowMessageQueueDAO dao, String... messageIds) {
        for (String id : messageIds) {
            dao.push(WF, message(id, WF));
        }
    }

    /** Claims ordinals {@code from}.. until one is empty; the ids, one list for each ordinal. */
    private static List<List<String>> claimUntilEmpty(
            RedisWorkflowMessageQueueDAO dao, int batch, long from) {
        List<List<String>> perOrdinal = new ArrayList<>();
        for (long ordinal = from; ; ordinal++) {
            List<String> got = ids(dao.claim(WF, batch, "pull", ordinal));
            if (got.isEmpty()) {
                return perOrdinal;
            }
            // a second run of the same ordinal gets the same messages
            assertEquals(got, ids(dao.claim(WF, batch, "pull", ordinal)));
            perOrdinal.add(got);
        }
    }

    // ---------------------------------------------------------------- a failed command

    /**
     * A command of a claim fails: Redis did not get it, or Redis ran it and the answer was lost.
     * The run is repeated, then the loop goes on. Each message reaches one ordinal, in order.
     */
    @Test
    public void aCommandOfAClaimThatFailsNeitherRepeatsNorLosesMessages() {
        int scenarios = 0;
        for (boolean executed : new boolean[] {false, true}) {
            for (int failAt = 1; ; failAt++) {
                flush();
                InterceptingJedisCommands interceptor =
                        InterceptingJedisCommands.of(new JedisStandalone(poolA));
                RedisWorkflowMessageQueueDAO dao = dao(interceptor.commands());
                push(dao, "a", "b", "c", "d", "e");
                // the DAO is warm: what fails is a command of a claim, not of the set-up
                assertTrue(dao.claim(WF, 2, "warm-up", 1).size() == 2);
                String scenario =
                        "command " + failAt + (executed ? " ran, answer lost" : " was not run");
                boolean failed = failCommand(interceptor, failAt, executed, dao);
                if (!failed) {
                    break; // the claim has fewer commands than failAt
                }
                scenarios++;
                interceptor.start(null);

                List<List<String>> perOrdinal = claimUntilEmpty(dao, 2, 1);
                assertEquals(
                        scenario + ": messages of ordinals 1, 2, ...",
                        List.of(List.of("c", "d"), List.of("e")),
                        perOrdinal);
            }
        }
        assertTrue(scenarios >= 2);
    }

    /**
     * The push of a message fails: Redis did not get it, or Redis ran it and the answer was lost.
     * The server cannot tell which, so it sends the same message again: it is stored once, and the
     * push succeeds.
     */
    @Test
    public void aPushWhoseAnswerIsLostStoresTheMessageOnce() {
        for (boolean executed : new boolean[] {false, true}) {
            flush();
            InterceptingJedisCommands interceptor =
                    InterceptingJedisCommands.of(new JedisStandalone(poolA));
            RedisWorkflowMessageQueueDAO dao = dao(interceptor.commands());
            push(dao, "warm-up"); // the script is loaded: what fails is the push itself
            dao.claim(WF, 5, "warm-up", 1);
            interceptor.start(
                    new InterceptingJedisCommands.Hook() {
                        @Override
                        public void before(int index, String command) {
                            if (!executed && index == 1) {
                                throw new JedisConnectionException("test: connection lost");
                            }
                        }

                        @Override
                        public void after(int index, String command) {
                            if (executed && index == 1) {
                                throw new JedisConnectionException("test: answer lost");
                            }
                        }
                    });
            push(dao, "a");
            interceptor.start(null);
            assertEquals(
                    executed ? "answer lost" : "not sent",
                    List.of("a"),
                    ids(dao.claim(WF, 5, "pull", 1)));
        }
    }

    /** Runs a claim of ordinal 1 whose command {@code failAt} fails; false if it did not fail. */
    private static boolean failCommand(
            InterceptingJedisCommands interceptor,
            int failAt,
            boolean executed,
            RedisWorkflowMessageQueueDAO dao) {
        interceptor.start(
                new InterceptingJedisCommands.Hook() {
                    @Override
                    public void before(int index, String command) {
                        if (!executed && index == failAt) {
                            throw new JedisConnectionException("test: connection lost");
                        }
                    }

                    @Override
                    public void after(int index, String command) {
                        if (executed && index == failAt) {
                            throw new JedisConnectionException("test: answer lost");
                        }
                    }
                });
        try {
            dao.claim(WF, 2, "pull", 1);
            return interceptor.sent().size() >= failAt;
        } catch (JedisConnectionException e) {
            return true;
        }
    }

    // ---------------------------------------------------------------- a stalled server

    /**
     * Server A stalls in a claim for longer than any lock of the claim lasts. Server B runs the
     * same handler run in that time. Both get the same messages, and the next run gets the next
     * messages: none is lost.
     */
    @Test
    public void aServerThatStallsInAClaimPastTheLockExpiryLosesNoMessage() {
        int scenarios =
                atEachPointOfAClaim(
                        serverB -> {
                            expireClaimLocks();
                            // server B runs in the thread of server A: a lock of the JVM does
                            // not hold it, as it would not hold a second server
                            assertEquals(List.of("a", "b"), ids(serverB.claim(WF, 2, "pull", 1)));
                        },
                        (stalledAt, serverA, fromA) -> {
                            assertEquals(stalledAt, List.of("a", "b"), fromA);
                            assertEquals(
                                    stalledAt + ": messages of ordinals 1, 2, ...",
                                    List.of(List.of("a", "b"), List.of("c", "d")),
                                    claimUntilEmpty(serverA, 2, 1));
                        });
        assertTrue(scenarios >= 1);
    }

    /** As above, and server B also runs the next handler run while server A is stalled. */
    @Test
    public void aStalledRunThatResumesAfterTheNextRunTakesNothing() {
        int scenarios =
                atEachPointOfAClaim(
                        serverB -> {
                            expireClaimLocks();
                            assertEquals(List.of("a", "b"), ids(serverB.claim(WF, 2, "pull", 1)));
                            expireClaimLocks();
                            assertEquals(List.of("c", "d"), ids(serverB.claim(WF, 2, "pull", 2)));
                        },
                        (stalledAt, serverA, fromA) -> {
                            // run 1 of server A is stale now: no task records what it returns.
                            // The messages of run 2 stay with run 2.
                            assertEquals(
                                    stalledAt + ": run 2 again",
                                    List.of("c", "d"),
                                    ids(serverA.claim(WF, 2, "pull", 2)));
                            assertTrue(stalledAt, serverA.claim(WF, 2, "pull", 3).isEmpty());
                        });
        assertTrue(scenarios >= 1);
    }

    // ---------------------------------------------------------------- an older server

    /**
     * A server of the version before claims pops with LRANGE then LTRIM and takes no lock. When
     * such a pop runs between two commands of a claim, each message still reaches one of them.
     */
    @Test
    public void aPopOfAnOlderServerDuringAClaimLosesNoMessage() {
        List<String> popped = new ArrayList<>();
        int scenarios =
                atEachPointOfAClaim(
                        serverB -> {
                            popped.clear();
                            popped.addAll(popAsAnOlderServer(2));
                        },
                        (stalledAt, serverA, fromA) -> {
                            List<String> all = new ArrayList<>(popped);
                            Set<String> claimed = new HashSet<>();
                            for (List<String> ordinal : claimUntilEmpty(serverA, 2, 1)) {
                                claimed.addAll(ordinal);
                                all.addAll(ordinal);
                            }
                            assertTrue(stalledAt, claimed.containsAll(fromA));
                            all.sort(null);
                            assertEquals(
                                    stalledAt + ": messages a server got",
                                    List.of("a", "b", "c", "d"),
                                    all);
                        });
        assertTrue(scenarios >= 1);
    }

    /**
     * The limit of a rolling upgrade: the two commands of an older server's pop are not one step,
     * so a claim can run between them. The claim itself stays whole: its messages are out of the
     * queue at once, a second run gets them again, and the next run gets none of them. The older
     * server then trims messages it never read; only the older server can prevent that.
     */
    @Test
    public void aClaimBetweenTheTwoCommandsOfAnOlderPopStaysWhole() {
        RedisWorkflowMessageQueueDAO dao = dao(new JedisStandalone(poolA));
        push(dao, "a", "b", "c", "d", "e", "f");
        try (Jedis older = poolB.getResource()) {
            String queue = older.keys("*wmq:" + WF).iterator().next();
            List<String> read = older.lrange(queue, 0, 1);
            // the older server has read a and b, which the claim takes too
            assertEquals(2, read.size());
            assertTrue(read.get(0).contains("\"a\"") && read.get(1).contains("\"b\""));

            assertEquals(List.of("a", "b"), ids(dao.claim(WF, 2, "pull", 1)));
            assertEquals(4, dao.size(WF));

            older.ltrim(queue, read.size(), -1);
        }
        assertEquals(List.of("a", "b"), ids(dao.claim(WF, 2, "pull", 1)));
        assertEquals(List.of("e", "f"), ids(dao.claim(WF, 2, "pull", 2)));
        assertTrue(dao.claim(WF, 2, "pull", 3).isEmpty());
    }

    /**
     * A limit of a rolling upgrade and of a rollback: an older server does not read the claims. A
     * run that claimed on a new server and is repeated on an older server gets the next messages.
     * The claimed messages stay in the claims and no older server delivers them.
     */
    @Test
    public void aRunRepeatedOnAnOlderServerDoesNotGetTheClaimedMessages() {
        RedisWorkflowMessageQueueDAO dao = dao(new JedisStandalone(poolA));
        push(dao, "a", "b", "c", "d");
        assertEquals(List.of("a", "b"), ids(dao.claim(WF, 2, "pull", 1)));

        assertEquals(List.of("c", "d"), popAsAnOlderServer(2));

        // a new server that repeats the run still gets them
        assertEquals(List.of("a", "b"), ids(dao.claim(WF, 2, "pull", 1)));
    }

    private interface AfterClaim {
        void check(String stalledAt, RedisWorkflowMessageQueueDAO serverA, List<String> fromA);
    }

    /**
     * Runs a claim of ordinal 1 on server A once for each point between two of its commands, and
     * once before its first command. At that point {@code meanwhile} runs with server B. The queue
     * starts with a, b, c, d and the batch size is 2. Returns the number of points.
     */
    private int atEachPointOfAClaim(
            Consumer<RedisWorkflowMessageQueueDAO> meanwhile, AfterClaim after) {
        int points = 0;
        for (int point = 1; ; point++) {
            flush();
            InterceptingJedisCommands interceptor =
                    InterceptingJedisCommands.of(new JedisStandalone(poolA));
            RedisWorkflowMessageQueueDAO serverA = dao(interceptor.commands());
            RedisWorkflowMessageQueueDAO serverB = dao(new JedisStandalone(poolB));
            // both servers have claimed before: no set-up is left for the claim under test
            serverA.claim("warm-up", 1, "pull", 1);
            serverB.claim("warm-up", 1, "pull", 1);
            push(serverB, "a", "b", "c", "d");

            int at = point;
            boolean[] ran = new boolean[1];
            interceptor.start(
                    new InterceptingJedisCommands.Hook() {
                        @Override
                        public void before(int index, String command) {
                            if (index == at) {
                                ran[0] = true;
                                meanwhile.accept(serverB);
                            }
                        }
                    });
            List<String> fromA = ids(serverA.claim(WF, 2, "pull", 1));
            List<String> sent = interceptor.sent();
            interceptor.start(null);
            if (!ran[0]) {
                return points; // the claim has fewer commands than point
            }
            points++;
            after.check("server A stalled before command " + point + " of " + sent, serverA, fromA);
        }
    }

    /**
     * Lets every lock key in Redis expire, as it does while its holder is stalled. A claim that is
     * one script has no lock key and no point between two commands: {@link #atEachPointOfAClaim}
     * then runs server B before server A. These tests fail again if a claim becomes several
     * commands.
     */
    private static void expireClaimLocks() {
        try (Jedis jedis = poolB.getResource()) {
            for (String key : jedis.keys("*lock*")) {
                jedis.pexpire(key, 1);
            }
            long deadline = System.currentTimeMillis() + 5_000;
            while (!jedis.keys("*lock*").isEmpty()) {
                if (System.currentTimeMillis() > deadline) {
                    fail("lock keys did not expire: " + jedis.keys("*lock*"));
                }
                Thread.sleep(2);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** The pop of the version before claims: LRANGE, then LTRIM, no lock. */
    private static List<String> popAsAnOlderServer(int maxCount) {
        try (Jedis jedis = poolB.getResource()) {
            Set<String> queues = jedis.keys("*wmq:" + WF);
            if (queues.isEmpty()) {
                return List.of();
            }
            String queue = queues.iterator().next();
            List<String> items = jedis.lrange(queue, 0, maxCount - 1L);
            if (!items.isEmpty()) {
                jedis.ltrim(queue, items.size(), -1);
            }
            List<WorkflowMessage> messages = new ArrayList<>();
            for (String json : items) {
                messages.add(
                        new ObjectMapperProvider()
                                .getObjectMapper()
                                .readValue(json, WorkflowMessage.class));
            }
            return ids(messages);
        }
    }

    // ---------------------------------------------------------------- real concurrency

    /** Two servers, many runs at once, the same ordinal and then higher ordinals. */
    @Test
    public void runsOnTwoServersGiveEachMessageToOneOrdinal() throws Exception {
        WorkflowMessageQueueScenarios.concurrentRunsGiveEachMessageToOneOrdinal(
                List.of(dao(new JedisStandalone(poolA)), dao(new JedisStandalone(poolB))),
                WF,
                List.of("handlers"),
                600);
    }

    /** As above, with three pulls that take from the same queue. */
    @Test
    public void runsOfThreePullsOnTwoServersGiveEachMessageToOneOrdinal() throws Exception {
        WorkflowMessageQueueScenarios.concurrentRunsGiveEachMessageToOneOrdinal(
                List.of(dao(new JedisStandalone(poolA)), dao(new JedisStandalone(poolB))),
                WF,
                List.of("pull_a", "pull_b", "handlers"),
                600);
    }
}
