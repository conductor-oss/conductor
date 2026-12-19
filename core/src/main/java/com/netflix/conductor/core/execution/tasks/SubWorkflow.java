/*
 * Copyright 2022 Conductor Authors.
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
package com.netflix.conductor.core.execution.tasks;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.netflix.conductor.common.metadata.workflow.IdempotencyStrategy;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.core.exception.NonTransientException;
import com.netflix.conductor.core.exception.NotFoundException;
import com.netflix.conductor.core.exception.TransientException;
import com.netflix.conductor.core.execution.StartWorkflowInput;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.core.utils.IDGenerator;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import tools.jackson.databind.ObjectMapper;

import static com.netflix.conductor.common.metadata.tasks.TaskType.TASK_TYPE_SUB_WORKFLOW;

@Component(TASK_TYPE_SUB_WORKFLOW)
public class SubWorkflow extends WorkflowSystemTask {

    private static final Logger LOGGER = LoggerFactory.getLogger(SubWorkflow.class);
    private static final String SUB_WORKFLOW_ID = "subWorkflowId";
    private static final String SUB_WORKFLOW_LAUNCH_ERROR = "subWorkflowLaunchError";

    private final ObjectMapper objectMapper;
    private final IDGenerator idGenerator;
    private final boolean sync;

    public SubWorkflow(ObjectMapper objectMapper, IDGenerator idGenerator) {
        this(objectMapper, idGenerator, false);
    }

    @Autowired
    public SubWorkflow(
            ObjectMapper objectMapper, IDGenerator idGenerator, ConductorProperties properties) {
        this(objectMapper, idGenerator, properties.isSubWorkflowSync());
    }

    SubWorkflow(ObjectMapper objectMapper, IDGenerator idGenerator, boolean sync) {
        super(TASK_TYPE_SUB_WORKFLOW);
        this.objectMapper = objectMapper;
        this.idGenerator = idGenerator;
        this.sync = sync;
    }

    @SuppressWarnings("unchecked")
    @Override
    public void start(WorkflowModel workflow, TaskModel task, WorkflowExecutor workflowExecutor) {
        // Guard against double-start: if the task has already moved past SCHEDULED state, a
        // sub-workflow was started on a prior call; skip re-creating it.
        // NOTE: we deliberately do NOT check task.getSubWorkflowId() here because
        // TaskModel.getSubWorkflowId() falls back to outputData, and retried tasks
        // inherit outputData from their failed predecessor — that would cause the guard
        // to trigger on a legitimately fresh retry attempt.
        if (task.getStatus() != TaskModel.Status.SCHEDULED) {
            LOGGER.warn(
                    "Sub-workflow task {} is already in state {}, skipping duplicate start.",
                    task.getTaskId(),
                    task.getStatus());
            return;
        }

        Map<String, Object> input = task.getInputData();

        // Null-safe version read: version may be absent when an inline workflowDefinition is
        // supplied (the mapper skips the MetadataDAO lookup in that case).
        // Use Number.intValue() — the same JSON round-trip issue that affects priority (Integer
        // stored, Double retrieved) applies here: parseInt("2.0") would throw and silently fall
        // back to null (= latest), causing the wrong sub-workflow version to be executed.
        Integer resolvedVersion = null;
        Object versionObj = input.get("subWorkflowVersion");
        if (versionObj instanceof Number) {
            int version = ((Number) versionObj).intValue();
            resolvedVersion = version == 0 ? null : version;
        }

        WorkflowDef workflowDefinition = null;
        String name;
        if (input.get("subWorkflowDefinition") != null) {
            // Convert the runtime Map to a WorkflowDef. This supports both the static
            // embedded-object form and the dynamic ${expr}-resolved form.
            workflowDefinition =
                    objectMapper.convertValue(
                            input.get("subWorkflowDefinition"), WorkflowDef.class);
            name = workflowDefinition.getName();
        } else {
            name =
                    input.get("subWorkflowName") != null
                            ? input.get("subWorkflowName").toString()
                            : null;
            if (name == null) {
                throw new NonTransientException(
                        "SubWorkflow name is null and no workflowDefinition supplied");
            }
        }

        Map<String, String> taskToDomain = workflow.getTaskToDomain();
        if (input.get("subWorkflowTaskToDomain") instanceof Map) {
            taskToDomain = (Map<String, String>) input.get("subWorkflowTaskToDomain");
        }

        var wfInput = (Map<String, Object>) input.get("workflowInput");
        if (wfInput == null || wfInput.isEmpty()) {
            wfInput = input;
        }

        // Mark dynamically-generated sub-workflows so they can be identified downstream.
        if (workflowDefinition != null) {
            wfInput = new HashMap<>(wfInput);
            Map<String, Object> systemMetadata =
                    wfInput.get("_systemMetadata") instanceof Map
                            ? new HashMap<>((Map<String, Object>) wfInput.get("_systemMetadata"))
                            : new HashMap<>();
            systemMetadata.put("dynamic", true);
            wfInput.put("_systemMetadata", systemMetadata);
        }

        // Priority: forward only when explicitly set in subWorkflowParams; otherwise leave null
        // so the sub-workflow inherits the server default (avoids breaking existing behaviour).
        // Use Number.intValue() to handle both Integer and Double (the latter appears after JSON
        // round-trips through the data store — e.g. "7" stored as 7.0 cannot be parseInt'd).
        Integer priority = null;
        Object priorityObj = input.get("priority");
        if (priorityObj instanceof Number) {
            priority = ((Number) priorityObj).intValue();
        }

        // Idempotency: read key and strategy forwarded by the mapper (fields present in
        // SubWorkflowParams and now propagated end-to-end; enforcement is implementation-specific).
        String idempotencyKey = null;
        if (input.get("idempotencyKey") != null) {
            idempotencyKey = String.valueOf(input.get("idempotencyKey"));
        }
        IdempotencyStrategy idempotencyStrategy = null;
        if (input.get("idempotencyStrategy") != null) {
            try {
                idempotencyStrategy =
                        IdempotencyStrategy.valueOf(
                                String.valueOf(input.get("idempotencyStrategy")));
            } catch (IllegalArgumentException ignored) {
                LOGGER.warn(
                        "Unknown idempotencyStrategy '{}' for task {} in {} — ignoring.",
                        input.get("idempotencyStrategy"),
                        task.getTaskId(),
                        workflow.toShortString());
            }
        }

        String correlationId = workflow.getCorrelationId();

        try {
            // Derive the parent reference from the task itself, not from the
            // caller-supplied `workflow` argument. `task.workflowInstanceId` is
            // stamped on the task when it's scheduled and always identifies the
            // workflow that owns the task. Reading it from `workflow` would let
            // a wrong-context caller (e.g. updateParentWorkflowTask invoking
            // SubWorkflow.execute with the child workflow as `workflow`) compute
            // a divergent deterministic child id and mint a phantom workflow.
            // Using the task-intrinsic ref makes the id derivation idempotent
            // across all callers, so the existing child-id lock inside
            // startWorkflowIdempotent serializes concurrent attempts onto the
            // same workflow.
            String parentWorkflowId = task.getWorkflowInstanceId();
            String subWorkflowId =
                    idGenerator.generateSubWorkflowId(
                            parentWorkflowId, task.getTaskId(), task.getRetryCount());
            LOGGER.debug(
                    "Launching sub-workflow task {} in parent workflow {} with deterministic child workflow id {}",
                    task.getTaskId(),
                    parentWorkflowId,
                    subWorkflowId);

            StartWorkflowInput startWorkflowInput = new StartWorkflowInput();
            startWorkflowInput.setWorkflowDefinition(workflowDefinition);
            startWorkflowInput.setName(name);
            startWorkflowInput.setVersion(resolvedVersion);
            startWorkflowInput.setWorkflowInput(wfInput);
            startWorkflowInput.setCorrelationId(correlationId);
            startWorkflowInput.setParentWorkflowId(parentWorkflowId);
            startWorkflowInput.setParentWorkflowTaskId(task.getTaskId());
            startWorkflowInput.setTaskToDomain(taskToDomain);
            startWorkflowInput.setWorkflowId(subWorkflowId);
            startWorkflowInput.setPriority(priority);
            startWorkflowInput.setIdempotencyKey(idempotencyKey);
            startWorkflowInput.setIdempotencyStrategy(idempotencyStrategy);

            // Attach to the created child as soon as the workflow record exists. The child's
            // initial decide continues asynchronously through the decider queue.
            WorkflowModel subWorkflow =
                    workflowExecutor.startWorkflowIdempotent(startWorkflowInput);
            if (subWorkflow.getStatus().isTerminal()
                    && (!subWorkflow.getStatus().isSuccessful()
                            || (subWorkflow.getCreateTime() != null
                                    && subWorkflow.getCreateTime() < task.getScheduledTime()))) {
                // The deterministic ID collides with a previously-terminated child, or with one
                // created before this task was last scheduled: a rerun schedules the task again
                // with the same id and retry count, and must run a new child, not reuse the old
                // one's result. Start a fresh child with a new random ID.
                startWorkflowInput.setWorkflowId(idGenerator.generate());
                subWorkflow = workflowExecutor.startWorkflowIdempotent(startWorkflowInput);
            }
            attachToSubWorkflow(task, subWorkflow);
        } catch (TransientException te) {
            task.setStatus(TaskModel.Status.SCHEDULED);
            task.setReasonForIncompletion(
                    String.format(
                            "Transient error starting sub workflow %s: %s", name, te.getMessage()));
            task.addOutput(SUB_WORKFLOW_LAUNCH_ERROR, te.getMessage());
            LOGGER.info(
                    "A transient backend error happened when task {} in {} tried to start sub workflow {}: {}",
                    task.getTaskId(),
                    workflow.toShortString(),
                    name,
                    te.getMessage());
            LOGGER.debug(
                    "Transient error details when task {} in {} tried to start sub workflow {}",
                    task.getTaskId(),
                    workflow.toShortString(),
                    name,
                    te);
        } catch (Exception ae) {
            task.setStatus(TaskModel.Status.FAILED);
            task.setReasonForIncompletion(ae.getMessage());
            LOGGER.error(
                    "Error starting sub workflow: {} from workflow: {}",
                    name,
                    workflow.toShortString(),
                    ae);
        }
    }

    @Override
    public boolean execute(
            WorkflowModel workflow, TaskModel task, WorkflowExecutor workflowExecutor) {
        String workflowId = task.getSubWorkflowId();
        if (StringUtils.isEmpty(workflowId)) {
            // SCHEDULED-recovery: the parent task is scheduled but its child
            // workflow id was never attached (e.g. async worker crashed mid-
            // launch). Re-run start() — safe in any caller context because
            // start() derives the deterministic id from task.workflowInstanceId,
            // and the child-id lock inside startWorkflowIdempotent serializes
            // any concurrent re-entry onto the same workflow.
            if (task.getStatus() == TaskModel.Status.SCHEDULED) {
                LOGGER.info(
                        "Retrying sub-workflow launch for task {} in parent workflow {} because it is scheduled without an attached child workflow id",
                        task.getTaskId(),
                        task.getWorkflowInstanceId());
                start(workflow, task, workflowExecutor);
                return StringUtils.isNotEmpty(task.getSubWorkflowId())
                        || task.getStatus().isTerminal();
            }
            return false;
        }

        WorkflowModel subWorkflow = workflowExecutor.getWorkflow(workflowId, false);
        if (subWorkflow == null) {
            // Sub-workflow may have already been deleted (e.g. data-store TTL expired).
            LOGGER.warn(
                    "Cannot execute sub-workflow {} — not found in store (already deleted?).",
                    workflowId);
            return false;
        }
        WorkflowModel.Status subWorkflowStatus = subWorkflow.getStatus();
        if (!subWorkflowStatus.isTerminal()) {
            return false;
        }

        updateTaskStatus(subWorkflow, task);
        return true;
    }

    @Override
    public void cancel(WorkflowModel workflow, TaskModel task, WorkflowExecutor workflowExecutor) {
        String workflowId = task.getSubWorkflowId();
        if (StringUtils.isEmpty(workflowId)) {
            workflowId =
                    idGenerator.generateSubWorkflowId(
                            workflow.getWorkflowId(), task.getTaskId(), task.getRetryCount());
            LOGGER.info(
                    "Checking deterministic child workflow {} for unattached sub-workflow task {} in parent workflow {} during cancel",
                    workflowId,
                    task.getTaskId(),
                    workflow.getWorkflowId());
            try {
                terminateSubWorkflow(workflow, workflowExecutor, workflowId);
            } catch (NotFoundException e) {
                LOGGER.info(
                        "No deterministic child workflow {} exists for unattached sub-workflow task {} in parent workflow {} during cancel",
                        workflowId,
                        task.getTaskId(),
                        workflow.getWorkflowId());
            }
        } else {
            terminateSubWorkflow(workflow, workflowExecutor, workflowId);
        }
    }

    private void terminateSubWorkflow(
            WorkflowModel workflow, WorkflowExecutor workflowExecutor, String workflowId) {
        WorkflowModel subWorkflow = workflowExecutor.getWorkflow(workflowId, true);
        if (subWorkflow == null) {
            // Sub-workflow may have already been deleted (e.g. data-store TTL expired).
            LOGGER.warn(
                    "Cannot cancel sub-workflow {} — not found in store (already deleted?).",
                    workflowId);
            return;
        }
        if (subWorkflow.getStatus().isTerminal()) {
            // it ended on its own while the parent was ending; its result stands, and reaches
            // the parent's task as usual
            return;
        }
        subWorkflow.setStatus(WorkflowModel.Status.TERMINATED);
        String reason =
                StringUtils.isEmpty(workflow.getReasonForIncompletion())
                        ? "Parent workflow has been terminated with status " + workflow.getStatus()
                        : "Parent workflow has been terminated with reason: "
                                + workflow.getReasonForIncompletion();
        workflowExecutor.terminateWorkflow(subWorkflow, reason, null);
    }

    /**
     * Keep Subworkflow task asyncComplete. The Subworkflow task will be executed once
     * asynchronously to move to IN_PROGRESS state, and will move to termination by Subworkflow's
     * completeWorkflow logic, there by avoiding periodic polling.
     *
     * @param task
     * @return
     */
    @Override
    public boolean isAsyncComplete(TaskModel task) {
        return true;
    }

    @Override
    public boolean isAsync() {
        // conductor.app.subWorkflowSync: start the child inside the parent's decide.
        return !sync;
    }

    @Override
    public Optional<Long> getEvaluationOffset(TaskModel taskModel, long maxOffset) {
        if (taskModel.getStatus() == TaskModel.Status.SCHEDULED && taskModel.getPollCount() > 1) {
            long backoff = 1L << Math.min(taskModel.getPollCount() - 1, 10);
            return Optional.of(Math.min(backoff, Math.max(1L, maxOffset)));
        }
        return Optional.empty();
    }

    private void updateTaskStatus(WorkflowModel subworkflow, TaskModel task) {
        WorkflowModel.Status status = subworkflow.getStatus();
        switch (status) {
            case RUNNING:
            case PAUSED:
                task.setStatus(TaskModel.Status.IN_PROGRESS);
                break;
            case COMPLETED:
                task.setStatus(TaskModel.Status.COMPLETED);
                break;
            case FAILED:
                task.setStatus(TaskModel.Status.FAILED);
                break;
            case TERMINATED:
                task.setStatus(TaskModel.Status.CANCELED);
                break;
            case TIMED_OUT:
                task.setStatus(TaskModel.Status.TIMED_OUT);
                break;
            default:
                throw new NonTransientException(
                        "Subworkflow status does not conform to relevant task status.");
        }

        if (status.isTerminal()) {
            if (subworkflow.getExternalOutputPayloadStoragePath() != null) {
                task.setExternalOutputPayloadStoragePath(
                        subworkflow.getExternalOutputPayloadStoragePath());
            } else {
                task.addOutput(subworkflow.getOutput());
            }
            if (!status.isSuccessful()) {
                task.setReasonForIncompletion(
                        String.format(
                                "Sub workflow %s failure reason: %s",
                                subworkflow.toShortString(),
                                subworkflow.getReasonForIncompletion()));
            }
        }
    }

    /**
     * We don't need the tasks when retrieving the workflow data.
     *
     * @return false
     */
    @Override
    public boolean isTaskRetrievalRequired() {
        return false;
    }

    private void attachToSubWorkflow(TaskModel task, WorkflowModel subWorkflow) {
        LOGGER.info(
                "Attached sub-workflow task {} in parent workflow {} to child workflow {} with status {}",
                task.getTaskId(),
                task.getWorkflowInstanceId(),
                subWorkflow.getWorkflowId(),
                subWorkflow.getStatus());
        task.setReasonForIncompletion(null);
        task.setSubWorkflowId(subWorkflow.getWorkflowId());
        task.addOutput(SUB_WORKFLOW_ID, subWorkflow.getWorkflowId());
        task.getOutputData().remove(SUB_WORKFLOW_LAUNCH_ERROR);
        updateTaskStatus(subWorkflow, task);
    }
}
