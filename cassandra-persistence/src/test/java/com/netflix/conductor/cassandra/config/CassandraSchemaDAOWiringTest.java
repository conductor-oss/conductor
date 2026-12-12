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
package com.netflix.conductor.cassandra.config;

import java.time.Duration;

import org.conductoross.conductor.dao.schema.SchemaDAO;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.testcontainers.containers.CassandraContainer;

import com.netflix.conductor.cassandra.dao.CassandraSchemaDAO;
import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.dao.QueueDAO;

import com.fasterxml.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards the regression in issue #2009: with the cassandra profile active, {@link
 * CassandraConfiguration} must contribute a {@link CassandraSchemaDAO} bean so {@code
 * SchemaService} can be wired and the context refreshes. Removing that bean brought the server down
 * on startup, and CI does not run the Cassandra end-to-end tests, so this is what catches it.
 */
class CassandraSchemaDAOWiringTest {

    @SuppressWarnings("resource")
    private static final CassandraContainer<?> CASSANDRA = new CassandraContainer<>();

    @BeforeAll
    static void startContainer() {
        CASSANDRA.withStartupTimeout(Duration.ofMinutes(5));
        CASSANDRA.start();
    }

    @AfterAll
    static void stopContainer() {
        CASSANDRA.stop();
    }

    private final ApplicationContextRunner runner =
            new ApplicationContextRunner()
                    .withUserConfiguration(CassandraConfiguration.class)
                    .withBean(
                            ObjectMapper.class, () -> new ObjectMapperProvider().getObjectMapper())
                    .withBean(CacheManager.class, ConcurrentMapCacheManager::new)
                    .withBean(QueueDAO.class, () -> Mockito.mock(QueueDAO.class))
                    .withPropertyValues(
                            "conductor.db.type=cassandra",
                            "conductor.cassandra.host-address=" + CASSANDRA.getHost(),
                            "conductor.cassandra.port=" + CASSANDRA.getMappedPort(9042),
                            "conductor.cassandra.keyspace=junit_wiring",
                            "conductor.cassandra.replication-factor-value=1",
                            "conductor.cassandra.read-consistency-level=LOCAL_ONE",
                            "conductor.cassandra.write-consistency-level=LOCAL_ONE");

    @Test
    void cassandraContributesTheSchemaDaoBean() {
        runner.run(
                context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(SchemaDAO.class))
                            .isInstanceOf(CassandraSchemaDAO.class);
                });
    }
}
