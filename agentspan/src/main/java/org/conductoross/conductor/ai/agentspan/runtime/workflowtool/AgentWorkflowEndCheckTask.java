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

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.netflix.conductor.core.exception.NotFoundException;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

/**
 * The end-of-run check of an agent with a workflow tool. It runs after each LLM turn, in the same
 * place as an output guardrail, and gives the same result shape: {@code passed}, {@code on_fail},
 * {@code message} and {@code should_continue}.
 *
 * <p>A turn that calls tools passes. A turn that would end the agent while workflows it started
 * still run gives {@code retry} with a reminder to wait for them or cancel them, and the loop goes
 * on. After {@value #MAX_REMINDERS} reminders it passes and lets the loop end; the wait after the
 * loop then waits for the workflows. It never asks to fail the agent.
 */
public class AgentWorkflowEndCheckTask extends WorkflowSystemTask {

    public static final String TASK_TYPE = "AGENT_WORKFLOW_END_CHECK";

    public static final String TOOL_CALLS_INPUT = "toolCalls";

    public static final String PASSED = "passed";
    public static final String ON_FAIL = "on_fail";
    public static final String MESSAGE = "message";
    public static final String SHOULD_CONTINUE = "should_continue";
    public static final String RETRY = "retry";
    public static final String PASS = "pass";

    static final int MAX_REMINDERS = 2;

    private static final Logger log = LoggerFactory.getLogger(AgentWorkflowEndCheckTask.class);

    public AgentWorkflowEndCheckTask() {
        super(TASK_TYPE);
    }

    @Override
    public void start(WorkflowModel agent, TaskModel task, WorkflowExecutor executor) {
        Object toolCalls = task.getInputData().get(TOOL_CALLS_INPUT);
        if (toolCalls instanceof Collection<?> calls && !calls.isEmpty()) {
            StartedWorkflowTask.complete(task, pass());
            return;
        }
        List<WorkflowModel> running = running(agent, task, executor);
        if (running.isEmpty() || remindersGiven(agent, task) >= MAX_REMINDERS) {
            StartedWorkflowTask.complete(task, pass());
            return;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(PASSED, false);
        result.put(ON_FAIL, RETRY);
        result.put(MESSAGE, reminder(running));
        result.put(SHOULD_CONTINUE, true);
        StartedWorkflowTask.complete(task, result);
    }

    /**
     * The started workflows that still run, a workflow with a retry to come included. A workflow
     * that cannot be read counts as running; a deleted one does not.
     */
    private static List<WorkflowModel> running(
            WorkflowModel agent, TaskModel task, WorkflowExecutor executor) {
        return StartedWorkflows.idsOf(agent).stream()
                .map(id -> currentState(agent, task, id, executor))
                .filter(started -> started != null && !started.getStatus().isTerminal())
                .toList();
    }

    /**
     * The started workflow as the check sees it; null when it was deleted. A workflow that cannot
     * be read is returned as an unknown one, which counts as running.
     */
    private static WorkflowModel currentState(
            WorkflowModel agent, TaskModel task, String id, WorkflowExecutor executor) {
        try {
            return AutoRetry.peek(agent, task, executor.getWorkflow(id, false));
        } catch (NotFoundException e) {
            // Deleted: nothing to wait for.
            return null;
        } catch (RuntimeException e) {
            log.warn(
                    "Could not read workflow {} started by agent workflow {}; counting it as"
                            + " running",
                    id,
                    agent.getWorkflowId(),
                    e);
            return AutoRetry.running(id);
        }
    }

    private static long remindersGiven(WorkflowModel agent, TaskModel current) {
        return agent.getTasks().stream()
                .filter(t -> TASK_TYPE.equals(t.getTaskType()))
                .filter(t -> !t.getTaskId().equals(current.getTaskId()))
                .filter(t -> RETRY.equals(t.getOutputData().get(ON_FAIL)))
                .count();
    }

    static String reminder(List<WorkflowModel> running) {
        String names =
                running.stream()
                        .map(AgentWorkflowEndCheckTask::label)
                        .collect(Collectors.joining(", "));
        return "These workflows you started are still running: "
                + names
                + ". Call wait_for_workflow to get their results, or cancel_workflow if they are"
                + " no longer needed, before you give your final answer.";
    }

    private static String label(WorkflowModel workflow) {
        // A workflow that could not be read has no definition, so no name.
        String name =
                workflow.getWorkflowDefinition() == null ? "workflow" : workflow.getWorkflowName();
        return name + " (" + workflow.getWorkflowId() + ")";
    }

    private static Map<String, Object> pass() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(PASSED, true);
        result.put(ON_FAIL, PASS);
        result.put(SHOULD_CONTINUE, false);
        return result;
    }
}
