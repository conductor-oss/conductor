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

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.LongStream;

import org.conductoross.conductor.ai.agentspan.runtime.util.ExecutionLimits;
import org.conductoross.conductor.ai.agentspan.runtime.util.RootWorkflowResolver;
import org.conductoross.conductor.ai.agentspan.runtime.util.TokenUsageSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.run.AggregateTokenUsage;
import com.netflix.conductor.common.run.Workflow;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.service.WorkflowService;

/**
 * Per-turn limit check of an agent loop. It gets the token usage of the whole execution (the root
 * workflow and all its sub-workflows) and the seconds since the root started, and compares them
 * with the root's enforced limits. The root's limits are the smallest of every agent in its tree,
 * so a limit set on any agent stops every loop in the execution. The agent's own limits are also
 * checked; this matters only when the root is not an agent (a plain workflow that runs agents) and
 * so has no limits.
 *
 * <p>Output: {@code token_usage} ({@code prompt_tokens}, {@code completion_tokens}, {@code
 * total_tokens}) when a token limit is set or a termination worker reads it, {@code
 * elapsed_seconds}, {@code stop}, and when {@code stop} is true, {@code reason}. The count and the
 * time only grow, so once a limit is reached every later check in any loop stops again; no shared
 * stop flag is written.
 *
 * <p>When no agent in the tree has a limit and no termination worker reads the usage, the check
 * outputs only {@code stop: false} and reads nothing.
 *
 * <p>A failed read does not fail the agent: the check logs it and lets the loop go on.
 */
public class AgentTokenCheckTask extends WorkflowSystemTask {

    public static final String TASK_TYPE = "AGENT_TOKEN_CHECK";

    /**
     * Input set by the compiler when the loop's termination worker reads {@code token_usage} and
     * {@code elapsed_seconds}.
     */
    public static final String NEEDS_USAGE_INPUT = "needsTokenUsage";

    /**
     * Input set when the agent tree has a token or time limit. Without it a sub-agent loop does not
     * read the root for limits: its check is there only for a termination worker.
     */
    public static final String LIMITS_IN_TREE_INPUT = "limitsInTree";

    public static final String TOKEN_USAGE_OUTPUT = "token_usage";

    public static final String ELAPSED_SECONDS_OUTPUT = "elapsed_seconds";

    private static final Logger log = LoggerFactory.getLogger(AgentTokenCheckTask.class);

    private final TokenUsageSource tokenUsageSource;
    private final RootWorkflowResolver rootWorkflowResolver;
    private final WorkflowService workflowService;

    public AgentTokenCheckTask(
            TokenUsageSource tokenUsageSource,
            RootWorkflowResolver rootWorkflowResolver,
            WorkflowService workflowService) {
        super(TASK_TYPE);
        this.tokenUsageSource = tokenUsageSource;
        this.rootWorkflowResolver = rootWorkflowResolver;
        this.workflowService = workflowService;
    }

    @Override
    public void start(WorkflowModel workflow, TaskModel task, WorkflowExecutor workflowExecutor) {
        Map<String, Object> output;
        try {
            output = check(workflow, task);
        } catch (RuntimeException e) {
            log.warn(
                    "Token check failed for workflow {}; the loop goes on",
                    workflow.getWorkflowId(),
                    e);
            output = goOn();
            output.put("error", String.valueOf(e.getMessage()));
        }
        task.setOutputData(output);
        task.setStatus(TaskModel.Status.COMPLETED);
    }

    private Map<String, Object> check(WorkflowModel workflow, TaskModel task) {
        String rootId =
                rootWorkflowResolver.rootOf(
                        workflow.getWorkflowId(), workflow.getParentWorkflowId());
        boolean isRoot = rootId.equals(workflow.getWorkflowId());
        ExecutionLimits ownLimits = limitsOf(workflow.getWorkflowDefinition());
        ExecutionLimits rootLimits = rootLimits(task, rootId, isRoot, ownLimits);
        boolean needsUsage = needsUsage(task);
        if (rootLimits == null && ownLimits == null && !needsUsage) {
            // Nothing reads the count, so it is not computed.
            return goOn();
        }

        AggregateTokenUsage usage =
                tokenUsage(workflow, rootId, isRoot, needsUsage, rootLimits, ownLimits);
        Long elapsedSeconds =
                elapsedSeconds(workflow, rootId, isRoot, needsUsage, rootLimits, ownLimits);
        String reason = reachedReason(rootLimits, usage, elapsedSeconds);
        if (reason == null) {
            reason = reachedReason(ownLimits, usage, elapsedSeconds);
        }

        Map<String, Object> output = new LinkedHashMap<>();
        if (usage != null) {
            output.put(TOKEN_USAGE_OUTPUT, toOutput(usage));
        }
        if (elapsedSeconds != null) {
            output.put(ELAPSED_SECONDS_OUTPUT, elapsedSeconds);
        }
        output.put("stop", reason != null);
        if (reason != null) {
            output.put("reason", reason);
        }
        return output;
    }

