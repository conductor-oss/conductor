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
package com.netflix.conductor.redis.config;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.redis.jedis.JedisClusterCommands;

import redis.clients.jedis.JedisCluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies that {@link RedisClusterConfiguration} builds exactly one {@link JedisCluster} client.
 *
 * <p>The configuration class uses {@code proxyBeanMethods = false}, so calling {@code
 * createUnifiedJedis} directly from another {@code @Bean} method bypasses Spring and creates a
 * second client, with its own connection pools. A real cluster is not needed: the client factory
 * method is overridden to count how often it runs and to return a mock.
 */
class RedisClusterConfigurationTest {

    private static final AtomicInteger CLIENTS_CREATED = new AtomicInteger();
    private static final JedisCluster CLIENT = mock(JedisCluster.class);

    /** Same wiring as production ({@code proxyBeanMethods = false}), minus the real cluster. */
    @Configuration(proxyBeanMethods = false)
    static class CountingClusterConfiguration extends RedisClusterConfiguration {

        @Override
        @Bean
        public JedisCluster createUnifiedJedis(RedisProperties properties) {
            CLIENTS_CREATED.incrementAndGet();
            return CLIENT;
        }
    }

    private AnnotationConfigApplicationContext context;

    @BeforeEach
    void setUp() {
        CLIENTS_CREATED.set(0);
        context = new AnnotationConfigApplicationContext();
        context.registerBean(
                RedisProperties.class, () -> new RedisProperties(new ConductorProperties()));
        context.register(CountingClusterConfiguration.class);
        context.refresh();
    }

    @AfterEach
    void tearDown() {
        context.close();
    }

    @Test
    void buildsOneClusterClient() {
        context.getBean(JedisClusterCommands.class);

        assertEquals(1, CLIENTS_CREATED.get(), "createUnifiedJedis must run once per instance");
        assertEquals(1, context.getBeansOfType(JedisCluster.class).size());
    }

    @Test
    void commandsUseTheClusterClientBean() {
        when(CLIENT.get("key")).thenReturn("value");

        assertEquals("value", context.getBean(JedisClusterCommands.class).get("key"));
    }
}
