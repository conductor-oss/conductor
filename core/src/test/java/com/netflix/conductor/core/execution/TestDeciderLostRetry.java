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
package com.netflix.conductor.core.execution;

import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import org.conductoross.conductor.core.execution.WorkflowDriversFixture;
import org.junit.Before;
import org.junit.Test;

import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.core.dal.ExecutionDAOFacade;
import com.netflix.conductor.core.exception.TerminateWorkflowException;
import com.netflix.conductor.core.execution.DeciderService.DeciderOutcome;
import com.netflix.conductor.core.execution.mapper.SimpleTaskMapper;
import com.netflix.conductor.core.execution.mapper.TaskMapper;
import com.netflix.conductor.core.execution.tasks.SystemTaskRegistry;
import com.netflix.conductor.core.utils.ExternalPayloadStorageUtils;
import com.netflix.conductor.core.utils.IDGenerator;
import com.netflix.conductor.core.utils.ParametersUtils;
import com.netflix.conductor.dao.MetadataDAO;
import com.netflix.conductor.dao.QueueDAO;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import tools.jackson.databind.ObjectMapper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * A task is marked {@code retried} and its next attempt is created in separate writes. When the
 * first write is stored and the second is lost, the workflow holds a failed task that is marked
 * retried and has no later attempt. Such a workflow must not be completed: the task never
 * succeeded.
 */
public class TestDeciderLostRetry {

    private static final String TASK_NAME = "greet";
    private static final String TASK_REF = "greet_ref";

    private DeciderService deciderService;

    @Before
    public void init() {
        ObjectMapper objectMapper = new ObjectMapper();
        ParametersUtils parametersUtils = new ParametersUtils(objectMapper);
        MetadataDAO metadataDAO = mock(MetadataDAO.class);
        ExternalPayloadStorageUtils externalPayloadStorageUtils =
                mock(ExternalPayloadStorageUtils.class);
        SystemTaskRegistry systemTaskRegistry = new SystemTaskRegistry(Collections.emptySet());
        Map<String, TaskMapper> taskMappers = new HashMap<>();
        taskMappers.put(TaskType.SIMPLE.name(), new SimpleTaskMapper(parametersUtils));
        deciderService =
                new DeciderService(
                        new IDGenerator(),
                        parametersUtils,
                        metadataDAO,
                        externalPayloadStorageUtils,
                        systemTaskRegistry,
                        WorkflowDriversFixture.drivers(
                                parametersUtils,
                                externalPayloadStorageUtils,
                                WorkflowDriversFixture.nativeContinuationService(
                                        objectMapper,
                                        new ConductorProperties(),
                                        metadataDAO,
                                        taskMappers),
                                metadataDAO,
                                mock(ExecutionDAOFacade.class),
                                mock(QueueDAO.class),
                                systemTaskRegistry),
                        taskMappers,
                        new HashMap<>(),
                        Duration.ofMinutes(60));
    }

    @Test
    public void workflowIsNotCompletedWhenTheRetryOfAFailedTaskWasLost() {
        WorkflowModel workflow = workflowWithSingleTask(retriableTaskDef(), new WorkflowTask());
        TaskModel timedOut = task(workflow, TaskModel.Status.TIMED_OUT, 0, true);
        timedOut.setReasonForIncompletion("responseTimeout: 10 exceeded");

        DeciderOutcome outcome = deciderService.decide(workflow);

        assertFalse(outcome.isComplete);
    }

    @Test
    public void lostRetryIsScheduledAgain() {
        WorkflowModel workflow = workflowWithSingleTask(retriableTaskDef(), new WorkflowTask());
        TaskModel timedOut = task(workflow, TaskModel.Status.TIMED_OUT, 0, true);

        DeciderOutcome outcome = deciderService.decide(workflow);

        assertEquals(1, outcome.tasksToBeScheduled.size());
        TaskModel retry = outcome.tasksToBeScheduled.get(0);
        assertEquals(TASK_REF, retry.getReferenceTaskName());
        assertEquals(1, retry.getRetryCount());
        assertEquals(timedOut.getTaskId(), retry.getRetriedTaskId());
        assertEquals(TaskModel.Status.SCHEDULED, retry.getStatus());
        assertTrue(timedOut.isRetried());
    }

