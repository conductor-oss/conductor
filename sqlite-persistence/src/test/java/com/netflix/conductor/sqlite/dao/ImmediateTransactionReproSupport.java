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
package com.netflix.conductor.sqlite.dao;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.model.WorkflowModel;

import com.zaxxer.hikari.HikariDataSource;

/**
 * Helpers for the tests of the transaction modes (see PR #1902). Everything is real: a SQLite file,
 * the Hikari pool, the DAO beans and the retry template from {@code SqliteConfiguration}.
 */
final class ImmediateTransactionReproSupport {

    /** Short, so that a wait on the write lock ends fast. The server default is longer. */
    static final int BUSY_TIMEOUT_MS = 500;

    private ImmediateTransactionReproSupport() {}

    /**
     * {@code SqliteConfiguration.initializeSqlite} sets {@code busy_timeout=30000} on one pooled
     * connection only. Give every pooled connection the same value, so that a result does not
     * depend on which connection a call gets.
     */
    static void setBusyTimeoutOnAllPooledConnections(DataSource dataSource) throws Exception {
        int size = ((HikariDataSource) dataSource).getMaximumPoolSize();
        List<Connection> all = new ArrayList<>();
        try {
            for (int i = 0; i < size; i++) {
                Connection c = dataSource.getConnection();
                all.add(c);
                try (Statement s = c.createStatement()) {
                    s.execute("PRAGMA busy_timeout=" + BUSY_TIMEOUT_MS);
                }
            }
        } finally {
            for (Connection c : all) {
                c.close();
            }
        }
    }

    /** A connection to the same database file that is not from the pool, as a second process. */
    static Connection rawConnection(DataSource dataSource, int busyTimeoutMs) throws Exception {
        Connection c = DriverManager.getConnection(((HikariDataSource) dataSource).getJdbcUrl());
        try (Statement s = c.createStatement()) {
            s.execute("PRAGMA busy_timeout=" + busyTimeoutMs);
        }
        return c;
    }

    static int count(DataSource dataSource, String sql) throws Exception {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    static WorkflowModel workflow(String name) {
        WorkflowDef def = new WorkflowDef();
        def.setName(name);
        def.setVersion(1);
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(def);
        workflow.setWorkflowId(UUID.randomUUID().toString());
        workflow.setCorrelationId("pr1902");
        workflow.setStatus(WorkflowModel.Status.RUNNING);
        workflow.setCreateTime(System.currentTimeMillis());
        return workflow;
    }

    /** The message of each cause, outermost first. */
    static String causes(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause()) {
            sb.append("\n  <- ").append(c.getClass().getSimpleName()).append(": ");
            sb.append(c.getMessage());
            if (c.getCause() == c) {
                break;
            }
        }
        return sb.toString();
    }
}
