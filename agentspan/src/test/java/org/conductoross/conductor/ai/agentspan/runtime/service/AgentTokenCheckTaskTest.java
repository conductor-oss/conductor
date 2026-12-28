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
package org.conductoross.conductor.ai.agentspan.runtime.service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.agentspan.runtime.util.ExecutionLimits;
import org.conductoross.conductor.ai.agentspan.runtime.util.RootWorkflowResolver;
import org.conductoross.conductor.ai.agentspan.runtime.util.TokenUsageSource;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.run.AggregateTokenUsage;
import com.netflix.conductor.common.run.Workflow;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.service.WorkflowService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentTokenCheckTaskTest {

    private final TokenUsageSource usageSource = mock(TokenUsageSource.class);
    private final RootWorkflowResolver resolver = mock(RootWorkflowResolver.class);
    private final WorkflowService workflowService = mock(WorkflowService.class);
    private final AgentTokenCheckTask check =
            new AgentTokenCheckTask(usageSource, resolver, workflowService);

    AgentTokenCheckTaskTest() {
        when(resolver.rootOf("root", null)).thenReturn("root");
        when(resolver.rootOf("child", "root")).thenReturn("root");
    }

    @Test
    void noLimitsNeverStopsAndReadsNothing() {
        Map<String, Object> out = run(workflow("child", "root", null), Map.of());

        assertThat(out).containsEntry("stop", false).doesNotContainKey("token_usage");
        verify(usageSource, never()).get(anyString());
        verify(usageSource, never()).get(any(WorkflowModel.class));
        verify(workflowService, never()).getExecutionStatus(anyString(), anyBoolean());
    }

    @Test
    void aSubAgentCheckForATerminationWorkerOutsideALimitDoesNotReadTheRootLimits() {
        usage(10, 2, 12);

        Map<String, Object> out =
                run(workflow("child", "root", null), Map.of("needsTokenUsage", true));

        assertThat(out).containsEntry("stop", false).containsKey("token_usage");
        verify(workflowService, never()).getExecutionStatus("root", false);
    }

    @Test
    void noLimitsStillCountsForATerminationWorker() {
        usage(1_000_000, 1_000_000, 2_000_000);

        Map<String, Object> out =
                run(workflow("root", null, null), Map.of("needsTokenUsage", true));

        assertThat(out).containsEntry("stop", false);
        assertThat(out.get("token_usage"))
                .isEqualTo(
                        Map.of(
                                "prompt_tokens", 1_000_000L,
                                "completion_tokens", 1_000_000L,
                                "total_tokens", 2_000_000L));
    }

    @Test
    void underTheLimitGoesOn() {
        usage(50, 20, 70);

        assertThat(run(workflow("root", null, new ExecutionLimits(100, null, null, null))))
                .containsEntry("stop", false);
    }

    @Test
    void rootTotalLimitStopsTheExecution() {
        usage(80, 20, 100);

        Map<String, Object> out =
                run(workflow("root", null, new ExecutionLimits(100, null, null, null)));

        assertThat(out)
                .containsEntry("stop", true)
                .containsEntry("reason", "Total tokens (100) >= limit (100)");
    }

    @Test
    void rootPromptLimitStopsTheExecution() {
        usage(60, 5, 65);

        assertThat(run(workflow("root", null, new ExecutionLimits(null, 50, null, null))))
                .containsEntry("reason", "Prompt tokens (60) >= limit (50)");
    }

    @Test
    void rootCompletionLimitStopsTheExecution() {
        usage(5, 12, 17);

        assertThat(run(workflow("root", null, new ExecutionLimits(null, null, 10, null))))
                .containsEntry("reason", "Completion tokens (12) >= limit (10)");
    }

    @Test
    void subAgentSeesTheRootLimit() {
        rootWithLimits(new ExecutionLimits(2000, null, null, null));
        usage(1500, 600, 2100);

        Map<String, Object> out = run(workflow("child", "root", null));

        assertThat(out).containsEntry("stop", true);
    }

    @Test
    void underAPlainWorkflowRootTheAgentsOwnLimitsApply() {
        rootWithLimits(null);
        usage(900, 200, 1100);

        Map<String, Object> out =
                run(workflow("child", "root", new ExecutionLimits(1000, null, null, null)));

        assertThat(out)
                .containsEntry("stop", true)
                .containsEntry("reason", "Total tokens (1100) >= limit (1000)")
                .doesNotContainKey("scope");
    }

    @Test
    void aSubAgentReadsTheRootLimitsAgainAfterARestartWithNewLimits() {
        usage(1000, 100, 1100);
        rootWithLimits(new ExecutionLimits(1000, null, null, null));
        assertThat(run(workflow("child", "root", null))).containsEntry("stop", true);

        // A restart with the latest definitions keeps the root id and can raise the limit.
        rootWithLimits(new ExecutionLimits(2000, null, null, null));
        assertThat(run(workflow("child", "root", null))).containsEntry("stop", false);
    }

    @Test
    void aRootLoopCountsFromTheWorkflowInMemory() {
        usage(10, 2, 12);

        run(workflow("root", null, new ExecutionLimits(100, null, null, null)));

        verify(usageSource).get(any(WorkflowModel.class));
        verify(usageSource, never()).get(anyString());
    }

    @Test
    void aSubAgentLoopReadsTheRootFromStorage() {
        usage(10, 2, 12);
        rootWithLimits(new ExecutionLimits(100, null, null, null));

        run(workflow("child", "root", null));

        verify(usageSource).get("root");
        verify(usageSource, never()).get(any(WorkflowModel.class));
    }

    @Test
    void failedReadLetsTheLoopGoOn() {
        when(usageSource.get(anyString())).thenThrow(new IllegalStateException("store down"));
        when(usageSource.get(any(WorkflowModel.class)))
                .thenThrow(new IllegalStateException("store down"));

        Map<String, Object> out =
                run(workflow("root", null, new ExecutionLimits(1, null, null, null)));

        assertThat(out).containsEntry("stop", false).containsEntry("error", "store down");
    }

    @Test
    void timeLimitStopsTheExecutionWithoutCountingTokens() {
        WorkflowModel root = workflow("root", null, new ExecutionLimits(null, null, null, 60));
        root.setCreateTime(System.currentTimeMillis() - 120_000);

        Map<String, Object> out = run(root);

        assertThat(out).containsEntry("stop", true).doesNotContainKey("token_usage");
        assertThat((String) out.get("reason"))
                .startsWith("Elapsed seconds (")
                .endsWith(">= limit (60)");
        verify(usageSource, never()).get(anyString());
        verify(usageSource, never()).get(any(WorkflowModel.class));
    }

    @Test
    void underTheTimeLimitGoesOn() {
        WorkflowModel root = workflow("root", null, new ExecutionLimits(null, null, null, 60));
        root.setCreateTime(System.currentTimeMillis() - 5_000);

        Map<String, Object> out = run(root);

        assertThat(out).containsEntry("stop", false);
        assertThat((Long) out.get("elapsed_seconds")).isBetween(5L, 59L);
    }

    @Test
    void aRerunOfTheWholeRootStartsTheTimeAgain() {
        // A rerun keeps the creation time but removes every task.
        WorkflowModel root = workflow("root", null, new ExecutionLimits(null, null, null, 60));
        root.setCreateTime(System.currentTimeMillis() - 7_200_000);
        root.setTasks(List.of(startedTask(System.currentTimeMillis() - 5_000)));

        Map<String, Object> out = run(root);

        assertThat(out).containsEntry("stop", false);
        assertThat((Long) out.get("elapsed_seconds")).isBetween(5L, 59L);
    }

    @Test
    void aRerunFromATaskKeepsTheStartOfTheTasksBeforeIt() {
        WorkflowModel root = workflow("root", null, new ExecutionLimits(null, null, null, 60));
        root.setCreateTime(System.currentTimeMillis() - 120_000);
        root.setTasks(
                List.of(
                        startedTask(System.currentTimeMillis() - 120_000),
                        startedTask(System.currentTimeMillis() - 1_000)));

        assertThat(run(root)).containsEntry("stop", true);
    }

    @Test
    void aSubAgentReadsTheRootStartAgainAfterARestart() {
        long now = System.currentTimeMillis();
        rootWithLimits(new ExecutionLimits(null, null, null, 60), now - 120_000);
        assertThat(run(workflow("child", "root", null))).containsEntry("stop", true);

        // A restart removes every task and sets a new creation time; the root id stays.
        rootWithLimits(new ExecutionLimits(null, null, null, 60), now - 5_000);
        assertThat(run(workflow("child", "root", null))).containsEntry("stop", false);
    }

    @Test
    void aSubAgentWithoutATimeLimitDoesNotReadTheRootTasks() {
        rootWithLimits(new ExecutionLimits(1000, null, null, null));
        usage(10, 10, 20);

        Map<String, Object> out = run(workflow("child", "root", null));

        assertThat(out).containsEntry("stop", false).doesNotContainKey("elapsed_seconds");
        verify(workflowService, never()).getExecutionStatus("root", true);
    }

    @Test
    void subAgentCountsTheTimeFromTheRootStart() {
        rootWithLimits(
                new ExecutionLimits(null, null, null, 60), System.currentTimeMillis() - 120_000);
        WorkflowModel child = workflow("child", "root", null);
        child.setCreateTime(System.currentTimeMillis());

        Map<String, Object> out = run(child);

        assertThat(out).containsEntry("stop", true);
        assertThat((Long) out.get("elapsed_seconds")).isGreaterThanOrEqualTo(120L);
    }

    /** Runs a check compiled under a limit, as every check without a termination worker is. */
    private Map<String, Object> run(WorkflowModel workflow) {
        return run(workflow, Map.of("limitsInTree", true));
    }

    private Map<String, Object> run(WorkflowModel workflow, Map<String, Object> input) {
        TaskModel task = new TaskModel();
        task.setInputData(new HashMap<>(input));
        check.start(workflow, task, null);
        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        return task.getOutputData();
    }

    private void usage(long prompt, long completion, long total) {
        AggregateTokenUsage usage = new AggregateTokenUsage();
        usage.setPromptTokens(prompt);
        usage.setCompletionTokens(completion);
        usage.setTotalTokens(total);
        when(usageSource.get("root")).thenReturn(usage);
        when(usageSource.get(any(WorkflowModel.class))).thenReturn(usage);
    }

    private void rootWithLimits(ExecutionLimits limits) {
        rootWithLimits(limits, 0);
    }

    private void rootWithLimits(ExecutionLimits limits, long startTime) {
        Workflow root = new Workflow();
        root.setCreateTime(startTime);
        when(workflowService.getExecutionStatus("root", true)).thenReturn(root);
        root.setWorkflowId("root");
        root.setWorkflowDefinition(def(limits));
        when(workflowService.getExecutionStatus("root", false)).thenReturn(root);
    }

    private static TaskModel startedTask(long startTime) {
        TaskModel task = new TaskModel();
        task.setTaskId("task-" + startTime);
        task.setStartTime(startTime);
        return task;
    }

    private static WorkflowModel workflow(String id, String parentId, ExecutionLimits limits) {
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowId(id);
        workflow.setParentWorkflowId(parentId);
        workflow.setWorkflowDefinition(def(limits));
        return workflow;
    }

    private static WorkflowDef def(ExecutionLimits limits) {
        WorkflowDef def = new WorkflowDef();
        def.setName("agent");
        Map<String, Object> metadata = new HashMap<>();
        if (limits != null) {
            metadata.put(ExecutionLimits.METADATA_KEY, limits.toMap());
        }
        def.setMetadata(metadata);
        return def;
    }
}