    /**
     * The output that lets the loop go on. It is mutable because the executor may add to a task's
     * output later, and {@code TaskModel.setOutputData} keeps the map as given.
     */
    private static Map<String, Object> goOn() {
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("stop", false);
        return output;
    }

    /**
     * The root's limits. A root loop has them in memory; a sub-agent reads the root only when the
     * tree has a limit.
     */
    private ExecutionLimits rootLimits(
            TaskModel task, String rootId, boolean isRoot, ExecutionLimits ownLimits) {
        if (isRoot) {
            return ownLimits;
        }
        if (!limitsInTree(task)) {
            return null;
        }
        return rootLimitsOf(rootId);
    }

    private static boolean limitsInTree(TaskModel task) {
        return task.getInputData() != null
                && Boolean.TRUE.equals(task.getInputData().get(LIMITS_IN_TREE_INPUT));
    }

    private static boolean needsUsage(TaskModel task) {
        return task.getInputData() != null
                && Boolean.TRUE.equals(task.getInputData().get(NEEDS_USAGE_INPUT));
    }

    /**
     * The token usage of the execution, or null when nothing reads it: the count walks the tree.
     * When this loop's workflow is the root, its tasks are already in memory.
     */
    private AggregateTokenUsage tokenUsage(
            WorkflowModel workflow,
            String rootId,
            boolean isRoot,
            boolean needsUsage,
            ExecutionLimits rootLimits,
            ExecutionLimits ownLimits) {
        if (!needsUsage && !hasTokenLimits(rootLimits) && !hasTokenLimits(ownLimits)) {
            return null;
        }
        return isRoot ? tokenUsageSource.get(workflow) : tokenUsageSource.get(rootId);
    }

    /**
     * The seconds since the root started, or null when nothing reads them: a sub-agent reads the
     * root's tasks for the start. The root's own tasks are in memory, so the root always has them.
     */
    private Long elapsedSeconds(
            WorkflowModel workflow,
            String rootId,
            boolean isRoot,
            boolean needsUsage,
            ExecutionLimits rootLimits,
            ExecutionLimits ownLimits) {
        if (isRoot) {
            return elapsedSecondsSince(startOf(workflow));
        }
        if (!needsUsage && !hasTimeLimit(rootLimits) && !hasTimeLimit(ownLimits)) {
            return null;
        }
        return elapsedSecondsSince(rootStart(rootId));
    }

    private static boolean hasTokenLimits(ExecutionLimits limits) {
        return limits != null && limits.hasTokenLimits();
    }

    private static boolean hasTimeLimit(ExecutionLimits limits) {
        return limits != null && limits.maxSeconds() != null;
    }

    private static String reachedReason(
            ExecutionLimits limits, AggregateTokenUsage usage, Long elapsedSeconds) {
        return limits == null
                ? null
                : limits.reachedReason(usage, elapsedSeconds == null ? 0 : elapsedSeconds);
    }

    private static long elapsedSecondsSince(long startTime) {
        return startTime <= 0 ? 0 : Math.max(0, (System.currentTimeMillis() - startTime) / 1000);
    }

    /**
     * The start of the run: the earliest start of a task the root still has. A restart or a rerun
     * of the whole workflow removes every task, so the time starts again; a rerun from a task keeps
     * the tasks before it, and a retry keeps all, so the time goes on. A workflow with no started
     * task yet starts at its creation.
     */
    private static long startOf(WorkflowModel workflow) {
        return earliest(
                workflow.getTasks().stream().mapToLong(TaskModel::getStartTime),
                workflow.getCreateTime());
    }

    /** {@link #startOf(WorkflowModel)} of the root, read on every call: a rerun changes it. */
    private long rootStart(String rootId) {
        Workflow root = workflowService.getExecutionStatus(rootId, true);
        if (root == null) {
            return 0;
        }
        return earliest(
                root.getTasks().stream().mapToLong(Task::getStartTime), root.getCreateTime());
    }

    private static long earliest(LongStream taskStarts, Long createTime) {
        return taskStarts
                .filter(start -> start > 0)
                .min()
                .orElse(createTime == null ? 0 : createTime);
    }

    /**
     * The root's limits, read on every call: a restart with the latest definitions keeps the root
     * id but can change its limits.
     */
    private ExecutionLimits rootLimitsOf(String rootId) {
        Workflow root = workflowService.getExecutionStatus(rootId, false);
        return root == null ? null : limitsOf(root.getWorkflowDefinition());
    }

    private static ExecutionLimits limitsOf(WorkflowDef def) {
        if (def == null || def.getMetadata() == null) {
            return null;
        }
        return ExecutionLimits.fromMap(def.getMetadata().get(ExecutionLimits.METADATA_KEY));
    }

    static Map<String, Object> toOutput(AggregateTokenUsage usage) {
        Map<String, Object> tokenUsage = new LinkedHashMap<>();
        tokenUsage.put("prompt_tokens", usage.getPromptTokens());
        tokenUsage.put("completion_tokens", usage.getCompletionTokens());
        tokenUsage.put("total_tokens", usage.getTotalTokens());
        return tokenUsage;
    }
}
