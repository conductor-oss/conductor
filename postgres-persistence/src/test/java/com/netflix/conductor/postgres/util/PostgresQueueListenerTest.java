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
package com.netflix.conductor.postgres.util;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.*;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit4.SpringRunner;
import org.testcontainers.shaded.com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.testcontainers.shaded.com.fasterxml.jackson.databind.node.ObjectNode;

import com.netflix.conductor.common.config.TestObjectMapperConfiguration;
import com.netflix.conductor.postgres.config.PostgresConfiguration;
import com.netflix.conductor.postgres.config.PostgresProperties;

import static org.awaitility.Awaitility.await;
import static org.junit.Assert.*;

@ContextConfiguration(
        classes = {
            TestObjectMapperConfiguration.class,
            PostgresConfiguration.class,
            FlywayAutoConfiguration.class
        })
@RunWith(SpringRunner.class)
@TestPropertySource(
        properties = {
            "conductor.elasticsearch.version=0",
            "spring.flyway.clean-disabled=false",
            "conductor.database.type=postgres",
            "conductor.postgres.experimentalQueueNotify=true",
            "conductor.postgres.experimentalQueueNotifyStalePeriod=5000",
            // Own database: experimentalQueueNotify adds the migration_postgres_notify Flyway
            // location (V10.1), so this context's schema history diverges from every other
            // postgres test's. When Gradle schedules this class before a standard-config class
            // in the SAME fork JVM (one tc: container per JVM, shared database), the next
            // context's Flyway validation fails with "applied migration not resolved locally:
            // 10.1". A separate database name isolates the divergent history.
            "spring.datasource.url=jdbc:tc:postgresql:11.15-alpine:///conductor_notify"
        })
@SpringBootTest
public class PostgresQueueListenerTest {

    private PostgresQueueListener listener;

    @Qualifier("dataSource")
    @Autowired
    private DataSource dataSource;

    @Autowired private PostgresProperties properties;

    private void clearDb() {
        try (Connection conn = dataSource.getConnection()) {
            // Explicitly disable autoCommit to match HikariCP pool configuration
            conn.setAutoCommit(false);
            conn.prepareStatement("truncate table queue_message restart identity cascade")
                    .executeUpdate();
            // Commit to ensure truncation is visible across connection pool
            conn.commit();
        } catch (Exception e) {
            e.printStackTrace();
            throw new RuntimeException(e);
        }
    }

    private void sendNotification(String queueName, int queueDepth, long nextDelivery) {
        JsonNodeFactory factory = JsonNodeFactory.instance;
        ObjectNode payload = factory.objectNode();
        ObjectNode queueNode = factory.objectNode();
        queueNode.put("depth", queueDepth);
        queueNode.put("nextDelivery", nextDelivery);
        payload.put("__now__", System.currentTimeMillis());
        payload.put(queueName, queueNode);

        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(true);
            PreparedStatement stmt =
                    conn.prepareStatement("SELECT pg_notify('conductor_queue_state', ?)");
            stmt.setString(1, payload.toString());
            stmt.execute();
        } catch (Exception e) {
            e.printStackTrace();
            throw new RuntimeException(e);
        }
    }

    private void createQueueMessage(String queue_name, String message_id) {
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(true);
            PreparedStatement stmt =
                    conn.prepareStatement(
                            "INSERT INTO queue_message (deliver_on, queue_name, message_id, priority, offset_time_seconds, payload) VALUES (current_timestamp AT TIME ZONE 'UTC', ?,?,?,?,?)");
            stmt.setString(1, queue_name);
            stmt.setString(2, message_id);
            stmt.setInt(3, 0);
            stmt.setInt(4, 0);
            stmt.setString(5, "dummy-payload");
            stmt.execute();
        } catch (Exception e) {
            e.printStackTrace();
            throw new RuntimeException(e);
        }
    }

    private void popQueueMessage(String message_id) {
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(true);
            PreparedStatement stmt =
                    conn.prepareStatement(
                            "UPDATE queue_message SET popped = TRUE where message_id = ?");
            stmt.setString(1, message_id);
            stmt.execute();
        } catch (Exception e) {
            e.printStackTrace();
            throw new RuntimeException(e);
        }
    }

    private void deleteQueueMessage(String message_id) {
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(true);
            PreparedStatement stmt =
                    conn.prepareStatement("DELETE FROM queue_message where message_id = ?");
            stmt.setString(1, message_id);
            stmt.execute();
        } catch (Exception e) {
            e.printStackTrace();
            throw new RuntimeException(e);
        }
    }

    @Before
    public void before() {
        listener = new PostgresQueueListener(dataSource, properties);
        clearDb();
    }

    @Test
    public void testHasReadyMessages() {
        assertFalse(listener.hasMessagesReady("dummy-task"));
        sendNotification("dummy-task", 3, System.currentTimeMillis() - 1);
        await().atMost(500, TimeUnit.MILLISECONDS)
                .pollInterval(20, TimeUnit.MILLISECONDS)
                .until(() -> listener.hasMessagesReady("dummy-task"));
    }

    @Test
    public void testHasReadyMessagesInFuture() {
        assertFalse(listener.hasMessagesReady("dummy-task"));
        sendNotification("dummy-task", 3, System.currentTimeMillis() + 100);
        assertFalse(listener.hasMessagesReady("dummy-task"));
        await().atMost(500, TimeUnit.MILLISECONDS)
                .pollInterval(20, TimeUnit.MILLISECONDS)
                .until(() -> listener.hasMessagesReady("dummy-task"));
    }

    // LISTEN/NOTIFY delivery to the listener's connection is asynchronous: asserting the
    // cached size IMMEDIATELY after a write races notification delivery and loses under CI
    // load (observed: expected 2, was 0). Poll for the eventual value with the same
    // await(500ms) idiom the other tests in this file already use - a deadline, not a sleep.
    private void awaitSize(String queue, int expected) {
        await().atMost(2, TimeUnit.SECONDS)
                .pollInterval(20, TimeUnit.MILLISECONDS)
                .until(() -> listener.getSize(queue).get().intValue() == expected);
    }

    @Test
    public void testGetSize() {
        assertEquals(0, listener.getSize("dummy-task").get().intValue());
        sendNotification("dummy-task", 3, System.currentTimeMillis() + 100);
        awaitSize("dummy-task", 3);
    }

    @Test
    public void testTrigger() throws InterruptedException {
        assertEquals(0, listener.getSize("dummy-task").get().intValue());
        assertFalse(listener.hasMessagesReady("dummy-task"));

        createQueueMessage("dummy-task", "dummy-id1");
        createQueueMessage("dummy-task", "dummy-id2");
        awaitSize("dummy-task", 2);
        assertTrue(listener.hasMessagesReady("dummy-task"));

        popQueueMessage("dummy-id2");
        awaitSize("dummy-task", 1);
        assertTrue(listener.hasMessagesReady("dummy-task"));

        deleteQueueMessage("dummy-id2");
        awaitSize("dummy-task", 1);
        assertTrue(listener.hasMessagesReady("dummy-task"));

        deleteQueueMessage("dummy-id1");
        awaitSize("dummy-task", 0);
        assertFalse(listener.hasMessagesReady("test-task"));
    }
}
