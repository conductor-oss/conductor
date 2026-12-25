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

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.netflix.conductor.core.exception.NotFoundException;
import com.netflix.conductor.core.exception.TransientException;
import com.netflix.conductor.core.execution.StartWorkflowInput;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

/**
 * A workflow tool call. The first run starts the workflow, with only {@code workflowInput} as its
 * input and no parent link, and writes {@code workflowId} to the output. Each run then reads the
 * workflow status. The call completes with the status result when the workflow has ended or when
 * the sync wait has passed (a handle); else it runs again after {@link #CHECK_INTERVAL_SECONDS}.
 * The wait also stops at the execution's time limit, so the next turn's limit check can stop the
 * agent on time.
 *
 * <p>The call never fails because of the started workflow: a failed workflow, or a workflow that
 * could not start, is a result for the LLM. Between runs no thread waits and no LLM runs.
 */
public class AgentWorkflowToolTask extends WorkflowSystemTask {

    public static final String TASK_TYPE = "AGENT_WORKFLOW_TOOL";

    public static final String WORKFLOW_NAME_INPUT = "workflowName";
    public static final String VERSION_INPUT = "version";
    public static final String SYNC_WAIT_INPUT = "syncWaitSeconds";
    public static final String WORKFLOW_INPUT = "workflowInput";

    static final long DEFAULT_SYNC_WAIT_SECONDS = 10;
    static final long CHECK_INTERVAL_SECONDS = 1;

    private static final Logger log = LoggerFactory.getLogger(AgentWorkflowToolTask.class);

    private final TimeLimitDeadline timeLimitDeadline;
    private final StartedWorkflowScope scope;

    public AgentWorkflowToolTask(TimeLimitDeadline timeLimitDeadline, StartedWorkflowScope scope) {
        super(TASK_TYPE);
        this.timeLimitDeadline = timeLimitDeadline;
        this.scope = scope;
    }

    @Override
    public boolean isAsync() {
        return true;
    }

    @Override
    public void start(WorkflowModel workflow, TaskModel task, WorkflowExecutor workflowExecutor) {
        Object name = task.getInputData().get(WORKFLOW_NAME_INPUT);
        if (!(name instanceof String workflowName) || workflowName.isBlank()) {
            complete(task, StartedWorkflowResults.error(null, "The workflow name is missing"));
            return;
        }
        String workflowId;
        try {
            workflowId =
                    workflowExecutor
                            .startWorkflowIdempotent(startInput(workflow, task, workflowName))
                            .getWorkflowId();
        } catch (TransientException e) {
            // Leave the task SCHEDULED: the next run starts the workflow again with the same
            // workflow id, so a workflow that was created before the error is not started twice.
            log.info(
                    "Transient error starting workflow {} for task {}; trying again",
                    workflowName,
                    task.getTaskId(),
                    e);
            return;
        } catch (RuntimeException e) {
            log.info("Could not start workflow {} for task {}", workflowName, task.getTaskId(), e);
            complete(
                    task,
                    StartedWorkflowResults.error(
                            null,
                            "Could not start workflow " + workflowName + ": " + e.getMessage()));
            return;
        }
        task.addOutput(StartedWorkflowResults.WORKFLOW_ID, workflowId);
        if (agentEnded(workflow, workflowExecutor)) {
            // The agent was stopped while this task started the workflow, so its terminate did not
            // see this workflow yet: stop it here.
            try {
                workflowExecutor.terminateWorkflow(
                        workflowId,
                        "Agent workflow " + workflow.getWorkflowId() + " ended before the start");
            } catch (RuntimeException e) {
                log.warn(
                        "Could not terminate workflow {} started by agent workflow {}",
                        workflowId,
                        workflow.getWorkflowId(),
                        e);
            }
            complete(task, StartedWorkflowResults.error(workflowId, "The agent workflow ended"));
            return;
        }
        timeLimitDeadline.remember(workflow, task);
        task.setStatus(TaskModel.Status.IN_PROGRESS);
        check(workflow, task, workflowId, workflowExecutor);
    }

