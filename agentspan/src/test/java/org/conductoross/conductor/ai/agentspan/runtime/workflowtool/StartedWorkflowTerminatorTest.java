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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.netflix.conductor.core.exception.NotFoundException;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class StartedWorkflowTerminatorTest {

    private final WorkflowExecutor executor = mock(WorkflowExecutor.class);
    private final StartedWorkflowTerminator terminator = new StartedWorkflowTerminator(executor);

    private static TaskModel call(String workflowId) {
        TaskModel call = new TaskModel();
        call.setTaskId("call-" + workflowId);
        call.setTaskType(AgentWorkflowToolTask.TASK_TYPE);
        call.setStatus(TaskModel.Status.COMPLETED);
        call.setOutputData(new HashMap<>(Map.of("workflowId", workflowId, "status", "RUNNING")));
        return call;
    }

    private static WorkflowModel agent(WorkflowModel.Status status, TaskModel... tasks) {
        WorkflowModel agent = new WorkflowModel();
        agent.setWorkflowId("agent-1");
        agent.setStatus(status);
        agent.setReasonForIncompletion("stopped by user");
        agent.setTasks(new ArrayList<>(List.of(tasks)));
        return agent;
    }

    private static WorkflowModel workflow(String id, WorkflowModel.Status status) {
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowId(id);
        workflow.setStatus(status);
        return workflow;
    }

    @ParameterizedTest
    @EnumSource(
            value = WorkflowModel.Status.class,
            names = {"TERMINATED", "FAILED", "TIMED_OUT"})
    void aStoppedAgentTerminatesOnlyItsRunningWorkflows(WorkflowModel.Status agentStatus) {
        when(executor.getWorkflow("wf-1", false))
                .thenReturn(workflow("wf-1", WorkflowModel.Status.RUNNING));
        when(executor.getWorkflow("wf-2", false))
                .thenReturn(workflow("wf-2", WorkflowModel.Status.COMPLETED));

        terminator.onWorkflowTerminatedIfEnabled(agent(agentStatus, call("wf-1"), call("wf-2")));

        verify(executor)
                .terminateWorkflow(
                        "wf-1",
                        "Agent workflow agent-1 ended as " + agentStatus + ": stopped by user");
        verify(executor, never()).terminateWorkflow(eq("wf-2"), anyString());
    }

    @Test
    void aWorkflowThatStartedNoWorkflowIsNotRead() {
        terminator.onWorkflowTerminatedIfEnabled(agent(WorkflowModel.Status.TERMINATED));

        verifyNoInteractions(executor);
    }

    @Test
    void aCompletedAgentTerminatesNothing() {
        terminator.onWorkflowCompletedIfEnabled(
                agent(WorkflowModel.Status.COMPLETED, call("wf-1")));

        verifyNoInteractions(executor);
    }

    @Test
    void aFailedReadDoesNotStopTheOtherTerminations() {
        when(executor.getWorkflow("wf-1", false)).thenThrow(new RuntimeException("down"));
        when(executor.getWorkflow("wf-2", false))
                .thenReturn(workflow("wf-2", WorkflowModel.Status.RUNNING));

        terminator.onWorkflowTerminatedIfEnabled(
                agent(WorkflowModel.Status.TERMINATED, call("wf-1"), call("wf-2")));

        verify(executor).terminateWorkflow(eq("wf-2"), anyString());
        verify(executor, never()).terminateWorkflow(eq("wf-1"), anyString());
    }

    @Test
    void aWorkflowStartedWhileTheAgentWasStoppedIsFoundByItsTaskAndTerminated() {
        TaskModel unsaved = call("x");
        unsaved.setTaskId("call-unsaved");
        unsaved.setStatus(TaskModel.Status.CANCELED);
        unsaved.setOutputData(new HashMap<>());
        String id = AgentWorkflowToolTask.startedWorkflowId(unsaved);
        when(executor.getWorkflow(id, false))
                .thenReturn(workflow(id, WorkflowModel.Status.RUNNING));

        terminator.onWorkflowTerminatedIfEnabled(agent(WorkflowModel.Status.TERMINATED, unsaved));

        verify(executor).terminateWorkflow(eq(id), anyString());
    }

    @Test
    void aCallTaskThatStartedNothingIsSkipped() {
        TaskModel unsaved = call("x");
        unsaved.setTaskId("call-unsaved");
        unsaved.setStatus(TaskModel.Status.CANCELED);
        unsaved.setOutputData(new HashMap<>());
        String id = AgentWorkflowToolTask.startedWorkflowId(unsaved);
        when(executor.getWorkflow(id, false)).thenThrow(new NotFoundException("no workflow"));

        terminator.onWorkflowTerminatedIfEnabled(agent(WorkflowModel.Status.TERMINATED, unsaved));

        verify(executor, never()).terminateWorkflow(anyString(), anyString());
    }
}
