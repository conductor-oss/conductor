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
package org.conductoross.conductor.ai.agentspan.runtime.workflowtool;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.netflix.conductor.core.exception.ConflictException;
import com.netflix.conductor.core.exception.NotFoundException;
import com.netflix.conductor.core.exception.TransientException;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CompanionTasksTest {

    private final WorkflowExecutor executor = mock(WorkflowExecutor.class);
    private final StartedWorkflowScope scope = mock(StartedWorkflowScope.class);
    private final TimeLimitDeadline deadline = mock(TimeLimitDeadline.class);

    {
        when(scope.startedBy(any(), anyString())).thenReturn(true);
    }

    private final WorkflowModel agent = agentWorkflow();

    private static WorkflowModel agentWorkflow() {
        WorkflowModel agent = new WorkflowModel();
        agent.setWorkflowId("agent-1");
        return agent;
    }

    private static TaskModel task(String type, Map<String, Object> input) {
        TaskModel task = new TaskModel();
        task.setTaskId("t-1");
        task.setTaskType(type);
        task.setStatus(TaskModel.Status.SCHEDULED);
        task.setStartTime(System.currentTimeMillis());
        task.setInputData(new HashMap<>(input));
        return task;
    }

    private static WorkflowModel workflow(WorkflowModel.Status status) {
        WorkflowModel started = new WorkflowModel();
        started.setWorkflowId("wf-1");
        started.setStatus(status);
        return started;
    }

    private void reads(WorkflowModel... states) {
        var stub = when(executor.getWorkflow("wf-1", false));
        for (WorkflowModel state : states) {
            stub = stub.thenReturn(state);
        }
    }

    // --- wait_for_workflow

    @Test
    void waitCompletesWhenTheWorkflowEnds() {
        WorkflowModel done = workflow(WorkflowModel.Status.COMPLETED);
        done.setOutput(Map.of("host", "10.0.0.7"));
        reads(workflow(WorkflowModel.Status.RUNNING), done);
        AgentWorkflowWaitTask wait = new AgentWorkflowWaitTask(scope, deadline);
        TaskModel task = task(AgentWorkflowWaitTask.TASK_TYPE, Map.of("workflowId", "wf-1"));

        wait.start(agent, task, executor);
        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.IN_PROGRESS);
        assertThat(wait.getEvaluationOffset(task, 30)).contains(5L);

        wait.execute(agent, task, executor);
        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData())
                .isEqualTo(
                        Map.of(
                                "workflowId", "wf-1",
                                "status", "COMPLETED",
                                "output", Map.of("host", "10.0.0.7")));
    }

    @Test
    void waitGivesTheRunningStatusAtTheTimeLimit() {
        reads(workflow(WorkflowModel.Status.RUNNING));
        AgentWorkflowWaitTask wait = new AgentWorkflowWaitTask(scope, deadline);
        TaskModel task =
                task(
                        AgentWorkflowWaitTask.TASK_TYPE,
                        Map.of("workflowId", "wf-1", "timeoutSeconds", 3600));
        doAnswer(
                        call -> {
                            task.addOutput(
                                    TimeLimitDeadline.OUTPUT_KEY,
                                    System.currentTimeMillis() + 60_000);
                            return null;
                        })
                .when(deadline)
                .remember(agent, task);
        wait.start(agent, task, executor);
        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.IN_PROGRESS);

        task.addOutput(TimeLimitDeadline.OUTPUT_KEY, System.currentTimeMillis() - 1);
        wait.execute(agent, task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData())
                .isEqualTo(Map.of("workflowId", "wf-1", "status", "RUNNING"));
    }

    @Test
    void waitGivesTheRunningStatusAtTheTimeout() {
        reads(workflow(WorkflowModel.Status.RUNNING));
        AgentWorkflowWaitTask wait = new AgentWorkflowWaitTask(scope, deadline);
        TaskModel task =
                task(
                        AgentWorkflowWaitTask.TASK_TYPE,
                        Map.of("workflowId", "wf-1", "timeoutSeconds", 30));
        wait.start(agent, task, executor);

        task.setStartTime(System.currentTimeMillis() - 31_000);
        wait.execute(agent, task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData())
                .isEqualTo(Map.of("workflowId", "wf-1", "status", "RUNNING"));
        verify(executor, never()).terminateWorkflow(anyString(), anyString());
    }

    @Test
    void aWaitWhoseReadsKeepFailingGivesAnErrorAtTheTimeout() {
        reads(workflow(WorkflowModel.Status.RUNNING));
        AgentWorkflowWaitTask wait = new AgentWorkflowWaitTask(scope, deadline);
        TaskModel task =
                task(
                        AgentWorkflowWaitTask.TASK_TYPE,
                        Map.of("workflowId", "wf-1", "timeoutSeconds", 30));
        wait.start(agent, task, executor);

        when(executor.getWorkflow("wf-1", false)).thenThrow(new RuntimeException("timeout"));
        wait.execute(agent, task, executor);
        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.IN_PROGRESS);

        task.setStartTime(System.currentTimeMillis() - 31_000);
        wait.execute(agent, task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData())
                .containsEntry("workflowId", "wf-1")
                .containsEntry("error", "Could not read the started workflow: timeout");
    }

    @Test
    void waitDefaultsTo300SecondsAndHasNoCap() {
        assertThat(
                        AgentWorkflowWaitTask.timeoutSeconds(
                                task(AgentWorkflowWaitTask.TASK_TYPE, Map.of())))
                .isEqualTo(300);

        reads(workflow(WorkflowModel.Status.RUNNING));
        AgentWorkflowWaitTask wait = new AgentWorkflowWaitTask(scope, deadline);
        TaskModel task =
                task(
                        AgentWorkflowWaitTask.TASK_TYPE,
                        Map.of("workflowId", "wf-1", "timeoutSeconds", 86_400));
        wait.start(agent, task, executor);
        // Two hours in, a one-day wait is still waiting.
        task.setStartTime(System.currentTimeMillis() - 7_200_000);
        wait.execute(agent, task, executor);

        assertThat(AgentWorkflowWaitTask.timeoutSeconds(task)).isEqualTo(86_400);
        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.IN_PROGRESS);
    }

    @Test
    void waitForUnknownWorkflowIsAnErrorResult() {
        when(executor.getWorkflow("wf-1", false)).thenThrow(new NotFoundException("gone"));
        TaskModel task = task(AgentWorkflowWaitTask.TASK_TYPE, Map.of("workflowId", "wf-1"));

        new AgentWorkflowWaitTask(scope, deadline).start(agent, task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData()).containsKey("error");
    }

    @Test
    void waitForAWorkflowSomeoneTerminatedGivesTheReason() {
        WorkflowModel terminated = workflow(WorkflowModel.Status.TERMINATED);
        terminated.setReasonForIncompletion("wrong region");
        reads(workflow(WorkflowModel.Status.RUNNING), terminated);
        AgentWorkflowWaitTask wait = new AgentWorkflowWaitTask(scope, deadline);
        TaskModel task = task(AgentWorkflowWaitTask.TASK_TYPE, Map.of("workflowId", "wf-1"));

        wait.start(agent, task, executor);
        wait.execute(agent, task, executor);

        // The wait completes with the reason; it does not fail the agent.
        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData())
                .isEqualTo(
                        Map.of(
                                "workflowId", "wf-1",
                                "status", "TERMINATED",
                                "reasonForIncompletion", "wrong region"));
    }

    // --- get_workflow_status

    @Test
    void statusOfAFailedWorkflowHasTheReason() {
        WorkflowModel failed = workflow(WorkflowModel.Status.TERMINATED);
        failed.setReasonForIncompletion("wrong region");
        reads(failed);
        TaskModel task = task(AgentWorkflowStatusTask.TASK_TYPE, Map.of("workflowId", "wf-1"));

        new AgentWorkflowStatusTask(scope).start(agent, task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData())
                .isEqualTo(
                        Map.of(
                                "workflowId", "wf-1",
                                "status", "TERMINATED",
                                "reasonForIncompletion", "wrong region"));
    }

    @Test
    void statusWithoutAnIdIsAnErrorResult() {
        TaskModel task = task(AgentWorkflowStatusTask.TASK_TYPE, Map.of());

        new AgentWorkflowStatusTask(scope).start(agent, task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData()).containsKey("error");
    }

    // --- cancel_workflow

    @Test
    void cancelTerminatesARunningWorkflow() {
        WorkflowModel terminated = workflow(WorkflowModel.Status.TERMINATED);
        terminated.setReasonForIncompletion("Cancelled by agent workflow agent-1");
        reads(workflow(WorkflowModel.Status.RUNNING), terminated);
        TaskModel task = task(AgentWorkflowCancelTask.TASK_TYPE, Map.of("workflowId", "wf-1"));

        new AgentWorkflowCancelTask(scope).start(agent, task, executor);

        verify(executor).terminateWorkflow("wf-1", "Cancelled by agent workflow agent-1");
        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData()).containsEntry("status", "TERMINATED");
    }

    @Test
    void cancelOfAnEndedWorkflowChangesNothing() {
        WorkflowModel done = workflow(WorkflowModel.Status.COMPLETED);
        done.setOutput(Map.of());
        reads(done);
        TaskModel task = task(AgentWorkflowCancelTask.TASK_TYPE, Map.of("workflowId", "wf-1"));

        new AgentWorkflowCancelTask(scope).start(agent, task, executor);

        verify(executor, never()).terminateWorkflow(anyString(), anyString());
        assertThat(task.getOutputData()).containsEntry("status", "COMPLETED");
    }

    @Test
    void cancelOfATimedOutWorkflowKeepsItFromAnAutomaticRetry() {
        reads(workflow(WorkflowModel.Status.TIMED_OUT));
        TaskModel task = task(AgentWorkflowCancelTask.TASK_TYPE, Map.of("workflowId", "wf-1"));

        new AgentWorkflowCancelTask(scope).start(agent, task, executor);

        verify(executor, never()).terminateWorkflow(anyString(), anyString());
        assertThat(task.getOutputData())
                .containsEntry("status", "TIMED_OUT")
                .containsEntry(AutoRetry.STOPPED_OUTPUT, List.of("wf-1"));
    }

    // --- retry_workflow

    @Test
    void retryRunsAFailedWorkflowAgainWithTheSameId() {
        reads(workflow(WorkflowModel.Status.FAILED), workflow(WorkflowModel.Status.RUNNING));
        TaskModel task = task(AgentWorkflowRetryTask.TASK_TYPE, Map.of("workflowId", "wf-1"));

        new AgentWorkflowRetryTask(scope).start(agent, task, executor);

        // The Conductor workflow retry runs the same id from the failed task.
        verify(executor).retry("wf-1", false);
        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData())
                .isEqualTo(Map.of("workflowId", "wf-1", "status", "RUNNING"));
    }

    @Test
    void retryOfARunningOrCompletedWorkflowIsAnErrorAndChangesNothing() {
        for (WorkflowModel.Status status :
                new WorkflowModel.Status[] {
                    WorkflowModel.Status.RUNNING, WorkflowModel.Status.COMPLETED
                }) {
            WorkflowExecutor executor = mock(WorkflowExecutor.class);
            when(executor.getWorkflow("wf-1", false)).thenReturn(workflow(status));
            TaskModel task = task(AgentWorkflowRetryTask.TASK_TYPE, Map.of("workflowId", "wf-1"));

            new AgentWorkflowRetryTask(scope).start(agent, task, executor);

            verify(executor, never()).retry(anyString(), anyBoolean());
            assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
            assertThat(task.getOutputData())
                    .containsEntry("workflowId", "wf-1")
                    .containsKey("error");
        }
    }

    @Test
    void retryThatTheServerRefusesIsAnErrorResult() {
        reads(workflow(WorkflowModel.Status.TERMINATED));
        org.mockito.Mockito.doThrow(new ConflictException("already retried"))
                .when(executor)
                .retry("wf-1", false);
        TaskModel task = task(AgentWorkflowRetryTask.TASK_TYPE, Map.of("workflowId", "wf-1"));

        new AgentWorkflowRetryTask(scope).start(agent, task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData())
                .containsEntry("error", "Could not retry the workflow: already retried");
    }

    // --- scope

    @Test
    void companionToolsDoNotTouchAWorkflowThisAgentDidNotStart() {
        when(scope.startedBy(agent, "other")).thenReturn(false);
        for (StartedWorkflowTask companion :
                new StartedWorkflowTask[] {
                    new AgentWorkflowWaitTask(scope, deadline),
                    new AgentWorkflowStatusTask(scope),
                    new AgentWorkflowCancelTask(scope),
                    new AgentWorkflowRetryTask(scope)
                }) {
            TaskModel task = task(companion.getTaskType(), Map.of("workflowId", "other"));

            companion.start(agent, task, executor);

            assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
            assertThat(task.getOutputData())
                    .containsEntry("error", "The workflow other is not one this agent started");
        }
        verify(executor, never()).getWorkflow(anyString(), anyBoolean());
        verify(executor, never()).terminateWorkflow(anyString(), anyString());
        verify(executor, never()).retry(anyString(), anyBoolean());
    }

    @Test
    void cancelOfAWorkflowThatEndsDuringTheTerminateReportsHowItEnded() {
        WorkflowModel done = workflow(WorkflowModel.Status.COMPLETED);
        done.setOutput(Map.of("host", "10.0.0.7"));
        reads(workflow(WorkflowModel.Status.RUNNING), done);
        doThrow(new ConflictException("Cannot terminate a COMPLETED workflow."))
                .when(executor)
                .terminateWorkflow(anyString(), anyString());
        TaskModel task = task(AgentWorkflowCancelTask.TASK_TYPE, Map.of("workflowId", "wf-1"));

        new AgentWorkflowCancelTask(scope).start(agent, task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData()).containsEntry("status", "COMPLETED");
    }

    @Test
    void aFailedReadCompletesWithAnErrorInsteadOfLeavingTheTaskScheduled() {
        when(executor.getWorkflow("wf-1", false)).thenThrow(new TransientException("store down"));
        TaskModel task = task(AgentWorkflowStatusTask.TASK_TYPE, Map.of("workflowId", "wf-1"));

        new AgentWorkflowStatusTask(scope).start(agent, task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData())
                .containsEntry("workflowId", "wf-1")
                .containsEntry("error", "The call failed: store down");
    }
}
