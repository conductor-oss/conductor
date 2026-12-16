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
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
import com.netflix.conductor.common.metadata.events.EventExecution;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.sqlite.config.SqliteConfiguration;

import static com.netflix.conductor.sqlite.dao.ImmediateTransactionReproSupport.*;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@code getWorkflowsByType} and {@code getEventExecutions} only read, but they use {@code
 * withTransaction}. In WAL mode a read does not wait for a writer and a writer does not wait for a
 * read. If {@code withTransaction} begins IMMEDIATE (PR #1902), these reads take the write lock.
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
            "spring.datasource.url=jdbc:sqlite:build/pr1902-repro-read-only.db?busy_timeout=500",
            "spring.flyway.clean-disabled=false"
        })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public class SqliteReadOnlyTransactionReproTest {

    private static final long HOLD_MS = 4L * BUSY_TIMEOUT_MS;

    @Autowired private SqliteExecutionDAO executionDAO;

    @Qualifier("dataSource")
    @Autowired
    private DataSource dataSource;

    @Before
    public void before() throws Exception {
        setBusyTimeoutOnAllPooledConnections(dataSource);
    }

    private interface Read {
        int rows() throws Exception;
    }

    /** Runs the read while another connection holds the write lock for HOLD_MS. */
    private void readWhileAnotherConnectionHoldsTheWriteLock(String name, int expected, Read read)
            throws Exception {
        AtomicBoolean released = new AtomicBoolean();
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
                                released.set(true);
                                s.execute("COMMIT");
                            } catch (Throwable t) {
                                holderFailure.set(t);
                            }
                        },
                        "write-lock-holder");
        release.start();

        long start = System.currentTimeMillis();
        try {
            int rows = read.rows();
            long took = System.currentTimeMillis() - start;
            assertFalse(
                    name + " returned only after the writer released the lock: " + took + " ms",
                    released.get());
            assertEquals(expected, rows);
        } catch (AssertionError e) {
            throw e;
        } catch (Throwable t) {
            fail(
                    name
                            + " failed after "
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
    }

    @Test
    public void getWorkflowsByTypeDoesNotWaitForAWriter() throws Exception {
        String name = "pr1902_read_" + UUID.randomUUID();
        long from = System.currentTimeMillis() - 1_000;
        for (int i = 0; i < 3; i++) {
            executionDAO.createWorkflow(workflow(name));
        }
        long to = System.currentTimeMillis() + 1_000;

        readWhileAnotherConnectionHoldsTheWriteLock(
                "getWorkflowsByType",
                3,
                () -> executionDAO.getWorkflowsByType(name, from, to).size());
    }

    @Test
    public void getEventExecutionsDoesNotWaitForAWriter() throws Exception {
        String handler = "pr1902_handler_" + UUID.randomUUID();
        String messageId = UUID.randomUUID().toString();
        for (int i = 0; i < 2; i++) {
            EventExecution execution = new EventExecution(messageId + "_" + i, messageId);
            execution.setName(handler);
            execution.setEvent("pr1902_event");
            execution.setStatus(EventExecution.Status.COMPLETED);
            execution.setCreated(System.currentTimeMillis());
            assertTrue(executionDAO.addEventExecution(execution));
        }

        readWhileAnotherConnectionHoldsTheWriteLock(
                "getEventExecutions",
                2,
                () ->
                        executionDAO
                                .getEventExecutions(handler, "pr1902_event", messageId, 5)
                                .size());
    }

    /**
     * The other direction. While getWorkflowsByType runs again and again, a second connection
     * writes with no busy timeout. It is the only writer, so no write can find the database busy.
     */
    @Test
    public void getWorkflowsByTypeDoesNotBlockAWriter() throws Exception {
        String name = "pr1902_block_" + UUID.randomUUID();
        int workflows = 100;
        long from = System.currentTimeMillis() - 1_000;
        for (int i = 0; i < workflows; i++) {
            executionDAO.createWorkflow(workflow(name));
        }
        long to = System.currentTimeMillis() + 1_000;

        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS pr1902_probe (name TEXT)");
        }

        AtomicBoolean stop = new AtomicBoolean();
        AtomicInteger reads = new AtomicInteger();
        AtomicReference<Throwable> readFailure = new AtomicReference<>();
        Thread reader =
                new Thread(
                        () -> {
                            try {
                                while (!stop.get()) {
                                    List<WorkflowModel> found =
                                            executionDAO.getWorkflowsByType(name, from, to);
                                    assertEquals(workflows, found.size());
                                    reads.incrementAndGet();
                                }
                            } catch (Throwable t) {
                                readFailure.set(t);
                            }
                        },
                        "reader");
        reader.start();

        int written = 0;
        int busy = 0;
        String firstBusy = null;
        try (Connection writer = rawConnection(dataSource, 0);
                Statement s = writer.createStatement()) {
            long end = System.currentTimeMillis() + 3_000;
            while (System.currentTimeMillis() < end) {
                try {
                    s.executeUpdate("INSERT INTO pr1902_probe VALUES ('w')");
                    written++;
                } catch (SQLException e) {
                    busy++;
                    if (firstBusy == null) {
                        firstBusy = e.getMessage();
                    }
                }
                Thread.sleep(2);
            }
        } finally {
            stop.set(true);
            reader.join(30_000);
        }

        assertNull(readFailure.get());
        assertTrue("the reader did not run", reads.get() > 0);
        assertEquals(
                "writes that found the database busy during "
                        + reads.get()
                        + " calls of getWorkflowsByType ("
                        + written
                        + " writes succeeded). First error: "
                        + firstBusy,
                0,
                busy);
    }
}
