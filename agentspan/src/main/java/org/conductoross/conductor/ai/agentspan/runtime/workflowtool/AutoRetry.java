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
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

/**
 * Automatic retry of a started workflow that failed: Conductor's workflow retry, so the same
 * workflowId continues from the failed task and completed tasks do not run again.
 *
 * <p>The retry runs when a task of the agent reads the workflow: the call, status and wait tasks,
 * the end-of-run check and the wait after the loop. A {@code FAILED} or {@code TIMED_OUT} workflow
 * with retries left is retried once its delay has passed (linear: the delay times the retry
 * number); until then it is reported as {@code RUNNING}. A {@code TERMINATED} workflow is never
 * retried: someone stopped it on purpose.
 *
 * <p>The settings come from the input of the call task that started the workflow. Each retry is
 * recorded in the output of the task that ran it ({@value #RETRIES_OUTPUT}: workflowId to the
 * number of retries so far), so the count survives across the agent's tasks.
 *
 * <p>A stop is recorded the same way ({@value #STOPPED_OUTPUT}: the workflow ids). {@code
 * cancel_workflow} on a failed workflow and the stop at the agent's token or time limit record it,
 * so a later read does not retry a workflow that the agent stopped. A stop recorded by another
 * agent of the execution counts too: before a retry, the tasks of the whole tree are checked.
 *
 * <p>The count is not atomic. Two tasks of one turn that read the same workflow at the same time,
 * such as two parallel {@code wait_for_workflow} calls, do not see each other's record. If a retry
 * fails again before the other task reads it, that task can retry once more, so the workflow can go
 * past the retry count by one per parallel read. The wait after the loop never runs at the same
 * time as the tasks in the loop.
 */
final class AutoRetry {

    static final String RETRY_COUNT_INPUT = "autoRetryCount";
    static final String RETRY_DELAY_INPUT = "autoRetryDelaySeconds";
    static final String RETRIES_OUTPUT = "autoRetries";
    static final String STOPPED_OUTPUT = "autoRetryStopped";

    static final int DEFAULT_RETRY_COUNT = 2;
    static final long DEFAULT_RETRY_DELAY_SECONDS = 2;

    private static final Set<WorkflowModel.Status> RETRIED =
            Set.of(WorkflowModel.Status.FAILED, WorkflowModel.Status.TIMED_OUT);

    private static final Logger log = LoggerFactory.getLogger(AutoRetry.class);

    private AutoRetry() {}

    /**
     * The workflow as the agent should see it: the workflow after a retry, a {@code RUNNING} view
     * while a retry is due, or the workflow as read.
     */
    static WorkflowModel apply(
            WorkflowModel agent,
            TaskModel task,
            WorkflowModel started,
            WorkflowExecutor executor,
            StartedWorkflowScope scope) {
        Due due = due(agent, task, started);
        if (due == null) {
            return started;
        }
        String id = started.getWorkflowId();
        if (System.currentTimeMillis() < due.atMillis()) {
            return running(id);
        }
        // Another agent of the execution may have cancelled it. The tree is read only here, once
        // per retry; during the delay such a workflow shows as RUNNING. A stop found here is
        // recorded in this task, so later reads stop at the local check.
        if (scope.anyTask(agent, (taskType, output) -> stoppedIn(output, id))) {
            stop(task, id);
            return started;
        }
        try {
            executor.retry(id, false);
        } catch (RuntimeException e) {
            WorkflowModel now = readOrNull(executor, id);
            if (now != null && !now.getStatus().isTerminal()) {
                // Another task of the agent retried it first, and that task recorded the retry.
                return now;
            }
            // The retry still counts, so a retry that keeps failing cannot loop.
            record(task, id, due.retry());
            log.warn(
                    "Could not retry workflow {} started by agent workflow {}",
                    id,
                    agent.getWorkflowId(),
                    e);
            return started;
        }
        record(task, id, due.retry());
        log.info(
                "Retried workflow {} started by agent workflow {} ({} of {})",
                id,
                agent.getWorkflowId(),
                due.retry(),
                due.retryCount());
        return executor.getWorkflow(id, false);
    }

    /**
     * The workflow as the agent should see it, for a task that runs in the agent's decide: no retry
     * runs and no other workflow is read. A workflow with a retry to come shows as {@code RUNNING};
     * a later read by an async task runs the retry.
     */
    static WorkflowModel peek(WorkflowModel agent, TaskModel task, WorkflowModel started) {
        return due(agent, task, started) == null ? started : running(started.getWorkflowId());
    }

    /** Whether a workflow that ended in this status gets an automatic retry. */
    static boolean isRetried(WorkflowModel.Status status) {
        return RETRIED.contains(status);
    }

