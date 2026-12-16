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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
import redis.clients.jedis.util.JedisClusterCRC16;

import static com.netflix.conductor.redis.dao.WorkflowMessageQueueScenarios.ids;
import static com.netflix.conductor.redis.dao.WorkflowMessageQueueScenarios.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * The keys of the workflow message queue on a real Redis: their names, their expiry, and what a
 * server of the version before claims left in them.
 */
public class RedisWorkflowMessageQueueDAOLayoutTest {

    private static final String WF = "0b8f6a52-1f0e-4a43-9d0c-5a2f2c1e7d10";
    private static final String QUEUE = "test.wmq:" + WF;
    private static final String CLAIMS = "{test.wmq:" + WF + "}.wmq-claims";
    private static final String POPS = "{test.wmq:" + WF + "}.wmq-pops";
    private static final String IDS = "{test.wmq:" + WF + "}.wmq-ids";
    private static final long TTL = 3600;

    private static final GenericContainer<?> redis =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

    private static JedisPool pool;
    private Jedis jedis;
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
        jedis = pool.getResource();
        jedis.flushAll();
        dao = dao();
    }

    @org.junit.After
    public void tearDown() {
        jedis.close();
    }

    private static RedisWorkflowMessageQueueDAO dao() {
        WorkflowMessageQueueProperties wmq = new WorkflowMessageQueueProperties();
        wmq.setTtlSeconds(TTL);
        ConductorProperties conductorProperties = new ConductorProperties();
        return new RedisWorkflowMessageQueueDAO(
                new JedisProxy(new JedisStandalone(pool)),
                new ObjectMapperProvider().getObjectMapper(),
                conductorProperties,
                new RedisProperties(conductorProperties),
                wmq);
    }

    private void push(String... messageIds) {
        for (String id : messageIds) {
            dao.push(WF, message(id, WF));
        }
    }

    // ---------------------------------------------------------------- keys

    /** The list keeps the key of the version before claims; the claims are one hash beside it. */
    @Test
    public void aWorkflowHasTheListOfOlderServersAndOneClaimsHash() {
        push("a", "b", "c");
        assertEquals(Set.of(QUEUE, IDS), jedis.keys("*"));

        assertEquals(List.of("a", "b"), ids(dao.claim(WF, 2, "pull", 4)));

        assertEquals(Set.of(QUEUE, CLAIMS, IDS), jedis.keys("*"));
        assertEquals(1, jedis.llen(QUEUE));
        assertEquals("4", jedis.hget(CLAIMS, "o:pull"));
        assertEquals(Set.of("o:pull", "m:pull"), jedis.hkeys(CLAIMS));

        dao.delete(WF);
        assertEquals(Set.of(), jedis.keys("*"));
    }

    /**
     * A pop sent again with the same name, as a Redis Cluster client does when it lost the answer,
     * returns the messages of the first and takes no more.
     */
    @Test
    public void aPopSentAgainReturnsTheSameMessages() {
        push("a", "b", "c");
        List<String> keys = List.of(QUEUE, POPS);
        List<String> args = List.of("2", "pop-1", "60");
        Object first = jedis.eval(RedisWorkflowMessageQueueDAO.POP_SCRIPT, keys, args);
        Object again = jedis.eval(RedisWorkflowMessageQueueDAO.POP_SCRIPT, keys, args);
        assertEquals(first, again);
        assertEquals(1, (long) jedis.llen(QUEUE));
        long ttl = jedis.ttl(POPS);
        assertTrue("ttl " + ttl, ttl > 0 && ttl <= 60);
    }

    /**
     * A push sent again, as a Redis Cluster client does when it lost the answer, stores the message
     * once: the ids of pushed messages are kept beside the queue, with its expiry.
     */
    @Test
    public void aMessagePushedAgainIsStoredOnce() {
        push("a");
        push("a");
        assertEquals(1, (long) jedis.llen(QUEUE));
        assertEquals(Set.of("a"), jedis.smembers(IDS));
        assertTtl(TTL, IDS);

        // also once it was claimed
        assertEquals(List.of("a"), ids(dao.claim(WF, 5, "pull", 1)));
        push("a");
        assertEquals(0, (long) jedis.llen(QUEUE));

        dao.delete(WF);
        assertEquals(Set.of(), jedis.keys("*"));
    }

    /** The answers kept for pops sent again go with the queue. */
    @Test
    public void aDeleteRemovesTheAnswersOfPops() {
        push("a", "b");
        assertEquals(List.of("a"), ids(dao.pop(WF, 1)));
        assertEquals(Set.of(QUEUE, POPS, IDS), jedis.keys("*"));
        dao.delete(WF);
        assertEquals(Set.of(), jedis.keys("*"));
    }

    /** Messages that a server of the version before claims pushed are claimed as any other. */
    @Test
    public void messagesPushedByAnOlderServerAreClaimed() {
        ObjectMapperProvider mappers = new ObjectMapperProvider();
        for (String id : List.of("old-1", "old-2")) {
            // the push of the older server: RPUSH of the message as JSON, then EXPIRE
            jedis.rpush(QUEUE, mappers.getObjectMapper().writeValueAsString(message(id, WF)));
            jedis.expire(QUEUE, TTL);
        }
        push("new-1");

        assertEquals(3, dao.size(WF));
        assertEquals(List.of("old-1", "old-2"), ids(dao.claim(WF, 2, "pull", 1)));
        assertEquals(List.of("new-1"), ids(dao.pop(WF, 5)));
        assertEquals(Set.of(CLAIMS, POPS, IDS), jedis.keys("*"));
    }

    /**
     * A limit of a rolling upgrade and of a rollback: an older server that ends a workflow deletes
     * only the list. The claims stay until they expire. An execution that starts again with the
     * same id on a new server then finds them: a run with a stored ordinal gets the old messages,
     * and a run with a lower ordinal gets nothing. A delete by a new server removes them.
     */
    @Test
    public void theDeleteOfAnOlderServerLeavesTheClaims() {
        push("a", "b");
        assertEquals(List.of("a"), ids(dao.claim(WF, 1, "pull", 0)));
        assertEquals(List.of("b"), ids(dao.claim(WF, 1, "loop", 3)));

        jedis.del(QUEUE); // the delete of the older server
        push("x", "y");

        assertEquals(List.of("a"), ids(dao.claim(WF, 1, "pull", 0)));
        assertTrue(dao.claim(WF, 1, "loop", 1).isEmpty());
        assertEquals(2, dao.size(WF));

        dao.delete(WF);
        push("x", "y");
        assertEquals(List.of("x"), ids(dao.claim(WF, 1, "pull", 0)));
        assertEquals(List.of("y"), ids(dao.claim(WF, 1, "loop", 1)));
    }

    /** A claim returns each message as it was pushed: the script does not decode the JSON. */
    @Test
    public void aClaimReturnsThePayloadAsPushed() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("text", "quote \" backslash \\ newline \n tab \t ünïcödé ✓ ] , [");
        payload.put("big", 9007199254740993L);
        payload.put("decimal", 0.1);
        payload.put("emptyList", List.of());
        payload.put("emptyMap", Map.of());
        payload.put("nothing", null);
        payload.put("nested", Map.of("list", List.of(1, "two", Map.of("three", 3.0))));
        dao.push(WF, new WorkflowMessage("a", WF, payload, "now"));
        dao.push(WF, new WorkflowMessage("b", WF, payload, "now"));
        dao.push(WF, new WorkflowMessage("c", WF, payload, "now"));

        List<WorkflowMessage> claimed = dao.claim(WF, 2, "pull", 1);
        List<WorkflowMessage> again = dao.claim(WF, 2, "pull", 1);
        List<WorkflowMessage> popped = dao.pop(WF, 5);

        assertEquals(List.of("a", "b"), ids(claimed));
        assertEquals(List.of("a", "b"), ids(again));
        assertEquals(List.of("c"), ids(popped));
        for (WorkflowMessage message : List.of(claimed.get(0), again.get(1), popped.get(0))) {
            assertEquals(payload, message.getPayload());
            assertEquals(WF, message.getWorkflowId());
            assertEquals("now", message.getReceivedAt());
        }
    }

    // ---------------------------------------------------------------- expiry

    @Test
    public void aClaimThatWritesSetsTheExpiryOfTheClaimsAndLeavesTheExpiryOfTheList() {
        push("a", "b", "c");
        jedis.expire(QUEUE, 500);

        assertEquals(List.of("a"), ids(dao.claim(WF, 1, "pull", 1)));
        assertTtl(TTL, CLAIMS);
        assertTtl(500, QUEUE);

        // the next run, with messages and then with none, sets it again
        jedis.expire(CLAIMS, 2000);
        assertEquals(List.of("b", "c"), ids(dao.claim(WF, 5, "pull", 2)));
        assertTtl(TTL, CLAIMS);
        jedis.expire(CLAIMS, 2000);
        assertTrue(dao.claim(WF, 5, "pull", 3).isEmpty());
        assertTtl(TTL, CLAIMS);
    }

    /**
     * A pull that polls an empty queue writes nothing, so its claims would expire and with them the
     * rule that an older run takes nothing. The poll renews the expiry when half of it is gone.
     */
    @Test
    public void aClaimThatChangesNothingRenewsTheExpiryOnlyWhenHalfOfItIsGone() {
        assertTrue(dao.claim(WF, 5, "pull", 1).isEmpty());
        assertTtl(TTL, CLAIMS);

        jedis.expire(CLAIMS, TTL / 2 + 100);
        assertTrue(dao.claim(WF, 5, "pull", 1).isEmpty());
        assertTtl(TTL / 2 + 100, CLAIMS);

        jedis.expire(CLAIMS, TTL / 2 - 100);
        assertTrue(dao.claim(WF, 5, "pull", 1).isEmpty());
        assertTtl(TTL, CLAIMS);

        // the same for a second run of a claim that got messages
        push("a");
        assertEquals(List.of("a"), ids(dao.claim(WF, 5, "pull", 2)));
        jedis.expire(CLAIMS, TTL / 2 - 100);
        assertEquals(List.of("a"), ids(dao.claim(WF, 5, "pull", 2)));
        assertTtl(TTL, CLAIMS);
    }

    private void assertTtl(long expected, String key) {
        long ttl = jedis.ttl(key);
        assertTrue(key + " expires in " + ttl + " s", ttl <= expected && ttl > expected - 30);
    }

    /** A batch size below 1 takes nothing, as on the SQL stores. */
    @Test
    public void aClaimOrAPopOfNoMessagesTakesNothing() {
        push("a", "b", "c");
        for (int maxCount : new int[] {0, -1, -5}) {
            assertTrue(dao.claim(WF, maxCount, "pull", 1).isEmpty());
            assertTrue(dao.pop(WF, maxCount).isEmpty());
        }
        assertEquals(3, dao.size(WF));
        assertEquals(List.of("a", "b", "c"), ids(dao.claim(WF, 5, "pull", 1)));
    }

    /** A queue that never expires keeps its claims: no expiry of 0 seconds deletes them. */
    @Test
    public void aTimeToLiveOfZeroDoesNotDeleteTheClaims() {
        WorkflowMessageQueueProperties wmq = new WorkflowMessageQueueProperties();
        wmq.setTtlSeconds(0);
        ConductorProperties conductorProperties = new ConductorProperties();
        RedisWorkflowMessageQueueDAO noExpiry =
                new RedisWorkflowMessageQueueDAO(
                        new JedisProxy(new JedisStandalone(pool)),
                        new ObjectMapperProvider().getObjectMapper(),
                        conductorProperties,
                        new RedisProperties(conductorProperties),
                        wmq);
        push("a", "b");
        assertEquals(List.of("a"), ids(noExpiry.claim(WF, 1, "pull", 1)));
        assertEquals(List.of("a"), ids(noExpiry.claim(WF, 1, "pull", 1)));
        assertEquals(-1, jedis.ttl(CLAIMS));
    }

    // ---------------------------------------------------------------- scripts

    /** Redis lost its scripts, as after a restart or a failover: the claim loads its script. */
    @Test
    public void aClaimAndAPopWorkAfterRedisLostItsScripts() {
        push("a", "b", "c", "d");
        assertEquals(List.of("a"), ids(dao.claim(WF, 1, "pull", 1)));
        assertEquals(List.of("b"), ids(dao.pop(WF, 1)));

        jedis.scriptFlush();

        assertEquals(List.of("a"), ids(dao.claim(WF, 1, "pull", 1)));
        assertEquals(List.of("c"), ids(dao.claim(WF, 1, "pull", 2)));
        assertEquals(List.of("d"), ids(dao.pop(WF, 1)));
    }

    /** A second server finds the scripts that the first one loaded. */
    @Test
    public void twoServersShareTheClaims() {
        RedisWorkflowMessageQueueDAO other = dao();
        push("a", "b");
        assertEquals(List.of("a"), ids(dao.claim(WF, 1, "pull", 1)));
        assertEquals(List.of("a"), ids(other.claim(WF, 1, "pull", 1)));
        assertEquals(List.of("b"), ids(other.claim(WF, 1, "pull", 2)));
        assertEquals(List.of("b"), ids(dao.claim(WF, 1, "pull", 2)));
    }

    // ---------------------------------------------------------------- the claims key

    /** The claims key is in the hash slot of the queue key, whatever the queue key contains. */
    @Test
    public void theClaimsKeyIsInTheSlotOfTheQueueKey() {
        List<String> queueKeys =
                List.of(
                        QUEUE,
                        "wmq:plain",
                        "ns.{tenant}.wmq:id",
                        "wmq:{a}{b}",
                        "wmq:a{b",
                        "wmq:a}b",
                        "wmq:}{",
                        "{}wmq:id",
                        "wmq:{}",
                        "wmq:{{x}}",
                        "wmq:a}{b}",
                        "}",
                        "{");
        for (String queueKey : queueKeys) {
            String claimsKey = RedisWorkflowMessageQueueDAO.claimsKey(queueKey);
            assertNotEquals(queueKey, claimsKey);
            assertEquals(
                    "slot of " + claimsKey + " for " + queueKey,
                    JedisClusterCRC16.getSlot(queueKey),
                    JedisClusterCRC16.getSlot(claimsKey));
        }
    }

    /** Two queues never share a claims key. */
    @Test
    public void eachQueueKeyHasItsOwnClaimsKey() {
        List<String> queueKeys =
                List.of(
                        "wmq:a",
                        "wmq:a.wmq-claims",
                        "wmq:{a}",
                        "wmq:{a}b",
                        "x.wmq:{a}",
                        "wmq:a}",
                        "wmq:a}b",
                        "{wmq:a");
        Map<String, String> queueOfClaims = new LinkedHashMap<>();
        for (String queueKey : queueKeys) {
            String claimsKey = RedisWorkflowMessageQueueDAO.claimsKey(queueKey);
            String other = queueOfClaims.put(claimsKey, queueKey);
            assertTrue(queueKey + " and " + other + " share " + claimsKey, other == null);
        }
    }
}
