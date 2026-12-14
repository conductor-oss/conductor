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
package org.conductoross.conductor.redis.dao;

import org.conductoross.conductor.dao.FileMetadataDAO;
import org.conductoross.conductor.dao.file.FileMetadataDAOTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.redis.config.RedisProperties;
import com.netflix.conductor.redis.dao.RedisFileMetadataDAO;
import com.netflix.conductor.redis.jedis.JedisProxy;
import com.netflix.conductor.redis.jedis.JedisStandalone;

import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;

/** Runs the {@link FileMetadataDAO} contract against a real Redis, which pages in memory. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class RedisFileMetadataDAOTest extends FileMetadataDAOTest {

    private static final GenericContainer<?> redis =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

    private JedisPool jedisPool;
    private FileMetadataDAO fileMetadataDAO;

    @BeforeAll
    void setUp() {
        redis.start();
        JedisPoolConfig config = new JedisPoolConfig();
        config.setMinIdle(2);
        config.setMaxTotal(10);
        jedisPool = new JedisPool(config, redis.getHost(), redis.getFirstMappedPort());
        ConductorProperties conductorProperties = new ConductorProperties();
        fileMetadataDAO =
                new RedisFileMetadataDAO(
                        new JedisProxy(new JedisStandalone(jedisPool)),
                        new ObjectMapperProvider().getObjectMapper(),
                        conductorProperties,
                        new RedisProperties(conductorProperties));
    }

    @AfterAll
    void tearDown() {
        if (jedisPool != null) {
            jedisPool.close();
        }
        redis.stop();
    }

    @Override
    protected FileMetadataDAO getFileMetadataDAO() {
        return fileMetadataDAO;
    }
}
