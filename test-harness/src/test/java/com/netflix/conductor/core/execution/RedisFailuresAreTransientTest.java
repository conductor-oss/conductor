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
package com.netflix.conductor.core.execution;

import org.junit.Test;

import redis.clients.jedis.ClusterCommandArguments;
import redis.clients.jedis.Protocol;
import redis.clients.jedis.exceptions.JedisClusterOperationException;
import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.exceptions.JedisDataException;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * A lost Redis connection is a transient storage failure, as a lost database connection is: the
 * decide is run again instead of failing the workflow. In this module because core does not depend
 * on the Redis client.
 */
public class RedisFailuresAreTransientTest {

    @Test
    public void aLostRedisConnectionIsTransient() {
        assertTrue(
                WorkflowExecutorOps.isTransientStorageFailure(
                        new JedisConnectionException("Unexpected end of stream.")));
        assertTrue(
                WorkflowExecutorOps.isTransientStorageFailure(
                        new RuntimeException(
                                "wrapped",
                                new JedisConnectionException("Unexpected end of stream."))));
        assertTrue(
                WorkflowExecutorOps.isTransientStorageFailure(
                        new JedisClusterOperationException("No more cluster attempts left.")));
    }

    @Test
    public void aRedisErrorAnswerIsNot() {
        assertFalse(
                WorkflowExecutorOps.isTransientStorageFailure(
                        new JedisDataException("WRONGTYPE Operation against a key")));
    }

    /** A command whose keys are in different cluster slots fails each time: it is not retried. */
    @Test
    public void aCommandAcrossClusterSlotsIsNot() {
        JedisClusterOperationException crossSlot =
                assertThrows(
                        JedisClusterOperationException.class,
                        () -> new ClusterCommandArguments(Protocol.Command.MGET).key("a").key("b"));
        assertFalse(WorkflowExecutorOps.isTransientStorageFailure(crossSlot));
    }
}