    /** The workflow retry API marks the old attempt both retried and executed. */
    @Test
    public void lostRetryIsScheduledAgainWhenTheOldAttemptIsMarkedExecuted() {
        WorkflowModel workflow = workflowWithSingleTask(retriableTaskDef(), new WorkflowTask());
        TaskModel failed = task(workflow, TaskModel.Status.FAILED, 0, true);
        failed.setExecuted(true);

        DeciderOutcome outcome = deciderService.decide(workflow);

        assertFalse(outcome.isComplete);
        assertEquals(1, outcome.tasksToBeScheduled.size());
        assertEquals(1, outcome.tasksToBeScheduled.get(0).getRetryCount());
    }

    @Test
    public void lostRetryFailsTheWorkflowWhenNoRetriesAreLeft() {
        TaskDef taskDef = retriableTaskDef();
        taskDef.setRetryCount(0);
        WorkflowModel workflow = workflowWithSingleTask(taskDef, new WorkflowTask());
        task(workflow, TaskModel.Status.FAILED, 0, true);

        assertThrows(TerminateWorkflowException.class, () -> deciderService.decide(workflow));
    }

    @Test
    public void completionCheckRejectsUnsuccessfulTerminalTask() {
        WorkflowModel workflow = workflowWithSingleTask(retriableTaskDef(), new WorkflowTask());
        task(workflow, TaskModel.Status.TIMED_OUT, 0, true);

        assertFalse(deciderService.checkForWorkflowCompletion(workflow));
    }

    @Test
    public void completionCheckRejectsUnsuccessfulExecutedRetriedTask() {
        WorkflowModel workflow = workflowWithSingleTask(retriableTaskDef(), new WorkflowTask());
        TaskModel failed = task(workflow, TaskModel.Status.FAILED, 0, true);
        failed.setExecuted(true);

        assertFalse(deciderService.checkForWorkflowCompletion(workflow));
    }

    @Test
    public void retriedTaskWithASuccessfulLaterAttemptCompletesTheWorkflow() {
        WorkflowModel workflow = workflowWithSingleTask(retriableTaskDef(), new WorkflowTask());
        task(workflow, TaskModel.Status.TIMED_OUT, 0, true);
        task(workflow, TaskModel.Status.COMPLETED, 1, false);

        DeciderOutcome outcome = deciderService.decide(workflow);

        assertTrue(outcome.isComplete);
        assertTrue(outcome.tasksToBeScheduled.isEmpty());
    }

    @Test
    public void retriedTaskWithARunningLaterAttemptIsLeftAlone() {
        WorkflowModel workflow = workflowWithSingleTask(retriableTaskDef(), new WorkflowTask());
        task(workflow, TaskModel.Status.TIMED_OUT, 0, true);
        TaskModel running = task(workflow, TaskModel.Status.IN_PROGRESS, 1, false);
        running.setUpdateTime(System.currentTimeMillis());

        DeciderOutcome outcome = deciderService.decide(workflow);

        assertFalse(outcome.isComplete);
        assertTrue(outcome.tasksToBeScheduled.isEmpty());
    }

    @Test
    public void retriedTaskWithAScheduledLaterAttemptIsLeftAlone() {
        WorkflowModel workflow = workflowWithSingleTask(retriableTaskDef(), new WorkflowTask());
        TaskModel timedOut = task(workflow, TaskModel.Status.TIMED_OUT, 0, true);
        TaskModel scheduled = task(workflow, TaskModel.Status.SCHEDULED, 1, false);
        scheduled.setScheduledTime(System.currentTimeMillis());

        DeciderOutcome outcome = deciderService.decide(workflow);

        assertFalse(outcome.isComplete);
        assertTrue(outcome.tasksToBeScheduled.isEmpty());
        assertTrue(timedOut.isRetried());
    }

