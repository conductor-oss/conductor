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

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;

import org.apache.commons.lang3.StringUtils;
import org.conductoross.conductor.ai.agentspan.runtime.util.RootWorkflowResolver;

import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.run.Workflow;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.service.WorkflowService;

/**
 * Whether a workflow was started by a workflow tool call of the same agent execution: the root
 * workflow and all its sub-workflows (sub-agents). Companion tools act only on these workflows.
 */
public class StartedWorkflowScope {

    /** Guards against a malformed sub-workflow cycle. Agent trees are far smaller. */
    static final int MAX_WORKFLOWS = 1_000;

    private final RootWorkflowResolver rootWorkflowResolver;
    private final WorkflowService workflowService;

    public StartedWorkflowScope(
            RootWorkflowResolver rootWorkflowResolver, WorkflowService workflowService) {
        this.rootWorkflowResolver = rootWorkflowResolver;
        this.workflowService = workflowService;
    }

    /**
     * @param agent the workflow that runs the companion tool; its own tasks are checked first,
     *     without a read
     * @param workflowId the workflow the LLM named
     */
    public boolean startedBy(WorkflowModel agent, String workflowId) {
        return anyTask(agent, (taskType, output) -> starts(taskType, output, workflowId));
    }

    /**
     * Whether a task of the agent execution matches: the agent's own tasks first, without a read,
     * then the tasks of every other workflow in the tree.
     *
     * @param match takes the task type and the task output (never null)
     */
    public boolean anyTask(WorkflowModel agent, BiPredicate<String, Map<String, Object>> match) {
        Set<String> visited = new HashSet<>();
        Deque<String> next = new ArrayDeque<>();
        visited.add(agent.getWorkflowId());
        for (TaskModel task : agent.getTasks()) {
            if (match.test(task.getTaskType(), outputOf(task.getOutputData()))) {
                return true;
            }
            queue(task.getSubWorkflowId(), visited, next);
        }
        queue(
                rootWorkflowResolver.rootOf(agent.getWorkflowId(), agent.getParentWorkflowId()),
                visited,
                next);
        while (!next.isEmpty()) {
            Workflow workflow = workflowService.getExecutionStatus(next.poll(), true);
            if (workflow == null || workflow.getTasks() == null) {
                continue;
            }
            for (Task task : workflow.getTasks()) {
                if (match.test(task.getTaskType(), outputOf(task.getOutputData()))) {
                    return true;
                }
                queue(task.getSubWorkflowId(), visited, next);
            }
        }
        return false;
    }

    private static Map<String, Object> outputOf(Map<String, Object> output) {
        return output == null ? Map.of() : output;
    }

    /** Adds a workflow of the tree to read, once. */
    private static void queue(String id, Set<String> visited, Deque<String> next) {
        if (StringUtils.isNotBlank(id) && visited.size() < MAX_WORKFLOWS && visited.add(id)) {
            next.add(id);
        }
    }

    private static boolean starts(String taskType, Map<String, Object> output, String workflowId) {
        return workflowId.equals(StartedWorkflowResults.startedWorkflowId(taskType, output));
    }
}
