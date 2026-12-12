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

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.conductoross.conductor.dao.schema.SchemaDAO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.netflix.conductor.annotations.Trace;
import com.netflix.conductor.cassandra.config.CassandraProperties;
import com.netflix.conductor.cassandra.util.Statements;
import com.netflix.conductor.common.metadata.SchemaDef;
import com.netflix.conductor.core.exception.TransientException;
import com.netflix.conductor.metrics.Monitors;

import com.datastax.driver.core.BatchStatement;
import com.datastax.driver.core.BoundStatement;
import com.datastax.driver.core.PreparedStatement;
import com.datastax.driver.core.ResultSet;
import com.datastax.driver.core.Row;
import com.datastax.driver.core.Session;
import com.datastax.driver.core.exceptions.DriverException;
import com.fasterxml.jackson.databind.ObjectMapper;

import static com.netflix.conductor.cassandra.util.Constants.SCHEMA_DEFINITION_KEY;
import static com.netflix.conductor.cassandra.util.Constants.SCHEMA_DEF_INDEX_KEY;
import static com.netflix.conductor.cassandra.util.Constants.SCHEMA_NAME_KEY;
import static com.netflix.conductor.cassandra.util.Constants.SCHEMA_VERSION_KEY;

/**
 * Cassandra {@link SchemaDAO}. Mirrors {@link CassandraMetadataDAO}: schemas live in a {@code
 * schema_defs} table partitioned by name and clustered by version descending, so every per-name
 * read stays in one partition and the newest version is the first row. A single-partition {@code
 * schema_defs_index} table carries each schema's payload alongside its name and version, so the
 * whole registry lists in one read without a cross-partition scan.
 *
 * <p>A schema and its index entry are written (and deleted) in one {@code LOGGED} batch, so the two
 * tables never drift apart on a partial failure.
 *
 * <p>Cassandra has no row-exists signal on a plain write or delete, so the delete methods read what
 * they are about to remove to return an accurate count, matching the SQL-backed DAOs.
 */
@Trace
public class CassandraSchemaDAO extends CassandraBaseDAO implements SchemaDAO {

    private static final Logger LOGGER = LoggerFactory.getLogger(CassandraSchemaDAO.class);
    private static final String CLASS_NAME = CassandraSchemaDAO.class.getSimpleName();

    private final PreparedStatement insertSchemaDefStatement;
    private final PreparedStatement insertSchemaDefIndexStatement;

    private final PreparedStatement selectSchemaDefStatement;
    private final PreparedStatement selectLatestSchemaDefByNameStatement;
    private final PreparedStatement selectAllSchemaDefVersionsByNameStatement;
    private final PreparedStatement selectAllSchemaDefsStatement;
    private final PreparedStatement selectAllSchemaDefPayloadsStatement;

    private final PreparedStatement deleteSchemaDefStatement;
    private final PreparedStatement deleteSchemaDefIndexStatement;
    private final PreparedStatement deleteAllSchemaDefByNameStatement;
    private final PreparedStatement deleteAllSchemaDefIndexByNameStatement;

    public CassandraSchemaDAO(
            Session session,
            ObjectMapper objectMapper,
            CassandraProperties properties,
            Statements statements) {
        super(session, objectMapper, properties);

        this.insertSchemaDefStatement =
                session.prepare(statements.getInsertSchemaDefStatement())
                        .setConsistencyLevel(properties.getWriteConsistencyLevel());
        this.insertSchemaDefIndexStatement =
                session.prepare(statements.getInsertSchemaDefIndexStatement())
                        .setConsistencyLevel(properties.getWriteConsistencyLevel());

        this.selectSchemaDefStatement =
                session.prepare(statements.getSelectSchemaDefStatement())
                        .setConsistencyLevel(properties.getReadConsistencyLevel());
        this.selectLatestSchemaDefByNameStatement =
                session.prepare(statements.getSelectLatestSchemaDefByNameStatement())
                        .setConsistencyLevel(properties.getReadConsistencyLevel());
        this.selectAllSchemaDefVersionsByNameStatement =
                session.prepare(statements.getSelectAllSchemaDefVersionsByNameStatement())
                        .setConsistencyLevel(properties.getReadConsistencyLevel());
        this.selectAllSchemaDefsStatement =
                session.prepare(statements.getSelectAllSchemaDefsStatement())
                        .setConsistencyLevel(properties.getReadConsistencyLevel());
        this.selectAllSchemaDefPayloadsStatement =
                session.prepare(statements.getSelectAllSchemaDefPayloadsStatement())
                        .setConsistencyLevel(properties.getReadConsistencyLevel());

        this.deleteSchemaDefStatement =
                session.prepare(statements.getDeleteSchemaDefStatement())
                        .setConsistencyLevel(properties.getWriteConsistencyLevel());
        this.deleteSchemaDefIndexStatement =
                session.prepare(statements.getDeleteSchemaDefIndexStatement())
                        .setConsistencyLevel(properties.getWriteConsistencyLevel());
        this.deleteAllSchemaDefByNameStatement =
                session.prepare(statements.getDeleteAllSchemaDefByNameStatement())
                        .setConsistencyLevel(properties.getWriteConsistencyLevel());
        this.deleteAllSchemaDefIndexByNameStatement =
                session.prepare(statements.getDeleteAllSchemaDefIndexByNameStatement())
                        .setConsistencyLevel(properties.getWriteConsistencyLevel());
    }