    @Test
    public void successfulTaskMarkedRetriedIsNotRetriedAgain() {
        WorkflowModel workflow = workflowWithSingleTask(retriableTaskDef(), new WorkflowTask());
        task(workflow, TaskModel.Status.COMPLETED, 0, true);

        DeciderOutcome outcome = deciderService.decide(workflow);

        assertTrue(outcome.tasksToBeScheduled.isEmpty());
    }

    @Test
    public void runningTaskMarkedRetriedIsNotRetriedAgain() {
        WorkflowModel workflow = workflowWithSingleTask(retriableTaskDef(), new WorkflowTask());
        TaskModel running = task(workflow, TaskModel.Status.IN_PROGRESS, 0, true);
        running.setUpdateTime(System.currentTimeMillis());

        DeciderOutcome outcome = deciderService.decide(workflow);

        assertFalse(outcome.isComplete);
        assertTrue(outcome.tasksToBeScheduled.isEmpty());
    }

    @Test
    public void optionalFailedTaskStillCompletesTheWorkflow() {
        TaskDef taskDef = retriableTaskDef();
        taskDef.setRetryCount(0);
        WorkflowTask workflowTask = new WorkflowTask();
        workflowTask.setOptional(true);
        WorkflowModel workflow = workflowWithSingleTask(taskDef, workflowTask);
        task(workflow, TaskModel.Status.FAILED, 0, false);

        DeciderOutcome outcome = deciderService.decide(workflow);

        assertTrue(outcome.isComplete);
    }

    @Test
    public void permissiveFailedTaskStillFailsTheWorkflowAtTheEnd() {
        TaskDef taskDef = retriableTaskDef();
        taskDef.setRetryCount(0);
        WorkflowTask workflowTask = new WorkflowTask();
        workflowTask.setPermissive(true);
        WorkflowModel workflow = workflowWithSingleTask(taskDef, workflowTask);
        TaskModel failed = task(workflow, TaskModel.Status.FAILED, 0, false);
        failed.setReasonForIncompletion("worker failed");

        assertThrows(TerminateWorkflowException.class, () -> deciderService.decide(workflow));
    }

    private WorkflowModel workflowWithSingleTask(TaskDef taskDef, WorkflowTask workflowTask) {
        workflowTask.setName(TASK_NAME);
        workflowTask.setTaskReferenceName(TASK_REF);
        workflowTask.setType(TaskType.SIMPLE.name());
        workflowTask.setTaskDefinition(taskDef);

        WorkflowDef def = new WorkflowDef();
        def.setName("greetings");
        def.setVersion(1);
        def.setSchemaVersion(2);
        def.getTasks().add(workflowTask);

        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowId("test-workflow-id");
        workflow.setWorkflowDefinition(def);
        workflow.setStatus(WorkflowModel.Status.RUNNING);
        return workflow;
    }

    private TaskModel task(
            WorkflowModel workflow, TaskModel.Status status, int retryCount, boolean retried) {
        TaskModel task = new TaskModel();
        task.setTaskId("task-id-" + retryCount);
        task.setTaskType(TASK_NAME);
        task.setTaskDefName(TASK_NAME);
        task.setReferenceTaskName(TASK_REF);
        task.setWorkflowInstanceId(workflow.getWorkflowId());
        task.setWorkflowType(workflow.getWorkflowName());
        task.setWorkflowTask(workflow.getWorkflowDefinition().getTasks().get(0));
        task.setStatus(status);
        task.setRetryCount(retryCount);
        task.setRetried(retried);
        task.setExecuted(false);
        task.setSeq(retryCount + 1);
        workflow.getTasks().add(task);
        return task;
    }

    private TaskDef retriableTaskDef() {
        TaskDef taskDef = new TaskDef();
        taskDef.setName(TASK_NAME);
        taskDef.setRetryCount(3);
        taskDef.setRetryDelaySeconds(5);
        taskDef.setResponseTimeoutSeconds(10);
        taskDef.setTimeoutSeconds(0);
        return taskDef;
    }
}
