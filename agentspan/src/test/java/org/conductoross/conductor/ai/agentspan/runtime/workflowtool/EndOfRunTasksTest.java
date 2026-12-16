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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EndOfRunTasksTest {

    private final WorkflowExecutor executor = mock(WorkflowExecutor.class);
    private final AgentWorkflowEndCheckTask check = new AgentWorkflowEndCheckTask();
    private final TimeLimitDeadline deadline = mock(TimeLimitDeadline.class);
    private final AgentWorkflowEndWaitTask wait =
            new AgentWorkflowEndWaitTask(deadline, mock(StartedWorkflowScope.class));

    private static TaskModel task(String id, String type, Map<String, Object> input) {
        TaskModel task = new TaskModel();
        task.setTaskId(id);
        task.setTaskType(type);
        task.setStatus(TaskModel.Status.SCHEDULED);
        task.setInputData(new HashMap<>(input));
        return task;
    }

    private static TaskModel call(String id, String workflowId) {
        TaskModel call = task(id, AgentWorkflowToolTask.TASK_TYPE, Map.of());
        call.setStatus(TaskModel.Status.COMPLETED);
        call.setOutputData(new HashMap<>(Map.of("workflowId", workflowId, "status", "RUNNING")));
        return call;
    }

    private static WorkflowModel agent(TaskModel... tasks) {
        WorkflowModel agent = new WorkflowModel();
        agent.setWorkflowId("agent-1");
        agent.setTasks(new ArrayList<>(List.of(tasks)));
        return agent;
    }

    private static WorkflowModel workflow(String id, WorkflowModel.Status status) {
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowId(id);
        workflow.setStatus(status);
        workflow.setWorkflowDefinition(
                new com.netflix.conductor.common.metadata.workflow.WorkflowDef());
        workflow.getWorkflowDefinition().setName("start_server");
        return workflow;
    }

    private TaskModel runCheck(WorkflowModel agent, Map<String, Object> input) {
        TaskModel task =
                task(
                        "check-" + agent.getTasks().size(),
                        AgentWorkflowEndCheckTask.TASK_TYPE,
                        input);
        agent.getTasks().add(task);
        check.start(agent, task, executor);
        return task;
    }

    // --- end-of-run check

    @Test
    void aTurnThatCallsToolsPasses() {
        WorkflowModel agent = agent(call("c1", "wf-1"));
        when(executor.getWorkflow("wf-1", false))
                .thenReturn(workflow("wf-1", WorkflowModel.Status.RUNNING));

        TaskModel task = runCheck(agent, Map.of("toolCalls", List.of(Map.of("name", "calc"))));

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData())
                .containsEntry("passed", true)
                .containsEntry("should_continue", false);
        verify(executor, never()).getWorkflow(anyString(), eq(false));
    }

    @Test
    void aFinalAnswerWithARunningWorkflowGetsAReminder() {
        WorkflowModel agent = agent(call("c1", "wf-1"));
        when(executor.getWorkflow("wf-1", false))
                .thenReturn(workflow("wf-1", WorkflowModel.Status.RUNNING));

        TaskModel task = runCheck(agent, Map.of());

        assertThat(task.getOutputData())
                .containsEntry("passed", false)
                .containsEntry("on_fail", "retry")
                .containsEntry("should_continue", true);
        assertThat((String) task.getOutputData().get("message"))
                .contains("start_server (wf-1)")
                .contains("wait_for_workflow")
                .contains("cancel_workflow");
    }

    @Test
    void aFailedWorkflowWithARetryToComeGetsAReminderButIsNotRetriedHere() {
        WorkflowModel agent = agent(call("c1", "wf-1"));
        WorkflowModel failed = workflow("wf-1", WorkflowModel.Status.FAILED);
        failed.setEndTime(System.currentTimeMillis() - 60_000);
        when(executor.getWorkflow("wf-1", false)).thenReturn(failed);

        TaskModel task = runCheck(agent, Map.of());

        assertThat(task.getOutputData()).containsEntry("on_fail", "retry");
        verify(executor, never()).retry(anyString(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    @Test
    void aDeletedWorkflowDoesNotHoldTheAgent() {
        WorkflowModel agent = agent(call("c1", "wf-1"));
        when(executor.getWorkflow("wf-1", false))
                .thenThrow(
                        new com.netflix.conductor.core.exception.NotFoundException(
                                "No such workflow found by id: wf-1"));

        assertThat(runCheck(agent, Map.of()).getOutputData()).containsEntry("on_fail", "pass");
    }

    @Test
    void aFinalAnswerAfterEveryWorkflowEndedPasses() {
        WorkflowModel agent = agent(call("c1", "wf-1"));
        when(executor.getWorkflow("wf-1", false))
                .thenReturn(workflow("wf-1", WorkflowModel.Status.COMPLETED));

        assertThat(runCheck(agent, Map.of()).getOutputData()).containsEntry("on_fail", "pass");
    }

    @Test
    void afterTwoRemindersTheCheckPassesAndDoesNotFailTheAgent() {
        WorkflowModel agent = agent(call("c1", "wf-1"));
        when(executor.getWorkflow("wf-1", false))
                .thenReturn(workflow("wf-1", WorkflowModel.Status.RUNNING));

        assertThat(runCheck(agent, Map.of()).getOutputData()).containsEntry("on_fail", "retry");
        assertThat(runCheck(agent, Map.of()).getOutputData()).containsEntry("on_fail", "retry");
        TaskModel third = runCheck(agent, Map.of());

        assertThat(third.getOutputData())
                .containsEntry("passed", true)
                .containsEntry("on_fail", "pass")
                .containsEntry("should_continue", false);
    }

    @Test
    void aWorkflowThatCannotBeReadCountsAsRunning() {
        WorkflowModel agent = agent(call("c1", "wf-1"));
        when(executor.getWorkflow("wf-1", false)).thenThrow(new RuntimeException("down"));

        assertThat(runCheck(agent, Map.of()).getOutputData()).containsEntry("on_fail", "retry");
    }

    // --- wait after the loop

    @Test
    void theWaitCompletesAtOnceWhenTheAgentStartedNoWorkflow() {
        TaskModel task = task("w1", AgentWorkflowEndWaitTask.TASK_TYPE, Map.of());

        wait.start(agent(), task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData()).isEqualTo(Map.of("startedWorkflows", List.of()));
    }

    @Test
    void theWaitWaitsUntilEveryStartedWorkflowEnds() {
        WorkflowModel agent = agent(call("c1", "wf-1"), call("c2", "wf-2"));
        WorkflowModel done = workflow("wf-1", WorkflowModel.Status.COMPLETED);
        done.setOutput(Map.of("host", "10.0.0.7"));
        when(executor.getWorkflow("wf-1", false)).thenReturn(done);
        when(executor.getWorkflow("wf-2", false))
                .thenReturn(workflow("wf-2", WorkflowModel.Status.RUNNING));
        TaskModel task = task("w1", AgentWorkflowEndWaitTask.TASK_TYPE, Map.of());

        wait.start(agent, task, executor);
        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.IN_PROGRESS);
        assertThat(wait.getEvaluationOffset(task, 30)).contains(5L);

        WorkflowModel failed = workflow("wf-2", WorkflowModel.Status.FAILED);
        failed.setReasonForIncompletion("disk full");
        when(executor.getWorkflow("wf-2", false)).thenReturn(failed);
        wait.execute(agent, task, executor);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(task.getOutputData().get("startedWorkflows"))
                .isEqualTo(
                        List.of(
                                Map.of(
                                        "workflowId", "wf-1",
                                        "status", "COMPLETED",
                                        "output", Map.of("host", "10.0.0.7")),
                                Map.of(
                                        "workflowId", "wf-2",
                                        "status", "FAILED",
                                        "reasonForIncompletion", "disk full")));
        verify(executor, never()).terminateWorkflow(anyString(), anyString());
    }

    @Test
    void aLoopStoppedAtTheLimitTerminatesTheRunningWorkflows() {
        WorkflowModel agent = agent(call("c1", "wf-1"));
        when(executor.getWorkflow("wf-1", false))
                .thenReturn(workflow("wf-1", WorkflowModel.Status.RUNNING))
                .thenReturn(workflow("wf-1", WorkflowModel.Status.TERMINATED));
        TaskModel task = task("w1", AgentWorkflowEndWaitTask.TASK_TYPE, Map.of("limitStop", true));

        wait.start(agent, task, executor);

        verify(executor).terminateWorkflow(eq("wf-1"), anyString());
        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
    }

    @Test
    void theWaitAfterANormalLoopEndStopsAtTheTimeLimit() {
        WorkflowModel agent = agent(call("c1", "wf-1"));
        when(executor.getWorkflow("wf-1", false))
                .thenReturn(workflow("wf-1", WorkflowModel.Status.RUNNING))
                .thenReturn(workflow("wf-1", WorkflowModel.Status.RUNNING))
                .thenReturn(workflow("wf-1", WorkflowModel.Status.TERMINATED));
        doAnswer(
                        invocation -> {
                            TaskModel t = invocation.getArgument(1);
                            t.addOutput("timeLimitDeadline", System.currentTimeMillis() + 60_000);
                            return null;
                        })
                .when(deadline)
                .remember(any(), any());
        TaskModel task = task("w1", AgentWorkflowEndWaitTask.TASK_TYPE, Map.of());

        wait.start(agent, task, executor);
        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.IN_PROGRESS);
        verify(executor, never()).terminateWorkflow(anyString(), anyString());

        task.addOutput("timeLimitDeadline", System.currentTimeMillis() - 1);
        wait.execute(agent, task, executor);

        verify(executor).terminateWorkflow(eq("wf-1"), anyString());
        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        List<?> results = (List<?>) task.getOutputData().get("startedWorkflows");
        assertThat(((Map<?, ?>) results.get(0)).get("status")).isEqualTo("TERMINATED");
    }
}