    @Override
    public void save(SchemaDef schemaDef) {
        try {
            String schemaDefinition = toJson(schemaDef);
            executeBatch(
                    insertSchemaDefStatement.bind(
                            schemaDef.getName(), schemaDef.getVersion(), schemaDefinition),
                    insertSchemaDefIndexStatement.bind(
                            schemaDef.getName(), schemaDef.getVersion(), schemaDefinition));
            recordCassandraDaoRequests("saveSchema");
            recordCassandraDaoPayloadSize(
                    "saveSchema", schemaDefinition.length(), "n/a", schemaDef.getName());
        } catch (DriverException e) {
            Monitors.error(CLASS_NAME, "save");
            String errorMsg =
                    String.format(
                            "Error saving schema definition: %s/%d",
                            schemaDef.getName(), schemaDef.getVersion());
            LOGGER.error(errorMsg, e);
            throw new TransientException(errorMsg, e);
        }
    }

    @Override
    public SchemaDef findByNameAndVersion(String name, Integer version) {
        Objects.requireNonNull(version, "Schema version cannot be null");
        try {
            recordCassandraDaoRequests("findSchemaByNameAndVersion");
            ResultSet resultSet = session.execute(selectSchemaDefStatement.bind(name, version));
            return Optional.ofNullable(resultSet.one())
                    .map(row -> readValue(row.getString(SCHEMA_DEFINITION_KEY), SchemaDef.class))
                    .orElse(null);
        } catch (DriverException e) {
            Monitors.error(CLASS_NAME, "findByNameAndVersion");
            String errorMsg =
                    String.format("Error fetching schema definition: %s/%d", name, version);
            LOGGER.error(errorMsg, e);
            throw new TransientException(errorMsg, e);
        }
    }

    @Override
    public SchemaDef findLatestVersionByName(String name) {
        // schema_defs clusters by version descending, so the first row is the newest version.
        try {
            recordCassandraDaoRequests("findLatestSchemaByName", "n/a", name);
            ResultSet resultSet = session.execute(selectLatestSchemaDefByNameStatement.bind(name));
            return Optional.ofNullable(resultSet.one())
                    .map(row -> readValue(row.getString(SCHEMA_DEFINITION_KEY), SchemaDef.class))
                    .orElse(null);
        } catch (DriverException e) {
            Monitors.error(CLASS_NAME, "findLatestVersionByName");
            String errorMsg = String.format("Error fetching latest schema definition: %s", name);
            LOGGER.error(errorMsg, e);
            throw new TransientException(errorMsg, e);
        }
    }

    @Override
    public List<SchemaDef> getAll() {
        // The index carries each payload, so the whole registry reads in one query, ordered by name
        // then version -- the same ordering the SQL-backed DAOs return.
        try {
            recordCassandraDaoRequests("getAllSchemas");
            ResultSet resultSet =
                    session.execute(selectAllSchemaDefPayloadsStatement.bind(SCHEMA_DEF_INDEX_KEY));
            List<SchemaDef> schemas = new ArrayList<>();
            for (Row row : resultSet) {
                schemas.add(readValue(row.getString(SCHEMA_DEFINITION_KEY), SchemaDef.class));
            }
            return schemas;
        } catch (DriverException e) {
            Monitors.error(CLASS_NAME, "getAll");
            String errorMsg = "Error retrieving all schema definitions";
            LOGGER.error(errorMsg, e);
            throw new TransientException(errorMsg, e);
        }
    }

