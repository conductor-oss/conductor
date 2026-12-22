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
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.netflix.conductor.core.exception.NotFoundException;
import com.netflix.conductor.core.exception.TransientException;
import com.netflix.conductor.core.execution.StartWorkflowInput;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentWorkflowToolTaskTest {

    private final WorkflowExecutor executor = mock(WorkflowExecutor.class);
    private final TimeLimitDeadline deadline = mock(TimeLimitDeadline.class);
    private final AgentWorkflowToolTask callTask =
            new AgentWorkflowToolTask(deadline, mock(StartedWorkflowScope.class));
    private final WorkflowModel agent = agentWorkflow();

    private static WorkflowModel agentWorkflow() {
        WorkflowModel agent = new WorkflowModel();
        agent.setWorkflowId("agent-1");
        agent.setCorrelationId("corr-1");
        agent.setTaskToDomain(Map.of("worker", "blue"));
        return agent;
    }

    private static TaskModel callTask(Map<String, Object> input) {
        TaskModel task = new TaskModel();
        task.setTaskId("call-1");
        task.setTaskType(AgentWorkflowToolTask.TASK_TYPE);
        task.setStatus(TaskModel.Status.SCHEDULED);
        task.setStartTime(System.currentTimeMillis());
        task.setInputData(new HashMap<>(input));
        return task;
    }

    private static Map<String, Object> input(Object syncWaitSeconds) {
        Map<String, Object> input = new HashMap<>();
        input.put(AgentWorkflowToolTask.WORKFLOW_NAME_INPUT, "start_server");
        input.put(AgentWorkflowToolTask.VERSION_INPUT, 3);
        input.put(AgentWorkflowToolTask.WORKFLOW_INPUT, Map.of("region", "us-east-1"));
        if (syncWaitSeconds != null) {
            input.put(AgentWorkflowToolTask.SYNC_WAIT_INPUT, syncWaitSeconds);
        }
        return input;
    }

    private static WorkflowModel started(WorkflowModel.Status status) {
        WorkflowModel started = new WorkflowModel();
        started.setWorkflowId("wf-1");
        started.setStatus(status);
        return started;
    }

    private void startsAndReads(WorkflowModel started) {
        when(executor.startWorkflowIdempotent(any()))
                .thenReturn(started(WorkflowModel.Status.RUNNING));
        when(executor.getWorkflow("wf-1", false)).thenReturn(started);
    }

    @Test
    void workflowThatCompletesInTheSyncWaitGivesItsOutput() {
        WorkflowModel done = started(WorkflowModel.Status.COMPLETED);
        done.setOutput(Map.of("price", 42));
        startsAndReads(done);
        TaskModel task = callTask(input(null));

        callTask.start(agent, task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData())
                .isEqualTo(
                        Map.of(
                                "workflowId", "wf-1",
                                "status", "COMPLETED",
                                "output", Map.of("price", 42)));
    }

    @Test
    void runningWorkflowWithinTheSyncWaitIsCheckedAgainEverySecond() {
        startsAndReads(started(WorkflowModel.Status.RUNNING));
        TaskModel task = callTask(input(null));

        callTask.start(agent, task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.IN_PROGRESS);
        assertThat(task.getOutputData()).containsEntry("workflowId", "wf-1");
        assertThat(callTask.getEvaluationOffset(task, 30)).contains(1L);
    }

    @Test
    void laterRunCompletesWhenTheWorkflowEnds() {
        startsAndReads(started(WorkflowModel.Status.RUNNING));
        TaskModel task = callTask(input(null));
        callTask.start(agent, task, executor);

        WorkflowModel done = started(WorkflowModel.Status.COMPLETED);
        done.setOutput(Map.of("host", "10.0.0.7"));
        when(executor.getWorkflow("wf-1", false)).thenReturn(done);
        callTask.execute(agent, task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData()).containsEntry("output", Map.of("host", "10.0.0.7"));
        verify(executor, times(1)).startWorkflowIdempotent(any());
    }

    @Test
    void runningWorkflowAtTheTimeLimitGivesAHandle() {
        startsAndReads(started(WorkflowModel.Status.RUNNING));
        TaskModel task = callTask(input(600));
        doAnswer(
                        call -> {
                            task.addOutput(
                                    TimeLimitDeadline.OUTPUT_KEY, System.currentTimeMillis() - 1);
                            return null;
                        })
                .when(deadline)
                .remember(agent, task);

        callTask.start(agent, task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData())
                .isEqualTo(Map.of("workflowId", "wf-1", "status", "RUNNING"));
    }

    @Test
    void runningWorkflowAfterTheSyncWaitGivesAHandle() {
        startsAndReads(started(WorkflowModel.Status.RUNNING));
        TaskModel task = callTask(input(10));
        callTask.start(agent, task, executor);

        task.setStartTime(System.currentTimeMillis() - 11_000);
        callTask.execute(agent, task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData())
                .isEqualTo(Map.of("workflowId", "wf-1", "status", "RUNNING"));
    }

    @Test
    void syncWaitZeroGivesAHandleAtOnce() {
        startsAndReads(started(WorkflowModel.Status.RUNNING));
        TaskModel task = callTask(input(0));

        callTask.start(agent, task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData())
                .isEqualTo(Map.of("workflowId", "wf-1", "status", "RUNNING"));
    }

    @Test
    void failedWorkflowIsAResultAndIsStartedOnce() {
        WorkflowModel failed = started(WorkflowModel.Status.FAILED);
        failed.setReasonForIncompletion("quota exceeded");
        startsAndReads(failed);
        Map<String, Object> input = input(null);
        input.put("autoRetryCount", 0);
        TaskModel task = callTask(input);

        callTask.start(agent, task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData())
                .isEqualTo(
                        Map.of(
                                "workflowId", "wf-1",
                                "status", "FAILED",
                                "reasonForIncompletion", "quota exceeded"));
        verify(executor, times(1)).startWorkflowIdempotent(any());
    }

    @Test
    void failedWorkflowInTheSyncWaitIsRetriedFromTheFailedTask() {
        WorkflowModel failed = started(WorkflowModel.Status.FAILED);
        failed.setEndTime(System.currentTimeMillis() - 3_000);
        WorkflowModel done = started(WorkflowModel.Status.COMPLETED);
        done.setOutput(Map.of("price", 42));
        when(executor.startWorkflowIdempotent(any()))
                .thenReturn(started(WorkflowModel.Status.RUNNING));
        when(executor.getWorkflow("wf-1", false))
                .thenReturn(failed)
                .thenReturn(started(WorkflowModel.Status.RUNNING))
                .thenReturn(done);
        TaskModel task = callTask(input(null));

        callTask.start(agent, task, executor);
        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.IN_PROGRESS);
        callTask.execute(agent, task, executor);

        verify(executor).retry("wf-1", false);
        verify(executor, times(1)).startWorkflowIdempotent(any());
        assertThat(task.getOutputData())
                .containsEntry("status", "COMPLETED")
                .containsEntry("output", Map.of("price", 42))
                .containsEntry("autoRetries", Map.of("wf-1", 1));
    }

    @Test
    void onlyTheWorkflowInputReachesTheWorkflowAndThereIsNoParent() {
        startsAndReads(started(WorkflowModel.Status.RUNNING));
        TaskModel task = callTask(input(null));

        callTask.start(agent, task, executor);

        ArgumentCaptor<StartWorkflowInput> captor =
                ArgumentCaptor.forClass(StartWorkflowInput.class);
        verify(executor).startWorkflowIdempotent(captor.capture());
        StartWorkflowInput start = captor.getValue();
        assertThat(start.getName()).isEqualTo("start_server");
        assertThat(start.getVersion()).isEqualTo(3);
        assertThat(start.getWorkflowInput()).isEqualTo(Map.of("region", "us-east-1"));
        assertThat(start.getParentWorkflowId()).isNull();
        assertThat(start.getParentWorkflowTaskId()).isNull();
        assertThat(start.getCorrelationId()).isEqualTo("corr-1");
        assertThat(start.getTaskToDomain()).isEqualTo(Map.of("worker", "blue"));
        assertThat(start.getWorkflowId()).isEqualTo(AgentWorkflowToolTask.startedWorkflowId(task));
    }

    @Test
    void aRunOfTheSameTaskAfterAnErrorStartsWithTheSameWorkflowId() {
        when(executor.startWorkflowIdempotent(any()))
                .thenThrow(new TransientException("store down"))
                .thenReturn(started(WorkflowModel.Status.RUNNING));
        when(executor.getWorkflow("wf-1", false)).thenReturn(started(WorkflowModel.Status.RUNNING));
        TaskModel task = callTask(input(null));

        callTask.start(agent, task, executor);
        callTask.start(agent, task, executor);

        ArgumentCaptor<StartWorkflowInput> captor =
                ArgumentCaptor.forClass(StartWorkflowInput.class);
        verify(executor, times(2)).startWorkflowIdempotent(captor.capture());
        assertThat(captor.getAllValues())
                .extracting(StartWorkflowInput::getWorkflowId)
                .containsOnly(AgentWorkflowToolTask.startedWorkflowId(task));
        assertThat(task.getOutputData()).containsEntry("workflowId", "wf-1");
    }

    @Test
    void eachCallTaskGetsItsOwnWorkflowId() {
        TaskModel first = callTask(input(null));
        TaskModel second = callTask(input(null));
        second.setTaskId("call-2");

        assertThat(AgentWorkflowToolTask.startedWorkflowId(first))
                .isEqualTo(AgentWorkflowToolTask.startedWorkflowId(callTask(input(null))))
                .isNotEqualTo(AgentWorkflowToolTask.startedWorkflowId(second));
    }

    @Test
    void workflowThatCannotStartIsAnErrorResult() {
        when(executor.startWorkflowIdempotent(any()))
                .thenThrow(new IllegalArgumentException("input does not match the schema"));
        TaskModel task = callTask(input(null));

        callTask.start(agent, task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData())
                .isEqualTo(
                        Map.of(
                                "error",
                                "Could not start workflow start_server: input does not match the schema"));
    }

    @Test
    void transientStartErrorLeavesTheTaskScheduled() {
        when(executor.startWorkflowIdempotent(any()))
                .thenThrow(new TransientException("store down"));
        TaskModel task = callTask(input(null));

        callTask.start(agent, task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.SCHEDULED);
        assertThat(task.getOutputData()).doesNotContainKey("workflowId");
    }

    @Test
    void failedStatusReadIsTriedAgain() {
        startsAndReads(started(WorkflowModel.Status.RUNNING));
        TaskModel task = callTask(input(null));
        callTask.start(agent, task, executor);

        when(executor.getWorkflow("wf-1", false)).thenThrow(new RuntimeException("timeout"));
        callTask.execute(agent, task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.IN_PROGRESS);
    }

    @Test
    void aStatusReadThatKeepsFailingGivesAnErrorAfterTheSyncWait() {
        startsAndReads(started(WorkflowModel.Status.RUNNING));
        TaskModel task = callTask(input(null));
        callTask.start(agent, task, executor);

        when(executor.getWorkflow("wf-1", false)).thenThrow(new RuntimeException("timeout"));
        task.setStartTime(System.currentTimeMillis() - 11_000);
        callTask.execute(agent, task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData())
                .containsEntry("workflowId", "wf-1")
                .containsEntry("error", "Could not read the started workflow: timeout");
    }

    @Test
    void deletedWorkflowIsAnErrorResult() {
        startsAndReads(started(WorkflowModel.Status.RUNNING));
        TaskModel task = callTask(input(null));
        callTask.start(agent, task, executor);

        when(executor.getWorkflow("wf-1", false)).thenThrow(new NotFoundException("gone"));
        callTask.execute(agent, task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData())
                .isEqualTo(
                        Map.of(
                                "workflowId",
                                "wf-1",
                                "error",
                                "The started workflow no longer exists"));
    }

    @Test
    void missingWorkflowNameIsAnErrorResultAndStartsNothing() {
        TaskModel task = callTask(Map.of());

        callTask.start(agent, task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData()).containsKey("error");
        verify(executor, never()).startWorkflowIdempotent(any());
    }

    @Test
    void aWorkflowStartedAfterTheAgentEndedIsTerminatedAtOnce() {
        startsAndReads(started(WorkflowModel.Status.RUNNING));
        WorkflowModel ended = agentWorkflow();
        ended.setStatus(WorkflowModel.Status.TERMINATED);
        when(executor.getWorkflow("agent-1", false)).thenReturn(ended);
        TaskModel task = callTask(input(null));

        callTask.start(agent, task, executor);

        verify(executor).terminateWorkflow(eq("wf-1"), anyString());
        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData())
                .containsEntry("workflowId", "wf-1")
                .containsEntry("error", "The agent workflow ended");
    }
}
