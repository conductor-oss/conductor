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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AutoRetryTest {

    private final WorkflowExecutor executor = mock(WorkflowExecutor.class);
    private final StartedWorkflowScope scope = mock(StartedWorkflowScope.class);

    private static TaskModel call(Map<String, Object> input) {
        TaskModel call = new TaskModel();
        call.setTaskId("call-1");
        call.setTaskType(AgentWorkflowToolTask.TASK_TYPE);
        call.setStatus(TaskModel.Status.COMPLETED);
        call.setInputData(new HashMap<>(input));
        call.setOutputData(new HashMap<>(Map.of("workflowId", "wf-1", "status", "RUNNING")));
        return call;
    }

    private static TaskModel reader(String id) {
        TaskModel task = new TaskModel();
        task.setTaskId(id);
        task.setTaskType(AgentWorkflowStatusTask.TASK_TYPE);
        task.setStatus(TaskModel.Status.SCHEDULED);
        return task;
    }

    private static WorkflowModel agent(TaskModel... tasks) {
        WorkflowModel agent = new WorkflowModel();
        agent.setWorkflowId("agent-1");
        agent.setTasks(new ArrayList<>(List.of(tasks)));
        return agent;
    }

    private static WorkflowModel workflow(WorkflowModel.Status status, long endedMillisAgo) {
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowId("wf-1");
        workflow.setStatus(status);
        workflow.setEndTime(System.currentTimeMillis() - endedMillisAgo);
        return workflow;
    }

    @Test
    void aFailedWorkflowIsRetriedFromTheFailedTaskOnceTheDelayPassed() {
        TaskModel reader = reader("r1");
        WorkflowModel agent = agent(call(Map.of()), reader);
        when(executor.getWorkflow("wf-1", false))
                .thenReturn(workflow(WorkflowModel.Status.RUNNING, 0));

        WorkflowModel seen =
                AutoRetry.apply(
                        agent,
                        reader,
                        workflow(WorkflowModel.Status.FAILED, 3_000),
                        executor,
                        scope);

        verify(executor).retry("wf-1", false);
        assertThat(seen.getStatus()).isEqualTo(WorkflowModel.Status.RUNNING);
        assertThat(reader.getOutputData()).containsEntry("autoRetries", Map.of("wf-1", 1));
    }

    @Test
    void aRetryKeepsTheRecordsOfOtherWorkflowsInAStoredRecord() {
        TaskModel reader = reader("r1");
        // A record read back from storage can be an immutable map with keys of any type.
        reader.setOutputData(new HashMap<>(Map.of("autoRetries", Map.of("wf-0", 2))));
        when(executor.getWorkflow("wf-1", false))
                .thenReturn(workflow(WorkflowModel.Status.RUNNING, 0));

        AutoRetry.apply(
                agent(call(Map.of()), reader),
                reader,
                workflow(WorkflowModel.Status.FAILED, 3_000),
                executor,
                scope);

        assertThat(reader.getOutputData())
                .containsEntry("autoRetries", Map.of("wf-0", 2, "wf-1", 1));
    }

    @Test
    void aStopKeepsTheEarlierStopsAndRecordsEachIdOnce() {
        TaskModel task = reader("r1");
        task.setOutputData(new HashMap<>(Map.of("autoRetryStopped", List.of("wf-0", "wf-1"))));

        AutoRetry.stop(task, "wf-1");
        assertThat(task.getOutputData()).containsEntry("autoRetryStopped", List.of("wf-0", "wf-1"));

        AutoRetry.stop(task, "wf-2");
        assertThat(task.getOutputData())
                .containsEntry("autoRetryStopped", List.of("wf-0", "wf-1", "wf-2"));
    }

    @Test
    void aTimedOutWorkflowIsRetriedToo() {
        TaskModel reader = reader("r1");
        when(executor.getWorkflow("wf-1", false))
                .thenReturn(workflow(WorkflowModel.Status.RUNNING, 0));

        AutoRetry.apply(
                agent(call(Map.of()), reader),
                reader,
                workflow(WorkflowModel.Status.TIMED_OUT, 3_000),
                executor,
                scope);

        verify(executor).retry("wf-1", false);
    }

    @Test
    void beforeTheDelayTheWorkflowIsReportedAsRunning() {
        TaskModel reader = reader("r1");

        WorkflowModel seen =
                AutoRetry.apply(
                        agent(call(Map.of()), reader),
                        reader,
                        workflow(WorkflowModel.Status.FAILED, 500),
                        executor,
                        scope);

        assertThat(seen.getStatus()).isEqualTo(WorkflowModel.Status.RUNNING);
        verify(executor, never()).retry(anyString(), anyBoolean());
    }

    @Test
    void theDelayGrowsWithEachRetry() {
        TaskModel earlier = reader("r0");
        earlier.setOutputData(new HashMap<>(Map.of("autoRetries", Map.of("wf-1", 1))));
        TaskModel reader = reader("r1");

        // The second retry waits 2 x 2 s: 3 s after the failure is too early.
        WorkflowModel seen =
                AutoRetry.apply(
                        agent(call(Map.of()), earlier, reader),
                        reader,
                        workflow(WorkflowModel.Status.FAILED, 3_000),
                        executor,
                        scope);

        assertThat(seen.getStatus()).isEqualTo(WorkflowModel.Status.RUNNING);
        verify(executor, never()).retry(anyString(), anyBoolean());
    }

    @Test
    void afterTheRetriesRunOutTheFailureIsReported() {
        TaskModel earlier = reader("r0");
        earlier.setOutputData(new HashMap<>(Map.of("autoRetries", Map.of("wf-1", 2))));
        TaskModel reader = reader("r1");

        WorkflowModel seen =
                AutoRetry.apply(
                        agent(call(Map.of()), earlier, reader),
                        reader,
                        workflow(WorkflowModel.Status.FAILED, 60_000),
                        executor,
                        scope);

        assertThat(seen.getStatus()).isEqualTo(WorkflowModel.Status.FAILED);
        verify(executor, never()).retry(anyString(), anyBoolean());
    }

    @Test
    void aTerminatedWorkflowIsNeverRetried() {
        TaskModel reader = reader("r1");

        WorkflowModel seen =
                AutoRetry.apply(
                        agent(call(Map.of()), reader),
                        reader,
                        workflow(WorkflowModel.Status.TERMINATED, 60_000),
                        executor,
                        scope);

        assertThat(seen.getStatus()).isEqualTo(WorkflowModel.Status.TERMINATED);
        verify(executor, never()).retry(anyString(), anyBoolean());
    }

    @Test
    void aRetryCountOfZeroTurnsTheRetryOff() {
        TaskModel reader = reader("r1");

        WorkflowModel seen =
                AutoRetry.apply(
                        agent(call(Map.of("autoRetryCount", 0)), reader),
                        reader,
                        workflow(WorkflowModel.Status.FAILED, 60_000),
                        executor,
                        scope);

        assertThat(seen.getStatus()).isEqualTo(WorkflowModel.Status.FAILED);
        verify(executor, never()).retry(anyString(), anyBoolean());
    }

    @Test
    void theCallTaskSettingsApply() {
        TaskModel reader = reader("r1");
        when(executor.getWorkflow("wf-1", false))
                .thenReturn(workflow(WorkflowModel.Status.RUNNING, 0));

        // A zero delay retries at once.
        AutoRetry.apply(
                agent(call(Map.of("autoRetryCount", 5, "autoRetryDelaySeconds", 0)), reader),
                reader,
                workflow(WorkflowModel.Status.FAILED, 0),
                executor,
                scope);

        verify(executor).retry("wf-1", false);
    }

    @Test
    void aWorkflowThisAgentDidNotStartIsNotRetried() {
        TaskModel reader = reader("r1");

        WorkflowModel seen =
                AutoRetry.apply(
                        agent(reader),
                        reader,
                        workflow(WorkflowModel.Status.FAILED, 60_000),
                        executor,
                        scope);

        assertThat(seen.getStatus()).isEqualTo(WorkflowModel.Status.FAILED);
        verify(executor, never()).retry(anyString(), anyBoolean());
    }

    @Test
    void aFailedWorkflowThatAnotherAgentOfTheExecutionCancelledIsNotRetried() {
        TaskModel reader = reader("r1");
        when(scope.anyTask(any(), any())).thenReturn(true);

        WorkflowModel seen =
                AutoRetry.apply(
                        agent(call(Map.of()), reader),
                        reader,
                        workflow(WorkflowModel.Status.FAILED, 3_000),
                        executor,
                        scope);

        assertThat(seen.getStatus()).isEqualTo(WorkflowModel.Status.FAILED);
        verify(executor, never()).retry(anyString(), anyBoolean());
    }

    @Test
    void aStopFoundInTheTreeIsRecordedSoTheTreeIsReadOnce() {
        TaskModel first = reader("r1");
        TaskModel second = reader("r2");
        WorkflowModel agent = agent(call(Map.of()), first, second);
        when(scope.anyTask(any(), any())).thenReturn(true);

        AutoRetry.apply(
                agent, first, workflow(WorkflowModel.Status.FAILED, 3_000), executor, scope);
        WorkflowModel seen =
                AutoRetry.apply(
                        agent,
                        second,
                        workflow(WorkflowModel.Status.FAILED, 3_000),
                        executor,
                        scope);

        assertThat(first.getOutputData()).containsEntry("autoRetryStopped", List.of("wf-1"));
        assertThat(seen.getStatus()).isEqualTo(WorkflowModel.Status.FAILED);
        verify(scope, times(1)).anyTask(any(), any());
        verify(executor, never()).retry(anyString(), anyBoolean());
    }

    @Test
    void theTreeIsNotReadDuringTheDelay() {
        TaskModel reader = reader("r1");

        WorkflowModel seen =
                AutoRetry.apply(
                        agent(call(Map.of()), reader),
                        reader,
                        workflow(WorkflowModel.Status.FAILED, 0),
                        executor,
                        scope);

        assertThat(seen.getStatus()).isEqualTo(WorkflowModel.Status.RUNNING);
        verify(scope, never()).anyTask(any(), any());
    }

    @Test
    void aRetryThatAnotherTaskAlreadyRanIsNotCountedAgain() {
        TaskModel reader = reader("r1");
        doThrow(new RuntimeException("Workflow is still running"))
                .when(executor)
                .retry("wf-1", false);
        when(executor.getWorkflow("wf-1", false))
                .thenReturn(workflow(WorkflowModel.Status.RUNNING, 0));

        WorkflowModel seen =
                AutoRetry.apply(
                        agent(call(Map.of()), reader),
                        reader,
                        workflow(WorkflowModel.Status.FAILED, 3_000),
                        executor,
                        scope);

        assertThat(seen.getStatus()).isEqualTo(WorkflowModel.Status.RUNNING);
        assertThat(reader.getOutputData()).doesNotContainKey("autoRetries");
    }

    @Test
    void peekShowsAWorkflowWithARetryToComeAsRunningWithoutRetrying() {
        TaskModel reader = reader("r1");

        WorkflowModel seen =
                AutoRetry.peek(
                        agent(call(Map.of()), reader),
                        reader,
                        workflow(WorkflowModel.Status.FAILED, 3_000));

        assertThat(seen.getStatus()).isEqualTo(WorkflowModel.Status.RUNNING);
        verify(executor, never()).retry(anyString(), anyBoolean());
        verify(scope, never()).anyTask(any(), any());
    }

    @Test
    void aRetryThatThrowsStillCountsSoItCannotLoop() {
        TaskModel reader = reader("r1");
        doThrow(new RuntimeException("conflict")).when(executor).retry("wf-1", false);

        WorkflowModel seen =
                AutoRetry.apply(
                        agent(call(Map.of()), reader),
                        reader,
                        workflow(WorkflowModel.Status.FAILED, 60_000),
                        executor,
                        scope);

        assertThat(seen.getStatus()).isEqualTo(WorkflowModel.Status.FAILED);
        assertThat(reader.getOutputData()).containsEntry("autoRetries", Map.of("wf-1", 1));
    }

    @Test
    void theWaitTaskKeepsWaitingThroughARetryAndKeepsTheRecord() {
        when(scope.startedBy(org.mockito.ArgumentMatchers.any(), anyString())).thenReturn(true);
        AgentWorkflowWaitTask wait =
                new AgentWorkflowWaitTask(scope, mock(TimeLimitDeadline.class));
        TaskModel task = reader("w1");
        task.setTaskType(AgentWorkflowWaitTask.TASK_TYPE);
        task.setStartTime(System.currentTimeMillis());
        task.setInputData(new HashMap<>(Map.of("workflowId", "wf-1")));
        WorkflowModel agent = agent(call(Map.of()), task);
        WorkflowModel done = workflow(WorkflowModel.Status.COMPLETED, 0);
        done.setOutput(Map.of("host", "10.0.0.7"));
        when(executor.getWorkflow("wf-1", false))
                .thenReturn(workflow(WorkflowModel.Status.FAILED, 3_000))
                .thenReturn(workflow(WorkflowModel.Status.RUNNING, 0))
                .thenReturn(done);

        wait.start(agent, task, executor);
        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.IN_PROGRESS);
        wait.execute(agent, task, executor);

        verify(executor, times(1)).retry("wf-1", false);
        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData())
                .containsEntry("status", "COMPLETED")
                .containsEntry("autoRetries", Map.of("wf-1", 1));
    }

    @Test
    void aFailureNobodyReadIsRetriedByTheWaitAfterTheLoop() {
        AgentWorkflowEndWaitTask endWait =
                new AgentWorkflowEndWaitTask(mock(TimeLimitDeadline.class), scope);
        TaskModel task = reader("end-wait");
        task.setTaskType(AgentWorkflowEndWaitTask.TASK_TYPE);
        task.setInputData(new HashMap<>());
        WorkflowModel agent = agent(call(Map.of()), task);
        when(executor.getWorkflow("wf-1", false))
                .thenReturn(workflow(WorkflowModel.Status.FAILED, 60_000))
                .thenReturn(workflow(WorkflowModel.Status.RUNNING, 0));

        endWait.start(agent, task, executor);

        verify(executor).retry("wf-1", false);
        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.IN_PROGRESS);
        assertThat(task.getOutputData()).containsEntry("autoRetries", Map.of("wf-1", 1));
    }

    @Test
    void aFailedWorkflowThatTheAgentCancelledIsNotRetried() {
        when(scope.startedBy(any(), anyString())).thenReturn(true);
        TaskModel cancel = reader("cancel");
        cancel.setTaskType(AgentWorkflowCancelTask.TASK_TYPE);
        cancel.setInputData(new HashMap<>(Map.of("workflowId", "wf-1")));
        TaskModel later = reader("status");
        WorkflowModel agent = agent(call(Map.of()), cancel, later);
        when(executor.getWorkflow("wf-1", false))
                .thenReturn(workflow(WorkflowModel.Status.FAILED, 60_000));

        new AgentWorkflowCancelTask(scope).start(agent, cancel, executor);
        WorkflowModel seen =
                AutoRetry.apply(agent, later, executor.getWorkflow("wf-1", false), executor, scope);

        verify(executor, never()).terminateWorkflow(anyString(), anyString());
        verify(executor, never()).retry(anyString(), anyBoolean());
        assertThat(cancel.getOutputData())
                .containsEntry("status", "FAILED")
                .containsEntry("autoRetryStopped", List.of("wf-1"));
        assertThat(seen.getStatus()).isEqualTo(WorkflowModel.Status.FAILED);
    }

    @Test
    void theWaitAfterALoopStoppedAtTheLimitDoesNotRetryAFailedWorkflow() {
        AgentWorkflowEndWaitTask endWait =
                new AgentWorkflowEndWaitTask(mock(TimeLimitDeadline.class), scope);
        TaskModel task = reader("end-wait");
        task.setTaskType(AgentWorkflowEndWaitTask.TASK_TYPE);
        task.setInputData(new HashMap<>(Map.of("limitStop", true)));
        WorkflowModel agent = agent(call(Map.of()), task);
        when(executor.getWorkflow("wf-1", false))
                .thenReturn(workflow(WorkflowModel.Status.FAILED, 60_000));

        endWait.start(agent, task, executor);

        verify(executor, never()).retry(anyString(), anyBoolean());
        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData()).containsEntry("autoRetryStopped", List.of("wf-1"));
        List<?> results = (List<?>) task.getOutputData().get("startedWorkflows");
        assertThat(((Map<?, ?>) results.get(0)).get("status")).isEqualTo("FAILED");
    }
}
