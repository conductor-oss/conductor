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

import java.util.*;

import org.apache.commons.lang3.StringUtils;
import org.conductoross.conductor.ai.agentspan.runtime.workflowtool.StartedWorkflowResults;
import org.conductoross.conductor.ai.model.LLMResponse;
import org.conductoross.conductor.ai.tasks.mapper.WebSearchTaskMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;

import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.common.run.AggregateTokenUsage;
import com.netflix.conductor.common.run.Workflow;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.service.WorkflowService;

/**
 * Aggregates LLM token usage across an execution and its sub-workflow tree. A workflow that a
 * workflow tool started is part of the tree too, although it is not a sub-workflow.
 *
 * <p>A sub-workflow in a terminal state does not change, so its subtotal (with its own
 * sub-workflows) is cached. A later aggregation reads only the workflow without its tasks to check
 * that the cached subtotal is still valid. This keeps a per-turn token check cheap for an execution
 * with many finished sub-agents.
 */
@Component
public final class AgentExecutionTokenUsageAggregator {

    private static final Logger log =
            LoggerFactory.getLogger(AgentExecutionTokenUsageAggregator.class);

    /**
     * Task types that report the tokens of an LLM call in their output: chat turns, and web
     * searches, which make their own chat call with the provider's search on.
     */
    private static final Set<String> TOKEN_TASK_TYPES =
            Set.of(TaskType.LLM_CHAT_COMPLETE.name(), WebSearchTaskMapper.NAME);

    static final int MAX_CACHED_SUBTOTALS = 10_000;

    private final WorkflowService workflowService;

    /** Subtotals of terminal sub-workflows, by workflow id. Access order, so it evicts the LRU. */
    private final Map<String, CachedSubtotal> finishedSubtotals =
            Collections.synchronizedMap(
                    new LinkedHashMap<>(16, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(
                                Map.Entry<String, CachedSubtotal> eldest) {
                            return size() > MAX_CACHED_SUBTOTALS;
                        }
                    });

    private record CachedSubtotal(long updateTime, AggregateTokenUsage subtotal) {}

    public AgentExecutionTokenUsageAggregator(WorkflowService workflowService) {
        this.workflowService = workflowService;
    }

    public AggregateTokenUsage aggregate(Workflow root) {
        return aggregateWorkflow(root, new Walk());
    }

    /**
     * Aggregates from a workflow the caller already holds in memory, such as the workflow being
     * decided. Its own tasks are not read from storage again; only its sub-workflows are.
     */
    public AggregateTokenUsage aggregate(WorkflowModel root) {
        AggregateTokenUsage tokenUsage = new AggregateTokenUsage();
        Walk walk = new Walk();
        if (StringUtils.isNotBlank(root.getWorkflowId())) {
            walk.visited.add(root.getWorkflowId());
        }
        for (TaskModel task : root.getTasks()) {
            addTask(
                    tokenUsage,
                    task.getTaskType(),
                    task.getOutputData(),
                    task.getSubWorkflowId(),
                    walk);
        }
        return tokenUsage;
    }

    /** State of one aggregation: the workflows seen, and the reads that failed. */
    private static final class Walk {
        private final Set<String> visited = new HashSet<>();
        private int failedReads;
    }

    private AggregateTokenUsage aggregateWorkflow(Workflow workflow, Walk walk) {
        AggregateTokenUsage tokenUsage = new AggregateTokenUsage();
        String workflowId = workflow.getWorkflowId();
        List<Task> tasks = workflow.getTasks();
        if ((StringUtils.isNotBlank(workflowId) && !walk.visited.add(workflowId))
                || CollectionUtils.isEmpty(tasks)) {
            return tokenUsage;
        }

        for (Task task : tasks) {
            addTask(
                    tokenUsage,
                    task.getTaskType(),
                    task.getOutputData(),
                    task.getSubWorkflowId(),
                    walk);
        }
        return tokenUsage;
    }

    /**
     * Adds one task's own token usage and the usage of the workflow it started, if any: a
     * sub-workflow, or a workflow that a workflow tool call started.
     */
    private void addTask(
            AggregateTokenUsage total,
            String taskType,
            Map<String, Object> output,
            String subWorkflowId,
            Walk walk) {
        addTaskTokenUsage(total, taskType, output);
        add(total, subWorkflowTokenUsage(subWorkflowId, walk));
        add(total, subWorkflowTokenUsage(startedWorkflowId(taskType, output), walk));
    }

    /** The id of the workflow a workflow tool call started, or null for any other task. */
    private static String startedWorkflowId(String taskType, Map<String, Object> output) {
        return StartedWorkflowResults.startedWorkflowId(taskType, output);
    }

