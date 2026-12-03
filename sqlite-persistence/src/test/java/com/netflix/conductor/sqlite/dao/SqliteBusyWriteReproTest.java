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
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit4.SpringRunner;

import com.netflix.conductor.common.config.TestObjectMapperConfiguration;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.sqlite.config.SqliteConfiguration;

import static com.netflix.conductor.sqlite.dao.ImmediateTransactionReproSupport.*;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

/**
 * Another connection holds the write lock for longer than the busy timeout, then releases it. A DAO
 * write ({@code createWorkflow}, which uses {@code withTransaction}) must get SQLITE_BUSY, be
 * retried by the retry template, and succeed after the release. This must stay true if {@code
 * withTransaction} begins IMMEDIATE (PR #1902), where the BEGIN itself can find the database busy.
 */
@ContextConfiguration(
        classes = {
            TestObjectMapperConfiguration.class,
            SqliteConfiguration.class,
            FlywayAutoConfiguration.class
        })
@RunWith(SpringRunner.class)
@SpringBootTest(
        properties = {
            "spring.datasource.url=jdbc:sqlite:build/pr1902-repro-busy-write.db?busy_timeout=500",
            "spring.flyway.clean-disabled=false"
        })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public class SqliteBusyWriteReproTest {

    /** Four busy timeouts. The retry template allows ten attempts. */
    private static final long HOLD_MS = 4L * BUSY_TIMEOUT_MS;

    @Autowired private SqliteExecutionDAO executionDAO;

    @Qualifier("dataSource")
    @Autowired
    private DataSource dataSource;

    @Before
    public void before() throws Exception {
        setBusyTimeoutOnAllPooledConnections(dataSource);
    }

    @Test
    public void aWriteThatFindsTheDatabaseBusyIsRetriedUntilTheOtherWriterCommits()
            throws Exception {
        AtomicReference<Throwable> holderFailure = new AtomicReference<>();
        Connection holder = rawConnection(dataSource, 5_000);
        try (Statement s = holder.createStatement()) {
            s.execute("BEGIN IMMEDIATE");
        }
        Thread release =
                new Thread(
                        () -> {
                            try (Statement s = holder.createStatement()) {
                                Thread.sleep(HOLD_MS);
                                s.execute("COMMIT");
                            } catch (Throwable t) {
                                holderFailure.set(t);
                            }
                        },
                        "write-lock-holder");
        release.start();

        WorkflowModel workflow = workflow("pr1902_busy_write");
        long start = System.currentTimeMillis();
        try {
            executionDAO.createWorkflow(workflow);
        } catch (Throwable t) {
            fail(
                    "createWorkflow failed after "
                            + (System.currentTimeMillis() - start)
                            + " ms, while another connection held the write lock for "
                            + HOLD_MS
                            + " ms (busy_timeout "
                            + BUSY_TIMEOUT_MS
                            + " ms):"
                            + causes(t));
        } finally {
            release.join(10_000);
            holder.close();
        }
        assertNull(holderFailure.get());
        assertNotNull(executionDAO.getWorkflow(workflow.getWorkflowId(), false));
    }
}