    @Override
    public int deleteByNameAndVersion(String name, Integer version) {
        Objects.requireNonNull(version, "Schema version cannot be null");
        try {
            int removed = findByNameAndVersion(name, version) == null ? 0 : 1;
            executeBatch(
                    deleteSchemaDefStatement.bind(name, version),
                    deleteSchemaDefIndexStatement.bind(SCHEMA_DEF_INDEX_KEY, name, version));
            recordCassandraDaoRequests("deleteSchema");
            return removed;
        } catch (DriverException e) {
            Monitors.error(CLASS_NAME, "deleteByNameAndVersion");
            String errorMsg =
                    String.format("Error deleting schema definition: %s/%d", name, version);
            LOGGER.error(errorMsg, e);
            throw new TransientException(errorMsg, e);
        }
    }

    @Override
    public int deleteAllByName(String name) {
        try {
            int removed = getAllVersions(name).size();
            executeBatch(
                    deleteAllSchemaDefByNameStatement.bind(name),
                    deleteAllSchemaDefIndexByNameStatement.bind(SCHEMA_DEF_INDEX_KEY, name));
            recordCassandraDaoRequests("deleteAllSchemaByName");
            return removed;
        } catch (DriverException e) {
            Monitors.error(CLASS_NAME, "deleteAllByName");
            String errorMsg = String.format("Error deleting schema definitions: %s", name);
            LOGGER.error(errorMsg, e);
            throw new TransientException(errorMsg, e);
        }
    }

    @Override
    public int deleteAllByNames(List<String> names) {
        if (names == null || names.isEmpty()) {
            return 0;
        }
        int removed = 0;
        for (String name : names) {
            removed += deleteAllByName(name);
        }
        return removed;
    }

    @Override
    public List<SchemaDef> findAllVersionsByName(String name) {
        // schema_defs clusters by version descending, so getAllVersions already returns
        // newest-first.
        return getAllVersions(name);
    }

    @Override
    public List<SchemaDef> getAllShortenedSchemas() {
        // The index carries name and version as columns, so a registry listing never reads a
        // payload.
        try {
            recordCassandraDaoRequests("getAllShortenedSchemas");
            ResultSet resultSet =
                    session.execute(selectAllSchemaDefsStatement.bind(SCHEMA_DEF_INDEX_KEY));
            List<SchemaDef> schemas = new ArrayList<>();
            for (Row row : resultSet) {
                schemas.add(
                        nameAndVersion(
                                row.getString(SCHEMA_NAME_KEY), row.getInt(SCHEMA_VERSION_KEY)));
            }
            return schemas;
        } catch (DriverException e) {
            Monitors.error(CLASS_NAME, "getAllShortenedSchemas");
            String errorMsg = "Error retrieving all schema names and versions";
            LOGGER.error(errorMsg, e);
            throw new TransientException(errorMsg, e);
        }
    }

    /**
     * Runs the given statements as one {@code LOGGED} batch, so the schema row and its index entry
     * commit together or not at all.
     */
    private void executeBatch(BoundStatement... boundStatements) {
        BatchStatement batch = new BatchStatement();
        for (BoundStatement boundStatement : boundStatements) {
            batch.add(boundStatement);
        }
        batch.setConsistencyLevel(properties.getWriteConsistencyLevel());
        session.execute(batch);
    }

    private List<SchemaDef> getAllVersions(String name) {
        try {
            ResultSet resultSet =
                    session.execute(selectAllSchemaDefVersionsByNameStatement.bind(name));
            recordCassandraDaoRequests("getAllSchemaVersions", "n/a", name);
            List<SchemaDef> schemas = new ArrayList<>();
            for (Row row : resultSet) {
                schemas.add(readValue(row.getString(SCHEMA_DEFINITION_KEY), SchemaDef.class));
            }
            return schemas;
        } catch (DriverException e) {
            Monitors.error(CLASS_NAME, "getAllVersions");
            String errorMsg = String.format("Error fetching schema versions for: %s", name);
            LOGGER.error(errorMsg, e);
            throw new TransientException(errorMsg, e);
        }
    }

    /**
     * A name and a version and nothing else — no type and no document, so the result identifies a
     * registered schema but cannot be validated against.
     */
    private static SchemaDef nameAndVersion(String name, int version) {
        SchemaDef schema = new SchemaDef();
        schema.setName(name);
        schema.setVersion(version);
        return schema;
    }
}
