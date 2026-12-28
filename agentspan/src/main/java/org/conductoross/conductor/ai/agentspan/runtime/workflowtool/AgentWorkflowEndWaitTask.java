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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.netflix.conductor.core.exception.NotFoundException;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

/**
 * The wait after the agent loop: the agent does not end while a workflow it started still runs. The
 * task completes when every started workflow has ended, with no time cap, and gives {@code
 * startedWorkflows}: the status result of each one.
 *
 * <p>When the loop ended because the agent reached its token or time limit ({@code limitStop}), the
 * agent was stopped from outside: the task terminates the started workflows that still run instead
 * of waiting for them.
 */
public class AgentWorkflowEndWaitTask extends WorkflowSystemTask {

    public static final String TASK_TYPE = "AGENT_WORKFLOW_END_WAIT";

    public static final String LIMIT_STOP_INPUT = "limitStop";
    public static final String STARTED_WORKFLOWS_OUTPUT = "startedWorkflows";

    static final long CHECK_INTERVAL_SECONDS = 5;

    private static final Logger log = LoggerFactory.getLogger(AgentWorkflowEndWaitTask.class);

    private final TimeLimitDeadline timeLimitDeadline;
    private final StartedWorkflowScope scope;

    public AgentWorkflowEndWaitTask(
            TimeLimitDeadline timeLimitDeadline, StartedWorkflowScope scope) {
        super(TASK_TYPE);
        this.timeLimitDeadline = timeLimitDeadline;
        this.scope = scope;
    }

    @Override
    public boolean isAsync() {
        return true;
    }

    @Override
    public void start(WorkflowModel agent, TaskModel task, WorkflowExecutor executor) {
        if (Boolean.TRUE.equals(task.getInputData().get(LIMIT_STOP_INPUT))) {
            stopAtLimit(agent, task, executor);
        } else {
            // The loop ended normally, so no limit check runs again: this task applies the limit.
            timeLimitDeadline.remember(agent, task);
        }
        task.setStatus(TaskModel.Status.IN_PROGRESS);
        check(agent, task, executor);
    }

    @Override
    public boolean execute(WorkflowModel agent, TaskModel task, WorkflowExecutor executor) {
        check(agent, task, executor);
        return true;
    }

    @Override
    public Optional<Long> getEvaluationOffset(TaskModel taskModel, long maxOffset) {
        return Optional.of(CHECK_INTERVAL_SECONDS);
    }

    /**
     * Terminates the started workflows that still run. The stop is recorded first, so the reads
     * that follow do not retry a failed workflow past the limit.
     */
    private static void stopAtLimit(
            WorkflowModel agent, TaskModel task, WorkflowExecutor executor) {
        StartedWorkflows.idsOf(agent).forEach(id -> AutoRetry.stop(task, id));
        StartedWorkflows.terminateRunning(
                agent,
                executor,
                "Agent workflow " + agent.getWorkflowId() + " stopped at its token or time limit");
    }

    private void check(WorkflowModel agent, TaskModel task, WorkflowExecutor executor) {
        if (TimeLimitDeadline.passed(task)) {
            stopAtLimit(agent, task, executor);
        }
        List<Map<String, Object>> results = new ArrayList<>();
        for (String id : StartedWorkflows.idsOf(agent)) {
            WorkflowModel started;
            try {
                started =
                        AutoRetry.apply(
                                agent, task, executor.getWorkflow(id, false), executor, scope);
            } catch (NotFoundException e) {
                results.add(StartedWorkflowResults.error(id, "No workflow has this id"));
                continue;
            } catch (RuntimeException e) {
                // A failed read does not end the wait; the next run reads again.
                log.warn(
                        "Could not read workflow {} started by agent workflow {}; reading again",
                        id,
                        agent.getWorkflowId(),
                        e);
                return;
            }
            if (!started.getStatus().isTerminal()) {
                return;
            }
            results.add(StartedWorkflowResults.status(started));
        }
        Map<String, Object> output = new LinkedHashMap<>();
        output.put(STARTED_WORKFLOWS_OUTPUT, results);
        StartedWorkflowTask.complete(task, output);
    }
}
