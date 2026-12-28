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
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.agentspan.runtime.util.RootWorkflowResolver;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.run.Workflow;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.service.WorkflowService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StartedWorkflowScopeTest {

    private final RootWorkflowResolver resolver = mock(RootWorkflowResolver.class);
    private final WorkflowService workflowService = mock(WorkflowService.class);
    private final StartedWorkflowScope scope = new StartedWorkflowScope(resolver, workflowService);

    private static TaskModel callModel(String startedId) {
        TaskModel task = new TaskModel();
        task.setTaskType(AgentWorkflowToolTask.TASK_TYPE);
        task.setOutputData(Map.of("workflowId", startedId));
        return task;
    }

    private static Task call(String startedId) {
        Task task = new Task();
        task.setTaskType(AgentWorkflowToolTask.TASK_TYPE);
        task.setOutputData(Map.of("workflowId", startedId));
        return task;
    }

    private static Task subWorkflow(String id) {
        Task task = new Task();
        task.setTaskType("SUB_WORKFLOW");
        task.setSubWorkflowId(id);
        return task;
    }

    private static WorkflowModel agent(String id, String parentId, TaskModel... tasks) {
        WorkflowModel agent = new WorkflowModel();
        agent.setWorkflowId(id);
        agent.setParentWorkflowId(parentId);
        agent.setTasks(new ArrayList<>(List.of(tasks)));
        return agent;
    }

    private void stored(String id, Task... tasks) {
        Workflow workflow = new Workflow();
        workflow.setWorkflowId(id);
        workflow.setTasks(new ArrayList<>(List.of(tasks)));
        when(workflowService.getExecutionStatus(id, true)).thenReturn(workflow);
    }

    @Test
    void workflowStartedByTheAgentItselfIsFoundWithoutAnyRead() {
        WorkflowModel agent = agent("agent", null, callModel("wf-1"));

        assertThat(scope.startedBy(agent, "wf-1")).isTrue();
        verify(workflowService, never()).getExecutionStatus(anyString(), anyBoolean());
    }

    @Test
    void workflowStartedByAnotherAgentOfTheSameExecutionIsFound() {
        // root -> sub-agent "agent" (the caller) and sub-agent "sibling", which started wf-2.
        WorkflowModel agent = agent("agent", "root");
        when(resolver.rootOf("agent", "root")).thenReturn("root");
        stored("root", subWorkflow("agent"), subWorkflow("sibling"));
        stored("sibling", call("wf-2"));

        assertThat(scope.startedBy(agent, "wf-2")).isTrue();
        // The caller's own tasks were in memory; it is not read again.
        verify(workflowService, never()).getExecutionStatus("agent", true);
    }

    @Test
    void anyTaskChecksTheTasksOfOtherAgentsOfTheExecution() {
        WorkflowModel agent = agent("agent", "root");
        when(resolver.rootOf("agent", "root")).thenReturn("root");
        Task cancel = new Task();
        cancel.setTaskType(AgentWorkflowCancelTask.TASK_TYPE);
        cancel.setOutputData(Map.of("autoRetryStopped", List.of("wf-2")));
        stored("root", subWorkflow("agent"), subWorkflow("sibling"));
        stored("sibling", cancel);

        assertThat(
                        scope.anyTask(
                                agent,
                                (type, output) ->
                                        output.get("autoRetryStopped") instanceof List<?> ids
                                                && ids.contains("wf-2")))
                .isTrue();
    }

    @Test
    void unknownWorkflowIsNotInScope() {
        WorkflowModel agent = agent("agent", null, callModel("wf-1"));
        when(resolver.rootOf("agent", null)).thenReturn("agent");

        assertThat(scope.startedBy(agent, "unknown")).isFalse();
    }

    @Test
    void workflowStartedByAnotherExecutionIsNotInScope() {
        // Another execution started wf-9; this tree never did.
        stored("other-root", call("wf-9"));
        WorkflowModel agent = agent("agent", "root");
        when(resolver.rootOf("agent", "root")).thenReturn("root");
        stored("root", subWorkflow("agent"));

        assertThat(scope.startedBy(agent, "wf-9")).isFalse();
        verify(workflowService, never()).getExecutionStatus("other-root", true);
    }

    @Test
    void subAgentsOfTheCallerAreChecked() {
        TaskModel subAgent = new TaskModel();
        subAgent.setTaskType("SUB_WORKFLOW");
        subAgent.setSubWorkflowId("child");
        WorkflowModel agent = agent("agent", null, subAgent);
        when(resolver.rootOf("agent", null)).thenReturn("agent");
        stored("child", call("wf-3"));

        assertThat(scope.startedBy(agent, "wf-3")).isTrue();
    }
}
