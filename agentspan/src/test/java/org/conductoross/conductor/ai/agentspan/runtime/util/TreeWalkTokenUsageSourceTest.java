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
package org.conductoross.conductor.ai.agentspan.runtime.util;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.conductoross.conductor.ai.agentspan.runtime.workflowtool.AgentWorkflowToolTask;
import org.conductoross.conductor.ai.agentspan.runtime.workflowtool.StartedWorkflowResults;
import org.conductoross.conductor.ai.model.LLMResponse;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.common.run.AggregateTokenUsage;
import com.netflix.conductor.common.run.Workflow;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.service.WorkflowService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TreeWalkTokenUsageSourceTest {

    private final Map<String, Workflow> executions = new ConcurrentHashMap<>();
    private final WorkflowService workflowService = mock(WorkflowService.class);
    private final TreeWalkTokenUsageSource source =
            new TreeWalkTokenUsageSource(
                    workflowService, new AgentExecutionTokenUsageAggregator(workflowService));

    TreeWalkTokenUsageSourceTest() {
        when(workflowService.getExecutionStatus(anyString(), eq(true)))
                .thenAnswer(invocation -> executions.get(invocation.getArgument(0)));
        when(workflowService.getExecutionStatus(anyString(), eq(false)))
                .thenAnswer(invocation -> withoutTasks(executions.get(invocation.getArgument(0))));
    }

    @Test
    void subAgentUsageIsCountedAgainstTheRoot() {
        put(workflow("root", Workflow.WorkflowStatus.RUNNING, llm(200, 100, 300), sub("child")));
        put(workflow("child", Workflow.WorkflowStatus.COMPLETED, llm(500, 200, 700)));

        assertThat(source.get("root").getTotalTokens()).isEqualTo(1000L);
    }

    @Test
    void everyLlmTaskInTheWorkflowIsCounted() {
        // An agent loop call and a guardrail judge call in the same workflow.
        put(workflow("root", Workflow.WorkflowStatus.RUNNING, llm(100, 20, 120), llm(40, 10, 50)));

        assertThat(source.get("root").getTotalTokens()).isEqualTo(170L);
    }

    @Test
    void aWebSearchCallIsCounted() {
        // The web_search tool makes its own chat call; the search content is its input.
        Task search = llm(3000, 150, 3150);
        search.setTaskType("WEB_SEARCH");
        put(workflow("root", Workflow.WorkflowStatus.RUNNING, llm(100, 20, 120), search));

        assertThat(source.get("root").getTotalTokens()).isEqualTo(3270L);
    }

    @Test
    void providerWithoutTotalCountsPromptPlusCompletion() {
        put(workflow("root", Workflow.WorkflowStatus.RUNNING, llm(80, 20, 0)));

        assertThat(source.get("root"))
                .extracting(
                        AggregateTokenUsage::getPromptTokens,
                        AggregateTokenUsage::getCompletionTokens,
                        AggregateTokenUsage::getTotalTokens)
                .containsExactly(80L, 20L, 100L);
    }

    @Test
    void callWithoutUsageAddsZero() {
        Task noUsage = new Task();
        noUsage.setTaskType(TaskType.LLM_CHAT_COMPLETE.name());
        noUsage.setOutputData(Map.of("result", "hello"));
        put(workflow("root", Workflow.WorkflowStatus.RUNNING, llm(10, 2, 12), noUsage));

        assertThat(source.get("root").getTotalTokens()).isEqualTo(12L);
    }

    @Test
    void missingRootCountsZero() {
        assertThat(source.get("gone").getTotalTokens()).isZero();
    }

    @Test
    void finishedSubWorkflowIsReadWithItsTasksOnce() {
        put(workflow("root", Workflow.WorkflowStatus.RUNNING, llm(10, 2, 12), sub("done")));
        put(workflow("done", Workflow.WorkflowStatus.COMPLETED, llm(20, 4, 24)));

        assertThat(source.get("root").getTotalTokens()).isEqualTo(36L);
        assertThat(source.get("root").getTotalTokens()).isEqualTo(36L);
        assertThat(source.get("root").getTotalTokens()).isEqualTo(36L);

        verify(workflowService, times(1)).getExecutionStatus("done", true);
    }

    @Test
    void runningSubWorkflowIsReadEveryTime() {
        put(workflow("root", Workflow.WorkflowStatus.RUNNING, sub("busy")));
        put(workflow("busy", Workflow.WorkflowStatus.RUNNING, llm(20, 4, 24)));
        assertThat(source.get("root").getTotalTokens()).isEqualTo(24L);

        put(workflow("busy", Workflow.WorkflowStatus.RUNNING, llm(20, 4, 24), llm(30, 6, 36)));
        assertThat(source.get("root").getTotalTokens()).isEqualTo(60L);

        verify(workflowService, times(2)).getExecutionStatus("busy", true);
        verify(workflowService, never()).getExecutionStatus("busy", false);
    }

    @Test
    void retriedSubWorkflowIsReadAgain() {
        put(workflow("root", Workflow.WorkflowStatus.RUNNING, sub("child")));
        Workflow failed = workflow("child", Workflow.WorkflowStatus.FAILED, llm(20, 4, 24));
        failed.setUpdateTime(1L);
        put(failed);
        assertThat(source.get("root").getTotalTokens()).isEqualTo(24L);

        // A retry reopens the sub-workflow and adds turns.
        Workflow retried =
                workflow(
                        "child", Workflow.WorkflowStatus.COMPLETED, llm(20, 4, 24), llm(30, 6, 36));
        retried.setUpdateTime(2L);
        put(retried);

        assertThat(source.get("root").getTotalTokens()).isEqualTo(60L);
    }

    @Test
    void cachedSubtotalIsNotChangedByLaterSums() {
        put(workflow("root", Workflow.WorkflowStatus.RUNNING, llm(10, 2, 12), sub("done")));
        put(workflow("done", Workflow.WorkflowStatus.COMPLETED, llm(20, 4, 24)));

        source.get("root");
        AggregateTokenUsage first = source.get("root");
        first.setTotalTokens(999L);

        assertThat(source.get("root").getTotalTokens()).isEqualTo(36L);
    }

    @Test
    void rootInMemoryIsNotReadFromStorage() {
        put(workflow("child", Workflow.WorkflowStatus.COMPLETED, llm(500, 200, 700)));
        WorkflowModel root = new WorkflowModel();
        root.setWorkflowId("root");
        TaskModel call = new TaskModel();
        call.setTaskType(TaskType.LLM_CHAT_COMPLETE.name());
        call.setOutputData(
                new HashMap<>(
                        Map.of(
                                LLMResponse.PROMPT_TOKENS, 200L,
                                LLMResponse.COMPLETION_TOKENS, 100L,
                                LLMResponse.TOKEN_USED, 300L)));
        TaskModel subAgent = new TaskModel();
        subAgent.setTaskType(TaskType.SUB_WORKFLOW.name());
        subAgent.setSubWorkflowId("child");
        root.setTasks(List.of(call, subAgent));

        assertThat(source.get(root).getTotalTokens()).isEqualTo(1000L);
        verify(workflowService, never()).getExecutionStatus(eq("root"), eq(true));
        verify(workflowService, never()).getExecutionStatus(eq("root"), eq(false));
    }

    @Test
    void finishedSubtotalIsNotCachedWhenAReadUnderItFailed() {
        put(workflow("root", Workflow.WorkflowStatus.RUNNING, sub("done")));
        put(workflow("done", Workflow.WorkflowStatus.COMPLETED, llm(20, 4, 24), sub("lost")));
        // "lost" cannot be read the first time.
        assertThat(source.get("root").getTotalTokens()).isEqualTo(24L);

        put(workflow("lost", Workflow.WorkflowStatus.COMPLETED, llm(30, 6, 36)));
        assertThat(source.get("root").getTotalTokens()).isEqualTo(60L);

        verify(workflowService, times(2)).getExecutionStatus("done", true);
    }

    @Test
    void aWorkflowStartedByAWorkflowToolIsCounted() {
        put(workflow("root", Workflow.WorkflowStatus.RUNNING, llm(200, 100, 300), call("started")));
        put(workflow("started", Workflow.WorkflowStatus.COMPLETED, llm(50, 10, 60)));

        assertThat(source.get("root").getTotalTokens()).isEqualTo(360L);
    }

    @Test
    void aStillRunningStartedWorkflowIsCountedAfterTheCallReturnedAHandle() {
        put(workflow("root", Workflow.WorkflowStatus.RUNNING, call("started")));
        put(workflow("started", Workflow.WorkflowStatus.RUNNING, llm(50, 10, 60)));
        assertThat(source.get("root").getTotalTokens()).isEqualTo(60L);

        put(workflow("started", Workflow.WorkflowStatus.RUNNING, llm(50, 10, 60), llm(30, 10, 40)));
        assertThat(source.get("root").getTotalTokens()).isEqualTo(100L);
    }

    @Test
    void aStartedWorkflowAndItsSubWorkflowsAreCountedOnceAcrossCompanionCalls() {
        put(
                workflow(
                        "root",
                        Workflow.WorkflowStatus.RUNNING,
                        call("started"),
                        companion("started")));
        put(workflow("started", Workflow.WorkflowStatus.COMPLETED, sub("nested")));
        put(workflow("nested", Workflow.WorkflowStatus.COMPLETED, llm(20, 4, 24)));

        assertThat(source.get("root").getTotalTokens()).isEqualTo(24L);
    }

    @Test
    void aStartedWorkflowOfAnInMemoryRootIsCounted() {
        put(workflow("started", Workflow.WorkflowStatus.COMPLETED, llm(50, 10, 60)));
        WorkflowModel root = new WorkflowModel();
        root.setWorkflowId("root");
        TaskModel call = new TaskModel();
        call.setTaskType(AgentWorkflowToolTask.TASK_TYPE);
        call.setOutputData(new HashMap<>(Map.of(StartedWorkflowResults.WORKFLOW_ID, "started")));
        root.setTasks(List.of(call));

        assertThat(source.get(root).getTotalTokens()).isEqualTo(60L);
    }

    private void put(Workflow workflow) {
        executions.put(workflow.getWorkflowId(), workflow);
    }

    private static Workflow workflow(String id, Workflow.WorkflowStatus status, Task... tasks) {
        Workflow workflow = new Workflow();
        workflow.setWorkflowId(id);
        workflow.setStatus(status);
        workflow.setTasks(List.of(tasks));
        return workflow;
    }

    private static Workflow withoutTasks(Workflow workflow) {
        if (workflow == null) {
            return null;
        }
        Workflow light = new Workflow();
        light.setWorkflowId(workflow.getWorkflowId());
        light.setStatus(workflow.getStatus());
        light.setUpdateTime(workflow.getUpdateTime());
        light.setParentWorkflowId(workflow.getParentWorkflowId());
        return light;
    }

    private static Task llm(long prompt, long completion, long total) {
        Task task = new Task();
        task.setTaskType(TaskType.LLM_CHAT_COMPLETE.name());
        Map<String, Object> output = new HashMap<>();
        output.put(LLMResponse.PROMPT_TOKENS, prompt);
        output.put(LLMResponse.COMPLETION_TOKENS, completion);
        output.put(LLMResponse.TOKEN_USED, total);
        task.setOutputData(output);
        return task;
    }

    private static Task call(String startedId) {
        Task task = new Task();
        task.setTaskType(AgentWorkflowToolTask.TASK_TYPE);
        task.setOutputData(new HashMap<>(Map.of(StartedWorkflowResults.WORKFLOW_ID, startedId)));
        return task;
    }

    /** A status, wait, cancel or retry call: its output names a workflow it did not start. */
    private static Task companion(String workflowId) {
        Task task = new Task();
        task.setTaskType("AGENT_WORKFLOW_WAIT");
        task.setOutputData(new HashMap<>(Map.of(StartedWorkflowResults.WORKFLOW_ID, workflowId)));
        return task;
    }

    private static Task sub(String childId) {
        Task task = new Task();
        task.setTaskType(TaskType.SUB_WORKFLOW.name());
        task.setSubWorkflowId(childId);
        return task;
    }
}
