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
package com.netflix.conductor.postgres.dao;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAccessor;
import java.util.*;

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

import com.netflix.conductor.common.config.TestObjectMapperConfiguration;
import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskExecLog;
import com.netflix.conductor.common.run.SearchResult;
import com.netflix.conductor.common.run.TaskSummary;
import com.netflix.conductor.common.run.Workflow;
import com.netflix.conductor.common.run.WorkflowSummary;
import com.netflix.conductor.postgres.config.PostgresConfiguration;
import com.netflix.conductor.postgres.util.Query;

import tools.jackson.databind.ObjectMapper;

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
            "conductor.app.asyncIndexingEnabled=false",
            "conductor.elasticsearch.version=0",
            "conductor.indexing.type=postgres"
        })
@SpringBootTest
public class PostgresIndexDAOTest {

    @Autowired private PostgresIndexDAO indexDAO;

    @Autowired private ObjectMapper objectMapper;

    @Qualifier("dataSource")
    @Autowired
    private DataSource dataSource;

    @Before
    public void before() {
        // Tests share a single database instance; each test scopes its own queries.
    }

    private WorkflowSummary getMockWorkflowSummary(String id) {
        WorkflowSummary wfs = new WorkflowSummary();
        wfs.setWorkflowId(id);
        wfs.setCorrelationId("correlation-id");
        wfs.setWorkflowType("workflow-type");
        wfs.setStartTime("2023-02-07T08:42:45Z");
        wfs.setUpdateTime("2023-02-07T08:43:45Z");
        wfs.setStatus(Workflow.WorkflowStatus.COMPLETED);
        return wfs;
    }

    private TaskSummary getMockTaskSummary(String taskId) {
        TaskSummary ts = new TaskSummary();
        ts.setTaskId(taskId);
        ts.setTaskType("task-type");
        ts.setTaskDefName("task-def-name");
        ts.setStatus(Task.Status.COMPLETED);
        ts.setStartTime("2023-02-07T09:41:45Z");
        ts.setUpdateTime("2023-02-07T09:42:45Z");
        ts.setWorkflowType("workflow-type");
        return ts;
    }

    private TaskExecLog getMockTaskExecutionLog(String taskId, long createdTime, String log) {
        TaskExecLog tse = new TaskExecLog();
        tse.setTaskId(taskId);
        tse.setLog(log);
        tse.setCreatedTime(createdTime);
        return tse;
    }

    private void compareWorkflowSummary(WorkflowSummary wfs) throws SQLException {
        List<Map<String, Object>> result =
                queryDb(
                        String.format(
                                "SELECT * FROM workflow_index WHERE workflow_id = '%s'",
                                wfs.getWorkflowId()));
        assertEquals("Wrong number of rows returned", 1, result.size());
        assertEquals(
                "Workflow id does not match",
                wfs.getWorkflowId(),
                result.get(0).get("workflow_id"));
        assertEquals(
                "Correlation id does not match",
                wfs.getCorrelationId(),
                result.get(0).get("correlation_id"));
        assertEquals(
                "Workflow type does not match",
                wfs.getWorkflowType(),
                result.get(0).get("workflow_type"));
        TemporalAccessor ta = DateTimeFormatter.ISO_INSTANT.parse(wfs.getStartTime());
        Timestamp startTime = Timestamp.from(Instant.from(ta));
        assertEquals("Start time does not match", startTime, result.get(0).get("start_time"));
        assertEquals(
                "Status does not match", wfs.getStatus().toString(), result.get(0).get("status"));
    }