    /** The next retry of a workflow, or null when it gets no more retries. */
    private static Due due(WorkflowModel agent, TaskModel task, WorkflowModel started) {
        if (!isRetried(started.getStatus())) {
            return null;
        }
        String id = started.getWorkflowId();
        TaskModel call = callOf(agent, task, id);
        if (call == null) {
            // Started by another agent in the tree: its own tasks apply its settings.
            return null;
        }
        if (stopped(agent, task, id)) {
            return null;
        }
        int retryCount =
                (int)
                        StartedWorkflowTask.nonNegativeInput(
                                call, RETRY_COUNT_INPUT, DEFAULT_RETRY_COUNT);
        long delaySeconds =
                StartedWorkflowTask.nonNegativeInput(
                        call, RETRY_DELAY_INPUT, DEFAULT_RETRY_DELAY_SECONDS);
        int used = retriesUsed(agent, task, id);
        if (used >= retryCount) {
            return null;
        }
        return new Due(
                used + 1, retryCount, started.getEndTime() + delaySeconds * 1000 * (used + 1));
    }

    private record Due(int retry, int retryCount, long atMillis) {}

    private static WorkflowModel readOrNull(WorkflowExecutor executor, String id) {
        try {
            return executor.getWorkflow(id, false);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Records that the workflow is not retried again, because the agent stopped it. */
    static void stop(TaskModel task, String id) {
        Stream<?> existing =
                task.getOutputData().get(STOPPED_OUTPUT) instanceof List<?> list
                        ? list.stream()
                        : Stream.empty();
        task.addOutput(
                STOPPED_OUTPUT,
                Stream.concat(existing, Stream.of(id)).map(String::valueOf).distinct().toList());
    }

    /**
     * A result with the retry and stop records of the task kept, so a completed task holds them.
     */
    static Map<String, Object> keepRecord(TaskModel task, Map<String, Object> result) {
        Map<String, Object> kept = new LinkedHashMap<>(result);
        Stream.of(RETRIES_OUTPUT, STOPPED_OUTPUT)
                .filter(key -> task.getOutputData().get(key) != null)
                .forEach(key -> kept.put(key, task.getOutputData().get(key)));
        return kept;
    }

    /** A view of a workflow that counts as running, with only its id. */
    static WorkflowModel running(String id) {
        WorkflowModel view = new WorkflowModel();
        view.setWorkflowId(id);
        view.setStatus(WorkflowModel.Status.RUNNING);
        return view;
    }

    private static TaskModel callOf(WorkflowModel agent, TaskModel current, String id) {
        if (isCallOf(current, id)) {
            return current;
        }
        return agent.getTasks().stream().filter(t -> isCallOf(t, id)).findFirst().orElse(null);
    }

    private static boolean isCallOf(TaskModel task, String id) {
        return id.equals(
                StartedWorkflowResults.startedWorkflowId(task.getTaskType(), task.getOutputData()));
    }

    private static int retriesUsed(WorkflowModel agent, TaskModel current, String id) {
        return Stream.concat(Stream.of(current), agent.getTasks().stream())
                .mapToInt(task -> recorded(task, id))
                .max()
                .orElse(0);
    }

    private static boolean stopped(WorkflowModel agent, TaskModel current, String id) {
        return stoppedBy(current, id) || agent.getTasks().stream().anyMatch(t -> stoppedBy(t, id));
    }

    private static boolean stoppedBy(TaskModel task, String id) {
        return stoppedIn(task.getOutputData(), id);
    }

    private static boolean stoppedIn(Map<String, Object> output, String id) {
        return output.get(STOPPED_OUTPUT) instanceof List<?> stopped && stopped.contains(id);
    }

    private static int recorded(TaskModel task, String id) {
        return task.getOutputData().get(RETRIES_OUTPUT) instanceof Map<?, ?> record
                        && record.get(id) instanceof Number count
                ? count.intValue()
                : 0;
    }

    private static void record(TaskModel task, String id, int count) {
        // A copy: the stored map can be immutable after the task is read back.
        Map<String, Object> record =
                task.getOutputData().get(RETRIES_OUTPUT) instanceof Map<?, ?> existing
                        ? existing.entrySet().stream()
                                .collect(
                                        Collectors.toMap(
                                                e -> String.valueOf(e.getKey()),
                                                e -> (Object) e.getValue(),
                                                (a, b) -> b,
                                                LinkedHashMap::new))
                        : new LinkedHashMap<>();
        record.put(id, count);
        task.addOutput(RETRIES_OUTPUT, record);
    }
}
