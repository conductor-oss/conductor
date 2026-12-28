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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.netflix.conductor.core.exception.NotFoundException;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

/** The workflows that an agent workflow started with its own workflow tool calls. */
final class StartedWorkflows {

    private static final Logger log = LoggerFactory.getLogger(StartedWorkflows.class);

    private StartedWorkflows() {}

    /** The ids of the started workflows, in call order. */
    static List<String> idsOf(WorkflowModel agent) {
        return callTasks(agent)
                .map(StartedWorkflows::savedId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
    }

    /**
     * Terminates the started workflows that still run, with {@code reason}. A workflow that cannot
     * be read or terminated is logged and skipped, so one failure does not stop the others.
     *
     * <p>A call task without a saved workflow id may still have started its workflow: the agent was
     * stopped while the task ran, so the task's output was not saved. The workflow id comes from
     * the task id, so that workflow is looked up too; when it does not exist, nothing was started.
     */
    static void terminateRunning(WorkflowModel agent, WorkflowExecutor executor, String reason) {
        // workflow id -> whether a call task saved it; an unsaved id may name nothing.
        Map<String, Boolean> ids =
                callTasks(agent)
                        .collect(
                                Collectors.toMap(
                                        StartedWorkflows::idOf,
                                        task -> savedId(task) != null,
                                        Boolean::logicalOr,
                                        LinkedHashMap::new));
        ids.forEach((id, saved) -> terminateIfRunning(agent, executor, id, saved, reason));
    }

    private static void terminateIfRunning(
            WorkflowModel agent,
            WorkflowExecutor executor,
            String id,
            boolean saved,
            String reason) {
        try {
            WorkflowModel started = executor.getWorkflow(id, false);
            if (!started.getStatus().isTerminal()) {
                executor.terminateWorkflow(id, reason);
            }
        } catch (NotFoundException e) {
            if (saved) {
                log.warn(
                        "Could not find workflow {} started by agent workflow {}",
                        id,
                        agent.getWorkflowId());
            }
        } catch (RuntimeException e) {
            log.warn(
                    "Could not terminate workflow {} started by agent workflow {}",
                    id,
                    agent.getWorkflowId(),
                    e);
        }
    }

    /** Whether the agent has a workflow tool call task. */
    static boolean hasCalls(WorkflowModel agent) {
        return agent.getTasks() != null && callTasks(agent).findAny().isPresent();
    }

    private static Stream<TaskModel> callTasks(WorkflowModel agent) {
        return agent.getTasks().stream()
                .filter(task -> AgentWorkflowToolTask.TASK_TYPE.equals(task.getTaskType()));
    }

    /** The saved workflow id, or for an unsaved call task the id its start used. */
    private static String idOf(TaskModel task) {
        String saved = savedId(task);
        return saved != null ? saved : AgentWorkflowToolTask.startedWorkflowId(task);
    }

    private static String savedId(TaskModel task) {
        return StartedWorkflowResults.startedWorkflowId(task.getTaskType(), task.getOutputData());
    }
}