    private List<Map<String, Object>> queryDb(String query) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            try (Query q = new Query(objectMapper, c, query)) {
                return q.executeAndFetchMap();
            }
        }
    }

    private void compareTaskSummary(TaskSummary ts) throws SQLException {
        List<Map<String, Object>> result =
                queryDb(
                        String.format(
                                "SELECT * FROM task_index WHERE task_id = '%s'", ts.getTaskId()));
        assertEquals("Wrong number of rows returned", 1, result.size());
        assertEquals("Task id does not match", ts.getTaskId(), result.get(0).get("task_id"));
        assertEquals("Task type does not match", ts.getTaskType(), result.get(0).get("task_type"));
        assertEquals(
                "Task def name does not match",
                ts.getTaskDefName(),
                result.get(0).get("task_def_name"));
        TemporalAccessor startTa = DateTimeFormatter.ISO_INSTANT.parse(ts.getStartTime());
        Timestamp startTime = Timestamp.from(Instant.from(startTa));
        assertEquals("Start time does not match", startTime, result.get(0).get("start_time"));
        TemporalAccessor updateTa = DateTimeFormatter.ISO_INSTANT.parse(ts.getUpdateTime());
        Timestamp updateTime = Timestamp.from(Instant.from(updateTa));
        assertEquals("Update time does not match", updateTime, result.get(0).get("update_time"));
        assertEquals(
                "Status does not match", ts.getStatus().toString(), result.get(0).get("status"));
        assertEquals(
                "Workflow type does not match",
                ts.getWorkflowType().toString(),
                result.get(0).get("workflow_type"));
    }

    @Test
    public void testIndexWorkflowStoresEndTimeOnceItIsSet() throws SQLException {
        WorkflowSummary wfs = getMockWorkflowSummary("workflow-id-end-time");

        // Still running: no end time on the summary, so the column holds the epoch sentinel
        // rather than NULL, which is what keeps endTime ordering the same on Postgres and SQLite.
        indexDAO.indexWorkflow(wfs);
        assertEquals(
                "Unfinished workflow should store the epoch",
                Timestamp.from(Instant.EPOCH),
                queryEndTime("workflow_index", "workflow_id", "workflow-id-end-time"));

        // Terminal: the end time must reach the column through the ON CONFLICT update path too,
        // since the row already exists by the time the workflow finishes.
        wfs.setEndTime("2023-02-07T08:44:45Z");
        wfs.setUpdateTime("2023-02-07T08:44:45Z");
        indexDAO.indexWorkflow(wfs);
        assertEquals(
                "End time does not match",
                Timestamp.from(Instant.from(DateTimeFormatter.ISO_INSTANT.parse(wfs.getEndTime()))),
                queryEndTime("workflow_index", "workflow_id", "workflow-id-end-time"));
    }

    @Test
    public void testIndexTaskStoresEndTime() throws SQLException {
        TaskSummary ts = getMockTaskSummary("task-id-end-time");
        ts.setEndTime("2023-02-07T09:43:45Z");

        indexDAO.indexTask(ts);

        assertEquals(
                "End time does not match",
                Timestamp.from(Instant.from(DateTimeFormatter.ISO_INSTANT.parse(ts.getEndTime()))),
                queryEndTime("task_index", "task_id", "task-id-end-time"));
    }

    private Object queryEndTime(String table, String idColumn, String id) throws SQLException {
        List<Map<String, Object>> result =
                queryDb(
                        String.format(
                                "SELECT end_time FROM %s WHERE %s = '%s'", table, idColumn, id));
        assertEquals("Wrong number of rows returned", 1, result.size());
        return result.get(0).get("end_time");
    }

    @Test
    public void testIndexNewWorkflow() throws SQLException {
        WorkflowSummary wfs = getMockWorkflowSummary("workflow-id-new");

        indexDAO.indexWorkflow(wfs);

        compareWorkflowSummary(wfs);
    }

    @Test
    public void testIndexWorkflowWithLongestCorrelationIdTheStoreAccepts() throws SQLException {
        // workflow.correlation_id is varchar(255); the index row must accept the same value.
        WorkflowSummary wfs = getMockWorkflowSummary("workflow-id-long-correlation-id");
        wfs.setCorrelationId("c".repeat(255));

        indexDAO.indexWorkflow(wfs);

        compareWorkflowSummary(wfs);
    }

    @Test
    public void testIndexExistingWorkflow() throws SQLException {
        WorkflowSummary wfs = getMockWorkflowSummary("workflow-id-existing");

        indexDAO.indexWorkflow(wfs);

        compareWorkflowSummary(wfs);

        wfs.setStatus(Workflow.WorkflowStatus.FAILED);
        wfs.setUpdateTime("2023-02-07T08:44:45Z");

        indexDAO.indexWorkflow(wfs);

        compareWorkflowSummary(wfs);
    }

    @Test
    public void testWhenWorkflowIsIndexedOutOfOrderOnlyLatestIsIndexed() throws SQLException {
        WorkflowSummary firstWorkflowUpdate =
                getMockWorkflowSummary("workflow-id-existing-no-index");
        firstWorkflowUpdate.setUpdateTime("2023-02-07T08:42:45Z");

        WorkflowSummary secondWorkflowUpdateSummary =
                getMockWorkflowSummary("workflow-id-existing-no-index");
        secondWorkflowUpdateSummary.setUpdateTime("2023-02-07T08:43:45Z");
        secondWorkflowUpdateSummary.setStatus(Workflow.WorkflowStatus.FAILED);

        indexDAO.indexWorkflow(secondWorkflowUpdateSummary);

        compareWorkflowSummary(secondWorkflowUpdateSummary);

        indexDAO.indexWorkflow(firstWorkflowUpdate);

        compareWorkflowSummary(secondWorkflowUpdateSummary);
    }

    @Test
    public void testWhenWorkflowUpdatesHaveTheSameUpdateTimeTheLastIsIndexed() throws SQLException {
        WorkflowSummary firstWorkflowUpdate =
                getMockWorkflowSummary("workflow-id-existing-same-time-index");
        firstWorkflowUpdate.setUpdateTime("2023-02-07T08:42:45Z");

        WorkflowSummary secondWorkflowUpdateSummary =
                getMockWorkflowSummary("workflow-id-existing-same-time-index");
        secondWorkflowUpdateSummary.setUpdateTime("2023-02-07T08:42:45Z");
        secondWorkflowUpdateSummary.setStatus(Workflow.WorkflowStatus.FAILED);

        indexDAO.indexWorkflow(firstWorkflowUpdate);

        compareWorkflowSummary(firstWorkflowUpdate);

        indexDAO.indexWorkflow(secondWorkflowUpdateSummary);

        compareWorkflowSummary(secondWorkflowUpdateSummary);
    }

    @Test
    public void testIndexNewTask() throws SQLException {
        TaskSummary ts = getMockTaskSummary("task-id-new");

        indexDAO.indexTask(ts);

        compareTaskSummary(ts);
    }

    @Test
    public void testIndexExistingTask() throws SQLException {
        TaskSummary ts = getMockTaskSummary("task-id-existing");

        indexDAO.indexTask(ts);

        compareTaskSummary(ts);

        ts.setUpdateTime("2023-02-07T09:43:45Z");
        ts.setStatus(Task.Status.FAILED);

        indexDAO.indexTask(ts);

        compareTaskSummary(ts);
    }

    @Test
    public void testWhenTaskIsIndexedOutOfOrderOnlyLatestIsIndexed() throws SQLException {
        TaskSummary firstTaskState = getMockTaskSummary("task-id-exiting-no-update");
        firstTaskState.setUpdateTime("2023-02-07T09:41:45Z");
        firstTaskState.setStatus(Task.Status.FAILED);

        TaskSummary secondTaskState = getMockTaskSummary("task-id-exiting-no-update");
        secondTaskState.setUpdateTime("2023-02-07T09:42:45Z");

        indexDAO.indexTask(secondTaskState);

        compareTaskSummary(secondTaskState);

        indexDAO.indexTask(firstTaskState);

        compareTaskSummary(secondTaskState);
    }

    @Test
    public void testWhenTaskUpdatesHaveTheSameUpdateTimeTheLastIsIndexed() throws SQLException {
        TaskSummary firstTaskState = getMockTaskSummary("task-id-exiting-same-time-update");
        firstTaskState.setUpdateTime("2023-02-07T09:42:45Z");
        firstTaskState.setStatus(Task.Status.FAILED);

        TaskSummary secondTaskState = getMockTaskSummary("task-id-exiting-same-time-update");
        secondTaskState.setUpdateTime("2023-02-07T09:42:45Z");

        indexDAO.indexTask(firstTaskState);

        compareTaskSummary(firstTaskState);

        indexDAO.indexTask(secondTaskState);

        compareTaskSummary(secondTaskState);
    }

    @Test
    public void testAddTaskExecutionLogs() throws SQLException {
        List<TaskExecLog> logs = new ArrayList<>();
        String taskId = UUID.randomUUID().toString();
        logs.add(getMockTaskExecutionLog(taskId, 1675845986000L, "Log 1"));
        logs.add(getMockTaskExecutionLog(taskId, 1675845987000L, "Log 2"));

        indexDAO.addTaskExecutionLogs(logs);

        List<Map<String, Object>> records =
                queryDb("SELECT * FROM task_execution_logs ORDER BY created_time ASC");
        assertEquals("Wrong number of logs returned", 2, records.size());
        assertEquals(logs.get(0).getLog(), records.get(0).get("log"));
        assertEquals(new Date(1675845986000L), records.get(0).get("created_time"));
        assertEquals(logs.get(1).getLog(), records.get(1).get("log"));
        assertEquals(new Date(1675845987000L), records.get(1).get("created_time"));
    }

    @Test
    public void testSearchWorkflowSummary() {
        WorkflowSummary wfs = getMockWorkflowSummary("workflow-id");

        indexDAO.indexWorkflow(wfs);

        String query = String.format("workflowId=\"%s\"", wfs.getWorkflowId());
        SearchResult<WorkflowSummary> results =
                indexDAO.searchWorkflowSummary(query, "*", 0, 15, new ArrayList());
        assertEquals("No results returned", 1, results.getResults().size());
        assertEquals(
                "Wrong workflow returned",
                wfs.getWorkflowId(),
                results.getResults().get(0).getWorkflowId());
    }

    @Test
    public void testSearchWorkflowSummaryWithSingleQuotes() {
        WorkflowSummary wfs = getMockWorkflowSummary("workflow-id-single-quote");

        indexDAO.indexWorkflow(wfs);

        String query = String.format("workflowId='%s'", wfs.getWorkflowId());
        SearchResult<WorkflowSummary> results =
                indexDAO.searchWorkflowSummary(query, "*", 0, 15, new ArrayList<>());
        assertEquals("No results returned", 1, results.getResults().size());
        assertEquals(
                "Wrong workflow returned",
                wfs.getWorkflowId(),
                results.getResults().get(0).getWorkflowId());

        indexDAO.removeWorkflow(wfs.getWorkflowId());
    }

    @Test
    public void testSearchWorkflowSummaryWithSingleQuotedMultiCondition() {
        WorkflowSummary wfs = getMockWorkflowSummary("workflow-id-multi-cond");
        wfs.setCorrelationId("test-correlation-id");

        indexDAO.indexWorkflow(wfs);

        String query =
                String.format(
                        "correlationId='%s' AND workflowType='%s'",
                        wfs.getCorrelationId(), wfs.getWorkflowType());
        SearchResult<WorkflowSummary> results =
                indexDAO.searchWorkflowSummary(query, "*", 0, 15, new ArrayList<>());
        assertEquals("No results returned", 1, results.getResults().size());
        assertEquals(
                "Wrong workflow returned",
                wfs.getWorkflowId(),
                results.getResults().get(0).getWorkflowId());

        indexDAO.removeWorkflow(wfs.getWorkflowId());
    }

    @Test
    public void testSearchWorkflowSummaryByClassifier() {
        String correlationId = "classifier-search-correlation-id";

        WorkflowSummary agentWfs = getMockWorkflowSummary("workflow-id-classifier-agent");
        agentWfs.setCorrelationId(correlationId);
        agentWfs.setClassifier("agent");
        indexDAO.indexWorkflow(agentWfs);

        WorkflowSummary plainWfs = getMockWorkflowSummary("workflow-id-classifier-plain");
        plainWfs.setCorrelationId(correlationId);
        plainWfs.setClassifier("workflow");
        indexDAO.indexWorkflow(plainWfs);

        // Simulates a row indexed before the classifier column existed (NULL classifier).
        WorkflowSummary legacyWfs = getMockWorkflowSummary("workflow-id-classifier-legacy");
        legacyWfs.setCorrelationId(correlationId);
        indexDAO.indexWorkflow(legacyWfs);

        String agentQuery =
                String.format("correlationId='%s' AND classifier='agent'", correlationId);
        SearchResult<WorkflowSummary> agentResults =
                indexDAO.searchWorkflowSummary(agentQuery, "*", 0, 15, new ArrayList<>());
        assertEquals("Wrong number of agent results", 1, agentResults.getResults().size());
        assertEquals(
                "Wrong workflow returned",
                agentWfs.getWorkflowId(),
                agentResults.getResults().get(0).getWorkflowId());

        // The untagged token must match both explicitly tagged plain workflows and legacy
        // NULL rows.
        String workflowQuery =
                String.format("correlationId='%s' AND classifier='workflow'", correlationId);
        SearchResult<WorkflowSummary> workflowResults =
                indexDAO.searchWorkflowSummary(workflowQuery, "*", 0, 15, new ArrayList<>());
        assertEquals("Wrong number of untagged results", 2, workflowResults.getResults().size());

        String inQuery =
                String.format("correlationId='%s' AND classifier IN (agent,other)", correlationId);
        SearchResult<WorkflowSummary> inResults =
                indexDAO.searchWorkflowSummary(inQuery, "*", 0, 15, new ArrayList<>());
        assertEquals("Wrong number of IN clause results", 1, inResults.getResults().size());

        indexDAO.removeWorkflow(agentWfs.getWorkflowId());
        indexDAO.removeWorkflow(plainWfs.getWorkflowId());
        indexDAO.removeWorkflow(legacyWfs.getWorkflowId());
    }

    @Test
    public void testFullTextSearchWorkflowSummary() {
        WorkflowSummary wfs = getMockWorkflowSummary("workflow-id");

        indexDAO.indexWorkflow(wfs);

        String freeText = "notworkflow-id";
        SearchResult<WorkflowSummary> results =
                indexDAO.searchWorkflowSummary("", freeText, 0, 15, new ArrayList());
        assertEquals("Wrong number of results returned", 0, results.getResults().size());

        freeText = "workflow-id";
        results = indexDAO.searchWorkflowSummary("", freeText, 0, 15, new ArrayList());
        assertEquals("No results returned", 1, results.getResults().size());
        assertEquals(
                "Wrong workflow returned",
                wfs.getWorkflowId(),
                results.getResults().get(0).getWorkflowId());
    }

    @Test
    public void testJsonSearchWorkflowSummary() {
        WorkflowSummary wfs = getMockWorkflowSummary("workflow-id-summary");
        wfs.setVersion(3);

        indexDAO.indexWorkflow(wfs);

        String freeText = "{\"correlationId\":\"not-the-id\"}";
        SearchResult<WorkflowSummary> results =
                indexDAO.searchWorkflowSummary("", freeText, 0, 15, new ArrayList());
        assertEquals("Wrong number of results returned", 0, results.getResults().size());

        freeText = "{\"correlationId\":\"correlation-id\", \"version\":3}";
        results = indexDAO.searchWorkflowSummary("", freeText, 0, 15, new ArrayList());
        assertEquals("No results returned", 1, results.getResults().size());
        assertEquals(
                "Wrong workflow returned",
                wfs.getWorkflowId(),
                results.getResults().get(0).getWorkflowId());
    }

    @Test
    public void testSearchWorkflowSummaryPagination() {
        for (int i = 0; i < 5; i++) {
            WorkflowSummary wfs = getMockWorkflowSummary("workflow-id-pagination-" + i);
            indexDAO.indexWorkflow(wfs);
        }

        List<String> orderBy = Arrays.asList(new String[] {"workflowId:DESC"});
        SearchResult<WorkflowSummary> results =
                indexDAO.searchWorkflowSummary("", "workflow-id-pagination*", 0, 2, orderBy);
        assertEquals("Wrong totalHits returned", 5, results.getTotalHits());
        assertEquals("Wrong number of results returned", 2, results.getResults().size());
        assertEquals(
                "Results returned in wrong order",
                "workflow-id-pagination-4",
                results.getResults().get(0).getWorkflowId());
        assertEquals(
                "Results returned in wrong order",
                "workflow-id-pagination-3",
                results.getResults().get(1).getWorkflowId());
        results = indexDAO.searchWorkflowSummary("", "workflow-id-pagination*", 2, 2, orderBy);
        assertEquals("Wrong totalHits returned", 5, results.getTotalHits());
        assertEquals("Wrong number of results returned", 2, results.getResults().size());
        assertEquals(
                "Results returned in wrong order",
                "workflow-id-pagination-2",
                results.getResults().get(0).getWorkflowId());
        assertEquals(
                "Results returned in wrong order",
                "workflow-id-pagination-1",
                results.getResults().get(1).getWorkflowId());
        results = indexDAO.searchWorkflowSummary("", "workflow-id-pagination*", 4, 2, orderBy);
        assertEquals("Wrong totalHits returned", 5, results.getTotalHits());
        assertEquals("Wrong number of results returned", 1, results.getResults().size());
        assertEquals(
                "Results returned in wrong order",
                "workflow-id-pagination-0",
                results.getResults().get(0).getWorkflowId());
    }

    @Test
    public void testSearchTaskSummary() {
        TaskSummary ts = getMockTaskSummary("task-id");

        indexDAO.indexTask(ts);

        String query = String.format("taskId=\"%s\"", ts.getTaskId());
        SearchResult<TaskSummary> results =
                indexDAO.searchTaskSummary(query, "*", 0, 15, new ArrayList());
        assertEquals("No results returned", 1, results.getResults().size());
        assertEquals(
                "Wrong task returned", ts.getTaskId(), results.getResults().get(0).getTaskId());
    }

    @Test
    public void testSearchTaskSummaryPagination() {
        for (int i = 0; i < 5; i++) {
            TaskSummary ts = getMockTaskSummary("task-id-pagination-" + i);
            indexDAO.indexTask(ts);
        }

        List<String> orderBy = Arrays.asList(new String[] {"taskId:DESC"});
        SearchResult<TaskSummary> results =
                indexDAO.searchTaskSummary("", "task-id-pagination*", 0, 2, orderBy);
        assertEquals("Wrong totalHits returned", 5, results.getTotalHits());
        assertEquals("Wrong number of results returned", 2, results.getResults().size());
        assertEquals(
                "Results returned in wrong order",
                "task-id-pagination-4",
                results.getResults().get(0).getTaskId());
        assertEquals(
                "Results returned in wrong order",
                "task-id-pagination-3",
                results.getResults().get(1).getTaskId());
        results = indexDAO.searchTaskSummary("", "task-id-pagination*", 2, 2, orderBy);
        assertEquals("Wrong totalHits returned", 5, results.getTotalHits());
        assertEquals("Wrong number of results returned", 2, results.getResults().size());
        assertEquals(
                "Results returned in wrong order",
                "task-id-pagination-2",
                results.getResults().get(0).getTaskId());
        assertEquals(
                "Results returned in wrong order",
                "task-id-pagination-1",
                results.getResults().get(1).getTaskId());
        results = indexDAO.searchTaskSummary("", "task-id-pagination*", 4, 2, orderBy);
        assertEquals("Wrong totalHits returned", 5, results.getTotalHits());
        assertEquals("Wrong number of results returned", 1, results.getResults().size());
        assertEquals(
                "Results returned in wrong order",
                "task-id-pagination-0",
                results.getResults().get(0).getTaskId());
    }

    @Test
    public void testGetTaskExecutionLogs() throws SQLException {
        List<TaskExecLog> logs = new ArrayList<>();
        String taskId = UUID.randomUUID().toString();
        logs.add(getMockTaskExecutionLog(taskId, new Date(1675845986000L).getTime(), "Log 1"));
        logs.add(getMockTaskExecutionLog(taskId, new Date(1675845987000L).getTime(), "Log 2"));

        indexDAO.addTaskExecutionLogs(logs);

        List<TaskExecLog> records = indexDAO.getTaskExecutionLogs(logs.get(0).getTaskId());
        assertEquals("Wrong number of logs returned", 2, records.size());
        assertEquals(logs.get(0).getLog(), records.get(0).getLog());
        assertEquals(logs.get(0).getCreatedTime(), 1675845986000L);
        assertEquals(logs.get(1).getLog(), records.get(1).getLog());
        assertEquals(logs.get(1).getCreatedTime(), 1675845987000L);
    }

    @Test
    public void testRemoveWorkflow() throws SQLException {
        String workflowId = UUID.randomUUID().toString();
        WorkflowSummary wfs = getMockWorkflowSummary(workflowId);
        indexDAO.indexWorkflow(wfs);

        List<Map<String, Object>> workflow_records =
                queryDb("SELECT * FROM workflow_index WHERE workflow_id = '" + workflowId + "'");
        assertEquals("Workflow index record was not created", 1, workflow_records.size());

        indexDAO.removeWorkflow(workflowId);

        workflow_records =
                queryDb("SELECT * FROM workflow_index WHERE workflow_id = '" + workflowId + "'");
        assertEquals("Workflow index record was not deleted", 0, workflow_records.size());
    }

    @Test
    public void testRemoveTask() throws SQLException {
        String workflowId = UUID.randomUUID().toString();

        String taskId = UUID.randomUUID().toString();
        TaskSummary ts = getMockTaskSummary(taskId);
        indexDAO.indexTask(ts);

        List<TaskExecLog> logs = new ArrayList<>();
        logs.add(getMockTaskExecutionLog(taskId, new Date(1675845986000L).getTime(), "Log 1"));
        logs.add(getMockTaskExecutionLog(taskId, new Date(1675845987000L).getTime(), "Log 2"));
        indexDAO.addTaskExecutionLogs(logs);

        List<Map<String, Object>> task_records =
                queryDb("SELECT * FROM task_index WHERE task_id = '" + taskId + "'");
        assertEquals("Task index record was not created", 1, task_records.size());

        List<Map<String, Object>> log_records =
                queryDb("SELECT * FROM task_execution_logs WHERE task_id = '" + taskId + "'");
        assertEquals("Task execution logs were not created", 2, log_records.size());

        indexDAO.removeTask(workflowId, taskId);

        task_records = queryDb("SELECT * FROM task_index WHERE task_id = '" + taskId + "'");
        assertEquals("Task index record was not deleted", 0, task_records.size());

        log_records = queryDb("SELECT * FROM task_execution_logs WHERE task_id = '" + taskId + "'");
        assertEquals("Task execution logs were not deleted", 0, log_records.size());
    }

    private WorkflowSummary getMockWorkflowSummary(String id, String parentWorkflowId) {
        WorkflowSummary wfs = getMockWorkflowSummary(id);
        wfs.setParentWorkflowId(parentWorkflowId);
        return wfs;
    }

    @Test
    public void testWildcardSearchWorkflowSummaryByType() {
        WorkflowSummary wfs1 = getMockWorkflowSummary("wf-wildcard-1");
        wfs1.setWorkflowType("wc_order_proc_v1");
        indexDAO.indexWorkflow(wfs1);

        WorkflowSummary wfs2 = getMockWorkflowSummary("wf-wildcard-2");
        wfs2.setWorkflowType("wc_order_proc_v2");
        indexDAO.indexWorkflow(wfs2);

        WorkflowSummary wfs3 = getMockWorkflowSummary("wf-wildcard-3");
        wfs3.setWorkflowType("wc_payment_proc_v1");
        indexDAO.indexWorkflow(wfs3);

        // Prefix wildcard: should match wfs1 and wfs2
        String query = "workflowType=wc_order_proc*";
        SearchResult<WorkflowSummary> results =
                indexDAO.searchWorkflowSummary(query, "*", 0, 15, new ArrayList<>());
        assertEquals("Should find 2 wc_order_proc workflows", 2, results.getResults().size());

        // Contains wildcard: should match all 3
        query = "workflowType=wc_*_proc*";
        results = indexDAO.searchWorkflowSummary(query, "*", 0, 15, new ArrayList<>());
        assertEquals("Should find 3 processing workflows", 3, results.getResults().size());
    }

    @Test
    public void testWildcardSearchNoMatches() {
        WorkflowSummary wfs = getMockWorkflowSummary("wf-wildcard-nomatch");
        wfs.setWorkflowType("nomatch_order_type_v1");
        indexDAO.indexWorkflow(wfs);

        String query = "workflowType=nomatch_zzz*";
        SearchResult<WorkflowSummary> results =
                indexDAO.searchWorkflowSummary(query, "*", 0, 15, new ArrayList<>());
        assertEquals("Should find 0 workflows", 0, results.getResults().size());
    }

    @Test
    public void testSearchExcludeSubWorkflows() {
        WorkflowSummary topLevel1 = getMockWorkflowSummary("wf-top-1", "");
        topLevel1.setWorkflowType("subwf_test_type");
        indexDAO.indexWorkflow(topLevel1);

        WorkflowSummary topLevel2 = getMockWorkflowSummary("wf-top-2", "");
        topLevel2.setWorkflowType("subwf_test_type");
        indexDAO.indexWorkflow(topLevel2);

        WorkflowSummary subWf1 = getMockWorkflowSummary("wf-sub-1", "wf-top-1");
        subWf1.setWorkflowType("subwf_test_type");
        indexDAO.indexWorkflow(subWf1);

        WorkflowSummary subWf2 = getMockWorkflowSummary("wf-sub-2", "wf-top-1");
        subWf2.setWorkflowType("subwf_test_type");
        indexDAO.indexWorkflow(subWf2);

        // Search for top-level only, scoped to our unique type
        String query = "parentWorkflowId=\"\" AND workflowType=subwf_test_type";
        SearchResult<WorkflowSummary> results =
                indexDAO.searchWorkflowSummary(query, "*", 0, 15, new ArrayList<>());
        assertEquals("Should find only 2 top-level workflows", 2, results.getResults().size());
    }

    @Test
    public void testSearchSubWorkflowsOfParent() {
        WorkflowSummary topLevel = getMockWorkflowSummary("wf-parent-1", "");
        indexDAO.indexWorkflow(topLevel);

        WorkflowSummary subWf1 = getMockWorkflowSummary("wf-child-1", "wf-parent-1");
        indexDAO.indexWorkflow(subWf1);

        WorkflowSummary subWf2 = getMockWorkflowSummary("wf-child-2", "wf-parent-1");
        indexDAO.indexWorkflow(subWf2);

        WorkflowSummary subWf3 = getMockWorkflowSummary("wf-child-3", "wf-parent-other");
        indexDAO.indexWorkflow(subWf3);

        String query = "parentWorkflowId=\"wf-parent-1\"";
        SearchResult<WorkflowSummary> results =
                indexDAO.searchWorkflowSummary(query, "*", 0, 15, new ArrayList<>());
        assertEquals("Should find 2 child workflows", 2, results.getResults().size());
    }

    @Test
    public void testSearchSubWorkflowsWrongParentReturnsEmpty() {
        WorkflowSummary subWf1 = getMockWorkflowSummary("wf-orphan-1", "wf-parent-1");
        indexDAO.indexWorkflow(subWf1);

        String query = "parentWorkflowId=\"wf-nonexistent-parent\"";
        SearchResult<WorkflowSummary> results =
                indexDAO.searchWorkflowSummary(query, "*", 0, 15, new ArrayList<>());
        assertEquals(
                "Should find 0 workflows for nonexistent parent", 0, results.getResults().size());
    }

    @Test
    public void testWildcardWithParentWorkflowIdFilter() {
        WorkflowSummary topOrder = getMockWorkflowSummary("wf-combined-1", "");
        topOrder.setWorkflowType("cmb_order_v1");
        indexDAO.indexWorkflow(topOrder);

        WorkflowSummary topPayment = getMockWorkflowSummary("wf-combined-2", "");
        topPayment.setWorkflowType("cmb_payment_v1");
        indexDAO.indexWorkflow(topPayment);

        WorkflowSummary subOrder = getMockWorkflowSummary("wf-combined-3", "wf-combined-1");
        subOrder.setWorkflowType("cmb_order_v1");
        indexDAO.indexWorkflow(subOrder);

        // Only top-level order workflows
        String query = "parentWorkflowId=\"\" AND workflowType=cmb_order*";
        SearchResult<WorkflowSummary> results =
                indexDAO.searchWorkflowSummary(query, "*", 0, 15, new ArrayList<>());
        assertEquals("Should find 1 top-level order workflow", 1, results.getResults().size());
        assertEquals("wf-combined-1", results.getResults().get(0).getWorkflowId());
    }

    /**
     * A serialized payload with 100k distinct numeric lexemes. Its tsvector is larger than the
     * Postgres limit of 1048575 bytes, so indexing it under the pre-V23 index expression failed
     * with "string is too long for tsvector" (see issue #604).
     */
    private String largePayload() {
        StringBuilder payload = new StringBuilder(1_200_000);
        payload.append('{');
        for (int i = 0; i < 100_000; i++) {
            if (i > 0) {
                payload.append(", ");
            }
            long value = ((i + 1L) * 2654435761L) % 100_000_000L;
            payload.append(value / 1000).append('.').append(value % 1000);
        }
        payload.append('}');
        return payload.toString();
    }

    @Test
    public void testIndexTaskWithLargeInputAndOutput() throws SQLException {
        TaskSummary ts = getMockTaskSummary("task-id-large-payload");
        ts.setInput(largePayload());
        ts.setOutput(largePayload());

        indexDAO.indexTask(ts);

        compareTaskSummary(ts);
        indexDAO.removeTask("workflow-type", ts.getTaskId());
    }

    @Test
    public void testIndexExistingTaskUpdatedWithLargePayload() throws SQLException {
        TaskSummary ts = getMockTaskSummary("task-id-large-payload-update");
        indexDAO.indexTask(ts);
        compareTaskSummary(ts);

        ts.setInput(largePayload());
        ts.setOutput(largePayload());
        ts.setStatus(Task.Status.FAILED);
        ts.setUpdateTime("2023-02-07T09:43:45Z");
        indexDAO.indexTask(ts);

        compareTaskSummary(ts);
        indexDAO.removeTask("workflow-type", ts.getTaskId());
    }

    @Test
    public void testFullTextSearchWithLargeTaskPayload() {
        TaskSummary largeTask = getMockTaskSummary("task-id-large-payload-search");
        largeTask.setInput("withinlimittoken " + largePayload());
        largeTask.setOutput(largePayload() + " beyondlimitpayloadtoken");
        indexDAO.indexTask(largeTask);

        TaskSummary ordinaryTask = getMockTaskSummary("task-id-ordinary-payload-search");
        ordinaryTask.setInput("ordinarysmalltoken");
        ordinaryTask.setOutput("{\"result\":\"done\"}");
        indexDAO.indexTask(ordinaryTask);

        // The large task is still findable by free text over its metadata fields, and the
        // search and count queries agree.
        SearchResult<TaskSummary> results =
                indexDAO.searchTaskSummary(
                        "", "task-id-large-payload-search", 0, 15, new ArrayList<>());
        assertEquals("Wrong number of results returned", 1, results.getResults().size());
        assertEquals("Wrong totalHits returned", 1, results.getTotalHits());
        assertEquals(
                "Wrong task returned",
                largeTask.getTaskId(),
                results.getResults().get(0).getTaskId());

        // Terms inside the indexed prefix of a large input remain searchable, as do terms in
        // an ordinary small payload.
        results = indexDAO.searchTaskSummary("", "withinlimittoken", 0, 15, new ArrayList<>());
        assertEquals("Wrong number of results returned", 1, results.getResults().size());
        assertEquals("Wrong totalHits returned", 1, results.getTotalHits());
        assertEquals(
                "Wrong task returned",
                largeTask.getTaskId(),
                results.getResults().get(0).getTaskId());

        results = indexDAO.searchTaskSummary("", "ordinarysmalltoken", 0, 15, new ArrayList<>());
        assertEquals("Wrong number of results returned", 1, results.getResults().size());
        assertEquals(
                "Wrong task returned",
                ordinaryTask.getTaskId(),
                results.getResults().get(0).getTaskId());

        // Terms beyond the indexed prefix of a large payload are not part of the tsvector, so
        // free-text search does not match them (structured search by task id still does above).
        results =
                indexDAO.searchTaskSummary("", "beyondlimitpayloadtoken", 0, 15, new ArrayList<>());
        assertEquals("Wrong number of results returned", 0, results.getResults().size());
        assertEquals("Wrong totalHits returned", 0, results.getTotalHits());

        indexDAO.removeTask("workflow-type", largeTask.getTaskId());
        indexDAO.removeTask("workflow-type", ordinaryTask.getTaskId());
    }

    @Test
    public void testIndexWorkflowWithLargeInputAndOutput() throws SQLException {
        WorkflowSummary wfs = getMockWorkflowSummary("workflow-id-large-payload");
        wfs.setInput(largePayload());
        wfs.setOutput(largePayload());

        indexDAO.indexWorkflow(wfs);
        compareWorkflowSummary(wfs);

        SearchResult<WorkflowSummary> results =
                indexDAO.searchWorkflowSummary(
                        "", "workflow-id-large-payload", 0, 15, new ArrayList<>());
        assertEquals("Wrong number of results returned", 1, results.getResults().size());
        assertEquals("Wrong totalHits returned", 1, results.getTotalHits());
        assertEquals(
                "Wrong workflow returned",
                wfs.getWorkflowId(),
                results.getResults().get(0).getWorkflowId());

        indexDAO.removeWorkflow(wfs.getWorkflowId());
    }

    @Test
    public void testFullTextIndexMigrationWithExistingOversizedRows() throws Exception {
        String taskId = "task-id-migration-oversized";
        String workflowId = "workflow-id-migration-oversized";
        String largePayload = largePayload();

        // Simulate a database that already contains oversized rows, e.g. because the old
        // full-text index had to be dropped to let those rows in, and then run the actual V23
        // migration statements against it. CONCURRENTLY index operations require autocommit.
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(true);
            try (Statement statement = connection.createStatement()) {
                statement.execute(
                        "DROP INDEX CONCURRENTLY IF EXISTS task_index_json_data_fulltext_idx");
                statement.execute(
                        "DROP INDEX CONCURRENTLY IF EXISTS workflow_index_json_data_fulltext_idx");
                statement.execute("DELETE FROM task_index WHERE task_id = '" + taskId + "'");
                statement.execute(
                        "DELETE FROM workflow_index WHERE workflow_id = '" + workflowId + "'");

                Map<String, Object> taskJson = new LinkedHashMap<>();
                taskJson.put("taskId", taskId);
                taskJson.put("input", largePayload);
                taskJson.put("output", largePayload);
                try (PreparedStatement insert =
                        connection.prepareStatement(
                                "INSERT INTO task_index (task_id, task_type, task_def_name, status,"
                                        + " start_time, update_time, workflow_type, json_data)"
                                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb)")) {
                    insert.setString(1, taskId);
                    insert.setString(2, "task-type");
                    insert.setString(3, "task-def-name");
                    insert.setString(4, "COMPLETED");
                    insert.setTimestamp(5, Timestamp.from(Instant.parse("2023-02-07T09:41:45Z")));
                    insert.setTimestamp(6, Timestamp.from(Instant.parse("2023-02-07T09:42:45Z")));
                    insert.setString(7, "workflow-type");
                    insert.setString(8, objectMapper.writeValueAsString(taskJson));
                    insert.executeUpdate();
                }

                Map<String, Object> workflowJson = new LinkedHashMap<>();
                workflowJson.put("workflowId", workflowId);
                workflowJson.put("input", largePayload);
                workflowJson.put("output", largePayload);
                try (PreparedStatement insert =
                        connection.prepareStatement(
                                "INSERT INTO workflow_index (workflow_id, correlation_id,"
                                        + " workflow_type, start_time, update_time, status, json_data)"
                                        + " VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)")) {
                    insert.setString(1, workflowId);
                    insert.setString(2, "correlation-id");
                    insert.setString(3, "workflow-type");
                    insert.setTimestamp(4, Timestamp.from(Instant.parse("2023-02-07T08:42:45Z")));
                    insert.setTimestamp(5, Timestamp.from(Instant.parse("2023-02-07T08:43:45Z")));
                    insert.setString(6, "COMPLETED");
                    insert.setString(7, objectMapper.writeValueAsString(workflowJson));
                    insert.executeUpdate();
                }

                String migration;
                try (InputStream stream =
                        getClass()
                                .getResourceAsStream(
                                        "/db/migration_postgres/V23__indexing_fulltext_large_payloads.sql")) {
                    assertNotNull("V23 migration not found on classpath", stream);
                    migration = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
                }
                for (String line : migration.split("\n")) {
                    if (line.trim().startsWith("--")) {
                        // Strip comments so each remaining chunk is a single statement.
                        migration = migration.replace(line, "");
                    }
                }
                for (String sql : migration.split(";")) {
                    if (!sql.trim().isEmpty()) {
                        statement.execute(sql.trim());
                    }
                }
            } finally {
                connection.setAutoCommit(false);
            }
        }

        List<Map<String, Object>> indexes =
                queryDb(
                        "SELECT indexname FROM pg_indexes WHERE indexname IN"
                                + " ('task_index_json_data_fulltext_idx',"
                                + " 'workflow_index_json_data_fulltext_idx')");
        assertEquals("V23 should (re)create both full-text indexes", 2, indexes.size());

        // The pre-existing oversized rows survive the migration and remain searchable.
        SearchResult<TaskSummary> taskResults =
                indexDAO.searchTaskSummary("", taskId, 0, 15, new ArrayList<>());
        assertEquals("Wrong number of task results returned", 1, taskResults.getResults().size());
        assertEquals("Wrong task totalHits returned", 1, taskResults.getTotalHits());

        SearchResult<WorkflowSummary> workflowResults =
                indexDAO.searchWorkflowSummary("", workflowId, 0, 15, new ArrayList<>());
        assertEquals(
                "Wrong number of workflow results returned",
                1,
                workflowResults.getResults().size());
        assertEquals("Wrong workflow totalHits returned", 1, workflowResults.getTotalHits());

        indexDAO.removeTask("workflow-type", taskId);
        indexDAO.removeWorkflow(workflowId);
    }
}