    /** Whether a task of this type reports the tokens of an LLM call in its output. */
    public static boolean reportsTokens(String taskType) {
        return taskType != null && TOKEN_TASK_TYPES.contains(taskType.toUpperCase(Locale.ROOT));
    }

    /**
     * Adds the token usage of one task, when it is an LLM task. The total is the provider's {@code
     * tokenUsed} when it reports one, and prompt plus completion tokens otherwise.
     */
    private static void addTaskTokenUsage(
            AggregateTokenUsage aggregate, String taskType, Map<String, Object> output) {
        if (!reportsTokens(taskType) || output == null) {
            return;
        }

        long promptTokens = toLong(output.get(LLMResponse.PROMPT_TOKENS));
        long completionTokens = toLong(output.get(LLMResponse.COMPLETION_TOKENS));
        long totalTokens = toLong(output.get(LLMResponse.TOKEN_USED));
        aggregate.setPromptTokens(aggregate.getPromptTokens() + promptTokens);
        aggregate.setCompletionTokens(aggregate.getCompletionTokens() + completionTokens);
        aggregate.setTotalTokens(
                aggregate.getTotalTokens()
                        + (totalTokens > 0 ? totalTokens : promptTokens + completionTokens));
    }

    /**
     * Token usage of a sub-workflow and its own sub-workflows. A finished sub-workflow's subtotal
     * is cached only when every read under it worked, so a failed read is not kept as a lower
     * count.
     */
    private AggregateTokenUsage subWorkflowTokenUsage(String childWorkflowId, Walk walk) {
        if (StringUtils.isBlank(childWorkflowId) || walk.visited.contains(childWorkflowId)) {
            return new AggregateTokenUsage();
        }

        AggregateTokenUsage cached = cachedSubtotal(childWorkflowId);
        if (cached != null) {
            walk.visited.add(childWorkflowId);
            return cached;
        }

        Workflow childWorkflow = loadChild(childWorkflowId, true);
        if (childWorkflow == null) {
            walk.failedReads++;
            return new AggregateTokenUsage();
        }
        int failedReadsBefore = walk.failedReads;
        AggregateTokenUsage subtotal = aggregateWorkflow(childWorkflow, walk);
        if (walk.failedReads == failedReadsBefore
                && childWorkflow.getStatus() != null
                && childWorkflow.getStatus().isTerminal()) {
            finishedSubtotals.put(
                    childWorkflowId,
                    new CachedSubtotal(childWorkflow.getUpdateTime(), copy(subtotal)));
        }
        return subtotal;
    }

    /**
     * The cached subtotal of a sub-workflow, when the sub-workflow is still terminal and has not
     * changed since. A retried or restarted sub-workflow changes, and is read again.
     */
    private AggregateTokenUsage cachedSubtotal(String workflowId) {
        CachedSubtotal cached = finishedSubtotals.get(workflowId);
        if (cached == null) {
            return null;
        }
        Workflow current = loadChild(workflowId, false);
        if (!isUnchanged(current, cached)) {
            finishedSubtotals.remove(workflowId);
            return null;
        }
        return copy(cached.subtotal());
    }

    /**
     * The sub-workflow is still terminal and has not been written since its subtotal was cached.
     */
    private static boolean isUnchanged(Workflow current, CachedSubtotal cached) {
        return current != null
                && current.getStatus() != null
                && current.getStatus().isTerminal()
                && current.getUpdateTime() == cached.updateTime();
    }

    private Workflow loadChild(String childId, boolean includeTasks) {
        try {
            return workflowService.getExecutionStatus(childId, includeTasks);
        } catch (RuntimeException e) {
            log.warn("Unable to include sub-workflow {} in token aggregation", childId, e);
            return null;
        }
    }

    private static void add(AggregateTokenUsage to, AggregateTokenUsage from) {
        to.setPromptTokens(to.getPromptTokens() + from.getPromptTokens());
        to.setCompletionTokens(to.getCompletionTokens() + from.getCompletionTokens());
        to.setTotalTokens(to.getTotalTokens() + from.getTotalTokens());
    }

    private static AggregateTokenUsage copy(AggregateTokenUsage from) {
        AggregateTokenUsage copy = new AggregateTokenUsage();
        add(copy, from);
        return copy;
    }

    private static long toLong(Object value) {
        if (value instanceof Number) return ((Number) value).longValue();
        if (value instanceof String) {
            try {
                return Long.parseLong((String) value);
            } catch (NumberFormatException ignored) {
            }
        }
        return 0;
    }
}
