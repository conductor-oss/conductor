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

import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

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
import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskExecLog;
import com.netflix.conductor.common.run.TaskSummary;
import com.netflix.conductor.sqlite.config.SqliteConfiguration;

import static com.netflix.conductor.sqlite.dao.ImmediateTransactionReproSupport.*;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

/**
 * {@code SqliteIndexDAO.removeTask} opens {@code withTransaction} and, inside it, runs each DELETE
 * through {@code queryWithTransaction} on a second pooled connection. If {@code withTransaction}
 * begins IMMEDIATE (PR #1902), the outer connection holds the write lock and the inner DELETE
 * cannot get it.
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
            "spring.datasource.url=jdbc:sqlite:build/pr1902-repro-remove-task.db?busy_timeout=500",
            "conductor.app.asyncIndexingEnabled=false",
            "conductor.elasticsearch.version=0",
            "conductor.indexing.type=sqlite",
            "conductor.db.type=sqlite",
            "spring.flyway.clean-disabled=false"
        })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public class SqliteRemoveTaskIndexReproTest {

    private static final long LIMIT_MS = 10_000;

    @Autowired private SqliteIndexDAO indexDAO;

    @Qualifier("dataSource")
    @Autowired
    private DataSource dataSource;

    @Before
    public void before() throws Exception {
        setBusyTimeoutOnAllPooledConnections(dataSource);
    }

    @Test
    public void removeTaskDeletesTheTaskIndexAndItsLogs() throws Exception {
        String taskId = UUID.randomUUID().toString();

        TaskSummary summary = new TaskSummary();
        summary.setTaskId(taskId);
        summary.setTaskType("task-type1");
        summary.setTaskDefName("task-def-name1");
        summary.setStatus(Task.Status.COMPLETED);
        summary.setStartTime("2023-02-07T09:41:45Z");
        summary.setUpdateTime("2023-02-07T09:42:45Z");
        summary.setWorkflowType("workflow-type");
        indexDAO.indexTask(summary);

        TaskExecLog log1 = new TaskExecLog("Log 1");
        log1.setTaskId(taskId);
        log1.setCreatedTime(1675845986000L);
        TaskExecLog log2 = new TaskExecLog("Log 2");
        log2.setTaskId(taskId);
        log2.setCreatedTime(1675845987000L);
        indexDAO.addTaskExecutionLogs(List.of(log1, log2));

        String indexRows = "SELECT COUNT(*) FROM task_index WHERE task_id = '" + taskId + "'";
        String logRows =
                "SELECT COUNT(*) FROM task_execution_logs WHERE task_id = '" + taskId + "'";
        assertEquals(1, count(dataSource, indexRows));
        assertEquals(2, count(dataSource, logRows));

        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread remover =
                new Thread(
                        () -> {
                            try {
                                indexDAO.removeTask(UUID.randomUUID().toString(), taskId);
                            } catch (Throwable t) {
                                failure.set(t);
                            }
                        },
                        "remove-task");
        long start = System.currentTimeMillis();
        remover.start();
        remover.join(LIMIT_MS);

        if (remover.isAlive()) {
            String stack =
                    Arrays.stream(remover.getStackTrace())
                            .limit(40)
                            .map(e -> "\n    at " + e)
                            .collect(Collectors.joining());
            remover.interrupt();
            fail(
                    "removeTask did not return in "
                            + LIMIT_MS
                            + " ms (busy_timeout "
                            + BUSY_TIMEOUT_MS
                            + " ms). Rows left: task_index="
                            + count(dataSource, indexRows)
                            + ", task_execution_logs="
                            + count(dataSource, logRows)
                            + ". It is here:"
                            + stack);
        }
        Throwable t = failure.get();
        assertNull(
                "removeTask failed after "
                        + (System.currentTimeMillis() - start)
                        + " ms:"
                        + (t == null ? "" : causes(t)),
                t);
        assertEquals("task index row", 0, count(dataSource, indexRows));
        assertEquals("task log rows", 0, count(dataSource, logRows));
    }
}
