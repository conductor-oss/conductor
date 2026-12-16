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

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import com.netflix.conductor.common.model.WorkflowMessage;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.core.config.WorkflowMessageQueueProperties;
import com.netflix.conductor.dao.WorkflowMessageQueueDAO;
import com.netflix.conductor.redis.config.RedisProperties;
import com.netflix.conductor.redis.jedis.JedisProxy;

import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.exceptions.JedisNoScriptException;
import redis.clients.jedis.util.JedisClusterCRC16;
import redis.clients.jedis.util.JedisClusterHashTag;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Redis List-backed implementation of {@link WorkflowMessageQueueDAO}.
 *
 * <p>Each workflow's queue is stored as a Redis List with key {@code wmq:{workflowId}}. Messages
 * are enqueued at the tail (RPUSH). A TTL is applied on every push so that orphaned queues expire
 * automatically.
 *
 * <p>A pop and a claim each run as one Lua script, so each is one step for every other client: no
 * lock is needed, and a server that stalls or dies leaves the queue either before or after the
 * step.
 *
 * <p>A claim moves messages from the head of the list into the claims hash of the workflow, so a
 * second run of the same claimant gets them again. The hash has two fields for each claimant:
 * {@code o:<claimant>} holds the ordinal it claimed with, and {@code m:<claimant>} holds the
 * messages it got, as a JSON array. Claimed messages do not count in {@link #size} or toward the
 * maximum queue size.
 *
 * <p>A script on Redis Cluster can only use keys of one hash slot. The claims key has a hash tag
 * that puts it in the slot of the list key (see {@link #claimsKey(String)}), so the list key keeps
 * the name that older servers use.
 *
 * <p>Limits while servers of the version before claims use the same Redis, in a rolling upgrade or
 * after a rollback. No script on this side can remove them:
 *
 * <ul>
 *   <li>Such a server pops with LRANGE and then LTRIM, with no lock. A claim that runs between
 *       those two commands gets messages that the older server also returns, and the older server
 *       then trims messages that no server read.
 *   <li>Such a server does not read the claims. A run that claimed here and is repeated there does
 *       not get the claimed messages again.
 *   <li>Such a server deletes only the list when a workflow ends. The claims stay until they
 *       expire. An execution that starts again with the same id then gets the old messages for a
 *       stored ordinal, and nothing for a lower ordinal.
 * </ul>
 *
 * <p>The in-memory store runs no scripts. On it, the same steps run in Java under a lock of this
 * JVM, which is the only user of that store.
 */
public class RedisWorkflowMessageQueueDAO extends BaseDynoDAO implements WorkflowMessageQueueDAO {

    private static final String KEY_PREFIX = "wmq:";
    private static final String CLAIMS_SUFFIX = ".wmq-claims";
    private static final String POPS_SUFFIX = ".wmq-pops";
    private static final String IDS_SUFFIX = ".wmq-ids";

    /** How many times a push is sent when the connection fails. */
    private static final int PUSH_ATTEMPTS = 3;

    /** How long the answer of a pop is kept for the same pop sent again: a client's retries. */
    private static final String POP_ANSWER_SECONDS = "60";

    private static final String ORDINAL_FIELD = "o:";
    private static final String MESSAGES_FIELD = "m:";
    private static final String NO_MESSAGES = "[]";

    private static final TypeReference<List<WorkflowMessage>> MESSAGES = new TypeReference<>() {};

    /** Pushes a message once. See the script for its keys and arguments. */
    static final String PUSH_SCRIPT = resource("/wmq_push.lua");

    /** Takes messages from the head of the list. See the script for its keys and arguments. */
    static final String POP_SCRIPT = resource("/wmq_pop.lua");

    /** Claims messages for one claimant and ordinal. See the script for its keys and arguments. */
    static final String CLAIM_SCRIPT = resource("/wmq_claim.lua");

    /** Deletes the list, the claims hash, the answers of pops and the pushed ids in one step. */
    static final String DELETE_SCRIPT = resource("/wmq_delete.lua");

    /** The locks of the in-memory store, which runs no scripts: one JVM holds all of it. */
    private static final Object[] IN_MEMORY_LOCKS = new Object[64];

    static {
        for (int i = 0; i < IN_MEMORY_LOCKS.length; i++) {
            IN_MEMORY_LOCKS[i] = new Object();
        }
    }

    /** A script and its SHA once a node has loaded it (the SHA is the same on every node). */
    private static final class Script {
        private final byte[] text;
        private volatile String sha;

        private Script(String text) {
            this.text = text.getBytes(StandardCharsets.UTF_8);
        }
    }

    private final Script pushScript = new Script(PUSH_SCRIPT);
    private final Script popScript = new Script(POP_SCRIPT);
    private final Script claimScript = new Script(CLAIM_SCRIPT);
    private final Script deleteScript = new Script(DELETE_SCRIPT);

    /** Set when the store answered that it runs no scripts: the in-memory store. */
    private volatile boolean storeRunsNoScripts;

    private final WorkflowMessageQueueProperties wmqProperties;

    public RedisWorkflowMessageQueueDAO(
            JedisProxy jedisProxy,
            ObjectMapper objectMapper,
            ConductorProperties conductorProperties,
            RedisProperties redisProperties,
            WorkflowMessageQueueProperties wmqProperties) {
        super(jedisProxy, objectMapper, conductorProperties, redisProperties);
        this.wmqProperties = wmqProperties;
    }

    @Override
    public void push(String workflowId, WorkflowMessage message) {
        String queue = queueKey(workflowId);
        List<String> keys = List.of(queue, slotKey(queue, IDS_SUFFIX));
        List<String> args =
                List.of(
                        message.getId(),
                        toJson(message),
                        Integer.toString(wmqProperties.getMaxQueueSize()),
                        Long.toString(wmqProperties.getTtlSeconds()));
        Object pushed;
        for (int attempt = 1; ; attempt++) {
            try {
                pushed = run(pushScript, keys, args);
                break;
            } catch (JedisConnectionException e) {
                // Redis may have run the push before the answer was lost. The script stores an
                // id once, so the same message is sent again: the caller then knows it is stored.
                if (attempt >= PUSH_ATTEMPTS) {
                    throw e;
                }
            }
        }
        if (pushed == null) {
            synchronized (inMemoryLock(workflowId)) {
                pushed = pushInMemory(queue, message);
            }
        }
        if (((Number) pushed).longValue() < 0) {
            throw new IllegalStateException(
                    "Workflow message queue for workflowId="
                            + workflowId
                            + " has reached the maximum size of "
                            + wmqProperties.getMaxQueueSize());
        }
    }

    /**
     * {@link #PUSH_SCRIPT} in Java, for the in-memory store, which no client sends twice. The
     * caller holds the lock.
     */
    private long pushInMemory(String queue, WorkflowMessage message) {
        if (jedisProxy.llen(queue) >= wmqProperties.getMaxQueueSize()) {
            return -1;
        }
        jedisProxy.rpush(queue, toJson(message));
        // a TTL of 0 or less keeps the list: EXPIRE 0 would delete it
        if (wmqProperties.getTtlSeconds() > 0) {
            jedisProxy.expire(queue, wmqProperties.getTtlSeconds());
        }
        return 1;
    }

    /**
     * {@inheritDoc}
     *
     * <p>A Redis Cluster client that sends the pop again after it lost the answer gets the same
     * messages: each call names its pop. A caller that calls pop again gets the next messages, so
     * when the answer is lost on the way to the caller, the messages are lost. Use {@link
     * #claim(String, int, String, long)} for messages that must not be lost.
     */
    @Override
    public List<WorkflowMessage> pop(String workflowId, int maxCount) {
        String queue = queueKey(workflowId);
        String popped =
                (String)
                        run(
                                popScript,
                                List.of(queue, slotKey(queue, POPS_SUFFIX)),
                                List.of(
                                        Integer.toString(maxCount),
                                        UUID.randomUUID().toString(),
                                        POP_ANSWER_SECONDS));
        if (popped == null) {
            synchronized (inMemoryLock(workflowId)) {
                popped = takeFromHead(queue, maxCount);
            }
        }
        return messages(popped);
    }

    @Override
    public List<WorkflowMessage> claim(
            String workflowId, int maxCount, String claimant, long ordinal) {
        String queue = queueKey(workflowId);
        String claims = claimsKey(queue);
        String claimed =
                (String)
                        run(
                                claimScript,
                                List.of(queue, claims),
                                List.of(
                                        claimant,
                                        Long.toString(ordinal),
                                        Integer.toString(maxCount),
                                        Long.toString(wmqProperties.getTtlSeconds())));
        if (claimed == null) {
            synchronized (inMemoryLock(workflowId)) {
                claimed = claimInMemory(queue, claims, maxCount, claimant, ordinal);
            }
        }
        return messages(claimed);
    }

    @Override
    public boolean supportsClaims() {
        return true;
    }

    @Override
    public long size(String workflowId) {
        return jedisProxy.llen(queueKey(workflowId));
    }

    @Override
    public void delete(String workflowId) {
        String queue = queueKey(workflowId);
        String claims = claimsKey(queue);
        String pops = slotKey(queue, POPS_SUFFIX);
        String ids = slotKey(queue, IDS_SUFFIX);
        // the claims go too, so a restarted execution's pulls start from iteration 1
        if (run(deleteScript, List.of(queue, claims, pops, ids), List.of()) == null) {
            synchronized (inMemoryLock(workflowId)) {
                jedisProxy.del(queue);
                jedisProxy.del(claims);
                jedisProxy.del(pops);
                jedisProxy.del(ids);
            }
        }
    }

    /**
     * Runs {@code script} with EVALSHA, which is one round trip once the node has the script.
     * Returns null when the store runs no scripts.
     */
    private Object run(Script script, List<String> keys, List<String> args) {
        if (storeRunsNoScripts) {
            return null;
        }
        String sha = script.sha;
        if (sha == null && (sha = load(script, keys.get(0))) == null) {
            storeRunsNoScripts = true;
            return null;
        }
        try {
            return jedisProxy.evalsha(sha, keys, args);
        } catch (RuntimeException e) {
            if (!isNoScript(e)) {
                throw e;
            }
            // the node lost its scripts (a restart, a failover) or never had this one (another
            // node of the cluster): the script did not run, so it runs now
            sha = load(script, keys.get(0));
            return jedisProxy.evalsha(sha, keys, args);
        }
    }

    /** Loads the script on the node of {@code sampleKey}; null when the store runs no scripts. */
    private String load(Script script, String sampleKey) {
        byte[] sha = jedisProxy.scriptLoad(script.text, sampleKey.getBytes(StandardCharsets.UTF_8));
        if (sha == null || sha.length == 0) {
            return null;
        }
        String loaded = new String(sha, StandardCharsets.UTF_8);
        script.sha = loaded;
        return loaded;
    }

    private static boolean isNoScript(RuntimeException e) {
        return e instanceof JedisNoScriptException
                || (e.getMessage() != null && e.getMessage().contains("NOSCRIPT"));
    }

    /** Reads a Lua script from the resources of this module. */
    private static String resource(String name) {
        try (InputStream stream = RedisWorkflowMessageQueueDAO.class.getResourceAsStream(name)) {
            if (stream == null) {
                throw new IllegalStateException("Missing script resource " + name);
            }
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Object inMemoryLock(String workflowId) {
        return IN_MEMORY_LOCKS[Math.floorMod(workflowId.hashCode(), IN_MEMORY_LOCKS.length)];
    }

    /** {@link #POP_SCRIPT} in Java, for the in-memory store. The caller holds the lock. */
    private String takeFromHead(String queue, int maxCount) {
        List<String> messages = maxCount < 1 ? null : jedisProxy.lrange(queue, 0, maxCount - 1L);
        if (messages == null || messages.isEmpty()) {
            return NO_MESSAGES;
        }
        jedisProxy.ltrim(queue, messages.size(), -1);
        return "[" + String.join(",", messages) + "]";
    }

    /** {@link #CLAIM_SCRIPT} in Java, for the in-memory store. The caller holds the lock. */
    private String claimInMemory(
            String queue, String claims, int maxCount, String claimant, long ordinal) {
        String ordinalField = ORDINAL_FIELD + claimant;
        String messagesField = MESSAGES_FIELD + claimant;
        String storedOrdinal = jedisProxy.hget(claims, ordinalField);
        Long current = storedOrdinal == null ? null : Long.valueOf(storedOrdinal);
        if (current != null) {
            if (ordinal < current) {
                // a later run of this pull has claimed: this run is stale, takes nothing
                return NO_MESSAGES;
            }
            String stored = ordinal == current ? jedisProxy.hget(claims, messagesField) : null;
            if (stored != null) {
                return stored;
            }
        }
        // an earlier iteration's claim is replaced: the loop only came here after it recorded
        // its result. Claims of other pulls stay.
        String claimed = takeFromHead(queue, maxCount);
        if (NO_MESSAGES.equals(claimed)) {
            if (current == null || current != ordinal) {
                jedisProxy.hset(claims, ordinalField, Long.toString(ordinal));
                jedisProxy.hdel(claims, messagesField);
                expireClaims(claims);
            }
            return NO_MESSAGES;
        }
        jedisProxy.hset(claims, ordinalField, Long.toString(ordinal));
        jedisProxy.hset(claims, messagesField, claimed);
        expireClaims(claims);
        return claimed;
    }

    private void expireClaims(String claims) {
        if (wmqProperties.getTtlSeconds() > 0) {
            jedisProxy.expire(claims, wmqProperties.getTtlSeconds());
        }
    }

    private List<WorkflowMessage> messages(String jsonArray) {
        if (jsonArray == null || NO_MESSAGES.equals(jsonArray)) {
            return Collections.emptyList();
        }
        return objectMapper.readValue(jsonArray, MESSAGES);
    }

    private String queueKey(String workflowId) {
        return nsKey(KEY_PREFIX + workflowId);
    }

    /**
     * The key of the claims hash of the queue {@code queueKey}, in the same Redis Cluster hash slot
     * as {@code queueKey}.
     *
     * <p>Redis Cluster hashes the text between the first <code>{</code> of a key and the next
     * <code>}</code>, or the whole key when there is no such text. So the claims key starts with
     * what the cluster hashes of the queue key, in braces. For a UUID workflow id that is the whole
     * queue key: <code>{ns.wmq:id}.wmq-claims</code>. A queue key with a <code>}</code> and no hash
     * tag cannot be put in braces: for it, a number with the same slot is found.
     */
    static String claimsKey(String queueKey) {
        return slotKey(queueKey, CLAIMS_SUFFIX);
    }

    /** A key named by {@code suffix} in the slot of {@code queueKey}; see {@link #claimsKey}. */
    private static String slotKey(String queueKey, String suffix) {
        String hashed = JedisClusterHashTag.getHashTag(queueKey);
        if (hashed.equals(queueKey)) {
            if (queueKey.indexOf('}') < 0) {
                return "{" + queueKey + "}" + suffix;
            }
            int slot = JedisClusterCRC16.getSlot(queueKey);
            for (int i = 0; ; i++) {
                hashed = Integer.toString(i);
                if (JedisClusterCRC16.getSlot(hashed) == slot) {
                    break;
                }
            }
        }
        return "{" + hashed + "}" + suffix + ":" + queueKey;
    }
}