    @Override
    public boolean execute(
            WorkflowModel workflow, TaskModel task, WorkflowExecutor workflowExecutor) {
        Object workflowId = task.getOutputData().get(StartedWorkflowResults.WORKFLOW_ID);
        if (!(workflowId instanceof String id)) {
            complete(task, StartedWorkflowResults.error(null, "The started workflow is unknown"));
            return true;
        }
        check(workflow, task, id, workflowExecutor);
        return true;
    }

    @Override
    public Optional<Long> getEvaluationOffset(TaskModel taskModel, long maxOffset) {
        return Optional.of(CHECK_INTERVAL_SECONDS);
    }

    /** Reads the workflow; completes with its status result when it ended or the wait passed. */
    private void check(
            WorkflowModel agent,
            TaskModel task,
            String workflowId,
            WorkflowExecutor workflowExecutor) {
        WorkflowModel started;
        try {
            started = workflowExecutor.getWorkflow(workflowId, false);
        } catch (NotFoundException e) {
            complete(
                    task,
                    StartedWorkflowResults.error(
                            workflowId, "The started workflow no longer exists"));
            return;
        } catch (RuntimeException e) {
            // A failed read does not end the call; the next run reads again.
            log.warn(
                    "Could not read workflow {} started by agent workflow {}; reading again",
                    workflowId,
                    agent.getWorkflowId(),
                    e);
            StartedWorkflowTask.failWhenWaitOver(task, workflowId, syncWaitSeconds(task), e);
            return;
        }
        started = AutoRetry.apply(agent, task, started, workflowExecutor, scope);
        StartedWorkflowTask.completeWhenDone(task, started, syncWaitSeconds(task));
    }

    static long syncWaitSeconds(TaskModel task) {
        return StartedWorkflowTask.nonNegativeInput(
                task, SYNC_WAIT_INPUT, DEFAULT_SYNC_WAIT_SECONDS);
    }

    /**
     * Only {@code workflowInput} becomes the workflow input, so a strict input schema sees exactly
     * the LLM's arguments. The task domains and correlation id are copied as {@code START_WORKFLOW}
     * does. There is no parent link: the started workflow is not a sub-workflow. The workflow id
     * comes from the call task id, so a run of the same task after a crash or a transient error
     * finds the workflow it already started instead of starting a second one.
     */
    private static StartWorkflowInput startInput(
            WorkflowModel workflow, TaskModel task, String workflowName) {
        StartWorkflowInput input = new StartWorkflowInput();
        input.setWorkflowId(startedWorkflowId(task));
        input.setName(workflowName);
        Object version = task.getInputData().get(VERSION_INPUT);
        if (version instanceof Number number && number.intValue() > 0) {
            input.setVersion(number.intValue());
        }
        Object arguments = task.getInputData().get(WORKFLOW_INPUT);
        Map<String, Object> workflowInput = new HashMap<>();
        if (arguments instanceof Map<?, ?> map) {
            map.forEach((key, value) -> workflowInput.put(String.valueOf(key), value));
        }
        input.setWorkflowInput(workflowInput);
        input.setCorrelationId(workflow.getCorrelationId());
        if (workflow.getTaskToDomain() != null && !workflow.getTaskToDomain().isEmpty()) {
            input.setTaskToDomain(new HashMap<>(workflow.getTaskToDomain()));
        }
        return input;
    }

    private static boolean agentEnded(WorkflowModel agent, WorkflowExecutor executor) {
        try {
            return executor.getWorkflow(agent.getWorkflowId(), false).getStatus().isTerminal();
        } catch (RuntimeException e) {
            // Not known: the terminate listener and the later reads still apply.
            return false;
        }
    }

    static String startedWorkflowId(TaskModel task) {
        return UUID.nameUUIDFromBytes(
                        ("agent-workflow-tool:" + task.getTaskId())
                                .getBytes(StandardCharsets.UTF_8))
                .toString();
    }

    /** Sets the whole output, so the handle's keys do not stay in the final result. */
    private static void complete(TaskModel task, Map<String, Object> result) {
        StartedWorkflowTask.complete(task, result);
    }
}
