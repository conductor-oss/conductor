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
package com.netflix.conductor.cassandra.dao;

import java.time.Duration;

import org.conductoross.conductor.dao.schema.SchemaDAO;
import org.conductoross.conductor.dao.schema.SchemaDAOTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.testcontainers.containers.CassandraContainer;

import com.netflix.conductor.cassandra.config.CassandraProperties;
import com.netflix.conductor.cassandra.util.Statements;
import com.netflix.conductor.common.config.ObjectMapperProvider;

import com.datastax.driver.core.ConsistencyLevel;
import com.datastax.driver.core.Session;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Runs the shared {@link SchemaDAO} contract against a real Cassandra container, so every behaviour
 * asserted for the SQL-backed DAOs -- including survival across a reopened store -- is asserted
 * here too, and anything added to the contract later runs for Cassandra without a change to this
 * class.
 */
class CassandraSchemaDAOTest extends SchemaDAOTest {

    private static final String KEYSPACE = "junit";
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapperProvider().getObjectMapper();

    @SuppressWarnings("resource")
    private static final CassandraContainer<?> CASSANDRA = new CassandraContainer<>();

    private static CassandraProperties properties;
    private static Statements statements;
    private static Session session;
    private static CassandraSchemaDAO schemaDAO;

    @BeforeAll
    static void startStore() {
        // Startup timeout is a deadline, not a sleep: guards against CPU-starved container boots
        // when CI runs many container-backed modules in parallel.
        CASSANDRA.withStartupTimeout(Duration.ofMinutes(5));
        CASSANDRA.start();
        properties = singleNodeProperties();
        statements = new Statements(KEYSPACE);
        session = CASSANDRA.getCluster().newSession();
        schemaDAO = new CassandraSchemaDAO(session, OBJECT_MAPPER, properties, statements);
    }

    @AfterAll
    static void stopStore() {
        if (session != null) {
            session.close();
        }
        CASSANDRA.stop();
    }

    @Override
    protected SchemaDAO getSchemaDAO() {
        return schemaDAO;
    }

    /**
     * A DAO over a session opened fresh against the same container, so the re-read crosses a new
     * connection rather than reusing the one the DAO under test holds.
     */
    @Override
    protected SchemaDAO reopenStore() {
        Session reopened = CASSANDRA.getCluster().newSession();
        return new CassandraSchemaDAO(reopened, OBJECT_MAPPER, properties, statements);
    }

    private static CassandraProperties singleNodeProperties() {
        CassandraProperties props = new CassandraProperties();
        props.setKeyspace(KEYSPACE);
        props.setReplicationStrategy("SimpleStrategy");
        props.setReplicationFactorKey("replication_factor");
        props.setReplicationFactorValue(1);
        props.setReadConsistencyLevel(ConsistencyLevel.LOCAL_ONE);
        props.setWriteConsistencyLevel(ConsistencyLevel.LOCAL_ONE);
        return props;
    }
}
