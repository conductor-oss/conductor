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
package com.netflix.conductor.redis.lock;

import org.junit.Test;
import org.redisson.config.ReadMode;
import org.redisson.config.SubscriptionMode;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import com.netflix.conductor.redislock.config.RedisLockProperties;

import static org.junit.Assert.assertEquals;

/**
 * Verifies the defaults and property binding for the lock round-trip settings. The defaults must
 * match Redisson's own defaults so behavior is unchanged, and the cheaper lock path (no INFO
 * REPLICATION / WAIT around each lock script) must be reachable by configuration alone.
 */
public class RedisLockPropertiesTest {

    @EnableConfigurationProperties(RedisLockProperties.class)
    static class TestConfig {}

    private final ApplicationContextRunner runner =
            new ApplicationContextRunner().withUserConfiguration(TestConfig.class);

    @Test
    public void defaultsMatchRedissonDefaults() {
        runner.run(
                context -> {
                    RedisLockProperties properties = context.getBean(RedisLockProperties.class);
                    assertEquals(ReadMode.SLAVE, properties.getReadMode());
                    assertEquals(SubscriptionMode.MASTER, properties.getSubscriptionMode());
                });
    }

    @Test
    public void masterModesCanBeEnabledToSkipReplicationSync() {
        runner.withPropertyValues(
                        "conductor.redis-lock.readMode=MASTER",
                        "conductor.redis-lock.subscriptionMode=MASTER")
                .run(
                        context -> {
                            RedisLockProperties properties =
                                    context.getBean(RedisLockProperties.class);
                            assertEquals(ReadMode.MASTER, properties.getReadMode());
                            assertEquals(SubscriptionMode.MASTER, properties.getSubscriptionMode());
                        });
    }
}
