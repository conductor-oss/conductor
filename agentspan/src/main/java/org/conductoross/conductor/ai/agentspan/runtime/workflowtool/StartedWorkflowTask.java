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
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.netflix.conductor.core.exception.NotFoundException;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

/**
 * A companion tool task that acts on one started workflow, named by the {@code workflowId} input. A
 * missing id or an unknown workflow completes the task with an error result for the LLM; the task
 * never fails the agent.
 */
abstract class StartedWorkflowTask extends WorkflowSystemTask {

    static final String WORKFLOW_ID_INPUT = "workflowId";

    private static final Logger log = LoggerFactory.getLogger(StartedWorkflowTask.class);

    final StartedWorkflowScope scope;

    StartedWorkflowTask(String taskType, StartedWorkflowScope scope) {
        super(taskType);
        this.scope = scope;
    }

    /**
     * Runs the step. An unexpected error (a failed read, a failed scope lookup) completes the task
     * with an error result: a system task whose start throws stays scheduled, so the agent's turn
     * would wait for the queue to deliver it again.
     */
    @Override
    public final void start(WorkflowModel workflow, TaskModel task, WorkflowExecutor executor) {
        try {
            run(workflow, task, executor);
        } catch (RuntimeException e) {
            log.warn("{} {} failed", getTaskType(), task.getTaskId(), e);
            Object id = task.getInputData().get(WORKFLOW_ID_INPUT);
            complete(
                    task,
                    StartedWorkflowResults.error(
                            id instanceof String workflowId ? workflowId : null,
                            "The call failed: " + e.getMessage()));
        }
    }

    /** The step of this companion tool, run once when the task starts. */
    abstract void run(WorkflowModel workflow, TaskModel task, WorkflowExecutor executor);

    /** Runs outside the agent's decide, so acting on another workflow takes only its own lock. */
    @Override
    public boolean isAsync() {
        return true;
    }

    /** The workflow id input, or null after completing the task with an error result. */
    static String workflowId(TaskModel task) {
        Object id = task.getInputData().get(WORKFLOW_ID_INPUT);
        if (id instanceof String workflowId && !workflowId.isBlank()) {
            return workflowId;
        }
        complete(task, StartedWorkflowResults.error(null, "The workflowId argument is missing"));
        return null;
    }

    /**
     * The workflow id input when a workflow tool call of this agent execution started that
     * workflow; else null after completing the task with an error result. Another workflow is not
     * read or changed.
     */
    String scopedWorkflowId(WorkflowModel agent, TaskModel task) {
        String workflowId = workflowId(task);
        if (workflowId == null) {
            return null;
        }
        if (!scope.startedBy(agent, workflowId)) {
            complete(
                    task,
                    StartedWorkflowResults.error(
                            workflowId,
                            "The workflow " + workflowId + " is not one this agent started"));
            return null;
        }
        return workflowId;
    }

    /** The started workflow, or null after completing the task with an error result. */
    static WorkflowModel read(TaskModel task, String workflowId, WorkflowExecutor executor) {
        try {
            return executor.getWorkflow(workflowId, false);
        } catch (NotFoundException e) {
            complete(task, StartedWorkflowResults.error(workflowId, "No workflow has this id"));
            return null;
        }
    }

    /**
     * Completes the task with the workflow's status result when the workflow has ended, the wait of
     * {@code waitSeconds} from the task start has passed, or the execution's time limit is reached.
     */
    static void completeWhenDone(TaskModel task, WorkflowModel started, long waitSeconds) {
        if (started.getStatus().isTerminal() || waitOver(task, waitSeconds)) {
            complete(task, StartedWorkflowResults.status(started));
        }
    }

    /**
     * After a failed read: completes the task with an error result when the wait is over, so a read
     * that keeps failing does not hold the agent.
     */
    static void failWhenWaitOver(
            TaskModel task, String workflowId, long waitSeconds, RuntimeException e) {
        if (waitOver(task, waitSeconds)) {
            complete(
                    task,
                    StartedWorkflowResults.error(
                            workflowId, "Could not read the started workflow: " + e.getMessage()));
        }
    }

    private static boolean waitOver(TaskModel task, long waitSeconds) {
        return System.currentTimeMillis() - task.getStartTime() >= waitSeconds * 1000
                || TimeLimitDeadline.passed(task);
    }

    /** A number input as a non-negative value; {@code fallback} when it is absent. */
    static long nonNegativeInput(TaskModel task, String key, long fallback) {
        return task.getInputData().get(key) instanceof Number number
                ? Math.max(0, number.longValue())
                : fallback;
    }

    /** Sets the whole output and completes the task. */
    static void complete(TaskModel task, Map<String, Object> result) {
        task.setOutputData(new LinkedHashMap<>(AutoRetry.keepRecord(task, result)));
        task.setStatus(TaskModel.Status.COMPLETED);
    }
}
