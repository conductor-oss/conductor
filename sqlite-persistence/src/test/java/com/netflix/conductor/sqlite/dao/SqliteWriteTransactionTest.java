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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit4.SpringRunner;

import com.netflix.conductor.common.config.TestObjectMapperConfiguration;
import com.netflix.conductor.core.exception.NonTransientException;
import com.netflix.conductor.sqlite.config.SqliteConfiguration;
import com.netflix.conductor.sqlite.util.TransactionalFunction;

import tools.jackson.databind.ObjectMapper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * A transaction that reads and then writes, while another connection commits a write in between. In
 * WAL mode a deferred transaction keeps the snapshot of its first read, and its write then fails at
 * once with SQLITE_BUSY, whatever the busy timeout; the DAOs retried it after a back-off of 50 ms
 * or more. A write transaction begins IMMEDIATE instead: the other writer waits for it. No retries
 * here, so a failure shows.
 */
@ContextConfiguration(
        classes = {
            TestObjectMapperConfiguration.class,
            SqliteConfiguration.class,
            FlywayAutoConfiguration.class
        })
@RunWith(SpringRunner.class)
// Its own database file: SqliteIndexDAOTest deletes the shared one, and a pool that is already open
// then has connections to two different files.
@SpringBootTest(
        properties = {
            "spring.datasource.url=jdbc:sqlite:build/write-transaction-test.db",
            "spring.flyway.clean-disabled=false"
        })
public class SqliteWriteTransactionTest {

    @Qualifier("dataSource")
    @Autowired
    private DataSource dataSource;

    @Autowired private ObjectMapper objectMapper;

    private Transactions dao;

    /** The DAO helpers, with no retries. */
    private static final class Transactions extends SqliteBaseDAO {
        Transactions(ObjectMapper objectMapper, DataSource dataSource) {
            super(
                    new RetryTemplate(RetryPolicy.builder().maxRetries(0).build()),
                    objectMapper,
                    dataSource);
        }

        <R> R deferred(TransactionalFunction<R> function) {
            return getWithRetriedTransactions(function);
        }

        <R> R write(TransactionalFunction<R> function) {
            return getWithRetriedWriteTransactions(function);
        }
    }

    @Before
    public void before() throws Exception {
        dao = new Transactions(objectMapper, dataSource);
        sql("CREATE TABLE IF NOT EXISTS write_probe (name TEXT)");
        sql("DELETE FROM write_probe");
    }

    @After
    public void after() throws Exception {
        sql("DROP TABLE IF EXISTS write_probe");
    }

    private void sql(String statement) throws Exception {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            c.setAutoCommit(true);
            s.executeUpdate(statement);
        }
    }

    private int rows() throws Exception {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            var rs = s.executeQuery("SELECT COUNT(*) FROM write_probe");
            rs.next();
            return rs.getInt(1);
        }
    }

    /**
     * Runs a transaction that reads, lets another connection write (waiting at most 300 ms for it
     * to commit), then writes. Returns the other writer's failure, if any.
     */
    private Throwable readThenWrite(boolean write) throws Exception {
        CountDownLatch read = new CountDownLatch(1);
        CountDownLatch otherCommitted = new CountDownLatch(1);
        AtomicReference<Throwable> otherFailed = new AtomicReference<>();
        Thread other =
                new Thread(
                        () -> {
                            try {
                                read.await(5, TimeUnit.SECONDS);
                                sql("INSERT INTO write_probe VALUES ('other')");
                                otherCommitted.countDown();
                            } catch (Throwable t) {
                                otherFailed.set(t);
                            }
                        });
        other.start();
        TransactionalFunction<Void> readThenWrite =
                tx -> {
                    try (Statement s = tx.createStatement()) {
                        s.executeQuery("SELECT COUNT(*) FROM write_probe").close();
                        read.countDown();
                        otherCommitted.await(300, TimeUnit.MILLISECONDS);
                        s.executeUpdate("INSERT INTO write_probe VALUES ('mine')");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                    return null;
                };
        try {
            if (write) {
                dao.write(readThenWrite);
            } else {
                dao.deferred(readThenWrite);
            }
        } finally {
            other.join(10_000);
        }
        return otherFailed.get();
    }

    @Test
    public void aDeferredTransactionThatReadsFailsItsWriteWhenAnotherCommittedMeanwhile()
            throws Exception {
        try {
            readThenWrite(false);
            fail("the write of a deferred transaction succeeded after another commit");
        } catch (NonTransientException e) {
            assertTrue(String.valueOf(e.getMessage()), String.valueOf(e).contains("BUSY"));
        }
        assertEquals(1, rows()); // only the other writer's row
    }

    @Test
    public void aWriteTransactionThatReadsFirstHoldsOffTheOtherWriter() throws Exception {
        assertNull(readThenWrite(true));
        assertEquals(2, rows());
    }
}
