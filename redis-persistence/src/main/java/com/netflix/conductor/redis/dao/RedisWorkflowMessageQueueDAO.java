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

import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import com.netflix.conductor.common.model.WorkflowMessage;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.core.config.WorkflowMessageQueueProperties;
import com.netflix.conductor.dao.WorkflowMessageQueueDAO;
import com.netflix.conductor.redis.config.RedisProperties;
import com.netflix.conductor.redis.jedis.JedisProxy;

import tools.jackson.databind.ObjectMapper;

/**
 * Redis List-backed implementation of {@link WorkflowMessageQueueDAO}.
 *
 * <p>Each workflow's queue is stored as a Redis List with key {@code wmq:{workflowId}}. Messages
 * are enqueued at the tail (RPUSH) and dequeued from the head via LRANGE + LTRIM, under the lock
 * described below.
 *
 * <p>A TTL is applied on every push so that orphaned queues expire automatically.
 *
 * <p>A claim moves messages from the head of the list into the hash {@code
 * wmq-claims:{workflowId}}, one field per claimant holding its ordinal and its messages, so a
 * second run of the same claimant gets them again. Claims are not covered by the workflow lock: a
 * handler run is claimed when a worker polls it, and two workers can poll the same run. So claims
 * and pops of one workflow take a short lock of their own: a lock in this JVM, and a Redis key set
 * with NX and an expiry, held for the few commands a claim runs. Each command touches one key, so
 * Redis Cluster needs no hash tags. A claim writes the claimant's field before it trims the list: a
 * server that dies in between leaves the messages in both, and the next claim delivers them again
 * rather than losing them. Claimed messages do not count in {@link #size} or toward the maximum
 * queue size.
 */
public class RedisWorkflowMessageQueueDAO extends BaseDynoDAO implements WorkflowMessageQueueDAO {

    private static final String KEY_PREFIX = "wmq:";
    private static final String CLAIMS_PREFIX = "wmq-claims:";
    private static final String LOCK_PREFIX = "wmq-lock:";

    /** How long the Redis lock of a claim is held at most: a claim runs a few commands. */
    private static final long LOCK_TTL_MILLIS = 10_000;

    /** How long a claim waits for another claim of the same workflow. */
    private static final long LOCK_WAIT_MILLIS = 5_000;

    private static final Object[] LOCAL_LOCKS = new Object[64];

    static {
        for (int i = 0; i < LOCAL_LOCKS.length; i++) {
            LOCAL_LOCKS[i] = new Object();
        }
    }

    /** A claimant's claim: the ordinal it claimed with and the messages it got. */
    record Claim(long ordinal, List<WorkflowMessage> messages) {}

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
        String key = queueKey(workflowId);
        long currentSize = jedisProxy.llen(key);
        if (currentSize >= wmqProperties.getMaxQueueSize()) {
            throw new IllegalStateException(
                    "Workflow message queue for workflowId="
                            + workflowId
                            + " has reached the maximum size of "
                            + wmqProperties.getMaxQueueSize());
        }
        jedisProxy.rpush(key, toJson(message));
        jedisProxy.expire(key, (int) wmqProperties.getTtlSeconds());
    }

    @Override
    public List<WorkflowMessage> pop(String workflowId, int maxCount) {
        return locked(workflowId, () -> takeFromHead(queueKey(workflowId), maxCount));
    }

    @Override
    public List<WorkflowMessage> claim(
            String workflowId, int maxCount, String claimant, long ordinal) {
        return locked(
                workflowId,
                () -> {
                    String claims = claimsKey(workflowId);
                    String stored = jedisProxy.hget(claims, claimant);
                    Claim current = stored == null ? null : readValue(stored, Claim.class);
                    if (current != null && ordinal < current.ordinal()) {
                        // a later run of this pull has claimed: this run is stale, takes nothing
                        return Collections.emptyList();
                    }
                    if (current != null
                            && ordinal == current.ordinal()
                            && !current.messages().isEmpty()) {
                        return current.messages();
                    }
                    // an earlier iteration's claim is replaced: the loop only came here after it
                    // recorded its result. Claims of other pulls stay.
                    String queue = queueKey(workflowId);
                    List<WorkflowMessage> claimed = read(queue, maxCount);
                    jedisProxy.hset(claims, claimant, toJson(new Claim(ordinal, claimed)));
                    jedisProxy.expire(claims, (int) wmqProperties.getTtlSeconds());
                    if (!claimed.isEmpty()) {
                        jedisProxy.ltrim(queue, claimed.size(), -1);
                    }
                    return claimed;
                });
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
        jedisProxy.del(queueKey(workflowId));
        // the claims go too, so a restarted execution's pulls start from iteration 1
        jedisProxy.del(claimsKey(workflowId));
    }

    private List<WorkflowMessage> takeFromHead(String queue, int maxCount) {
        List<WorkflowMessage> messages = read(queue, maxCount);
        if (!messages.isEmpty()) {
            jedisProxy.ltrim(queue, messages.size(), -1);
        }
        return messages;
    }

    /** The first {@code maxCount} messages of the list, left in place. */
    private List<WorkflowMessage> read(String queue, int maxCount) {
        List<String> items = jedisProxy.lrange(queue, 0, maxCount - 1L);
        if (items == null || items.isEmpty()) {
            return Collections.emptyList();
        }
        return items.stream()
                .map(json -> readValue(json, WorkflowMessage.class))
                .collect(Collectors.toList());
    }

    /** Runs {@code body} holding the claim lock of the workflow, in this JVM and in Redis. */
    private <T> T locked(String workflowId, Supplier<T> body) {
        synchronized (LOCAL_LOCKS[Math.floorMod(workflowId.hashCode(), LOCAL_LOCKS.length)]) {
            String lock = nsKey(LOCK_PREFIX + workflowId);
            String token = UUID.randomUUID().toString();
            long deadline = System.currentTimeMillis() + LOCK_WAIT_MILLIS;
            while (!"OK"
                    .equals(
                            jedisProxy.setWithExpiryInMilliIfNotExists(
                                    lock, token, LOCK_TTL_MILLIS))) {
                if (System.currentTimeMillis() > deadline) {
                    throw new IllegalStateException(
                            "Workflow message queue for workflowId="
                                    + workflowId
                                    + " is locked by another claim");
                }
                try {
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
            try {
                return body.get();
            } finally {
                if (Objects.equals(token, jedisProxy.get(lock))) {
                    jedisProxy.del(lock);
                }
            }
        }
    }

    private String queueKey(String workflowId) {
        return nsKey(KEY_PREFIX + workflowId);
    }

    private String claimsKey(String workflowId) {
        return nsKey(CLAIMS_PREFIX + workflowId);
    }
}
