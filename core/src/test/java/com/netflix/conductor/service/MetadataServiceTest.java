/*
 * Copyright 2020 Conductor Authors.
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
package com.netflix.conductor.service;

import java.util.*;
import java.util.stream.Collectors;

import org.conductoross.conductor.core.listener.MetadataChangeListenerStub;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit4.SpringRunner;

import com.netflix.conductor.common.metadata.events.EventHandler;
import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.common.metadata.workflow.StateChangeEvent;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowDefSummary;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.common.model.BulkResponse;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.core.exception.NotFoundException;
import com.netflix.conductor.dao.EventHandlerDAO;
import com.netflix.conductor.dao.MetadataDAO;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;

import static com.netflix.conductor.TestUtils.getConstraintViolationMessages;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SuppressWarnings("SpringJavaAutowiredMembersInspection")
@RunWith(SpringRunner.class)
@TestPropertySource(properties = "conductor.app.workflow.name-validation.enabled=true")
@EnableAutoConfiguration
public class MetadataServiceTest {

    @TestConfiguration
    static class TestMetadataConfiguration {
        @Bean
        public MetadataDAO metadataDAO() {
            return mock(MetadataDAO.class);
        }

        @Bean
        public ConductorProperties properties() {
            ConductorProperties properties = mock(ConductorProperties.class);
            when(properties.isOwnerEmailMandatory()).thenReturn(true);

            return properties;
        }

        @Bean
        public MetadataService metadataService(
                MetadataDAO metadataDAO, ConductorProperties properties) {
            EventHandlerDAO eventHandlerDAO = mock(EventHandlerDAO.class);

            Map<String, TaskDef> taskDefinitions = new HashMap<>();

            when(metadataDAO.getAllWorkflowDefs()).thenReturn(mockWorkflowDefs());
            when(metadataDAO.getWorkflowNames())
                    .thenReturn(Arrays.asList("alpha_workflow", "beta_workflow"));
            when(metadataDAO.getWorkflowVersions("test_workflow_def"))
                    .thenReturn(mockWorkflowVersions());

            Answer<TaskDef> upsertTaskDef =
                    (invocation) -> {
                        TaskDef argument = invocation.getArgument(0, TaskDef.class);
                        taskDefinitions.put(argument.getName(), argument);
                        return argument;
                    };
            when(metadataDAO.createTaskDef(any(TaskDef.class))).then(upsertTaskDef);
            when(metadataDAO.updateTaskDef(any(TaskDef.class))).then(upsertTaskDef);
            when(metadataDAO.getTaskDef(any()))
                    .then(
                            invocation ->
                                    taskDefinitions.get(invocation.getArgument(0, String.class)));

            return new MetadataServiceImpl(
                    metadataDAO, eventHandlerDAO, new MetadataChangeListenerStub(), properties);
        }

        private List<WorkflowDef> mockWorkflowDefs() {
            // Returns list of workflowDefs in reverse version order.
            List<WorkflowDef> retval = new ArrayList<>();
            for (int i = 5; i > 0; i--) {
                WorkflowDef def = new WorkflowDef();
                def.setCreateTime(new Date().getTime());
                def.setUpdateTime(new Date().getTime());
                def.setVersion(i);
                def.setName("test_workflow_def");
                retval.add(def);
            }
            return retval;
        }

        private List<WorkflowDefSummary> mockWorkflowVersions() {
            List<WorkflowDefSummary> retval = new ArrayList<>();
            for (int i = 1; i <= 5; i++) {
                WorkflowDefSummary summary = new WorkflowDefSummary();
                summary.setName("test_workflow_def");
                summary.setVersion(i);
                summary.setCreateTime(new Date().getTime());
                retval.add(summary);
            }
            return retval;
        }
    }

    @Autowired private MetadataDAO metadataDAO;

    @Autowired private MetadataService metadataService;

    @Test(expected = ConstraintViolationException.class)
    public void testRegisterTaskDefNoName() {
        TaskDef taskDef = new TaskDef();
        try {
            metadataService.registerTaskDef(Collections.singletonList(taskDef));
        } catch (ConstraintViolationException ex) {
            assertEquals(2, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("TaskDef name cannot be null or empty"));
            assertTrue(messages.contains("ownerEmail cannot be empty"));
            throw ex;
        }
        fail("metadataService.registerTaskDef did not throw ConstraintViolationException !");
    }

    @Test(expected = ConstraintViolationException.class)
    public void testRegisterTaskDefNull() {
        try {
            metadataService.registerTaskDef(null);
        } catch (ConstraintViolationException ex) {
            assertEquals(1, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("TaskDefList cannot be empty or null"));
            throw ex;
        }
        fail("metadataService.registerTaskDef did not throw ConstraintViolationException !");
    }

    @Test(expected = ConstraintViolationException.class)
    public void testRegisterTaskDefNoResponseTimeout() {
        try {
            TaskDef taskDef = new TaskDef();
            taskDef.setName("somename");
            taskDef.setOwnerEmail("sample@test.com");
            taskDef.setResponseTimeoutSeconds(0);
            metadataService.registerTaskDef(Collections.singletonList(taskDef));
        } catch (ConstraintViolationException ex) {
            assertEquals(1, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(
                    messages.contains(
                            "TaskDef responseTimeoutSeconds: 0 should be minimum 1 second"));
            throw ex;
        }
        fail("metadataService.registerTaskDef did not throw ConstraintViolationException !");
    }

    @Test(expected = ConstraintViolationException.class)
    public void testUpdateTaskDefNameNull() {
        try {
            TaskDef taskDef = new TaskDef();
            metadataService.updateTaskDef(taskDef);
        } catch (ConstraintViolationException ex) {
            assertEquals(2, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("TaskDef name cannot be null or empty"));
            assertTrue(messages.contains("ownerEmail cannot be empty"));
            throw ex;
        }
        fail("metadataService.updateTaskDef did not throw ConstraintViolationException !");
    }

    @Test(expected = ConstraintViolationException.class)
    public void testUpdateTaskDefNull() {
        try {
            metadataService.updateTaskDef(null);
        } catch (ConstraintViolationException ex) {
            assertEquals(1, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("TaskDef cannot be null"));
            throw ex;
        }
        fail("metadataService.updateTaskDef did not throw ConstraintViolationException !");
    }

    @Test(expected = NotFoundException.class)
    public void testUpdateTaskDefNotExisting() {
        TaskDef taskDef = new TaskDef();
        taskDef.setName("test");
        taskDef.setOwnerEmail("sample@test.com");
        metadataService.updateTaskDef(taskDef);
    }

    @Test(expected = NotFoundException.class)
    public void testUpdateTaskDefDaoException() {
        TaskDef taskDef = new TaskDef();
        taskDef.setName("test");
        taskDef.setOwnerEmail("sample@test.com");
        metadataService.updateTaskDef(taskDef);
    }

    @Test
    public void testRegisterTaskDef() {
        TaskDef taskDef = new TaskDef();
        taskDef.setName("somename");
        taskDef.setOwnerEmail("sample@test.com");
        taskDef.setResponseTimeoutSeconds(60 * 60);
        metadataService.registerTaskDef(Collections.singletonList(taskDef));
        verify(metadataDAO, times(1)).createTaskDef(any(TaskDef.class));
    }

    @Test
    public void testUpdateTask() {
        String taskDefName = "another-task";
        TaskDef taskDef = new TaskDef();
        taskDef.setName(taskDefName);
        taskDef.setOwnerEmail("sample@test.com");
        taskDef.setRetryCount(1);
        metadataService.registerTaskDef(Collections.singletonList(taskDef));
        TaskDef before = metadataService.getTaskDef(taskDefName);

        taskDef.setRetryCount(2);
        taskDef.setCreatedBy("someone-else");
        taskDef.setCreateTime(1000L);
        metadataService.updateTaskDef(taskDef);
        verify(metadataDAO, times(1)).updateTaskDef(any(TaskDef.class));

        TaskDef after = metadataService.getTaskDef(taskDefName);
        assertEquals(2, after.getRetryCount());
        assertEquals(before.getCreateTime(), after.getCreateTime());
    }

    @Test
    public void testUpdateTaskDefPreservesRuntimeMetadataWhenIncomingEmpty() {
        String taskDefName = "task-with-creds";
        TaskDef taskDef = new TaskDef();
        taskDef.setName(taskDefName);
        taskDef.setOwnerEmail("sample@test.com");
        taskDef.setRuntimeMetadata(new ArrayList<>(Arrays.asList("MY_CRED")));
        metadataService.registerTaskDef(Collections.singletonList(taskDef));

        // Worker re-registration supplies an empty TaskDef (no runtimeMetadata).
        TaskDef update = new TaskDef();
        update.setName(taskDefName);
        update.setOwnerEmail("sample@test.com");
        update.setRuntimeMetadata(new ArrayList<>());
        update.setRetryCount(5);
        metadataService.updateTaskDef(update);

        TaskDef after = metadataService.getTaskDef(taskDefName);
        assertEquals(Collections.singletonList("MY_CRED"), after.getRuntimeMetadata());
        assertEquals(5, after.getRetryCount());
    }

    @Test
    public void testUpdateTaskDefPreservesRuntimeMetadataWhenIncomingNull() {
        String taskDefName = "task-with-creds-null-update";
        TaskDef taskDef = new TaskDef();
        taskDef.setName(taskDefName);
        taskDef.setOwnerEmail("sample@test.com");
        taskDef.setRuntimeMetadata(new ArrayList<>(Arrays.asList("MY_CRED")));
        metadataService.registerTaskDef(Collections.singletonList(taskDef));

        // A deserialized TaskDef may carry a null runtimeMetadata rather than an empty list; it
        // must be treated the same as empty and not clear the stored names.
        TaskDef update = new TaskDef();
        update.setName(taskDefName);
        update.setOwnerEmail("sample@test.com");
        update.setRuntimeMetadata(null);
        metadataService.updateTaskDef(update);

        TaskDef after = metadataService.getTaskDef(taskDefName);
        assertEquals(Collections.singletonList("MY_CRED"), after.getRuntimeMetadata());
    }

    @Test
    public void testUpdateTaskDefOverwritesRuntimeMetadataWhenIncomingNonEmpty() {
        String taskDefName = "task-update-creds";
        TaskDef taskDef = new TaskDef();
        taskDef.setName(taskDefName);
        taskDef.setOwnerEmail("sample@test.com");
        taskDef.setRuntimeMetadata(new ArrayList<>(Arrays.asList("OLD_CRED")));
        metadataService.registerTaskDef(Collections.singletonList(taskDef));

        TaskDef update = new TaskDef();
        update.setName(taskDefName);
        update.setOwnerEmail("sample@test.com");
        update.setRuntimeMetadata(new ArrayList<>(Arrays.asList("NEW_CRED")));
        metadataService.updateTaskDef(update);

        TaskDef after = metadataService.getTaskDef(taskDefName);
        assertEquals(Collections.singletonList("NEW_CRED"), after.getRuntimeMetadata());
    }

    @Test(expected = ConstraintViolationException.class)
    public void testUpdateWorkflowDefNull() {
        try {
            List<WorkflowDef> workflowDefList = null;
            metadataService.updateWorkflowDef(workflowDefList);
        } catch (ConstraintViolationException ex) {
            assertEquals(1, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("WorkflowDef list name cannot be null or empty"));
            throw ex;
        }
        fail("metadataService.updateWorkflowDef did not throw ConstraintViolationException !");
    }

    @Test(expected = ConstraintViolationException.class)
    public void testUpdateWorkflowDefEmptyList() {
        try {
            List<WorkflowDef> workflowDefList = new ArrayList<>();
            metadataService.updateWorkflowDef(workflowDefList);
        } catch (ConstraintViolationException ex) {
            assertEquals(1, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("WorkflowDefList is empty"));
            throw ex;
        }
        fail("metadataService.updateWorkflowDef did not throw ConstraintViolationException !");
    }

    @Test(expected = ConstraintViolationException.class)
    public void testUpdateWorkflowDefWithNullWorkflowDef() {
        try {
            List<WorkflowDef> workflowDefList = new ArrayList<>();
            workflowDefList.add(null);
            metadataService.updateWorkflowDef(workflowDefList);
        } catch (ConstraintViolationException ex) {
            assertEquals(1, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("WorkflowDef cannot be null"));
            throw ex;
        }
        fail("metadataService.updateWorkflowDef did not throw ConstraintViolationException !");
    }

    @Test(expected = ConstraintViolationException.class)
    public void testUpdateWorkflowDefWithEmptyWorkflowDefName() {
        try {
            List<WorkflowDef> workflowDefList = new ArrayList<>();
            WorkflowDef workflowDef = new WorkflowDef();
            workflowDef.setName(null);
            workflowDef.setOwnerEmail(null);
            workflowDefList.add(workflowDef);
            metadataService.updateWorkflowDef(workflowDefList);
        } catch (ConstraintViolationException ex) {
            assertEquals(3, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("WorkflowDef name cannot be null or empty"));
            assertTrue(messages.contains("WorkflowTask list cannot be empty"));
            assertTrue(messages.contains("ownerEmail cannot be empty"));
            throw ex;
        }
        fail("metadataService.updateWorkflowDef did not throw ConstraintViolationException !");
    }

    @Test
    public void testUpdateWorkflowDef() {
        WorkflowDef workflowDef = new WorkflowDef();
        workflowDef.setName("somename");
        workflowDef.setOwnerEmail("sample@test.com");
        List<WorkflowTask> tasks = new ArrayList<>();
        WorkflowTask workflowTask = new WorkflowTask();
        workflowTask.setTaskReferenceName("hello");
        workflowTask.setName("hello");
        tasks.add(workflowTask);
        workflowDef.setTasks(tasks);
        metadataService.updateWorkflowDef(Collections.singletonList(workflowDef));
        verify(metadataDAO, times(1)).updateWorkflowDef(workflowDef);
    }

    @Test(expected = ConstraintViolationException.class)
    public void testUpdateWorkflowDefWithCaseExpression() {
        WorkflowDef workflowDef = new WorkflowDef();
        workflowDef.setName("somename");
        workflowDef.setOwnerEmail("sample@test.com");
        List<WorkflowTask> tasks = new ArrayList<>();
        WorkflowTask workflowTask = new WorkflowTask();
        workflowTask.setTaskReferenceName("hello");
        workflowTask.setName("hello");
        workflowTask.setType("DECISION");

        WorkflowTask caseTask = new WorkflowTask();
        caseTask.setTaskReferenceName("casetrue");
        caseTask.setName("casetrue");

        List<WorkflowTask> caseTaskList = new ArrayList<>();
        caseTaskList.add(caseTask);

        Map<String, List<WorkflowTask>> decisionCases = new HashMap();
        decisionCases.put("true", caseTaskList);

        workflowTask.setDecisionCases(decisionCases);
        workflowTask.setCaseExpression("1 >0abcd");
        tasks.add(workflowTask);
        workflowDef.setTasks(tasks);

        BulkResponse<String> bulkResponse =
                metadataService.updateWorkflowDef(Collections.singletonList(workflowDef));
    }

    @Test(expected = ConstraintViolationException.class)
    public void testUpdateWorkflowDefWithJavscriptEvaluator() {
        WorkflowDef workflowDef = new WorkflowDef();
        workflowDef.setName("somename");
        workflowDef.setOwnerEmail("sample@test.com");
        List<WorkflowTask> tasks = new ArrayList<>();
        WorkflowTask workflowTask = new WorkflowTask();
        workflowTask.setTaskReferenceName("hello");
        workflowTask.setName("hello");
        workflowTask.setType("SWITCH");
        workflowTask.setEvaluatorType("javascript");
        // A genuine syntax error: registration validates syntax only, since expressions
        // referencing runtime bound values cannot be evaluated at registration time
        workflowTask.setExpression("1 >");
        WorkflowTask caseTask = new WorkflowTask();
        caseTask.setTaskReferenceName("casetrue");
        caseTask.setName("casetrue");

        List<WorkflowTask> caseTaskList = new ArrayList<>();
        caseTaskList.add(caseTask);

        Map<String, List<WorkflowTask>> decisionCases = new HashMap();
        decisionCases.put("true", caseTaskList);

        workflowTask.setDecisionCases(decisionCases);
        tasks.add(workflowTask);
        workflowDef.setTasks(tasks);

        BulkResponse<String> bulkResponse =
                metadataService.updateWorkflowDef(Collections.singletonList(workflowDef));
    }

    @Test(expected = ConstraintViolationException.class)
    public void testRegisterWorkflowDefNoName() {
        try {
            WorkflowDef workflowDef = new WorkflowDef();
            metadataService.registerWorkflowDef(workflowDef);
        } catch (ConstraintViolationException ex) {
            assertEquals(3, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("WorkflowDef name cannot be null or empty"));
            assertTrue(messages.contains("WorkflowTask list cannot be empty"));
            assertTrue(messages.contains("ownerEmail cannot be empty"));
            throw ex;
        }
        fail("metadataService.registerWorkflowDef did not throw ConstraintViolationException !");
    }

    @Test(expected = ConstraintViolationException.class)
    public void testValidateWorkflowDefNoName() {
        try {
            WorkflowDef workflowDef = new WorkflowDef();
            metadataService.validateWorkflowDef(workflowDef);
        } catch (ConstraintViolationException ex) {
            assertEquals(3, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("WorkflowDef name cannot be null or empty"));
            assertTrue(messages.contains("WorkflowTask list cannot be empty"));
            assertTrue(messages.contains("ownerEmail cannot be empty"));
            throw ex;
        }
        fail("metadataService.validateWorkflowDef did not throw ConstraintViolationException !");
    }

    @Test(expected = ConstraintViolationException.class)
    public void testRegisterWorkflowDefInvalidName() {
        try {
            WorkflowDef workflowDef = new WorkflowDef();
            workflowDef.setName("invalid:name");
            workflowDef.setOwnerEmail("inavlid-email");
            metadataService.registerWorkflowDef(workflowDef);
        } catch (ConstraintViolationException ex) {
            assertEquals(2, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("WorkflowTask list cannot be empty"));
            assertTrue(
                    messages.contains(
                            "Invalid name 'invalid:name'. Allowed characters are alphanumeric, underscores, spaces, hyphens, and special characters like <, >, {, }, #"));
            throw ex;
        }
        fail("metadataService.registerWorkflowDef did not throw ConstraintViolationException !");
    }

    @Test(expected = ConstraintViolationException.class)
    public void testValidateWorkflowDefInvalidName() {
        try {
            WorkflowDef workflowDef = new WorkflowDef();
            workflowDef.setName("invalid:name");
            workflowDef.setOwnerEmail("inavlid-email");
            metadataService.validateWorkflowDef(workflowDef);
        } catch (ConstraintViolationException ex) {
            assertEquals(2, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("WorkflowTask list cannot be empty"));
            assertTrue(
                    messages.contains(
                            "Invalid name 'invalid:name'. Allowed characters are alphanumeric, underscores, spaces, hyphens, and special characters like <, >, {, }, #"));
            throw ex;
        }
        fail("metadataService.validateWorkflowDef did not throw ConstraintViolationException !");
    }

    @Test
    public void testRegisterWorkflowDef() {
        WorkflowDef workflowDef = new WorkflowDef();
        workflowDef.setName("somename");
        workflowDef.setSchemaVersion(2);
        workflowDef.setOwnerEmail("sample@test.com");
        List<WorkflowTask> tasks = new ArrayList<>();
        WorkflowTask workflowTask = new WorkflowTask();
        workflowTask.setTaskReferenceName("hello");
        workflowTask.setName("hello");
        tasks.add(workflowTask);
        workflowDef.setTasks(tasks);

        metadataService.registerWorkflowDef(workflowDef);
        verify(metadataDAO, times(1)).createWorkflowDef(workflowDef);
        assertEquals(2, workflowDef.getSchemaVersion());
    }

    @Test(expected = ConstraintViolationException.class)
    public void testUpdateWorkflowDefRejectsExclusiveJoinAfterForkJoin() {
        WorkflowDef workflowDef = new WorkflowDef();
        workflowDef.setName("fork_exclusive_join_def");
        workflowDef.setOwnerEmail("sample@test.com");

        WorkflowTask forkTask = new WorkflowTask();
        forkTask.setName("fork_task");
        forkTask.setTaskReferenceName("fork_task_ref");
        forkTask.setType(TaskType.FORK_JOIN.name());
        WorkflowTask forkBranchTask = workflowTask("fork_branch_task", "fork_branch_task_ref");
        forkTask.setForkTasks(Collections.singletonList(Collections.singletonList(forkBranchTask)));

        WorkflowTask exclusiveJoinTask = workflowTask("exclusive_join", "exclusive_join_ref");
        exclusiveJoinTask.setType(TaskType.EXCLUSIVE_JOIN.name());

        workflowDef.setTasks(Arrays.asList(forkTask, exclusiveJoinTask));

        try {
            metadataService.updateWorkflowDef(Collections.singletonList(workflowDef));
        } catch (ConstraintViolationException ex) {
            assertEquals(1, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(
                    messages.contains(
                            "EXCLUSIVE_JOIN cannot follow FORK_JOIN. Use JOIN to wait for all fork branches, or use SWITCH + EXCLUSIVE_JOIN for conditional branching."));
            verify(metadataDAO, never()).updateWorkflowDef(workflowDef);
            throw ex;
        }
        fail("metadataService.updateWorkflowDef did not throw ConstraintViolationException !");
    }

    @Test
    public void testValidateWorkflowDef() {
        WorkflowDef workflowDef = new WorkflowDef();
        workflowDef.setName("somename");
        workflowDef.setSchemaVersion(2);
        workflowDef.setOwnerEmail("sample@test.com");
        List<WorkflowTask> tasks = new ArrayList<>();
        WorkflowTask workflowTask = new WorkflowTask();
        workflowTask.setTaskReferenceName("hello");
        workflowTask.setName("hello");
        tasks.add(workflowTask);
        workflowDef.setTasks(tasks);

        metadataService.validateWorkflowDef(workflowDef);
        verify(metadataDAO, times(1)).createWorkflowDef(workflowDef);
        assertEquals(2, workflowDef.getSchemaVersion());
    }

    @Test
    public void testRegisterWorkflowDefWithValidNestedWorkflowTasksAndOnStateChange() {
        WorkflowDef workflowDef = new WorkflowDef();
        workflowDef.setName("nested_validation_def");
        workflowDef.setOwnerEmail("sample@test.com");

        WorkflowTask decisionTask = new WorkflowTask();
        decisionTask.setName("decision_task");
        decisionTask.setTaskReferenceName("decision_task_ref");
        decisionTask.setType(TaskType.DECISION.name());
        decisionTask.setCaseValueParam("case");
        WorkflowTask caseTask = workflowTask("case_task", "case_task_ref");
        decisionTask.setDecisionCases(
                Collections.singletonMap("true", Collections.singletonList(caseTask)));
        WorkflowTask defaultCaseTask = workflowTask("default_case_task", "default_case_task_ref");
        decisionTask.setDefaultCase(Collections.singletonList(defaultCaseTask));

        WorkflowTask forkTask = new WorkflowTask();
        forkTask.setName("fork_task");
        forkTask.setTaskReferenceName("fork_task_ref");
        forkTask.setType(TaskType.FORK_JOIN.name());
        WorkflowTask forkBranchTask = workflowTask("fork_branch_task", "fork_branch_task_ref");
        forkTask.setForkTasks(Collections.singletonList(Collections.singletonList(forkBranchTask)));

        WorkflowTask simpleTask = new WorkflowTask();
        simpleTask.setName("simple_task");
        simpleTask.setTaskReferenceName("simple_task_ref");
        StateChangeEvent stateChangeEvent = new StateChangeEvent();
        stateChangeEvent.setType("task_status_change");
        simpleTask.setOnStateChange(
                Collections.singletonMap(
                        "onTaskUpdate", Collections.singletonList(stateChangeEvent)));

        List<WorkflowTask> tasks = new ArrayList<>();
        tasks.add(decisionTask);
        tasks.add(forkTask);
        tasks.add(simpleTask);
        workflowDef.setTasks(tasks);

        // Populated nested structures including onStateChange must remain registrable under
        // Hibernate Validator 9 (issue #1752).
        metadataService.registerWorkflowDef(workflowDef);
        verify(metadataDAO, times(1)).createWorkflowDef(workflowDef);
    }

    @Test(expected = ConstraintViolationException.class)
    public void testRegisterWorkflowDefWithInvalidNestedTaskInDecisionCases() {
        WorkflowDef workflowDef = new WorkflowDef();
        workflowDef.setName("invalid_nested_decision_def");
        workflowDef.setOwnerEmail("sample@test.com");

        WorkflowTask decisionTask = new WorkflowTask();
        decisionTask.setName("decision_task");
        decisionTask.setTaskReferenceName("decision_task_ref");
        decisionTask.setType(TaskType.DECISION.name());
        decisionTask.setCaseValueParam("case");
        // Nested task without a name: rejected through the cascaded validation of decisionCases.
        decisionTask.setDecisionCases(
                Collections.singletonMap(
                        "true",
                        Collections.singletonList(workflowTaskWithoutName("nested_case_ref"))));

        List<WorkflowTask> tasks = new ArrayList<>();
        tasks.add(decisionTask);
        workflowDef.setTasks(tasks);

        try {
            metadataService.registerWorkflowDef(workflowDef);
        } catch (ConstraintViolationException ex) {
            assertEquals(1, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("WorkflowTask name cannot be empty or null"));
            assertNestedViolationPath(ex.getConstraintViolations(), "decisionCases");
            verify(metadataDAO, never()).createWorkflowDef(workflowDef);
            throw ex;
        }
        fail("metadataService.registerWorkflowDef did not throw ConstraintViolationException !");
    }

    @Test(expected = ConstraintViolationException.class)
    public void testRegisterWorkflowDefWithInvalidNestedTaskInDefaultCase() {
        WorkflowDef workflowDef = new WorkflowDef();
        workflowDef.setName("invalid_nested_default_case_def");
        workflowDef.setOwnerEmail("sample@test.com");

        WorkflowTask decisionTask = new WorkflowTask();
        decisionTask.setName("decision_task");
        decisionTask.setTaskReferenceName("decision_task_ref");
        decisionTask.setType(TaskType.DECISION.name());
        decisionTask.setCaseValueParam("case");
        // A valid case branch keeps the DECISION task itself valid, so the only violation is the
        // nested task inside defaultCase.
        decisionTask.setDecisionCases(
                Collections.singletonMap(
                        "true",
                        Collections.singletonList(workflowTask("case_task", "case_task_ref"))));
        // Nested task without a name: rejected through the cascaded validation of defaultCase.
        decisionTask.setDefaultCase(
                Collections.singletonList(workflowTaskWithoutName("nested_default_case_ref")));

        List<WorkflowTask> tasks = new ArrayList<>();
        tasks.add(decisionTask);
        workflowDef.setTasks(tasks);

        try {
            metadataService.registerWorkflowDef(workflowDef);
        } catch (ConstraintViolationException ex) {
            assertEquals(1, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("WorkflowTask name cannot be empty or null"));
            assertNestedViolationPath(ex.getConstraintViolations(), "defaultCase");
            verify(metadataDAO, never()).createWorkflowDef(workflowDef);
            throw ex;
        }
        fail("metadataService.registerWorkflowDef did not throw ConstraintViolationException !");
    }

    @Test(expected = ConstraintViolationException.class)
    public void testRegisterWorkflowDefWithInvalidNestedTaskInForkTasks() {
        WorkflowDef workflowDef = new WorkflowDef();
        workflowDef.setName("invalid_nested_fork_def");
        workflowDef.setOwnerEmail("sample@test.com");

        WorkflowTask forkTask = new WorkflowTask();
        forkTask.setName("fork_task");
        forkTask.setTaskReferenceName("fork_task_ref");
        forkTask.setType(TaskType.FORK_JOIN.name());
        // Nested task without a name: rejected through the cascaded validation of forkTasks.
        forkTask.setForkTasks(
                Collections.singletonList(
                        Collections.singletonList(workflowTaskWithoutName("nested_fork_ref"))));

        List<WorkflowTask> tasks = new ArrayList<>();
        tasks.add(forkTask);
        workflowDef.setTasks(tasks);

        try {
            metadataService.registerWorkflowDef(workflowDef);
        } catch (ConstraintViolationException ex) {
            assertEquals(1, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("WorkflowTask name cannot be empty or null"));
            assertNestedViolationPath(ex.getConstraintViolations(), "forkTasks");
            verify(metadataDAO, never()).createWorkflowDef(workflowDef);
            throw ex;
        }
        fail("metadataService.registerWorkflowDef did not throw ConstraintViolationException !");
    }

    @Test(expected = ConstraintViolationException.class)
    public void testUnregisterWorkflowDefNoName() {
        try {
            metadataService.unregisterWorkflowDef("", null);
        } catch (ConstraintViolationException ex) {
            assertEquals(2, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("Workflow name cannot be null or empty"));
            assertTrue(messages.contains("Version cannot be null"));
            throw ex;
        }
        fail("metadataService.unregisterWorkflowDef did not throw ConstraintViolationException !");
    }

    @Test
    public void testUnregisterWorkflowDef() {
        metadataService.unregisterWorkflowDef("somename", 111);
        verify(metadataDAO, times(1)).removeWorkflowDef("somename", 111);
    }

    @Test(expected = ConstraintViolationException.class)
    public void testValidateEventNull() {
        try {
            metadataService.addEventHandler(null);
        } catch (ConstraintViolationException ex) {
            assertEquals(1, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("EventHandler cannot be null"));
            throw ex;
        }
        fail("metadataService.addEventHandler did not throw ConstraintViolationException !");
    }

    @Test(expected = ConstraintViolationException.class)
    public void testValidateEventNoEvent() {
        try {
            EventHandler eventHandler = new EventHandler();
            metadataService.addEventHandler(eventHandler);
        } catch (ConstraintViolationException ex) {
            assertEquals(3, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("Missing event handler name"));
            assertTrue(messages.contains("Missing event location"));
            assertTrue(
                    messages.contains("No actions specified. Please specify at-least one action"));
            throw ex;
        }
        fail("metadataService.addEventHandler did not throw ConstraintViolationException !");
    }

    @Test
    public void testWorkflowNames() {
        List<String> names = metadataService.getWorkflowNames();
        assertNotNull(names);
        assertEquals(2, names.size());
        assertEquals("alpha_workflow", names.get(0));
        assertEquals("beta_workflow", names.get(1));
    }

    @Test
    public void testWorkflowNamesAndVersions() {
        Map<String, ? extends Iterable<WorkflowDefSummary>> namesAndVersions =
                metadataService.getWorkflowNamesAndVersions();

        Iterator<WorkflowDefSummary> versions =
                namesAndVersions.get("test_workflow_def").iterator();

        for (int i = 1; i <= 5; i++) {
            WorkflowDefSummary ver = versions.next();
            assertEquals(i, ver.getVersion());
            assertNotNull(ver.getCreateTime());
            assertNotNull(ver.getUpdateTime());
            assertEquals("test_workflow_def", ver.getName());
        }
    }

    @Test
    public void testGetWorkflowVersions() {
        List<WorkflowDefSummary> versions =
                metadataService.getWorkflowVersions("test_workflow_def");
        assertNotNull(versions);
        assertEquals(5, versions.size());
        for (int i = 0; i < 5; i++) {
            WorkflowDefSummary summary = versions.get(i);
            assertEquals(i + 1, summary.getVersion());
            assertEquals("test_workflow_def", summary.getName());
            assertNotNull(summary.getCreateTime());
        }
        verify(metadataDAO, times(1)).getWorkflowVersions("test_workflow_def");
    }

    private WorkflowTask workflowTask(String name, String taskReferenceName) {
        WorkflowTask workflowTask = new WorkflowTask();
        workflowTask.setName(name);
        workflowTask.setTaskReferenceName(taskReferenceName);
        return workflowTask;
    }

    private WorkflowTask workflowTaskWithoutName(String taskReferenceName) {
        // Leaves the name unset so the nested @NotEmpty constraint on WorkflowTask.name is
        // violated.
        return workflowTask(null, taskReferenceName);
    }

    /**
     * Asserts that a constraint violation is reported inside the given nested workflow task
     * structure (decisionCases, defaultCase or forkTasks), proving that cascaded validation reached
     * the nested {@link WorkflowTask} rather than only the top level.
     */
    private void assertNestedViolationPath(
            Set<ConstraintViolation<?>> violations, String structure) {
        Set<String> paths =
                violations.stream()
                        .map(violation -> violation.getPropertyPath().toString())
                        .collect(Collectors.toSet());
        assertTrue(
                paths.stream()
                        .anyMatch(path -> path.contains(structure) && path.endsWith(".name")));
    }
}
