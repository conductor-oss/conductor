/*
 * Copyright 2023 Conductor Authors.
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
package com.netflix.conductor.sqlite.config;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;

import javax.sql.DataSource;

import org.conductoross.conductor.dao.schema.SchemaDAO;
import org.conductoross.conductor.sqlite.dao.SqliteFileMetadataDAO;
import org.conductoross.conductor.sqlite.dao.SqliteSchemaDAO;
import org.conductoross.conductor.sqlite.dao.SqliteSkillMetadataDAO;
import org.conductoross.conductor.sqlite.dao.SqliteSkillPackageDAO;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;

import com.netflix.conductor.core.config.WorkflowMessageQueueProperties;
import com.netflix.conductor.core.sync.Lock;
import com.netflix.conductor.core.sync.local.LocalOnlyLock;
import com.netflix.conductor.dao.WorkflowMessageQueueDAO;
import com.netflix.conductor.sqlite.dao.*;
import com.netflix.conductor.sqlite.dao.metadata.SqliteEventHandlerMetadataDAO;
import com.netflix.conductor.sqlite.dao.metadata.SqliteMetadataDAO;
import com.netflix.conductor.sqlite.dao.metadata.SqliteTaskMetadataDAO;
import com.netflix.conductor.sqlite.dao.metadata.SqliteWorkflowMetadataDAO;

import jakarta.annotation.PostConstruct;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SqliteProperties.class)
@ConditionalOnProperty(name = "conductor.db.type", havingValue = "sqlite")
@Import(DataSourceAutoConfiguration.class)
@ConfigurationProperties(prefix = "conductor.sqlite")
public class SqliteConfiguration {

    DataSource dataSource;

    private final SqliteProperties properties;

    public SqliteConfiguration(DataSource dataSource, SqliteProperties properties) {
        this.dataSource = dataSource;
        this.properties = properties;
    }

    @PostConstruct
    public void initializeSqlite() {
        try (Connection conn = dataSource.getConnection();
                Statement stmt = conn.createStatement()) {

            // Enable WAL mode for better concurrent access
            stmt.execute("PRAGMA journal_mode=WAL");

            // Set busy timeout to 30 seconds (30000 ms)
            // This makes SQLite wait up to 30s when encountering locks
            stmt.execute("PRAGMA busy_timeout=30000");

            // Enable foreign keys
            stmt.execute("PRAGMA foreign_keys=ON");

            // Optimize for concurrency
            stmt.execute("PRAGMA synchronous=NORMAL");

            // Use memory for temporary storage
            stmt.execute("PRAGMA temp_store=MEMORY");

        } catch (SQLException e) {
            throw new RuntimeException("Failed to initialize SQLite database", e);
        }
    }

    @Bean(initMethod = "migrate")
    public Flyway flywayForPrimaryDb() {
        FluentConfiguration config =
                Flyway.configure()
                        .dataSource(dataSource) // SQLite doesn't need username/password
                        .locations("classpath:db/migration_sqlite") // Location of migration files
                        .sqlMigrationPrefix("V") // V1, V2, etc.
                        .sqlMigrationSeparator("__") // V1__description
                        .mixed(true) // Allow mixed migrations (both versioned and repeatable)
                        .validateOnMigrate(true)
                        // scheduler flyway shares this db (own history table, baseline 0) —
                        // baseline-0 keeps boot independent of migration order
                        .baselineOnMigrate(true)
                        .baselineVersion("0")
                        .cleanDisabled(false);

        return new Flyway(config);
    }

    @Bean
    @DependsOn({"flywayForPrimaryDb"})
    public SqliteMetadataDAO sqliteMetadataDAO(
            SqliteTaskMetadataDAO taskMetadataDAO,
            SqliteWorkflowMetadataDAO workflowMetadataDAO,
            SqliteEventHandlerMetadataDAO eventHandlerMetadataDAO) {
        return new SqliteMetadataDAO(taskMetadataDAO, workflowMetadataDAO, eventHandlerMetadataDAO);
    }

    @Bean
    @DependsOn({"flywayForPrimaryDb"})
    public SqliteEventHandlerMetadataDAO sqliteEventHandlerMetadataDAO(
            @Qualifier("sqliteRetryTemplate") RetryTemplate retryTemplate,
            ObjectMapper objectMapper) {
        return new SqliteEventHandlerMetadataDAO(retryTemplate, objectMapper, dataSource);
    }

    @Bean
    @DependsOn({"flywayForPrimaryDb"})
    public SqliteWorkflowMetadataDAO sqliteWorkflowMetadataDAO(
            @Qualifier("sqliteRetryTemplate") RetryTemplate retryTemplate,
            ObjectMapper objectMapper) {
        return new SqliteWorkflowMetadataDAO(retryTemplate, objectMapper, dataSource);
    }

    @Bean
    @DependsOn({"flywayForPrimaryDb"})
    public SqliteTaskMetadataDAO sqliteTaskMetadataDAO(
            @Qualifier("sqliteRetryTemplate") RetryTemplate retryTemplate,
            ObjectMapper objectMapper) {
        return new SqliteTaskMetadataDAO(retryTemplate, objectMapper, dataSource);
    }

    @Bean
    @DependsOn({"flywayForPrimaryDb"})
    public SqliteExecutionDAO sqliteExecutionDAO(
            @Qualifier("sqliteRetryTemplate") RetryTemplate retryTemplate,
            ObjectMapper objectMapper,
            SqliteQueueDAO queueDAO) {
        return new SqliteExecutionDAO(retryTemplate, objectMapper, dataSource, queueDAO);
    }

    @Bean
    @DependsOn({"flywayForPrimaryDb"})
    public SqlitePollDataDAO sqlitePollDataDAO(
            @Qualifier("sqliteRetryTemplate") RetryTemplate retryTemplate,
            ObjectMapper objectMapper) {
        return new SqlitePollDataDAO(retryTemplate, objectMapper, dataSource);
    }

    @Bean
    @DependsOn({"flywayForPrimaryDb"})
    public SqliteQueueDAO sqliteQueueDAO(
            @Qualifier("sqliteRetryTemplate") RetryTemplate retryTemplate,
            ObjectMapper objectMapper,
            SqliteProperties properties) {
        return new SqliteQueueDAO(retryTemplate, objectMapper, dataSource, properties);
    }

    @Bean
    @DependsOn({"flywayForPrimaryDb"})
    @ConditionalOnProperty(name = "conductor.indexing.type", havingValue = "sqlite")
    public SqliteIndexDAO sqliteIndexDAO(
            @Qualifier("sqliteRetryTemplate") RetryTemplate retryTemplate,
            ObjectMapper objectMapper,
            SqliteProperties properties) {
        return new SqliteIndexDAO(retryTemplate, objectMapper, dataSource, properties);
    }

    @Bean
    @DependsOn({"flywayForPrimaryDb"})
    @ConditionalOnProperty(name = "conductor.workflow-execution-lock.type", havingValue = "sqlite")
    public Lock sqliteLockDAO(
            @Qualifier("sqliteRetryTemplate") RetryTemplate retryTemplate,
            ObjectMapper objectMapper) {
        return new LocalOnlyLock();
    }

    @Bean
    public RetryTemplate sqliteRetryTemplate(SqliteProperties properties) {
        // Ten attempts in total, so nine retries. SQLite serialises writers, so a busy database
        // needs the writer to finish rather than a quick re-run: back off from 50ms, doubling to a
        // 5s ceiling.
        return new RetryTemplate(
                RetryPolicy.builder()
                        .maxRetries(9)
                        .delay(Duration.ofMillis(50))
                        .multiplier(2.0)
                        .maxDelay(Duration.ofMillis(5000))
                        .predicate(CustomRetryPolicy::isRetryable)
                        .build());
    }

    /**
     * Durable workflow message queue, replacing the in-memory fallback when the queue is enabled,
     * so messages pushed to running workflows survive a server restart.
     */
    @Bean
    @Primary
    @DependsOn("flywayForPrimaryDb")
    @ConditionalOnProperty(name = "conductor.workflow-message-queue.enabled", havingValue = "true")
    public WorkflowMessageQueueDAO sqliteWorkflowMessageQueueDAO(
            ObjectMapper objectMapper, WorkflowMessageQueueProperties properties) {
        return new SqliteWorkflowMessageQueueDAO(dataSource, objectMapper, properties);
    }

    @Bean
    @DependsOn({"flywayForPrimaryDb"})
    @ConditionalOnProperty(name = "conductor.file-storage.enabled", havingValue = "true")
    public SqliteFileMetadataDAO sqliteFileMetadataDAO(
            @Qualifier("sqliteRetryTemplate") RetryTemplate retryTemplate,
            ObjectMapper objectMapper) {
        return new SqliteFileMetadataDAO(retryTemplate, objectMapper, dataSource);
    }

    @Bean
    @DependsOn({"flywayForPrimaryDb"})
    @ConditionalOnProperty(
            name = "conductor.integrations.ai.enabled",
            havingValue = "true",
            matchIfMissing = true)
    public SqliteSkillMetadataDAO sqliteSkillMetadataDAO(
            @Qualifier("sqliteRetryTemplate") RetryTemplate retryTemplate,
            ObjectMapper objectMapper) {
        return new SqliteSkillMetadataDAO(retryTemplate, objectMapper, dataSource);
    }

    @Bean
    @DependsOn({"flywayForPrimaryDb"})
    @ConditionalOnProperty(
            name = "conductor.integrations.ai.enabled",
            havingValue = "true",
            matchIfMissing = true)
    public SqliteSkillPackageDAO sqliteSkillPackageDAO(
            @Qualifier("sqliteRetryTemplate") RetryTemplate retryTemplate,
            ObjectMapper objectMapper) {
        return new SqliteSkillPackageDAO(retryTemplate, objectMapper, dataSource);
    }

    @Bean
    @DependsOn("flywayForPrimaryDb")
    public SchemaDAO sqliteSchemaDAO(
            @Qualifier("sqliteRetryTemplate") RetryTemplate retryTemplate,
            ObjectMapper objectMapper) {
        return new SqliteSchemaDAO(retryTemplate, objectMapper, dataSource);
    }

    /** Retries deadlocks, serialization conflicts, and SQLite's busy/locked failures. */
    public static class CustomRetryPolicy {

        // PostgreSQL error codes
        private static final String ER_LOCK_DEADLOCK = "40P01";
        private static final String ER_SERIALIZATION_FAILURE = "40001";

        // SQLite error codes
        private static final int SQLITE_BUSY = 5;
        private static final int SQLITE_LOCKED = 6;

        static boolean isRetryable(Throwable throwable) {
            return isDeadLockError(throwable) || isSqliteBusyError(throwable);
        }

        private static boolean isDeadLockError(Throwable throwable) {
            SQLException sqlException = findCauseSQLException(throwable);
            if (sqlException == null) {
                return false;
            }
            return ER_LOCK_DEADLOCK.equals(sqlException.getSQLState())
                    || ER_SERIALIZATION_FAILURE.equals(sqlException.getSQLState());
        }

        private static boolean isSqliteBusyError(Throwable throwable) {
            SQLException sqlException = findCauseSQLException(throwable);
            if (sqlException == null) {
                return false;
            }

            // Check for SQLite BUSY (5) or LOCKED (6) error codes
            int errorCode = sqlException.getErrorCode();
            if (errorCode == SQLITE_BUSY || errorCode == SQLITE_LOCKED) {
                return true;
            }

            // Also check message for SQLite busy/locked indicators
            String message = sqlException.getMessage();
            if (message != null) {
                return message.contains("SQLITE_BUSY")
                        || message.contains("database is locked")
                        || message.contains("SQLITE_LOCKED")
                        || message.contains("table is locked");
            }

            return false;
        }

        private static SQLException findCauseSQLException(Throwable throwable) {
            Throwable causeException = throwable;
            while (null != causeException && !(causeException instanceof SQLException)) {
                causeException = causeException.getCause();
            }
            return (SQLException) causeException;
        }
    }
}
