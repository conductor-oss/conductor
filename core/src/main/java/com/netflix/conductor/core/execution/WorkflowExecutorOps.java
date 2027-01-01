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
package com.netflix.conductor.core.execution;

import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.time.StopWatch;
import org.conductoross.conductor.common.metadata.agent.AgentConfig;
import org.conductoross.conductor.common.metadata.agent.AgentStartRequest;
import org.conductoross.conductor.common.metadata.agent.AgentStartResponse;
import org.conductoross.conductor.common.metadata.agent.ModelParser;
import org.conductoross.conductor.common.metadata.agent.ModelParser.ParsedModel;
import org.conductoross.conductor.core.exception.SchemaValidationException;
import org.conductoross.conductor.core.execution.NativeContinuationService;
import org.conductoross.conductor.core.execution.NativeWorkflows;
import org.conductoross.conductor.core.execution.WorkflowDriver;
import org.conductoross.conductor.core.execution.WorkflowDrivers;
import org.conductoross.conductor.service.SchemaService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Component;

import com.netflix.conductor.annotations.Trace;
import com.netflix.conductor.annotations.VisibleForTesting;
import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.SchemaDef;
import com.netflix.conductor.common.metadata.tasks.*;
import com.netflix.conductor.common.metadata.workflow.*;
import com.netflix.conductor.common.run.Workflow;
import com.netflix.conductor.common.utils.ExternalPayloadStorage;
import com.netflix.conductor.common.utils.TaskUtils;
import com.netflix.conductor.core.WorkflowContext;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.core.dal.ExecutionDAOFacade;
import com.netflix.conductor.core.exception.*;
import com.netflix.conductor.core.execution.tasks.Join;
import com.netflix.conductor.core.execution.tasks.SystemTaskRegistry;
import com.netflix.conductor.core.execution.tasks.Terminate;
import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask;
import com.netflix.conductor.core.listener.TaskStatusListener;
import com.netflix.conductor.core.listener.WorkflowStatusListener;
import com.netflix.conductor.core.listener.WorkflowStatusListener.WorkflowEventType;
import com.netflix.conductor.core.metadata.MetadataMapperService;
import com.netflix.conductor.core.utils.IDGenerator;
import com.netflix.conductor.core.utils.ParametersUtils;
import com.netflix.conductor.core.utils.QueueUtils;
import com.netflix.conductor.core.utils.Utils;
import com.netflix.conductor.dao.MetadataDAO;
import com.netflix.conductor.dao.QueueDAO;
import com.netflix.conductor.dao.WorkflowMessageQueueDAO;
import com.netflix.conductor.metrics.Monitors;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.service.ExecutionLockService;

import com.google.common.base.Preconditions;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import static com.netflix.conductor.core.utils.Utils.DECIDER_QUEUE;
import static com.netflix.conductor.model.TaskModel.Status.*;

import static org.conductoross.conductor.core.execution.ExecutorUtils.computePostpone;
import static org.conductoross.conductor.core.execution.ExecutorUtils.expedite;
import static org.conductoross.conductor.core.execution.ExecutorUtils.hasInProgressHumanTask;

/** Workflow services provider interface */
@Trace
@Component
public class WorkflowExecutorOps implements WorkflowExecutor {

    private static final Logger LOGGER = LoggerFactory.getLogger(WorkflowExecutorOps.class);
    private static final int EXPEDITED_PRIORITY = 10;
    private static final String CLASS_NAME = WorkflowExecutor.class.getSimpleName();
    private static final Predicate<TaskModel> UNSUCCESSFUL_TERMINAL_TASK =
            task -> !task.getStatus().isSuccessful() && task.getStatus().isTerminal();
    private static final Predicate<TaskModel> UNSUCCESSFUL_JOIN_TASK =
            UNSUCCESSFUL_TERMINAL_TASK.and(t -> TaskType.TASK_TYPE_JOIN.equals(t.getTaskType()));
    private static final Predicate<TaskModel> NON_TERMINAL_TASK =
            task -> !task.getStatus().isTerminal();
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapperProvider().getObjectMapper();
    private final MetadataDAO metadataDAO;
    private final QueueDAO queueDAO;
    private final DeciderService deciderService;
    private final NativeContinuationService nativeContinuationService;
    private final WorkflowDrivers drivers;
    private final ConductorProperties properties;
    private final MetadataMapperService metadataMapperService;
    private final ExecutionDAOFacade executionDAOFacade;
    private final ParametersUtils parametersUtils;
    private final IDGenerator idGenerator;
    private final WorkflowStatusListener workflowStatusListener;
    private final TaskStatusListener taskStatusListener;
    private final SystemTaskRegistry systemTaskRegistry;
    private long activeWorkerLastPollMs;
    private final ExecutionLockService executionLockService;
    private final Optional<WorkflowMessageQueueDAO> workflowMessageQueueDAO;
    private final SchemaService schemaService;
    private final ExternalPayloadStorage externalPayloadStorage;

    private final Predicate<PollData> validateLastPolledTime =
            pollData ->
                    pollData.getLastPollTime()
                            > System.currentTimeMillis() - activeWorkerLastPollMs;

    public WorkflowExecutorOps(
            DeciderService deciderService,
            MetadataDAO metadataDAO,
            QueueDAO queueDAO,
            MetadataMapperService metadataMapperService,
            WorkflowStatusListener workflowStatusListener,
            TaskStatusListener taskStatusListener,
            ExecutionDAOFacade executionDAOFacade,
            ConductorProperties properties,
            ExecutionLockService executionLockService,
            SystemTaskRegistry systemTaskRegistry,
            ParametersUtils parametersUtils,
            IDGenerator idGenerator,
            Optional<WorkflowMessageQueueDAO> workflowMessageQueueDAO,
            SchemaService schemaService,
            NativeContinuationService nativeContinuationService,
            WorkflowDrivers drivers,
            ExternalPayloadStorage externalPayloadStorage) {
        this.deciderService = deciderService;
        this.nativeContinuationService = nativeContinuationService;
        this.drivers = drivers;
        this.metadataDAO = metadataDAO;
        this.queueDAO = queueDAO;
        this.properties = properties;
        this.metadataMapperService = metadataMapperService;
        this.executionDAOFacade = executionDAOFacade;
        this.activeWorkerLastPollMs = properties.getActiveWorkerLastPollTimeout().toMillis();
        this.workflowStatusListener = workflowStatusListener;
        this.taskStatusListener = taskStatusListener;
        this.executionLockService = executionLockService;
        this.parametersUtils = parametersUtils;
        this.idGenerator = idGenerator;
        this.systemTaskRegistry = systemTaskRegistry;
        this.workflowMessageQueueDAO = workflowMessageQueueDAO;
        this.schemaService = schemaService;
        this.externalPayloadStorage = externalPayloadStorage;
    }

    /**
     * @param workflowId the id of the workflow for which task callbacks are to be reset
     * @throws ConflictException if the workflow is in terminal state
     */
    @Override
    public void resetCallbacksForWorkflow(String workflowId) {
        WorkflowModel workflow = executionDAOFacade.getWorkflowModel(workflowId, true);
        if (workflow.getStatus().isTerminal()) {
            throw new ConflictException(
                    "Workflow is in terminal state. Status = %s", workflow.getStatus());
        }

        // Get SIMPLE tasks in SCHEDULED state that have callbackAfterSeconds > 0 and
        // set the
        // callbackAfterSeconds to 0
        workflow.getTasks().stream()
                .filter(
                        task ->
                                !systemTaskRegistry.isSystemTask(task.getTaskType())
                                        && SCHEDULED == task.getStatus()
                                        && task.getCallbackAfterSeconds() > 0)
                .forEach(
                        task -> {
                            if (queueDAO.resetOffsetTime(
                                    QueueUtils.getQueueName(task), task.getTaskId())) {
                                task.setCallbackAfterSeconds(0);
                                executionDAOFacade.updateTask(task);
                            }
                        });
    }

    @Override
    public String rerun(RerunWorkflowRequest request) {
        Utils.checkNotNull(request.getReRunFromWorkflowId(), "reRunFromWorkflowId is missing");
        if (!rerunWF(
                request.getReRunFromWorkflowId(),
                request.getReRunFromTaskId(),
                request.getTaskInput(),
                request.getWorkflowInput(),
                request.getCorrelationId())) {
            throw new IllegalArgumentException(
                    "Task " + request.getReRunFromTaskId() + " not found");
        }
        return request.getReRunFromWorkflowId();
    }

    /**
     * @param workflowId the id of the workflow to be restarted
     * @param useLatestDefinitions if true, use the latest workflow and task definitions upon
     *     restart
     * @throws ConflictException Workflow is not in a terminal state.
     * @throws NotFoundException Workflow definition is not found or Workflow is deemed
     *     non-restartable as per workflow definition.
     */
    @Override
    public void restart(String workflowId, boolean useLatestDefinitions) {
        final WorkflowModel workflow = executionDAOFacade.getWorkflowModel(workflowId, true);

        if (!workflow.getStatus().isTerminal()) {
            String errorMsg =
                    String.format(
                            "Workflow: %s is not in terminal state, unable to restart.", workflow);
            LOGGER.error(errorMsg);
            throw new ConflictException(errorMsg);
        }

        WorkflowDef workflowDef;
        if (useLatestDefinitions) {
            workflowDef =
                    metadataDAO
                            .getLatestWorkflowDef(workflow.getWorkflowName())
                            .orElseThrow(
                                    () ->
                                            new NotFoundException(
                                                    "Unable to find latest definition for %s",
                                                    workflowId));
            workflow.setWorkflowDefinition(workflowDef);
            workflowDef = metadataMapperService.populateTaskDefinitions(workflowDef);
        } else {
            workflowDef =
                    Optional.ofNullable(workflow.getWorkflowDefinition())
                            .orElseGet(
                                    () ->
                                            metadataDAO
                                                    .getWorkflowDef(
                                                            workflow.getWorkflowName(),
                                                            workflow.getWorkflowVersion())
                                                    .orElseThrow(
                                                            () ->
                                                                    new NotFoundException(
                                                                            "Unable to find definition for %s",
                                                                            workflowId)));
        }

        workflowDef =
                drivers.of(workflow).resetForRestart(workflow, workflowDef, useLatestDefinitions);
        if (!workflowDef.isRestartable()
                && workflow.getStatus()
                        .equals(
                                WorkflowModel.Status
                                        .COMPLETED)) { // Can only restart non-completed workflows
            // when the configuration is set to false
            throw new NotFoundException("Workflow: %s is non-restartable", workflow);
        }

        // Reset the workflow in the primary datastore and remove from indexer; then
        // re-create it
        executionDAOFacade.resetWorkflow(workflowId);

        workflow.getTasks().clear();
        workflow.setReasonForIncompletion(null);
        workflow.setFailedTaskId(null);
        workflow.setCreateTime(System.currentTimeMillis());
        workflow.setEndTime(0);
        workflow.setLastRetriedTime(0);
        // Change the status to running
        workflow.setStatus(WorkflowModel.Status.RUNNING);
        workflow.setOutput(null);
        workflow.setExternalOutputPayloadStoragePath(null);

        try {
            executionDAOFacade.createWorkflow(workflow);
            // Notify on workflow started.
            notifyWorkflowStatusListener(workflow, WorkflowEventType.RESTARTED);
        } catch (Exception e) {
            Monitors.recordWorkflowStartError(
                    workflowDef.getName(), WorkflowContext.get().getClientApp());
            LOGGER.error("Unable to restart workflow: {}", workflowDef.getName(), e);
            terminateWorkflow(workflowId, "Error when restarting the workflow");
            throw e;
        }

        metadataMapperService.populateWorkflowWithDefinitions(workflow);
        decide(workflowId);

        updateAndPushParents(workflow, "restarted");
    }

    /**
     * Gets the last instance of each failed task and reschedule each Gets all cancelled tasks and
     * schedule all of them except JOIN (join should change status to INPROGRESS) Switch workflow
     * back to RUNNING status and call decider.
     *
     * @param workflowId the id of the workflow to be retried
     */
    @Override
    public void retry(String workflowId, boolean resumeSubworkflowTasks) {
        WorkflowModel workflow = executionDAOFacade.getWorkflowModel(workflowId, true);
        if (!workflow.getStatus().isTerminal()) {
            throw new NotFoundException(
                    "Workflow is still running.  status=%s", workflow.getStatus());
        }
        if (workflow.getStatus() == WorkflowModel.Status.COMPLETED) {
            // A retry gives a failed workflow another chance. A completed one may still hold
            // tasks that did not succeed, such as those a TERMINATE with status COMPLETED
            // cancelled; retrying them would reopen a workflow that succeeded. Rerun or restart
            // runs it again.
            throw new ConflictException(
                    "Workflow %s is COMPLETED and cannot be retried; rerun or restart it instead",
                    workflowId);
        }
        if (workflow.getTasks().isEmpty()) {
            throw new ConflictException("Workflow has not started yet");
        }

        if (resumeSubworkflowTasks) {
            Optional<TaskModel> taskToRetry =
                    workflow.getTasks().stream().filter(UNSUCCESSFUL_TERMINAL_TASK).findFirst();
            if (taskToRetry.isPresent()) {
                workflow = findLastFailedSubWorkflowIfAny(taskToRetry.get(), workflow);
                retry(workflow);
                updateAndPushParents(workflow, "retried");
                decide(workflow.getWorkflowId());
            }
        } else {
            retry(workflow);
            updateAndPushParents(workflow, "retried");
            decide(workflow.getWorkflowId());
        }
    }

    private void updateAndPushParents(WorkflowModel workflow, String operation) {
        String workflowIdentifier = "";
        while (workflow.hasParent()) {
            // update parent's sub workflow task
            TaskModel subWorkflowTask =
                    executionDAOFacade.getTaskModel(workflow.getParentWorkflowTaskId());
            if (subWorkflowTask == null || subWorkflowTask.getWorkflowTask() == null) {
                // orphan sub-workflow: parent task reference no longer exists (e.g. parent was
                // restarted and task list was cleared) — stop walking parent chain
                break;
            }
            // An optional child's failure did not fail a standard parent, so it is left as it is.
            // A native parent's tasks are all optional so that its code can catch a failure: one
            // it did not catch failed the parent, which runs again with the child.
            if (subWorkflowTask.getWorkflowTask().isOptional()
                    && !NativeWorkflows.isNative(
                            executionDAOFacade.getWorkflowModel(
                                    workflow.getParentWorkflowId(), false))) {
                LOGGER.info(
                        "Sub workflow task {} is optional, skip updating parents", subWorkflowTask);
                break;
            }
            if (subWorkflowTask.isRetried()
                    && TaskType.TASK_TYPE_SUB_WORKFLOW.equalsIgnoreCase(
                            subWorkflowTask.getTaskType())) {
                // this sub-workflow belongs to a superseded retry attempt; the parent has already
                // advanced to a newer task — stop walking
                break;
            }
            subWorkflowTask.setSubworkflowChanged(true);
            subWorkflowTask.setStatus(IN_PROGRESS);
            subWorkflowTask.setReasonForIncompletion(null);
            executionDAOFacade.updateTask(subWorkflowTask);

            // add an execution log
            String currentWorkflowIdentifier = workflow.toShortString();
            workflowIdentifier =
                    !workflowIdentifier.equals("")
                            ? String.format(
                                    "%s -> %s", currentWorkflowIdentifier, workflowIdentifier)
                            : currentWorkflowIdentifier;
            TaskExecLog log =
                    new TaskExecLog(
                            String.format("Sub workflow %s %s.", workflowIdentifier, operation));
            log.setTaskId(subWorkflowTask.getTaskId());
            executionDAOFacade.addTaskExecLog(Collections.singletonList(log));
            LOGGER.info("Task {} updated. {}", log.getTaskId(), log.getLog());

            // push the parent workflow to decider queue for asynchronous 'decide'
            String parentWorkflowId = workflow.getParentWorkflowId();
            WorkflowModel parentWorkflow =
                    executionDAOFacade.getWorkflowModel(parentWorkflowId, true);
            // A native parent's code saw the child fail and went on from there. It runs again
            // from the sub workflow task when the resumed child ends: what the code did after
            // the task is undone, as a rerun from the task does, and the child stays as it is.
            List<TaskModel> reopenedJoins = new ArrayList<>();
            if (NativeWorkflows.isNative(parentWorkflow)) {
                TaskModel resumed =
                        parentWorkflow.getTasks().stream()
                                .filter(t -> t.getTaskId().equals(subWorkflowTask.getTaskId()))
                                .findFirst()
                                .orElse(subWorkflowTask);
                // the output still says how the child failed, which the code would read again
                resumed.clearOutput();
                executionDAOFacade.updateTask(resumed);
                reopenedJoins.addAll(drivers.of(parentWorkflow).undoAfter(parentWorkflow, resumed));
            }
            parentWorkflow.setStatus(WorkflowModel.Status.RUNNING);
            parentWorkflow.setReasonForIncompletion(null);
            parentWorkflow.setFailedTaskId(null);
            parentWorkflow.setFailedReferenceTaskNames(new HashSet<>());
            parentWorkflow.setFailedTaskNames(new HashSet<>());
            parentWorkflow.setLastRetriedTime(System.currentTimeMillis());
            // Deliberately NOT persisted yet (mirrors OrkesWorkflowExecutor): while the sibling
            // tasks below are being repaired, the stored parent must stay terminal so any
            // concurrent decide bounces off the terminal guard instead of evaluating a RUNNING
            // parent whose CANCELED sibling still points at a not-yet-resumed TERMINATED child
            // (that stale read terminated the freshly retried parent under CI load).

            for (TaskModel task : parentWorkflow.getTasks()) {
                if (task.getTaskType().equalsIgnoreCase(TaskType.TASK_TYPE_SUB_WORKFLOW)
                        && task.getSubWorkflowId() != null
                        && UNSUCCESSFUL_TERMINAL_TASK.test(task)) {
                    // retry sibling sub-workflows that are still in a failed/timed-out state
                    WorkflowModel child =
                            executionDAOFacade.getWorkflowModel(task.getSubWorkflowId(), true);
                    if (child != null) {
                        if (child.getStatus() == WorkflowModel.Status.RUNNING) {
                            // Child was already set RUNNING by an in-progress rerun; surfacing
                            // that
                            // to the parent task without calling retry() avoids creating a
                            // spurious
                            // new task instance that conflicts with the rerun's own
                            // finalizeRerun.
                            task.setStatus(IN_PROGRESS);
                            task.setReasonForIncompletion(null);
                            task.setSubworkflowChanged(true);
                            executionDAOFacade.updateTask(task);
                        } else if (child.getTasks().stream().anyMatch(UNSUCCESSFUL_TERMINAL_TASK)) {
                            retry(child);
                            task.setStatus(IN_PROGRESS);
                            task.setReasonForIncompletion(null);
                            task.setSubworkflowChanged(true);
                            executionDAOFacade.updateTask(task);
                        }
                    }
                } else if (task.getStatus() == CANCELED) {
                    if (task.getTaskType().equalsIgnoreCase(TaskType.JOIN.toString())
                            || task.getTaskType().equalsIgnoreCase(TaskType.DO_WHILE.toString())) {
                        task.setStatus(IN_PROGRESS);
                        executionDAOFacade.updateTask(task);
                    } else {
                        task.setRetryCount(task.getRetryCount() + 1);
                        task.setReasonForIncompletion(null);
                        task.setPollCount(0);
                        task.setWorkerId(null);
                        task.setScheduledTime(System.currentTimeMillis());
                        task.setStartTime(0);
                        task.setEndTime(0);
                        task.setRetried(false);
                        task.setExecuted(false);
                        task.setStatus(SCHEDULED);
                        executionDAOFacade.updateTask(task);
                        addTaskToQueue(task);
                    }
                }
            }

            // Persist the RUNNING parent only after every sibling task above has been
            // repaired, then decide inline (not via the decider queue) so the first evaluation
            // of the revived parent happens on the fully repaired state — mirrors
            // OrkesWorkflowExecutor.
            executionDAOFacade.updateWorkflow(parentWorkflow);
            // JOINs a native parent waits on again, saved and queued once the parent is saved
            reopenedJoins.forEach(
                    join -> {
                        executionDAOFacade.updateTask(join);
                        addTaskToQueue(join);
                    });

            try {
                WorkflowStatusListener.WorkflowEventType event =
                        WorkflowStatusListener.WorkflowEventType.valueOf(operation.toUpperCase());
                notifyWorkflowStatusListener(parentWorkflow, event);
            } catch (IllegalArgumentException e) {
                LOGGER.warn("Unknown workflow operation: {}", operation);
            }

            decide(parentWorkflowId);

            workflow = parentWorkflow;
        }
    }

    private void resetUnsuccessfulJoinTasks(WorkflowModel workflow) {
        if (workflow.getWorkflowDefinition().containsType(TaskType.TASK_TYPE_JOIN)
                || workflow.getWorkflowDefinition()
                        .containsType(TaskType.TASK_TYPE_FORK_JOIN_DYNAMIC)) {
            // saved before queued: a JOIN the async executor picks up must see itself reopened
            List<TaskModel> joins =
                    workflow.getTasks().stream().filter(UNSUCCESSFUL_JOIN_TASK).toList();
            joins.forEach(
                    task -> {
                        task.setStatus(TaskModel.Status.IN_PROGRESS);
                        executionDAOFacade.updateTask(task);
                    });
            joins.forEach(this::addTaskToQueue);
        }
    }

    private void retry(WorkflowModel workflow) {
        WorkflowDriver.RetryOutcome outcome = drivers.of(workflow).retry(workflow);
        switch (outcome.next()) {
            case RETRY_FAILED_TASKS -> retryFailedTasks(workflow);
            case RERUN_FROM_TASK ->
                    rerunWF(workflow.getWorkflowId(), outcome.taskId(), null, null, null);
            case DONE -> {}
        }
    }

    private void retryFailedTasks(WorkflowModel workflow) {
        // Get all FAILED or CANCELED tasks that are not COMPLETED (or reach other
        // terminal states)
        // on further executions.
        // // Eg: for Seq of tasks task1.CANCELED, task1.COMPLETED, task1 shouldn't be
        // retried.
        // Throw an exception if there are no FAILED tasks.
        // Handle JOIN task CANCELED status as special case.
        Map<String, TaskModel> retriableMap = new HashMap<>();
        // JOINs and loops reopened in place: queued only once the retry is saved, or the async
        // executor runs one on the stored workflow, where the attempts the retry replaces have
        // not yet been marked retried, and it ends the workflow again on them
        List<TaskModel> reopened = new ArrayList<>();
        for (TaskModel task : workflow.getTasks()) {
            switch (task.getStatus()) {
                case FAILED:
                    if (task.getTaskType().equalsIgnoreCase(TaskType.JOIN.toString())
                            || task.getTaskType()
                                    .equalsIgnoreCase(TaskType.EXCLUSIVE_JOIN.toString())) {
                        @SuppressWarnings("unchecked")
                        List<String> joinOn = (List<String>) task.getInputData().get("joinOn");
                        boolean joinOnFailedPermissive = isJoinOnFailedPermissive(joinOn, workflow);
                        if (joinOnFailedPermissive) {
                            task.setStatus(IN_PROGRESS);
                            reopened.add(task);
                            break;
                        }
                    }
                case FAILED_WITH_TERMINAL_ERROR:
                case TIMED_OUT:
                    retriableMap.put(task.getReferenceTaskName(), task);
                    break;
                case CANCELED:
                    if (task.getTaskType().equalsIgnoreCase(TaskType.JOIN.toString())
                            || task.getTaskType().equalsIgnoreCase(TaskType.DO_WHILE.toString())) {
                        task.setStatus(IN_PROGRESS);
                        reopened.add(task);
                        // Task doesn't have to be updated yet. Will be updated along with other
                        // Workflow tasks downstream.
                    } else {
                        retriableMap.put(task.getReferenceTaskName(), task);
                    }
                    break;
                default:
                    retriableMap.remove(task.getReferenceTaskName());
                    break;
            }
        }

        // if workflow TIMED_OUT due to timeoutSeconds configured in the workflow
        // definition,
        // it may not have any unsuccessful tasks that can be retried
        if (retriableMap.values().size() == 0
                && workflow.getStatus() != WorkflowModel.Status.TIMED_OUT) {
            throw new ConflictException(
                    "There are no retryable tasks! Use restart if you want to attempt entire workflow execution again.");
        }

        // Update Workflow with new status.
        // This should load Workflow from archive, if archived.
        workflow.setStatus(WorkflowModel.Status.RUNNING);
        workflow.setLastRetriedTime(System.currentTimeMillis());
        String lastReasonForIncompletion = workflow.getReasonForIncompletion();
        workflow.setReasonForIncompletion(null);
        executionDAOFacade.updateWorkflow(workflow);
        notifyWorkflowStatusListener(workflow, WorkflowEventType.RETRIED);
        LOGGER.info(
                "Workflow {} that failed due to '{}' was retried",
                workflow.toShortString(),
                lastReasonForIncompletion);

        // taskToBeRescheduled would set task `retried` to true, and hence it's
        // important to
        // updateTasks after obtaining task copy from taskToBeRescheduled.
        final WorkflowModel finalWorkflow = workflow;
        List<TaskModel> retriableTasks =
                retriableMap.values().stream()
                        .sorted(Comparator.comparingInt(TaskModel::getSeq))
                        .map(task -> taskToBeRescheduled(finalWorkflow, task))
                        .collect(Collectors.toList());

        dedupAndAddTasks(workflow, retriableTasks);
        // Note: updateTasks before updateWorkflow might fail when Workflow is archived
        // and doesn't
        // exist in primary store.
        executionDAOFacade.updateTasks(workflow.getTasks());
        scheduleTask(workflow, retriableTasks);
        reopened.forEach(this::addTaskToQueue);
        // Push AFTER tasks are reset so async decider sees SCHEDULED/IN_PROGRESS, not stale state
        queueDAO.push(
                DECIDER_QUEUE,
                workflow.getWorkflowId(),
                workflow.getPriority(),
                properties.getWorkflowOffsetTimeout().getSeconds());
    }

    private WorkflowModel findLastFailedSubWorkflowIfAny(
            TaskModel task, WorkflowModel parentWorkflow) {
        if (!UNSUCCESSFUL_TERMINAL_TASK.test(task)) return parentWorkflow;

        if (TaskType.TASK_TYPE_SUB_WORKFLOW.equals(task.getTaskType())) {
            WorkflowModel subWorkflow =
                    executionDAOFacade.getWorkflowModel(task.getSubWorkflowId(), true);
            return subWorkflow.getTasks().stream()
                    .filter(UNSUCCESSFUL_TERMINAL_TASK)
                    .findFirst()
                    .map(t -> findLastFailedSubWorkflowIfAny(t, subWorkflow))
                    .orElse(parentWorkflow);
        }

        if (TaskType.TASK_TYPE_DO_WHILE.equals(task.getTaskType())) {
            return parentWorkflow.getTasks().stream()
                    .filter(t -> TaskType.TASK_TYPE_SUB_WORKFLOW.equals(t.getTaskType()))
                    .filter(UNSUCCESSFUL_TERMINAL_TASK)
                    .findFirst()
                    .map(t -> findLastFailedSubWorkflowIfAny(t, parentWorkflow))
                    .orElse(parentWorkflow);
        }

        return parentWorkflow;
    }

    /**
     * Reschedule a task
     *
     * @param task failed or cancelled task
     * @return new instance of a task with "SCHEDULED" status
     */
    private TaskModel taskToBeRescheduled(WorkflowModel workflow, TaskModel task) {
        // Container and join tasks are retried in place (same task id), mirroring
        // OrkesWorkflowExecutor#taskToBeRescheduled. JOIN/EXCLUSIVE_JOIN are included here
        // because conductor-oss's Join is async (Orkes' is sync and takes the sync-system-task
        // copy branch there): a JOIN must never be SCHEDULED — the mappers create joins
        // IN_PROGRESS because the async executor evaluates a JOIN only via execute() (called
        // for IN_PROGRESS tasks), so a fresh SCHEDULED copy is popped, never evaluated, and
        // postponed forever, leaving the workflow RUNNING after every branch completes.
        if (task.getTaskType().equalsIgnoreCase(TaskType.DO_WHILE.name())
                || task.getTaskType().equalsIgnoreCase(TaskType.FORK_JOIN.name())
                || task.getTaskType().equalsIgnoreCase(TaskType.JOIN.name())
                || task.getTaskType().equalsIgnoreCase(TaskType.EXCLUSIVE_JOIN.name())) {
            task.setRetried(false);
            task.setRetryCount(task.getRetryCount() + 1);
            task.setStatus(IN_PROGRESS);
            return task;
        }
        TaskModel taskToBeRetried = task.copy();
        taskToBeRetried.setTaskId(idGenerator.generate());
        taskToBeRetried.setRetriedTaskId(task.getTaskId());
        taskToBeRetried.setStatus(SCHEDULED);
        taskToBeRetried.setRetryCount(task.getRetryCount() + 1);
        taskToBeRetried.setRetried(false);
        taskToBeRetried.setPollCount(0);
        taskToBeRetried.setCallbackAfterSeconds(0);
        taskToBeRetried.setSubWorkflowId(null);
        taskToBeRetried.setScheduledTime(0);
        taskToBeRetried.setStartTime(0);
        taskToBeRetried.setEndTime(0);
        taskToBeRetried.setWorkerId(null);
        taskToBeRetried.setReasonForIncompletion(null);
        taskToBeRetried.setSeq(0);
        // an operator's retry gives the task a fresh total time budget; scheduling stamps it
        taskToBeRetried.setFirstScheduledTime(0);
        clearRetriedTaskRuntimeState(taskToBeRetried);

        // perform parameter replacement for retried task
        if (taskToBeRetried.getWorkflowTask() != null) {
            Optional<Map<String, Object>> rebuilt =
                    deciderService.rebuildInputForRetry(
                            workflow,
                            taskToBeRetried.getWorkflowTask(),
                            taskToBeRetried.getWorkflowTask().getTaskDefinition(),
                            taskToBeRetried);
            if (rebuilt.isPresent()) {
                // As for a newly scheduled task: the mapper gives the whole input, and a large
                // input goes to external storage again when the task is created.
                taskToBeRetried.setInputData(rebuilt.get());
                taskToBeRetried.setExternalInputPayloadStoragePath(null);
            } else {
                Map<String, Object> taskInput =
                        parametersUtils.getTaskInput(
                                taskToBeRetried.getWorkflowTask().getInputParameters(),
                                workflow,
                                taskToBeRetried.getWorkflowTask().getTaskDefinition(),
                                taskToBeRetried.getTaskId());
                taskToBeRetried.getInputData().putAll(taskInput);
            }
        }
        clearLegacySubWorkflowId(taskToBeRetried);

        task.setRetried(true);
        // since this task is being retried and a retry has been computed, task
        // lifecycle is
        // complete
        task.setExecuted(true);
        return taskToBeRetried;
    }

    private void clearRetriedTaskRuntimeState(TaskModel task) {
        task.setUpdateTime(0);
        task.setCallbackAfterMs(0);
        task.setOutputData(new HashMap<>());
        task.setExternalOutputPayloadStoragePath(null);
        task.setOutputMessage(null);
    }

    public static void clearLegacySubWorkflowId(TaskModel task) {
        task.setSubWorkflowId(null);
        task.getInputData().remove("subWorkflowId");
        task.getOutputData().remove("subWorkflowId");
    }

    private void endExecution(WorkflowModel workflow, TaskModel terminateTask) {
        boolean raiseFinalizedNotification = false;
        if (terminateTask != null) {
            String terminationStatus =
                    (String)
                            terminateTask
                                    .getInputData()
                                    .get(Terminate.getTerminationStatusParameter());
            String reason =
                    (String)
                            terminateTask
                                    .getInputData()
                                    .get(Terminate.getTerminationReasonParameter());
            if (StringUtils.isBlank(reason)) {
                reason =
                        String.format(
                                "Workflow is %s by TERMINATE task: %s",
                                terminationStatus, terminateTask.getTaskId());
            }
            if (WorkflowModel.Status.FAILED.name().equals(terminationStatus)) {
                workflow.setStatus(WorkflowModel.Status.FAILED);
                workflow =
                        terminate(
                                workflow,
                                new TerminateWorkflowException(
                                        reason, workflow.getStatus(), terminateTask));
            } else if (WorkflowModel.Status.TERMINATED.name().equals(terminationStatus)) {
                workflow.setStatus(WorkflowModel.Status.TERMINATED);
                workflow =
                        terminate(
                                workflow,
                                new TerminateWorkflowException(
                                        reason, workflow.getStatus(), terminateTask));
            } else {
                workflow.setReasonForIncompletion(reason);
                workflow = completeWorkflow(workflow);
                raiseFinalizedNotification = true;
            }
        } else {
            workflow = completeWorkflow(workflow);
            raiseFinalizedNotification = true;
        }
        cancelNonTerminalTasks(workflow, raiseFinalizedNotification);
    }

    /**
     * @param workflow the workflow to be completed
     * @throws ConflictException if workflow is already in terminal state.
     */
    @VisibleForTesting
    WorkflowModel completeWorkflow(WorkflowModel workflow) {
        LOGGER.debug("Completing workflow execution for {}", workflow.getWorkflowId());

        if (workflow.getStatus().equals(WorkflowModel.Status.COMPLETED)) {
            queueDAO.remove(DECIDER_QUEUE, workflow.getWorkflowId()); // remove from the sweep queue
            executionDAOFacade.removeFromPendingWorkflow(
                    workflow.getWorkflowName(), workflow.getWorkflowId());
            LOGGER.debug("Workflow: {} has already been completed.", workflow.getWorkflowId());
            return workflow;
        }

        if (workflow.getStatus().isTerminal()) {
            String msg =
                    "Workflow is already in terminal state. Current status: "
                            + workflow.getStatus();
            throw new ConflictException(msg);
        }

        deciderService.updateWorkflowOutput(workflow, null);

        try {
            validateSchema(outputSchemaOf(workflow.getWorkflowDefinition()), workflow.getOutput());
        } catch (SchemaValidationException e) {
            throw new TerminateWorkflowException(e.getMessage(), WorkflowModel.Status.FAILED);
        }

        workflow.setStatus(WorkflowModel.Status.COMPLETED);

        // update the failed reference task names
        List<TaskModel> failedTasks =
                workflow.getTasks().stream()
                        .filter(
                                t ->
                                        FAILED.equals(t.getStatus())
                                                || FAILED_WITH_TERMINAL_ERROR.equals(t.getStatus()))
                        .collect(Collectors.toList());

        workflow.getFailedReferenceTaskNames()
                .addAll(
                        failedTasks.stream()
                                .map(TaskModel::getReferenceTaskName)
                                .collect(Collectors.toSet()));

        workflow.getFailedTaskNames()
                .addAll(
                        failedTasks.stream()
                                .map(TaskModel::getTaskDefName)
                                .collect(Collectors.toSet()));

        executionDAOFacade.updateWorkflow(workflow);
        LOGGER.debug("Completed workflow execution for {}", workflow.getWorkflowId());
        notifyWorkflowStatusListener(workflow, WorkflowEventType.COMPLETED);
        Monitors.recordWorkflowCompletion(
                workflow.getWorkflowName(),
                workflow.getEndTime() - workflow.getCreateTime(),
                workflow.getOwnerApp());

        if (workflow.hasParent()) {
            updateParentWorkflowTask(workflow);
            LOGGER.info(
                    "{} updated parent {} task {}",
                    workflow.toShortString(),
                    workflow.getParentWorkflowId(),
                    workflow.getParentWorkflowTaskId());
            expediteLazyWorkflowEvaluation(workflow.getParentWorkflowId());
        }

        discardWorkflowMessages(workflow);
        executionLockService.releaseLock(workflow.getWorkflowId());
        executionLockService.deleteLock(workflow.getWorkflowId());
        return workflow;
    }

    /**
     * Deletes the messages of an execution that has ended. Messages still queued were accepted but
     * will never be handled, so the loss is logged and counted rather than silent.
     */
    private void discardWorkflowMessages(WorkflowModel workflow) {
        workflowMessageQueueDAO.ifPresent(
                dao -> {
                    long left = dao.size(workflow.getWorkflowId());
                    if (left > 0) {
                        LOGGER.warn(
                                "Workflow {} ended with status {} and {} undelivered message(s); discarding them",
                                workflow.getWorkflowId(),
                                workflow.getStatus(),
                                left);
                        Monitors.recordWorkflowMessagesDiscarded(workflow.getWorkflowName());
                    }
                    dao.delete(workflow.getWorkflowId());
                });
    }

    @Override
    public void terminateWorkflow(String workflowId, String reason) {
        WorkflowModel workflow = executionDAOFacade.getWorkflowModel(workflowId, true);
        if (WorkflowModel.Status.COMPLETED.equals(workflow.getStatus())) {
            throw new ConflictException("Cannot terminate a COMPLETED workflow.");
        }
        if (WorkflowModel.Status.TERMINATED.equals(workflow.getStatus())) {
            // Workflow is already in TERMINATED state; no additional termination action is
            // required.
            return;
        }
        if (workflow.getStatus().isTerminal()) {
            // it already ended, FAILED or TIMED_OUT: terminating would relabel it and replace
            // the reason it ended
            throw new ConflictException(
                    "Cannot terminate a %s workflow.", workflow.getStatus().name());
        }
        workflow.setStatus(WorkflowModel.Status.TERMINATED);
        terminateWorkflow(workflow, reason, null);
    }

    /**
     * @param workflow Workflow to be terminated
     * @param reason Reason for termination
     * @param failureWorkflow Failure workflow (if any), to be triggered as a result of this
     *     termination
     * @param failureWorkflowVersion Failure workflow version (if any)
     */
    @Override
    public WorkflowModel terminateWorkflow(
            WorkflowModel workflow,
            String reason,
            String failureWorkflow,
            Integer failureWorkflowVersion) {
        try {
            executionLockService.acquireLock(workflow.getWorkflowId(), 60000);

            if (!workflow.getStatus().isTerminal()) {
                workflow.setStatus(WorkflowModel.Status.TERMINATED);
            }

            try {
                deciderService.updateWorkflowOutput(workflow, null);
            } catch (Exception e) {
                // catch any failure in this step and continue the execution of terminating
                // workflow
                LOGGER.error(
                        "Failed to update output data for workflow: {}",
                        workflow.getWorkflowId(),
                        e);
                Monitors.error(CLASS_NAME, "terminateWorkflow");
            }

            // update the failed reference task names
            List<TaskModel> failedTasks =
                    workflow.getTasks().stream()
                            .filter(
                                    t ->
                                            FAILED.equals(t.getStatus())
                                                    || FAILED_WITH_TERMINAL_ERROR.equals(
                                                            t.getStatus()))
                            .collect(Collectors.toList());

            workflow.getFailedReferenceTaskNames()
                    .addAll(
                            failedTasks.stream()
                                    .map(TaskModel::getReferenceTaskName)
                                    .collect(Collectors.toSet()));

            workflow.getFailedTaskNames()
                    .addAll(
                            failedTasks.stream()
                                    .map(TaskModel::getTaskDefName)
                                    .collect(Collectors.toSet()));

            String workflowId = workflow.getWorkflowId();
            workflow.setReasonForIncompletion(reason);
            // Cancel non-terminal tasks before updating workflow state and notifying the status
            // listener. The TERMINATED notification may trigger an archiving listener (e.g.
            // ArchivingWorkflowStatusListener) that immediately removes the workflow from the
            // primary data store. Archival requires tasks to be in a terminal state, so we must
            // cancel SCHEDULED/IN_PROGRESS tasks first.
            List<String> cancelErrors = cancelNonTerminalTasks(workflow);
            if (!cancelErrors.isEmpty()) {
                throw new NonTransientException(
                        String.format(
                                "Error canceling system tasks: %s",
                                String.join(",", cancelErrors)));
            }
            executionDAOFacade.updateWorkflow(workflow);
            notifyWorkflowStatusListener(workflow, WorkflowEventType.TERMINATED);
            Monitors.recordWorkflowTermination(
                    workflow.getWorkflowName(), workflow.getStatus(), workflow.getOwnerApp());
            LOGGER.info("Workflow {} is terminated because of {}", workflowId, reason);
            List<TaskModel> tasks = workflow.getTasks();
            try {
                // Remove from the task queue if they were there
                tasks.forEach(
                        task -> queueDAO.remove(QueueUtils.getQueueName(task), task.getTaskId()));
            } catch (Exception e) {
                LOGGER.warn(
                        "Error removing task(s) from queue during workflow termination : {}",
                        workflowId,
                        e);
            }

            if (workflow.hasParent()) {
                updateParentWorkflowTask(workflow);
                LOGGER.info(
                        "{} updated parent {} task {}",
                        workflow.toShortString(),
                        workflow.getParentWorkflowId(),
                        workflow.getParentWorkflowTaskId());
                expediteLazyWorkflowEvaluation(workflow.getParentWorkflowId());
            }

            if (!StringUtils.isBlank(failureWorkflow)) {
                Map<String, Object> input = new HashMap<>(workflow.getInput());
                input.put("workflowId", workflowId);
                input.put("reason", reason);
                input.put("failureStatus", workflow.getStatus().toString());
                if (workflow.getFailedTaskId() != null) {
                    input.put("failureTaskId", workflow.getFailedTaskId());
                }
                // Convert to a Map: the JsonPath provider used by ParametersUtils cannot traverse
                // POJOs, so a raw WorkflowModel makes nested references like
                // ${workflow.input.failedWorkflow.workflowId} silently resolve to null (#1164).
                input.put(
                        "failedWorkflow",
                        OBJECT_MAPPER.convertValue(
                                workflow, new TypeReference<Map<String, Object>>() {}));

                try {
                    String failureWFId = idGenerator.generate();
                    StartWorkflowInput startWorkflowInput = new StartWorkflowInput();
                    startWorkflowInput.setName(failureWorkflow);
                    startWorkflowInput.setVersion(failureWorkflowVersion);
                    startWorkflowInput.setWorkflowInput(input);
                    startWorkflowInput.setCorrelationId(workflow.getCorrelationId());
                    startWorkflowInput.setTaskToDomain(workflow.getTaskToDomain());
                    startWorkflowInput.setWorkflowId(failureWFId);
                    startWorkflowInput.setTriggeringWorkflowId(workflowId);

                    startWorkflow(startWorkflowInput);

                    workflow.addOutput("conductor.failure_workflow", failureWFId);
                } catch (Exception e) {
                    LOGGER.error("Failed to start error workflow", e);
                    workflow.getOutput()
                            .put(
                                    "conductor.failure_workflow",
                                    "Error workflow "
                                            + failureWorkflow
                                            + " failed to start.  reason: "
                                            + e.getMessage());
                    Monitors.recordWorkflowStartError(
                            failureWorkflow, WorkflowContext.get().getClientApp());
                }
                executionDAOFacade.updateWorkflow(workflow);
            }
            executionDAOFacade.removeFromPendingWorkflow(
                    workflow.getWorkflowName(), workflow.getWorkflowId());

            discardWorkflowMessages(workflow);
            return workflow;
        } finally {
            executionLockService.releaseLock(workflow.getWorkflowId());
            executionLockService.deleteLock(workflow.getWorkflowId());
        }
    }

    /**
     * @param taskResult the task result to be updated.
     * @throws IllegalArgumentException if the {@link TaskResult} is null. @Returns Updated task
     * @throws NotFoundException if the Task is not found.
     */
    @Override
    public TaskModel updateTask(TaskResult taskResult) {
        if (taskResult == null) {
            throw new IllegalArgumentException("Task object is null");
        } else if (taskResult.isExtendLease()) {
            extendLease(taskResult);
            return null;
        }
        if (NativeWorkflows.isSyntheticId(taskResult.getTaskId())) {
            // the bootstrap or handler continuation of a native workflow: no task row. The id
            // names the execution; a completion that names another one would apply there
            String owner = NativeWorkflows.workflowIdOf(taskResult.getTaskId());
            if (!owner.equals(taskResult.getWorkflowInstanceId())) {
                throw new IllegalArgumentException(
                        String.format(
                                "Continuation %s belongs to workflow %s, not %s",
                                taskResult.getTaskId(), owner, taskResult.getWorkflowInstanceId()));
            }
            return completeContinuationLocked(taskResult, null);
        }

        String workflowId = taskResult.getWorkflowInstanceId();
        WorkflowModel workflowInstance = executionDAOFacade.getWorkflowModel(workflowId, false);

        TaskModel task =
                Optional.ofNullable(executionDAOFacade.getTaskModel(taskResult.getTaskId()))
                        .orElseThrow(
                                () ->
                                        new NotFoundException(
                                                "No such task found by id: %s",
                                                taskResult.getTaskId()));
        if (NativeWorkflows.isAwaited(task)
                && NativeWorkflows.isContinuationCompletion(taskResult.getOutputData())) {
            // the code paused on this task and its continuation finished: the result is the
            // code's, not the task's, whose own status stays what its worker set (a stale one is
            // refused, never applied to the task)
            return completeContinuationLocked(taskResult, task);
        }

        LOGGER.debug("Task: {} belonging to Workflow {} being updated", task, workflowInstance);

        String taskQueueName = QueueUtils.getQueueName(task);

        if (task.getStatus().isTerminal()) {
            // Task was already updated....
            queueDAO.remove(taskQueueName, taskResult.getTaskId());
            LOGGER.info(
                    "Task: {} has already finished execution with status: {} within workflow: {}. Removed task from queue: {}",
                    task.getTaskId(),
                    task.getStatus(),
                    task.getWorkflowInstanceId(),
                    taskQueueName);
            Monitors.recordUpdateConflict(
                    task.getTaskType(), workflowInstance.getWorkflowName(), task.getStatus());
            return task;
        }

        if (workflowInstance.getStatus().isTerminal()) {
            // Workflow is in terminal state
            queueDAO.remove(taskQueueName, taskResult.getTaskId());
            LOGGER.info(
                    "Workflow: {} has already finished execution. Task update for: {} ignored and removed from Queue: {}.",
                    workflowInstance,
                    taskResult.getTaskId(),
                    taskQueueName);
            Monitors.recordUpdateConflict(
                    task.getTaskType(),
                    workflowInstance.getWorkflowName(),
                    workflowInstance.getStatus());
            return task;
        }

        // for system tasks, setting to SCHEDULED would mean restarting the task which
        // is
        // undesirable
        // for worker tasks, set status to SCHEDULED and push to the queue
        if (!systemTaskRegistry.isSystemTask(task.getTaskType())
                && taskResult.getStatus() == TaskResult.Status.IN_PROGRESS) {
            task.setStatus(SCHEDULED);
        } else {
            task.setStatus(TaskModel.Status.valueOf(taskResult.getStatus().name()));
        }
        task.setOutputMessage(taskResult.getOutputMessage());
        task.setReasonForIncompletion(taskResult.getReasonForIncompletion());
        task.setWorkerId(taskResult.getWorkerId());
        task.setCallbackAfterSeconds(taskResult.getCallbackAfterSeconds());
        task.setOutputData(taskResult.getOutputData());
        task.setSubWorkflowId(taskResult.getSubWorkflowId());

        if (StringUtils.isNotBlank(taskResult.getExternalOutputPayloadStoragePath())) {
            task.setExternalOutputPayloadStoragePath(
                    taskResult.getExternalOutputPayloadStoragePath());
        }

        // Only check output for COMPLETED tasks. Externalized outputs are skipped: outputData is
        // empty in that case, so validating it would reject valid large payloads.
        if (task.getStatus() == COMPLETED
                && StringUtils.isBlank(task.getExternalOutputPayloadStoragePath())) {
            try {
                validateSchema(outputSchemaOf(taskDefinitionOrNull(task)), task.getOutputData());
            } catch (SchemaValidationException e) {
                // Terminal: re-running won't fix an invalid output shape.
                task.setStatus(FAILED_WITH_TERMINAL_ERROR);
                task.setReasonForIncompletion(e.getMessage());
            }
        }

        if (task.getStatus().isTerminal()) {
            task.setEndTime(System.currentTimeMillis());
        }

        // Update message in Task queue based on Task status
        switch (task.getStatus()) {
            case COMPLETED:
            case CANCELED:
            case FAILED:
            case FAILED_WITH_TERMINAL_ERROR:
            case TIMED_OUT:
                try {
                    queueDAO.remove(taskQueueName, taskResult.getTaskId());
                    LOGGER.debug(
                            "Task: {} removed from taskQueue: {} since the task status is {}",
                            task,
                            taskQueueName,
                            task.getStatus().name());
                } catch (Exception e) {
                    // Ignore exceptions on queue remove as it wouldn't impact task and workflow
                    // execution, and will be cleaned up eventually
                    String errorMsg =
                            String.format(
                                    "Error removing the message in queue for task: %s for workflow: %s",
                                    task.getTaskId(), workflowId);
                    LOGGER.warn(errorMsg, e);
                    Monitors.recordTaskQueueOpError(
                            task.getTaskType(), workflowInstance.getWorkflowName());
                }
                break;
            case IN_PROGRESS:
            case SCHEDULED:
                try {
                    long callBack = taskResult.getCallbackAfterSeconds();
                    queueDAO.postpone(
                            taskQueueName, task.getTaskId(), task.getWorkflowPriority(), callBack);
                    LOGGER.debug(
                            "Task: {} postponed in taskQueue: {} since the task status is {} with callbackAfterSeconds: {}",
                            task,
                            taskQueueName,
                            task.getStatus().name(),
                            callBack);
                } catch (Exception e) {
                    // Throw exceptions on queue postpone, this would impact task execution
                    String errorMsg =
                            String.format(
                                    "Error postponing the message in queue for task: %s for workflow: %s",
                                    task.getTaskId(), workflowId);
                    LOGGER.error(errorMsg, e);
                    Monitors.recordTaskQueueOpError(
                            task.getTaskType(), workflowInstance.getWorkflowName());
                    throw new TransientException(errorMsg, e);
                }
                break;
            default:
                break;
        }

        // Throw a TransientException if below operations fail to avoid workflow
        // inconsistencies.
        boolean written;
        try {
            // The check above read the task; another update of the same task may have finished it
            // since. The write is conditional on the stored task not having finished, in the store
            // itself, so that update is never undone.
            written = executionDAOFacade.updateTaskIfNotTerminal(task);
        } catch (Exception e) {
            String errorMsg =
                    String.format(
                            "Error updating task: %s for workflow: %s",
                            task.getTaskId(), workflowId);
            LOGGER.error(errorMsg, e);
            Monitors.recordTaskUpdateError(task.getTaskType(), workflowInstance.getWorkflowName());
            throw new TransientException(errorMsg, e);
        }
        if (!written) {
            // finished by another update between the read and the write: as above, the update is
            // ignored; that update decides the workflow
            TaskModel stored = executionDAOFacade.getTaskModel(task.getTaskId());
            LOGGER.info(
                    "Task: {} was finished by another update while this one was applied; update ignored",
                    task.getTaskId());
            Monitors.recordUpdateConflict(
                    task.getTaskType(),
                    workflowInstance.getWorkflowName(),
                    stored != null ? stored.getStatus() : task.getStatus());
            return stored != null ? stored : task;
        }

        try {
            notifyTaskStatusListener(task);
        } catch (Exception e) {
            String errorMsg =
                    String.format(
                            "Error while notifying TaskStatusListener: %s for workflow: %s",
                            task.getTaskId(), workflowId);
            LOGGER.error(errorMsg, e);
        }

        List<TaskExecLog> taskLogs = taskResult.getLogs();
        if (taskLogs != null) {
            taskLogs.forEach(taskExecLog -> taskExecLog.setTaskId(task.getTaskId()));
            executionDAOFacade.addTaskExecLog(taskLogs);
        }

        if (task.getStatus().isTerminal()) {
            long duration = getTaskDuration(0, task);
            long lastDuration = task.getEndTime() - task.getStartTime();
            Monitors.recordTaskExecutionTime(
                    task.getTaskDefName(), duration, true, task.getStatus());
            Monitors.recordTaskExecutionTime(
                    task.getTaskDefName(), lastDuration, false, task.getStatus());
        }

        if (properties.isHumanTaskPreventsDeciderQueue()
                && TaskType.TASK_TYPE_HUMAN.equals(task.getTaskType())
                && task.getStatus().isTerminal()) {
            // The sweeper removes workflows blocked on a HUMAN task from the decider queue.
            // Re-queue this workflow so it is evaluated immediately now that the HUMAN task has
            // reached a terminal status.
            queueDAO.push(DECIDER_QUEUE, workflowId, workflowInstance.getPriority(), 0);
            LOGGER.debug(
                    "Waking up workflow {} because HUMAN task {} reached terminal status {}",
                    workflowId,
                    task.getTaskId(),
                    task.getStatus());
        }

        if (!isLazyEvaluateWorkflow(workflowInstance.getWorkflowDefinition(), task)) {
            decide(workflowId);
        }
        return task;
    }

    /**
     * Applies a native continuation's completion, under the workflow lock the caller holds: the
     * fragment is appended, the marker recorded, the touched tasks saved before the workflow row,
     * the queue message acknowledged, and the execution completed or failed when its code returned.
     * Returns the task the code paused on (or a stand-in for the bootstrap and handler lanes).
     */
    private TaskModel completeContinuation(
            TaskResult taskResult, TaskModel awaited, WorkflowModel workflow) {
        String workflowId = taskResult.getWorkflowInstanceId();
        // What the update returns: a finished task of the code type, so that update-v2 polls the
        // continuation queue for this worker's next continuation rather than the queue of the
        // task the code paused on (which another kind of worker serves).
        TaskModel standIn = new TaskModel();
        standIn.setTaskId(taskResult.getTaskId());
        standIn.setWorkflowInstanceId(workflowId);
        standIn.setStatus(COMPLETED);
        if (workflow.getNativeState() != null) {
            standIn.setTaskType(NativeWorkflows.codeType(workflow));
        }
        if (workflow.getStatus().isTerminal()) {
            LOGGER.info(
                    "Workflow {} has already finished; continuation {} ignored",
                    workflow.toShortString(),
                    taskResult.getTaskId());
            return standIn;
        }
        // the task as this execution has it now: one a rerun removed is no longer waited on
        TaskModel target =
                awaited == null
                        ? null
                        : workflow.getTasks().stream()
                                .filter(t -> awaited.getTaskId().equals(t.getTaskId()))
                                .findFirst()
                                .orElseThrow(
                                        () ->
                                                new ConflictException(
                                                        "Task %s is no longer part of workflow %s",
                                                        awaited.getTaskId(), workflowId));
        NativeContinuationService.Completion completion =
                nativeContinuationService.complete(workflow, target, taskResult);
        // a deferred continuation is offered again after its backoff, saved with the rest
        NativeContinuationService.Offer offer =
                completion.deferred && !completion.waitsForHandlers && !completion.waitsForResume
                        ? nativeContinuationService.offer(
                                workflow,
                                target != null
                                        ? NativeWorkflows.markerOf(workflow, target)
                                        : NativeWorkflows.syntheticMarkerOf(
                                                workflow, completion.ackId),
                                completion.ackId,
                                completion.retryDelaySeconds)
                        : null;
        // The tasks first, then the workflow row: the definition that holds the fragment and the
        // marker that says it applied, together. A server that dies between the two writes has
        // saved only that the awaited task is to be evaluated again (and the WAITs a handler run
        // released as completed): the marker is still leased, so the completion applies when the
        // worker sends it again, or when the continuation is redelivered and run again. The
        // other way round, the row said the continuation applied while the task said it was
        // evaluated, and no decide ever scheduled what the fragment appended.
        executionDAOFacade.updateTasks(completion.touchedTasks);
        executionDAOFacade.updateWorkflow(workflow);
        if (completion.ackQueue != null) {
            queueDAO.remove(completion.ackQueue, completion.ackId);
        }
        if (completion.ackPinnedQueue != null) {
            // offered to the worker that held the execution as well: neither message is left
            queueDAO.remove(completion.ackPinnedQueue, completion.ackId);
        }
        // a worker that now holds the execution in memory is handed its next continuation from
        // its own queue, where the decide that follows offers it
        standIn.setDomain(completion.pinnedTo);
        if (offer != null) {
            nativeContinuationService.push(workflow, List.of(offer));
        } else if (completion.finished) {
            // the code raised, or its fragment was rejected
            terminate(
                    workflow,
                    new TerminateWorkflowException(
                            completion.reason, WorkflowModel.Status.FAILED, completion.causeTask));
        }
        return standIn;
    }

    /**
     * A native continuation's completion changes the workflow row (the fragment, variables,
     * markers), which only a decide writes: it is applied under the workflow's lock, then the
     * decide it triggers runs in that same acquisition. The markers are on the workflow row, not on
     * the tasks' rows, which a worker's result or a system task's run saves without the lock.
     */
    private TaskModel completeContinuationLocked(TaskResult taskResult, TaskModel awaited) {
        String workflowId = taskResult.getWorkflowInstanceId();
        if (!executionLockService.acquireLock(workflowId)) {
            throw new TransientException(
                    "Workflow " + workflowId + " is busy; retry the task update");
        }
        try {
            WorkflowModel workflow = executionDAOFacade.getWorkflowModel(workflowId, true);
            TaskModel updated;
            try {
                updated = completeContinuation(taskResult, awaited, workflow);
            } catch (ConflictException e) {
                // a non-owner's completion was failed so that it is retried: offer it now
                decide(workflow);
                throw e;
            }
            // the workflow as the completion saved it, still under this lock
            decide(workflow);
            return updated;
        } finally {
            executionLockService.releaseLock(workflowId);
        }
    }

    private void notifyTaskStatusListener(TaskModel task) {
        switch (task.getStatus()) {
            case COMPLETED:
                taskStatusListener.onTaskCompletedIfEnabled(task);
                break;
            case CANCELED:
                taskStatusListener.onTaskCanceledIfEnabled(task);
                break;
            case FAILED:
                taskStatusListener.onTaskFailedIfEnabled(task);
                break;
            case FAILED_WITH_TERMINAL_ERROR:
                taskStatusListener.onTaskFailedWithTerminalErrorIfEnabled(task);
                break;
            case TIMED_OUT:
                taskStatusListener.onTaskTimedOutIfEnabled(task);
                break;
            case IN_PROGRESS:
                taskStatusListener.onTaskInProgressIfEnabled(task);
                break;
            case SCHEDULED:
            // no-op, already done in addTaskToQueue
            default:
                break;
        }
    }

    /**
     * Reopens the loop that holds the rerun task, at the task's iteration. The rerun removed what
     * came after the task: the rest of its iteration, later iterations and what follows the loop. A
     * completed loop never schedules another iteration, so it goes back to {@code IN_PROGRESS}: it
     * waits for this iteration, decides by its condition whether to go on, and once it completes
     * the decider schedules what follows it.
     */
    private void reopenLoopHolding(WorkflowModel workflow, TaskModel rerunFromTask) {
        int iteration = rerunFromTask.getIteration();
        if (iteration <= 0 || !rerunFromTask.isLoopOverTask()) {
            return;
        }
        String ref = TaskUtils.removeIterationFromTaskRefName(rerunFromTask.getReferenceTaskName());
        TaskModel holder = null;
        for (TaskModel task : workflow.getTasks()) {
            if (TaskType.TASK_TYPE_DO_WHILE.equals(task.getTaskType())
                    && task.getSeq() < rerunFromTask.getSeq()
                    && task.getWorkflowTask() != null
                    && task.getWorkflowTask().has(ref)
                    // the latest loop scheduled before the task that holds it is the innermost
                    && (holder == null || holder.getSeq() < task.getSeq())) {
                holder = task;
            }
        }
        if (holder == null) {
            return;
        }
        holder.setStatus(IN_PROGRESS);
        holder.setIteration(iteration);
        holder.setEndTime(0);
        holder.setExecuted(false);
        holder.setReasonForIncompletion(null);
        // the outputs of this iteration and later ones are produced again
        holder.getOutputData()
                .keySet()
                .removeIf(key -> key.matches("\\d+") && Integer.parseInt(key) >= iteration);
        holder.addOutput("iteration", iteration);
        executionDAOFacade.updateTask(holder);
    }

    /** The latest attempt of the task the given attempt belongs to. */
    private static TaskModel latestAttempt(WorkflowModel workflow, TaskModel attempt) {
        TaskModel latest = attempt;
        for (TaskModel task : workflow.getTasks()) {
            if (task.getReferenceTaskName().equals(attempt.getReferenceTaskName())
                    && task.getSeq() > latest.getSeq()) {
                latest = task;
            }
        }
        return latest;
    }

    /**
     * Schedules again what a rerun removed although the flow had already passed it. A rerun removes
     * every task scheduled after the one it starts from, including what other fork branches
     * scheduled meanwhile; nothing would schedule those again, so a JOIN waiting for them waited
     * forever. Each finished task the rerun kept gets back what it had started: the next task in
     * its list, a fork's branches, a switch's chosen case. A finished JOIN that waits for a task
     * now gone or running again goes back to waiting.
     */
    private List<TaskModel> scheduleForgotten(WorkflowModel workflow, TaskModel rerunFromTask) {
        // the JOINs reopened here: the caller saves and queues them once the rerun task is saved
        List<TaskModel> reopened = new ArrayList<>();
        Map<String, TaskModel> byRef = new HashMap<>();
        workflow.getTasks().forEach(t -> byRef.put(t.getReferenceTaskName(), t));
        // A JOIN can wait for another JOIN, so one that goes back to waiting can send the JOIN
        // that waits for it back too: repeat until none changes. Each pass opens a finished JOIN
        // or stops.
        boolean changed = true;
        while (changed) {
            changed = false;
            for (TaskModel join : workflow.getTasks()) {
                if (join != rerunFromTask
                        && TaskType.TASK_TYPE_JOIN.equals(join.getTaskType())
                        && join.getStatus().isTerminal()
                        && joinTargets(join).stream()
                                // what the JOIN waits for: past a switch, the last task of its case
                                .map(ref -> Join.awaited(workflow, ref))
                                .anyMatch(
                                        t ->
                                                t == null
                                                        || t == rerunFromTask
                                                        || !t.getStatus().isTerminal())) {
                    join.setStatus(IN_PROGRESS);
                    join.setExecuted(false);
                    join.setEndTime(0);
                    join.setReasonForIncompletion(null);
                    join.clearOutput();
                    reopened.add(join);
                    changed = true;
                }
            }
        }
        List<WorkflowTask> choosers =
                workflow.getWorkflowDefinition().collectTasks().stream()
                        .filter(
                                t ->
                                        TaskType.SWITCH.name().equals(t.getType())
                                                || TaskType.DECISION.name().equals(t.getType()))
                        .toList();
        Map<String, TaskModel> missing = new LinkedHashMap<>();
        for (TaskModel task : List.copyOf(workflow.getTasks())) {
            if (task == rerunFromTask
                    || !task.isExecuted()
                    || task.isRetried()
                    || !task.getStatus().isTerminal()
                    || !task.getStatus().isSuccessful()) {
                continue;
            }
            // a dynamic fork's own mapping decides its copies and the JOIN waiting for them; the
            // task before the fork maps it as already there, with a JOIN that waits for nothing
            boolean dynamicFork =
                    TaskType.TASK_TYPE_FORK.equals(task.getTaskType())
                            && task.getWorkflowTask() != null
                            && TaskType.FORK_JOIN_DYNAMIC
                                    .name()
                                    .equals(task.getWorkflowTask().getType());
            List<TaskModel> started;
            try {
                started = startedBy(workflow, task);
            } catch (TerminateWorkflowException e) {
                // The tasks after the rerun task are removed already, so the rerun must go on.
                // What this task started cannot be worked out again, e.g. a dynamic fork whose
                // input no longer resolves: it is left as the rerun found it.
                LOGGER.warn(
                        "Rerun of workflow {}: cannot work out what task {} started: {}",
                        workflow.getWorkflowId(),
                        task.getReferenceTaskName(),
                        e.getMessage());
                continue;
            }
            // only the fork itself restores its JOIN: when the rerun starts from the fork, the
            // fork is not walked here, and finalizeRerun maps it again with its copies and its JOIN
            Set<String> emptyJoins =
                    dynamicFork ? Set.of() : joinsOfDynamicForksAlreadyThere(workflow, started);
            for (TaskModel next : started) {
                if (next.getWorkflowTask() != null
                        && emptyJoins.contains(next.getWorkflowTask().getTaskReferenceName())) {
                    continue;
                }
                // only the switch itself restores its case, from the one on record
                if (entersASwitchAlreadyThere(choosers, byRef, task, next)) {
                    continue;
                }
                if (!byRef.containsKey(next.getReferenceTaskName())) {
                    if (dynamicFork) {
                        missing.put(next.getReferenceTaskName(), next);
                    } else {
                        missing.putIfAbsent(next.getReferenceTaskName(), next);
                    }
                }
            }
        }
        if (missing.isEmpty()) {
            return reopened;
        }
        List<TaskModel> tasks = new ArrayList<>(missing.values());
        setTaskDomains(tasks, workflow);
        workflow.getTasks().addAll(tasks);
        scheduleTask(workflow, tasks);
        return reopened;
    }

    /**
     * The JOINs, by their reference in the definition, of the dynamic forks that the given mapping
     * found already in the workflow. The mapper makes such a fork's copies only once, so here it
     * returns the fork again with a JOIN that waits for nothing.
     */
    private static Set<String> joinsOfDynamicForksAlreadyThere(
            WorkflowModel workflow, List<TaskModel> mapped) {
        Set<String> joins = new HashSet<>();
        for (TaskModel fork : mapped) {
            WorkflowTask wft = fork.getWorkflowTask();
            if (wft == null
                    || !TaskType.TASK_TYPE_FORK.equals(fork.getTaskType())
                    || !TaskType.FORK_JOIN_DYNAMIC.name().equals(wft.getType())
                    || workflow.getTaskByRefName(fork.getReferenceTaskName()) == null) {
                continue;
            }
            WorkflowTask join =
                    workflow.getWorkflowDefinition().getNextTask(wft.getTaskReferenceName());
            if (join != null) {
                joins.add(join.getTaskReferenceName());
            }
        }
        return joins;
    }

    /**
     * True when the mapped task is in a case of a switch that is in the workflow already, and the
     * task it was mapped from is outside that switch. Mapping a switch that is already there
     * chooses its case again from what the switch reads now, and that can be another case than the
     * one it took: in a loop, a later iteration changed what it reads. The walk of the kept switch
     * gives back the case on record.
     */
    private static boolean entersASwitchAlreadyThere(
            List<WorkflowTask> choosers,
            Map<String, TaskModel> byRef,
            TaskModel from,
            TaskModel mapped) {
        if (mapped.getWorkflowTask() == null) {
            return false;
        }
        String mappedRef = mapped.getWorkflowTask().getTaskReferenceName();
        String fromRef =
                from.isLoopOverTask()
                        ? TaskUtils.removeIterationFromTaskRefName(from.getReferenceTaskName())
                        : from.getReferenceTaskName();
        for (WorkflowTask chooser : choosers) {
            String chooserRef = chooser.getTaskReferenceName();
            if (chooserRef.equals(mappedRef) || !chooser.has(mappedRef) || chooser.has(fromRef)) {
                continue;
            }
            String there =
                    mapped.isLoopOverTask()
                            ? TaskUtils.appendIteration(chooserRef, mapped.getIteration())
                            : chooserRef;
            if (byRef.containsKey(there)) {
                return true;
            }
        }
        return false;
    }

    /** The references a JOIN waits for, with the iteration when it runs in a loop. */
    @SuppressWarnings("unchecked")
    private static List<String> joinTargets(TaskModel join) {
        Object joinOn = join.getInputData().get("joinOn");
        if (!(joinOn instanceof List<?> refs)) {
            return List.of();
        }
        return ((List<String>) refs)
                .stream()
                        .map(
                                ref ->
                                        join.isLoopOverTask()
                                                ? TaskUtils.appendIteration(
                                                        ref, join.getIteration())
                                                : ref)
                        .toList();
    }

    /** What the decider scheduled when the given finished task was evaluated. */
    private List<TaskModel> startedBy(WorkflowModel workflow, TaskModel task) {
        WorkflowTask wft = task.getWorkflowTask();
        boolean fork = wft != null && TaskType.TASK_TYPE_FORK.equals(task.getTaskType());
        List<TaskModel> started = new ArrayList<>();
        if (fork && TaskType.FORK_JOIN_DYNAMIC.name().equals(wft.getType())) {
            // The mapper makes the copies, and the JOIN that waits for them, only when neither
            // the fork nor a copy is in the workflow yet: map it as it was when it ran, seeing
            // only the tasks scheduled before it.
            List<TaskModel> tasks = workflow.getTasks();
            workflow.setTasks(
                    tasks.stream()
                            .filter(t -> t.getSeq() < task.getSeq())
                            .collect(Collectors.toCollection(ArrayList::new)));
            try {
                started.addAll(deciderService.getTasksToBeScheduled(workflow, wft, 0));
            } finally {
                workflow.setTasks(tasks);
            }
        } else {
            started.addAll(deciderService.getNextTask(workflow, task));
        }
        if (fork && !TaskType.FORK_JOIN_DYNAMIC.name().equals(wft.getType())) {
            for (List<WorkflowTask> branch : wft.getForkTasks()) {
                if (!branch.isEmpty()) {
                    started.addAll(
                            deciderService.getTasksToBeScheduled(workflow, branch.get(0), 0));
                }
            }
        } else if (wft != null
                && (TaskType.TASK_TYPE_SWITCH.equals(task.getTaskType())
                        || TaskType.TASK_TYPE_DECISION.equals(task.getTaskType()))
                && task.getInputData().get("case") != null) {
            String chosen = String.valueOf(task.getInputData().get("case"));
            List<WorkflowTask> caseTasks = wft.getDecisionCases().get(chosen);
            if (caseTasks == null) {
                caseTasks = wft.getDefaultCase();
            }
            if (caseTasks != null && !caseTasks.isEmpty()) {
                started.addAll(deciderService.getTasksToBeScheduled(workflow, caseTasks.get(0), 0));
            }
        }
        if (task.isLoopOverTask() && !TaskType.TASK_TYPE_DO_WHILE.equals(task.getTaskType())) {
            started = deciderService.filterNextLoopOverTasks(started, task, workflow);
        }
        return started;
    }

    private void extendLease(TaskResult taskResult) {
        TaskModel task =
                Optional.ofNullable(executionDAOFacade.getTaskModel(taskResult.getTaskId()))
                        .orElseThrow(
                                () ->
                                        new NotFoundException(
                                                "No such task found by id: %s",
                                                taskResult.getTaskId()));

        LOGGER.debug(
                "Extend lease for Task: {} belonging to Workflow: {}",
                task,
                task.getWorkflowInstanceId());
        if (!task.getStatus().isTerminal()) {
            try {
                executionDAOFacade.extendLease(task);
            } catch (Exception e) {
                String errorMsg =
                        String.format(
                                "Error extend lease for Task: %s belonging to Workflow: %s",
                                task.getTaskId(), task.getWorkflowInstanceId());
                LOGGER.error(errorMsg, e);
                Monitors.recordTaskExtendLeaseError(task.getTaskType(), task.getWorkflowType());
                throw new TransientException(errorMsg, e);
            }
        }
    }

    /**
     * Determines if a workflow can be lazily evaluated, if it meets any of these criteria
     *
     * <ul>
     *   <li>The task is NOT a loop task within DO_WHILE
     *   <li>The task is one of the intermediate tasks in a branch within a FORK_JOIN
     *   <li>The task is forked from a FORK_JOIN_DYNAMIC
     * </ul>
     *
     * @param workflowDef The workflow definition of the workflow for which evaluation decision is
     *     to be made
     * @param task The task which is attempting to trigger the evaluation
     * @return true if workflow can be lazily evaluated, false otherwise
     */
    @VisibleForTesting
    boolean isLazyEvaluateWorkflow(WorkflowDef workflowDef, TaskModel task) {
        if (task.isLoopOverTask()) {
            return false;
        }

        String taskRefName = task.getReferenceTaskName();
        List<WorkflowTask> workflowTasks = workflowDef.collectTasks();

        List<WorkflowTask> forkTasks =
                workflowTasks.stream()
                        .filter(t -> t.getType().equals(TaskType.FORK_JOIN.name()))
                        .collect(Collectors.toList());

        List<WorkflowTask> joinTasks =
                workflowTasks.stream()
                        .filter(t -> t.getType().equals(TaskType.JOIN.name()))
                        .collect(Collectors.toList());

        if (forkTasks.stream().anyMatch(fork -> fork.has(taskRefName))) {
            return joinTasks.stream().anyMatch(join -> join.getJoinOn().contains(taskRefName))
                    && task.getStatus().isSuccessful();
        }

        // Tasks not in the workflow definition are dynamically forked (FORK_JOIN_DYNAMIC).
        // Always trigger decide for these tasks: they rely on the sweeper which has a
        // 30+ second initial delay, causing workflows to stall if decide is skipped.
        return false;
    }

    @Override
    public TaskModel getTask(String taskId) {
        return Optional.ofNullable(executionDAOFacade.getTaskModel(taskId))
                .map(
                        task -> {
                            if (task.getWorkflowTask() != null) {
                                return metadataMapperService.populateTaskWithDefinition(task);
                            }
                            return task;
                        })
                .orElse(null);
    }

    @Override
    public List<Workflow> getRunningWorkflows(String workflowName, int version) {
        return executionDAOFacade.getPendingWorkflowsByName(workflowName, version);
    }

    @Override
    public List<String> getWorkflows(String name, Integer version, Long startTime, Long endTime) {
        return executionDAOFacade.getWorkflowsByName(name, startTime, endTime).stream()
                .filter(workflow -> workflow.getWorkflowVersion() == version)
                .map(Workflow::getWorkflowId)
                .collect(Collectors.toList());
    }

    @Override
    public List<String> getRunningWorkflowIds(String workflowName, int version) {
        return executionDAOFacade.getRunningWorkflowIds(workflowName, version);
    }

    /** Records a metric for the "decide" process. */
    @Override
    public WorkflowModel decide(String workflowId) {
        StopWatch watch = new StopWatch();
        watch.start();
        boolean lockAcquired = executionLockService.acquireLock(workflowId);
        if (!lockAcquired) {
            // Lock contention is transient (millisecond-scale). Re-queue the workflow for a prompt
            // retry so that a missed decide — whether triggered by a completion event
            // (updateTask / AsyncSystemTaskExecutor) or the sweeper — does not silently fall back
            // to the workflow's decider-queue entry, which a polled task postpones out to
            // responseTimeoutSeconds (the multi-minute pause). Backoff is lockTimeToTry-scale, not
            // lockLeaseTime-scale (the latter is only appropriate for an orphaned lock).
            long backoffMillis = Math.max(properties.getLockTimeToTry().toMillis() / 2, 100);
            queueDAO.push(DECIDER_QUEUE, workflowId, 0, Duration.ofMillis(backoffMillis));
            return null;
        }
        try {

            WorkflowModel workflow = executionDAOFacade.getWorkflowModel(workflowId, true);
            if (workflow == null) {
                // This can happen if the workflowId is incorrect
                return null;
            }
            return decide(workflow);

        } finally {
            if (lockAcquired) {
                executionLockService.releaseLock(workflowId);
            }
            watch.stop();
            Monitors.recordWorkflowDecisionTime(watch.getTime());
        }
    }

    @Override
    public WorkflowModel decide(String workflowId, Consumer<WorkflowModel> change) {
        if (!executionLockService.acquireLock(workflowId)) {
            throw new TransientException("Workflow " + workflowId + " is busy; retry");
        }
        try {
            WorkflowModel workflow = executionDAOFacade.getWorkflowModel(workflowId, true);
            if (workflow == null) {
                throw new NotFoundException("No such workflow found by id: %s", workflowId);
            }
            change.accept(workflow);
            try {
                return decide(workflow);
            } catch (RuntimeException e) {
                // the change is made; the sweeper decides again
                LOGGER.warn("Decide after a change to workflow {} failed", workflowId, e);
                queueDAO.push(DECIDER_QUEUE, workflowId, workflow.getPriority(), 0);
                return workflow;
            }
        } finally {
            executionLockService.releaseLock(workflowId);
        }
    }

    @Override
    public WorkflowModel decideWithLock(WorkflowModel workflow) {
        if (!executionLockService.acquireLock(workflow.getWorkflowId())) {
            LOGGER.debug(
                    "decideWithLock couldn't acquire lock for workflow {}",
                    workflow.getWorkflowId());
            return null;
        }
        try {
            return decide(workflow);
        } finally {
            executionLockService.releaseLock(workflow.getWorkflowId());
        }
    }

    /**
     * @param workflow the workflow to evaluate the state for
     * @return true if the workflow has completed (success or failed), false otherwise. Note: This
     *     method does not acquire the lock on the workflow and should ony be called / overridden if
     *     No locking is required or lock is acquired externally
     */
    private WorkflowModel decide(WorkflowModel workflow) {
        WorkflowModel decided = decideOnce(workflow);
        if (DecideTrace.enabled()) {
            DecideTrace.record(decided != null ? decided : workflow);
        }
        return decided;
    }

    private WorkflowModel decideOnce(WorkflowModel workflow) {
        if (workflow.getStatus().isTerminal()) {
            if (!workflow.getStatus().isSuccessful()) {
                cancelNonTerminalTasks(workflow);
            }
            return workflow;
        }

        // we find any sub workflow tasks that have changed
        // and change the workflow/task state accordingly
        adjustStateIfSubWorkflowChanged(workflow);

        // Guard against holding the lock past its lease time. If synchronous system tasks
        // (e.g. INLINE inside a DO_WHILE) keep changing state, we loop instead of recursing to
        // avoid a StackOverflowError. When the lease is about to expire we break out, persist the
        // current state, and re-queue the workflow so the sweeper picks it up cleanly.
        final long maxRuntime = properties.getLockLeaseTime().toMillis() - 100;
        StopWatch decideWatch = new StopWatch();
        decideWatch.start();

        try {
            boolean continueLoop = true;
            // Set when an iteration changed the workflow but continued the loop without persisting
            // it. A later iteration with nothing to schedule or update must still write the
            // workflow row, or in-memory changes such as variables applied from a task completion
            // are lost.
            boolean workflowDirty = false;
            while (continueLoop) {
                continueLoop = false;

                DeciderService.DeciderOutcome outcome = deciderService.decide(workflow);
                if (outcome.isComplete) {
                    // Save what this decide changed on the tasks first, e.g. an optional task
                    // that failed last, now COMPLETED_WITH_ERRORS: ending does not save them.
                    if (!outcome.tasksToBeUpdated.isEmpty()) {
                        executionDAOFacade.updateTasks(outcome.tasksToBeUpdated);
                    }
                    endExecution(workflow, outcome.terminateTask);
                    return workflow;
                }

                List<TaskModel> tasksToBeScheduled = outcome.tasksToBeScheduled;
                setTaskDomains(tasksToBeScheduled, workflow);
                List<TaskModel> tasksToBeUpdated = outcome.tasksToBeUpdated;

                tasksToBeScheduled = dedupAndAddTasks(workflow, tasksToBeScheduled);

                boolean stateChanged = scheduleTask(workflow, tasksToBeScheduled);

                for (TaskModel task : outcome.tasksToBeScheduled) {
                    executionDAOFacade.populateTaskData(task);
                    if (systemTaskRegistry.isSystemTask(task.getTaskType())
                            && NON_TERMINAL_TASK.test(task)) {
                        WorkflowSystemTask workflowSystemTask =
                                systemTaskRegistry.get(task.getTaskType());
                        if (!workflowSystemTask.isAsync()
                                && executeSyncSystemTaskWithSecrets(
                                        workflowSystemTask, workflow, task)) {
                            // Sync system tasks skip the task-update API path, so check here.
                            validateSystemTaskOutput(task);
                            tasksToBeUpdated.add(task);
                            stateChanged = true;
                        }
                    }
                }

                if (!outcome.tasksToBeUpdated.isEmpty() || !tasksToBeScheduled.isEmpty()) {
                    executionDAOFacade.updateTasks(tasksToBeUpdated);
                }

                drivers.of(workflow).continueCode(workflow);

                if (stateChanged) {
                    if (decideWatch.getTime() < maxRuntime) {
                        workflowDirty = true;
                        continueLoop = true;
                        continue;
                    }
                    // Lock lease is about to expire. Persist current state and re-queue so
                    // the next decide() cycle continues without holding a stale lock.
                    LOGGER.info(
                            "Workflow {} decide loop approaching lock lease time after {} ms, "
                                    + "re-queuing for continued processing",
                            workflow.getWorkflowId(),
                            decideWatch.getTime());
                    executionDAOFacade.updateWorkflow(workflow);
                    queueDAO.push(DECIDER_QUEUE, workflow.getWorkflowId(), 0);
                    return workflow;
                }

                if (workflowDirty
                        || !outcome.tasksToBeUpdated.isEmpty()
                        || !tasksToBeScheduled.isEmpty()) {
                    executionDAOFacade.updateWorkflow(workflow);
                    workflowDirty = false;
                }

                Duration timeout = properties.getWorkflowOffsetTimeout();
                if (!workflow.getStatus().isTerminal()) {
                    if (properties.isHumanTaskPreventsDeciderQueue()
                            && hasInProgressHumanTask(workflow)) {
                        // A workflow blocked on a HUMAN task can wait indefinitely for external
                        // input. Keeping it in the decider queue only churns the sweeper, so
                        // remove it; updateTask() re-queues the workflow when the HUMAN task
                        // reaches a terminal status.
                        LOGGER.debug(
                                "Removing workflow {} from decider queue; blocked on HUMAN task",
                                workflow.getWorkflowId());
                        queueDAO.remove(DECIDER_QUEUE, workflow.getWorkflowId());
                    } else {
                        Duration updatedOffset =
                                computePostpone(
                                        workflow,
                                        timeout,
                                        properties.getMaxPostponeDurationSeconds());
                        drivers.of(workflow).postponeDecide(workflow, updatedOffset, timeout);
                    }
                }
            }

            return workflow;

        } catch (TerminateWorkflowException twe) {
            LOGGER.info("Execution terminated of workflow: {}", workflow, twe);
            terminate(workflow, twe);
            return workflow;
        } catch (RuntimeException e) {
            LOGGER.error("Error deciding workflow: {}", workflow.getWorkflowId(), e);
            throw e;
        }
    }

    private void adjustStateIfSubWorkflowChanged(WorkflowModel workflow) {
        Optional<TaskModel> changedSubWorkflowTask = findChangedSubWorkflowTask(workflow);
        if (changedSubWorkflowTask.isPresent()) {
            // reset the flag
            TaskModel subWorkflowTask = changedSubWorkflowTask.get();
            subWorkflowTask.setSubworkflowChanged(false);
            executionDAOFacade.updateTask(subWorkflowTask);

            LOGGER.info(
                    "{} reset subworkflowChanged flag for {}",
                    workflow.toShortString(),
                    subWorkflowTask.getTaskId());

            // find all terminal and unsuccessful JOIN tasks and set them to IN_PROGRESS
            // if we are here, then the SUB_WORKFLOW task could be part of a FORK_JOIN or
            // FORK_JOIN_DYNAMIC and the JOIN task(s) needs to be evaluated again, set them to
            // IN_PROGRESS
            resetUnsuccessfulJoinTasks(workflow);
        }
    }

    /**
     * Re-queue every IN_PROGRESS JOIN in {@code parentWorkflowId} for immediate re-evaluation.
     * Called when a fork branch's sub-workflow reaches a terminal state: the sibling JOIN may now
     * be satisfiable, but as an async task it only re-polls on exponential backoff (capped at
     * workflowOffsetTimeout, default 30s). Without this nudge the parent can hang for up to that
     * cap after the last branch finishes before the JOIN notices. Mirrors {@link
     * #expediteLazyWorkflowEvaluation}: postpone the existing queue message to 0 if present, else
     * push a fresh one — idempotent by task id, so no duplicate queue entries.
     */
    private void expediteInProgressJoinTasks(String parentWorkflowId) {
        WorkflowModel parentWorkflow = executionDAOFacade.getWorkflowModel(parentWorkflowId, true);
        if (parentWorkflow == null) {
            return;
        }
        for (TaskModel joinTask : parentWorkflow.getTasks()) {
            if (!TaskType.TASK_TYPE_JOIN.equals(joinTask.getTaskType())
                    || joinTask.getStatus() != TaskModel.Status.IN_PROGRESS) {
                continue;
            }
            expedite(queueDAO, joinTask);
        }
    }

    private Optional<TaskModel> findChangedSubWorkflowTask(WorkflowModel workflow) {
        WorkflowDef workflowDef =
                Optional.ofNullable(workflow.getWorkflowDefinition())
                        .orElseGet(
                                () ->
                                        metadataDAO
                                                .getWorkflowDef(
                                                        workflow.getWorkflowName(),
                                                        workflow.getWorkflowVersion())
                                                .orElseThrow(
                                                        () ->
                                                                new TransientException(
                                                                        "Workflow Definition is not found")));
        if (workflowDef.containsType(TaskType.TASK_TYPE_SUB_WORKFLOW)
                || workflow.getWorkflowDefinition()
                        .containsType(TaskType.TASK_TYPE_FORK_JOIN_DYNAMIC)) {
            return workflow.getTasks().stream()
                    .filter(
                            t ->
                                    t.getTaskType().equals(TaskType.TASK_TYPE_SUB_WORKFLOW)
                                            && t.isSubworkflowChanged()
                                            && !t.isRetried())
                    .findFirst();
        }
        return Optional.empty();
    }

    @VisibleForTesting
    List<String> cancelNonTerminalTasks(WorkflowModel workflow) {
        return cancelNonTerminalTasks(workflow, true);
    }

    List<String> cancelNonTerminalTasks(WorkflowModel workflow, boolean raiseFinalized) {
        List<String> erroredTasks = new ArrayList<>();
        // Update non-terminal tasks' status to CANCELED
        for (TaskModel task : workflow.getTasks()) {
            if (!task.getStatus().isTerminal()) {
                // Cancel the ones which are not completed yet....
                task.setStatus(CANCELED);
                try {
                    notifyTaskStatusListener(task);
                } catch (Exception e) {
                    String errorMsg =
                            String.format(
                                    "Error while notifying TaskStatusListener: %s for workflow: %s",
                                    task.getTaskId(), task.getWorkflowInstanceId());
                    LOGGER.error(errorMsg, e);
                }
                if (systemTaskRegistry.isSystemTask(task.getTaskType())) {
                    WorkflowSystemTask workflowSystemTask =
                            systemTaskRegistry.get(task.getTaskType());
                    try {
                        workflowSystemTask.cancel(workflow, task, this);
                    } catch (Exception e) {
                        erroredTasks.add(task.getReferenceTaskName());
                        LOGGER.error(
                                "Error canceling system task:{}/{} in workflow: {}",
                                workflowSystemTask.getTaskType(),
                                task.getTaskId(),
                                workflow.getWorkflowId(),
                                e);
                    }
                }
                executionDAOFacade.updateTask(task);
            }
        }
        if (erroredTasks.isEmpty()) {
            try {
                if (raiseFinalized) {
                    notifyWorkflowStatusListener(workflow, WorkflowEventType.FINALIZED);
                }
                queueDAO.remove(DECIDER_QUEUE, workflow.getWorkflowId());
            } catch (Exception e) {
                LOGGER.error(
                        "Error removing workflow: {} from decider queue",
                        workflow.getWorkflowId(),
                        e);
            }
        }
        return erroredTasks;
    }

    @VisibleForTesting
    List<TaskModel> dedupAndAddTasks(WorkflowModel workflow, List<TaskModel> tasks) {
        Set<String> tasksInWorkflow =
                workflow.getTasks().stream()
                        .map(task -> task.getReferenceTaskName() + "_" + task.getRetryCount())
                        .collect(Collectors.toSet());

        List<TaskModel> dedupedTasks =
                tasks.stream()
                        .filter(
                                task ->
                                        !tasksInWorkflow.contains(
                                                task.getReferenceTaskName()
                                                        + "_"
                                                        + task.getRetryCount()))
                        .collect(Collectors.toList());

        workflow.getTasks().addAll(dedupedTasks);
        return dedupedTasks;
    }

    /**
     * @throws ConflictException if the workflow is in terminal state.
     */
    @Override
    public void pauseWorkflow(String workflowId) {
        try {
            executionLockService.acquireLock(workflowId, 60000);
            WorkflowModel.Status status = WorkflowModel.Status.PAUSED;
            WorkflowModel workflow = executionDAOFacade.getWorkflowModel(workflowId, false);
            if (workflow.getStatus().isTerminal()) {
                throw new ConflictException(
                        "Workflow %s has ended, status cannot be updated.",
                        workflow.toShortString());
            }
            if (workflow.getStatus().equals(status)) {
                return; // Already paused!
            }
            workflow.setStatus(status);
            executionDAOFacade.updateWorkflow(workflow);

            // Notify on workflow paused.
            notifyWorkflowStatusListener(workflow, WorkflowEventType.PAUSED);
        } finally {
            executionLockService.releaseLock(workflowId);
        }

        // remove from the sweep queue
        // any exceptions can be ignored, as this is not critical to the pause operation
        try {
            queueDAO.remove(DECIDER_QUEUE, workflowId);
        } catch (Exception e) {
            LOGGER.info(
                    "[pauseWorkflow] Error removing workflow: {} from decider queue",
                    workflowId,
                    e);
        }
    }

    /**
     * @param workflowId the workflow to be resumed
     * @throws ConflictException if the workflow is not in PAUSED state (unless it is already
     *     RUNNING, in which case resume is a no-op)
     */
    @Override
    public void resumeWorkflow(String workflowId) {
        try {
            executionLockService.acquireLock(workflowId, 60000);
            WorkflowModel workflow = executionDAOFacade.getWorkflowModel(workflowId, false);
            if (workflow.getStatus().equals(WorkflowModel.Status.RUNNING)) {
                return; // Already resumed!
            }
            if (!workflow.getStatus().equals(WorkflowModel.Status.PAUSED)) {
                throw new ConflictException(
                        "The workflow "
                                + workflowId
                                + " is not PAUSED so cannot resume. "
                                + "Current status is "
                                + workflow.getStatus().name());
            }
            workflow.setStatus(WorkflowModel.Status.RUNNING);
            workflow.setLastRetriedTime(System.currentTimeMillis());
            // Add to decider queue
            queueDAO.push(
                    DECIDER_QUEUE,
                    workflow.getWorkflowId(),
                    workflow.getPriority(),
                    properties.getWorkflowOffsetTimeout().getSeconds());
            executionDAOFacade.updateWorkflow(workflow);
            // Notify on workflow resumed.
            notifyWorkflowStatusListener(workflow, WorkflowEventType.RESUMED);
        } finally {
            executionLockService.releaseLock(workflowId);
        }
        decide(workflowId);
    }

    /**
     * @param workflowId the id of the workflow
     * @param taskReferenceName the referenceName of the task to be skipped
     * @param skipTaskRequest the {@link SkipTaskRequest} object
     * @throws ConflictException if the workflow is not RUNNING, or the task has already been
     *     processed
     * @throws IllegalArgumentException if the task reference name is not part of the workflow
     *     definition
     */
    @Override
    public void skipTaskFromWorkflow(
            String workflowId, String taskReferenceName, SkipTaskRequest skipTaskRequest) {

        WorkflowModel workflow = executionDAOFacade.getWorkflowModel(workflowId, true);

        // If the workflow is not running then cannot skip any task
        if (!workflow.getStatus().equals(WorkflowModel.Status.RUNNING)) {
            String errorMsg =
                    String.format(
                            "The workflow %s is not running so the task referenced by %s cannot be skipped",
                            workflowId, taskReferenceName);
            throw new ConflictException(errorMsg);
        }

        // Check if the reference name is as per the workflowdef
        WorkflowTask workflowTask =
                workflow.getWorkflowDefinition().getTaskByRefName(taskReferenceName);
        if (workflowTask == null) {
            String errorMsg =
                    String.format(
                            "The task referenced by %s does not exist in the WorkflowDefinition %s",
                            taskReferenceName, workflow.getWorkflowName());
            throw new IllegalArgumentException(errorMsg);
        }

        // If the task is already started the again it cannot be skipped
        workflow.getTasks()
                .forEach(
                        task -> {
                            if (task.getReferenceTaskName().equals(taskReferenceName)) {
                                String errorMsg =
                                        String.format(
                                                "The task referenced %s has already been processed, cannot be skipped",
                                                taskReferenceName);
                                throw new ConflictException(errorMsg);
                            }
                        });

        // Now create a "SKIPPED" task for this workflow.
        // The task must carry the same identity fields (workflowType, taskDefName,
        // workflowTask, scheduledTime) that TaskMapperContext#createTaskModel sets on a
        // decider-scheduled task. Rerunning the workflow later updates this task and the
        // index DAOs write task.getWorkflowType() into task_index.workflow_type, which is
        // NOT NULL - a null there fails the rerun with a constraint violation.
        TaskModel taskToBeSkipped = new TaskModel();
        taskToBeSkipped.setTaskId(idGenerator.generate());
        taskToBeSkipped.setReferenceTaskName(taskReferenceName);
        taskToBeSkipped.setWorkflowInstanceId(workflowId);
        taskToBeSkipped.setWorkflowType(workflow.getWorkflowName());
        taskToBeSkipped.setWorkflowPriority(workflow.getPriority());
        taskToBeSkipped.setStatus(SKIPPED);
        taskToBeSkipped.setTaskType(workflowTask.getName());
        taskToBeSkipped.setTaskDefName(workflowTask.getName());
        taskToBeSkipped.setWorkflowTask(workflowTask);
        taskToBeSkipped.setScheduledTime(System.currentTimeMillis());
        taskToBeSkipped.setEndTime(System.currentTimeMillis());
        taskToBeSkipped.setCorrelationId(workflow.getCorrelationId());
        if (skipTaskRequest != null) {
            taskToBeSkipped.setInputData(skipTaskRequest.getTaskInput());
            taskToBeSkipped.setOutputData(skipTaskRequest.getTaskOutput());
            taskToBeSkipped.setInputMessage(skipTaskRequest.getTaskInputMessage());
            taskToBeSkipped.setOutputMessage(skipTaskRequest.getTaskOutputMessage());
        }
        List<TaskModel> skipped = new ArrayList<>(List.of(taskToBeSkipped));
        if (TaskType.FORK_JOIN.name().equals(workflowTask.getType())
                || TaskType.FORK_JOIN_DYNAMIC.name().equals(workflowTask.getType())) {
            // A skipped fork is skipped with its JOIN: the flow goes on after the JOIN, which
            // would otherwise wait for branches that never run.
            WorkflowTask join = workflow.getWorkflowDefinition().getNextTask(taskReferenceName);
            if (join != null
                    && TaskType.JOIN.name().equals(join.getType())
                    && workflow.getTaskByRefName(join.getTaskReferenceName()) == null) {
                TaskModel joinSkipped = taskToBeSkipped.copy();
                joinSkipped.setTaskId(idGenerator.generate());
                joinSkipped.setReferenceTaskName(join.getTaskReferenceName());
                joinSkipped.setTaskType(join.getName());
                joinSkipped.setInputData(new HashMap<>());
                joinSkipped.setOutputData(new HashMap<>());
                skipped.add(joinSkipped);
            }
        }
        executionDAOFacade.createTasks(skipped);
        decide(workflow.getWorkflowId());
    }

    @Override
    public WorkflowModel getWorkflow(String workflowId, boolean includeTasks) {
        return executionDAOFacade.getWorkflowModel(workflowId, includeTasks);
    }

    @Override
    @SuppressWarnings("unchecked")
    public AgentStartResponse startAgentExecution(AgentStartRequest request) {
        Preconditions.checkArgument(request != null, "AgentStartRequest must not be null");
        Preconditions.checkArgument(
                StringUtils.isNotBlank(request.getName()), "Agent name must not be blank");

        WorkflowDef registeredDef =
                request.getVersion() != null
                        ? metadataDAO
                                .getWorkflowDef(request.getName(), request.getVersion())
                                .orElseThrow(
                                        () ->
                                                new NotFoundException(
                                                        "Agent not found: %s v%s",
                                                        request.getName(), request.getVersion()))
                        : metadataDAO
                                .getLatestWorkflowDef(request.getName())
                                .orElseThrow(
                                        () ->
                                                new NotFoundException(
                                                        "Agent not found: %s", request.getName()));
        if (!registeredDef.isAgent()) {
            throw new NotFoundException("Agent not found: %s", request.getName());
        }

        Map<String, Object> metadata = registeredDef.getMetadata();
        if (metadata == null || !(metadata.get("agentDef") instanceof Map<?, ?> rawAgentDef)) {
            throw new IllegalStateException(
                    "Registered agent definition is missing metadata.agentDef: "
                            + registeredDef.getName()
                            + " v"
                            + registeredDef.getVersion());
        }
        Map<String, Object> executionConfig = (Map<String, Object>) rawAgentDef;
        Object normalizedAgentDef = metadata.get("normalizedAgentDef");
        Map<String, Object> configSource =
                normalizedAgentDef instanceof Map<?, ?> normalized
                        ? (Map<String, Object>) normalized
                        : executionConfig;
        AgentConfig config = OBJECT_MAPPER.convertValue(configSource, AgentConfig.class);

        // Metadata DAOs may return cached instances. Clone before applying a per-execution
        // timeout/model override — the registered definition itself is never mutated.
        WorkflowDef executionDef = OBJECT_MAPPER.convertValue(registeredDef, WorkflowDef.class);
        if (request.getTimeoutSeconds() != null && request.getTimeoutSeconds() > 0) {
            executionDef.setTimeoutSeconds(request.getTimeoutSeconds());
        }
        if (StringUtils.isNotBlank(request.getModel())) {
            applyModelOverride(executionDef, request.getModel());
        }
        return startAgentExecution(request, config, executionDef, executionConfig);
    }

    /**
     * Overrides the model on every compiled {@code LLM_CHAT_COMPLETE} task in the agent's own
     * definition (not any separately-registered sub-agent, which is a distinct {@link WorkflowDef}
     * this recursion never reaches). This patches the already-compiled task inputs directly rather
     * than recompiling the {@code AgentConfig} — the {@code AgentCompiler} that would do that lives
     * in a higher-level module this one can't depend on — so it applies uniformly to every
     * registered agent, including ones compiled before this override existed.
     */
    static void applyModelOverride(WorkflowDef executionDef, String modelOverride) {
        ParsedModel parsed = ModelParser.parse(modelOverride);
        for (WorkflowTask task : executionDef.collectTasks()) {
            if (!"LLM_CHAT_COMPLETE".equals(task.getType())) {
                continue;
            }
            Map<String, Object> inputParameters = task.getInputParameters();
            if (inputParameters == null) {
                continue;
            }
            inputParameters.put("llmProvider", parsed.getProvider());
            inputParameters.put("model", parsed.getModel());
        }
    }

    @Override
    public AgentStartResponse startAgentExecution(
            AgentStartRequest request,
            AgentConfig config,
            WorkflowDef def,
            Map<String, Object> executionConfig) {
        StartWorkflowRequest startReq = new StartWorkflowRequest();
        startReq.setName(def.getName());
        startReq.setVersion(def.getVersion());
        startReq.setWorkflowDef(def);

        Map<String, Object> input = new LinkedHashMap<>();
        input.put("prompt", request.getPrompt());
        input.put("media", request.getMedia() != null ? request.getMedia() : List.of());
        input.put("context", request.getContext() != null ? request.getContext() : Map.of());
        input.put("session_id", request.getSessionId() != null ? request.getSessionId() : "");
        // Static plan for PLAN_EXECUTE: SDK forwards Plan dict here; PAC's
        // extract_json INLINE reads ${workflow.input.static_plan} as Case-0.
        if (request.getStaticPlan() != null) {
            input.put("static_plan", request.getStaticPlan());
        }
        // Extract cwd from the inline or stored framework config when present.
        String cwd = ".";
        if (executionConfig != null && executionConfig.get("cwd") instanceof String rawCwd) {
            cwd = rawCwd;
        }
        input.put("cwd", cwd);
        startReq.setInput(input);

        Set<String> startWorkerNames = def.collectSimpleTaskNames();
        config.collectDeclaredWorkerTaskNames(startWorkerNames);
        List<String> requiredWorkers = new ArrayList<>(startWorkerNames);

        // Domain-based task routing for stateful agents.
        // Route only Python worker tasks to the run-specific domain.
        // We cannot use "*" because that would also route system tasks like
        // LLM_CHAT_COMPLETE to the domain, where no worker polls them.
        // startWorkerNames has static SIMPLE tasks; we also add worker tool
        // names from the config since they are dispatched dynamically via
        // FORK_JOIN_DYNAMIC and are absent from the compiled WorkflowDef.
        if (request.getRunId() != null && !request.getRunId().isEmpty()) {
            Map<String, String> taskToDomain = new HashMap<>();
            for (String taskName : startWorkerNames) {
                taskToDomain.put(taskName, request.getRunId());
            }
            config.collectWorkerToolNames(taskToDomain, request.getRunId());
            if (!taskToDomain.isEmpty()) {
                startReq.setTaskToDomain(taskToDomain);
                LOGGER.debug(
                        "Stateful agent '{}': routing {} worker task(s) to domain '{}'",
                        config.getName(),
                        taskToDomain.size(),
                        request.getRunId());
            }
        }

        // The correlation-id lookup uses asynchronous search on Redis-backed deployments. Use a
        // stable workflow ID as well so immediate and concurrent retries reuse the durable
        // execution record instead of depending on index visibility.
        if (request.getIdempotencyKey() != null && !request.getIdempotencyKey().isEmpty()) {
            startReq.setCorrelationId(request.getIdempotencyKey());
            startReq.setIdempotencyKey(request.getIdempotencyKey());
            StartWorkflowInput idempotentInput = new StartWorkflowInput(startReq);
            idempotentInput.setWorkflowId(
                    agentIdempotencyWorkflowId(def.getName(), request.getIdempotencyKey()));
            WorkflowModel execution = startWorkflowIdempotent(idempotentInput);
            return AgentStartResponse.builder()
                    .executionId(execution.getWorkflowId())
                    .agentName(def.getName())
                    .requiredWorkers(requiredWorkers)
                    .build();
        }
        String executionId = startWorkflow(new StartWorkflowInput(startReq));
        LOGGER.debug("Started agent workflow: {} (id={})", def.getName(), executionId);

        return AgentStartResponse.builder()
                .executionId(executionId)
                .agentName(def.getName())
                .requiredWorkers(requiredWorkers)
                .build();
    }

    private static String agentIdempotencyWorkflowId(String workflowName, String idempotencyKey) {
        return UUID.nameUUIDFromBytes(
                        ("agent:" + workflowName + ":" + idempotencyKey)
                                .getBytes(StandardCharsets.UTF_8))
                .toString();
    }

    private void addTaskToQueue(TaskModel task) {
        // put in queue
        String taskQueueName = QueueUtils.getQueueName(task);
        if (task.getCallbackAfterMs() > 0) {
            // Use ms-precision Duration overload to preserve sub-second jitter
            queueDAO.push(
                    taskQueueName,
                    task.getTaskId(),
                    task.getWorkflowPriority(),
                    Duration.ofMillis(task.getCallbackAfterMs()));
        } else if (task.getCallbackAfterSeconds() > 0) {
            queueDAO.push(
                    taskQueueName,
                    task.getTaskId(),
                    task.getWorkflowPriority(),
                    task.getCallbackAfterSeconds());
        } else {
            queueDAO.push(taskQueueName, task.getTaskId(), task.getWorkflowPriority(), 0);
        }
        LOGGER.debug(
                "Added task {} with priority {} to queue {} with call back seconds {}",
                task,
                task.getWorkflowPriority(),
                taskQueueName,
                task.getCallbackAfterSeconds());
    }

    @VisibleForTesting
    void setTaskDomains(List<TaskModel> tasks, WorkflowModel workflow) {
        Map<String, String> taskToDomain = workflow.getTaskToDomain();
        if (taskToDomain != null) {
            // Step 1: Apply * mapping to all tasks, if present.
            String domainstr = taskToDomain.get("*");
            if (StringUtils.isNotBlank(domainstr)) {
                String[] domains = domainstr.split(",");
                tasks.forEach(
                        task -> {
                            // Filter out SystemTask
                            if (!systemTaskRegistry.isSystemTask(task.getTaskType())) {
                                // Check which domain worker is polling
                                // Set the task domain
                                task.setDomain(getActiveDomain(task.getTaskType(), domains));
                            }
                        });
            }
            // Step 2: Override additional mappings.
            tasks.forEach(
                    task -> {
                        if (!systemTaskRegistry.isSystemTask(task.getTaskType())) {
                            String taskDomainstr = taskToDomain.get(task.getTaskType());
                            if (taskDomainstr != null) {
                                task.setDomain(
                                        getActiveDomain(
                                                task.getTaskType(), taskDomainstr.split(",")));
                            }
                        }
                    });
        }
    }

    /**
     * Gets the active domain from the list of domains where the task is to be queued. The domain
     * list must be ordered. In sequence, check if any worker has polled for last
     * `activeWorkerLastPollMs`, if so that is the Active domain. When no active domains are found:
     * <li>If NO_DOMAIN token is provided, return null.
     * <li>Else, return last domain from list.
     *
     * @param taskType the taskType of the task for which active domain is to be found
     * @param domains the array of domains for the task. (Must contain atleast one element).
     * @return the active domain where the task will be queued
     */
    @VisibleForTesting
    String getActiveDomain(String taskType, String[] domains) {
        if (domains == null || domains.length == 0) {
            return null;
        }

        return Arrays.stream(domains)
                .filter(domain -> !domain.equalsIgnoreCase("NO_DOMAIN"))
                .map(domain -> executionDAOFacade.getTaskPollDataByDomain(taskType, domain.trim()))
                .filter(Objects::nonNull)
                .filter(validateLastPolledTime)
                .findFirst()
                .map(PollData::getDomain)
                .orElse(
                        domains[domains.length - 1].trim().equalsIgnoreCase("NO_DOMAIN")
                                ? null
                                : domains[domains.length - 1].trim());
    }

    private long getTaskDuration(long s, TaskModel task) {
        long duration = task.getEndTime() - task.getStartTime();
        s += duration;
        if (task.getRetriedTaskId() == null) {
            return s;
        }
        return s + getTaskDuration(s, executionDAOFacade.getTaskModel(task.getRetriedTaskId()));
    }

    /**
     * Whether a failure came from storage being briefly unavailable rather than from the workflow:
     * a transient exception, or an SQL state for a lost connection (08), a rolled-back transaction
     * (40, including deadlocks and serialization failures), exhausted resources (53) or a database
     * shutting down (57P), anywhere in the cause chain.
     */
    @VisibleForTesting
    static boolean isTransientStorageFailure(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof TransientException
                    || t instanceof SQLTransientException
                    || t instanceof SQLRecoverableException
                    || t instanceof SocketException
                    || t instanceof SocketTimeoutException) {
                return true;
            }
            if (t instanceof SQLException sql) {
                String state = sql.getSQLState();
                if (state != null
                        && (state.startsWith("08")
                                || state.startsWith("40")
                                || state.startsWith("53")
                                || state.startsWith("57P"))) {
                    return true;
                }
                // HikariCP reports a connection closed under it with no SQL state
                if (state == null && "Connection is closed".equals(sql.getMessage())) {
                    return true;
                }
            }
        }
        return false;
    }

    @VisibleForTesting
    boolean scheduleTask(WorkflowModel workflow, List<TaskModel> tasks) {
        List<TaskModel> tasksToBeQueued;
        boolean startedSystemTasks = false;
        final Set<String> rejectedIds = new HashSet<>();

        try {
            if (tasks == null || tasks.isEmpty()) {
                return false;
            }

            // Get the highest seq number
            int count = workflow.getTasks().stream().mapToInt(TaskModel::getSeq).max().orElse(0);

            for (TaskModel task : tasks) {
                if (task.getSeq() == 0) { // Set only if the seq was not set
                    task.setSeq(++count);
                }
                // Stamp the very first time this task enters the queue. Retried tasks carry
                // this value forward (via TaskModel.copy()), so it is never overwritten here.
                if (task.getFirstScheduledTime() == 0) {
                    task.setFirstScheduledTime(System.currentTimeMillis());
                }
            }

            rejectedIds.addAll(rejectTasksFailingInputSchema(tasks));

            // metric to track the distribution of number of tasks within a workflow
            Monitors.recordNumTasksInWorkflow(
                    workflow.getTasks().size() + tasks.size(),
                    workflow.getWorkflowName(),
                    String.valueOf(workflow.getWorkflowVersion()));

            // Persist rejected tasks too so the next decide() cycle sees their terminal state.
            executionDAOFacade.createTasks(tasks);

            List<TaskModel> acceptedTasks =
                    tasks.stream()
                            .filter(task -> !rejectedIds.contains(task.getTaskId()))
                            .collect(Collectors.toList());

            List<TaskModel> systemTasks =
                    acceptedTasks.stream()
                            .filter(task -> systemTaskRegistry.isSystemTask(task.getTaskType()))
                            .collect(Collectors.toList());

            tasksToBeQueued =
                    acceptedTasks.stream()
                            .filter(task -> !systemTaskRegistry.isSystemTask(task.getTaskType()))
                            .collect(Collectors.toList());

            // Traverse through all the system tasks, start the sync tasks, in case of async
            // queue
            // the tasks
            for (TaskModel task : systemTasks) {
                WorkflowSystemTask workflowSystemTask = systemTaskRegistry.get(task.getTaskType());
                if (workflowSystemTask == null) {
                    throw new NotFoundException(
                            "No system task found by name %s", task.getTaskType());
                }
                if (task.getStatus() != null
                        && !task.getStatus().isTerminal()
                        && task.getStartTime() == 0) {
                    task.setStartTime(System.currentTimeMillis());
                }
                if (!workflowSystemTask.isAsync()) {
                    // createTasks made the task visible, and a client can complete a task that
                    // has not finished (a HUMAN task, through the task update API)
                    boolean canBeCompletedMeanwhile =
                            task.getStatus() != null && !task.getStatus().isTerminal();
                    try {
                        // start execution of synchronous system tasks
                        startSyncSystemTaskWithSecrets(workflowSystemTask, workflow, task);
                    } catch (Exception e) {
                        String errorMsg =
                                String.format(
                                        "Unable to start system task: %s, {id: %s, name: %s}",
                                        task.getTaskType(),
                                        task.getTaskId(),
                                        task.getTaskDefName());
                        throw new NonTransientException(errorMsg, e);
                    }
                    startedSystemTasks = true;
                    // Synchronous system tasks (e.g. HUMAN) transition their own status inside
                    // start(...) here in the decide loop, and never reach the
                    // updateTask(TaskResult) hand-off path that notifies the listener. Notify
                    // explicitly below so status changes such as IN_PROGRESS are not silently
                    // dropped. See issue #1176.
                    boolean notifyListener = true;
                    if (!canBeCompletedMeanwhile) {
                        executionDAOFacade.updateTask(task);
                    } else if (!executionDAOFacade.updateTaskIfNotTerminal(task)) {
                        TaskModel stored = executionDAOFacade.getTaskModel(task.getTaskId());
                        if (stored == null) {
                            // no stored task to keep: save the task, as before
                            executionDAOFacade.updateTask(task);
                        } else {
                            // An update finished the task between createTasks and this save.
                            // That result stays, and this decide goes on with the task as it
                            // is stored.
                            LOGGER.info(
                                    "Task {}/{} was finished by an update while the decide started it; the update is kept",
                                    task.getTaskType(),
                                    task.getTaskId());
                            BeanUtils.copyProperties(stored, task);
                            // the copy does not carry an output kept in external storage
                            executionDAOFacade.populateTaskData(task);
                            // The update that finished this task already notified the listener
                            // via its own updateTask(TaskResult) path; don't double-notify.
                            notifyListener = false;
                        }
                    }
                    // notifyTaskStatusListener dispatches by the task's current status, so this
                    // fires IN_PROGRESS for a HUMAN task, the terminal event for a sync task that
                    // completes inside start(), and stays a no-op while still SCHEDULED.
                    if (notifyListener) {
                        try {
                            notifyTaskStatusListener(task);
                        } catch (Exception e) {
                            String errorMsg =
                                    String.format(
                                            "Error while notifying TaskStatusListener: %s for workflow: %s",
                                            task.getTaskId(), workflow.getWorkflowId());
                            LOGGER.error(errorMsg, e);
                        }
                    }
                } else {
                    tasksToBeQueued.add(task);
                }
            }

        } catch (Exception e) {
            List<String> taskIds =
                    tasks.stream().map(TaskModel::getTaskId).collect(Collectors.toList());
            String errorMsg =
                    String.format(
                            "Error scheduling tasks: %s, for workflow: %s",
                            taskIds, workflow.getWorkflowId());
            LOGGER.error(errorMsg, e);
            Monitors.error(CLASS_NAME, "scheduleTask");
            if (isTransientStorageFailure(e)) {
                // A lost database connection or a rolled-back transaction says nothing about the
                // workflow. Creating tasks is idempotent, so abort this decide and let the
                // sweeper run it again instead of terminating a healthy workflow.
                throw new TransientException(
                        errorMsg + " (transient storage failure; will retry)", e);
            }
            throw new TerminateWorkflowException(errorMsg);
        }

        // On addTaskToQueue failures, ignore the exceptions and let
        // WorkflowRepairService take care
        // of republishing the messages to the queue.
        try {
            addTaskToQueue(tasksToBeQueued);
        } catch (Exception e) {
            List<String> taskIds =
                    tasksToBeQueued.stream().map(TaskModel::getTaskId).collect(Collectors.toList());
            String errorMsg =
                    String.format(
                            "Error pushing tasks to the queue: %s, for workflow: %s",
                            taskIds, workflow.getWorkflowId());
            LOGGER.warn(errorMsg, e);
            Monitors.error(CLASS_NAME, "scheduleTask");
        }
        return startedSystemTasks || !rejectedIds.isEmpty();
    }

    /**
     * Fails tasks whose input violates their definition's schema, before they are queued. Failures
     * are terminal — retrying the same payload against the same schema achieves nothing.
     *
     * @return ids of rejected tasks, which must not be queued or started
     */
    private Set<String> rejectTasksFailingInputSchema(List<TaskModel> tasks) {
        Set<String> rejected = new HashSet<>();
        for (TaskModel task : tasks) {
            try {
                validateSchema(inputSchemaOf(taskDefinitionOrNull(task)), task.getInputData());
            } catch (SchemaValidationException e) {
                LOGGER.info(
                        "Task {} rejected before scheduling: {}", task.getTaskId(), e.getMessage());
                task.setStatus(FAILED_WITH_TERMINAL_ERROR);
                task.setReasonForIncompletion(e.getMessage());
                task.setEndTime(System.currentTimeMillis());
                rejected.add(task.getTaskId());
            }
        }
        return rejected;
    }

    /** Returns the task's definition, or null if absent (no schema to enforce). */
    private TaskDef taskDefinitionOrNull(TaskModel task) {
        return task.getTaskDefinition()
                .orElseGet(
                        () ->
                                task.getTaskDefName() == null
                                        ? null
                                        : metadataDAO.getTaskDef(task.getTaskDefName()));
    }

    /**
     * Runs a synchronous system task's {@code start(...)} (e.g. JSON_JQ_TRANSFORM, WAIT, HUMAN)
     * against a secret-resolved view of its input, while keeping the persisted task input literal.
     *
     * <p>{@code ${workflow.secrets.X}} references are deferred at schedule time and are normally
     * only resolved at task hand-off (worker poll or async system task execution). Synchronous
     * system tasks execute inline in the decide loop and never go through those hand-off points, so
     * without this substitution they would see the literal, unresolved secret reference.
     */
    private void startSyncSystemTaskWithSecrets(
            WorkflowSystemTask systemTask, WorkflowModel workflow, TaskModel task) {
        Map<String, Object> literalInput = task.getInputData();
        try {
            task.setInputData(parametersUtils.substituteSecrets(literalInput));
            systemTask.start(workflow, task, this);
        } finally {
            task.setInputData(literalInput);
        }
    }

    /**
     * Runs a synchronous system task's {@code execute(...)} (e.g. INLINE, SET_VARIABLE) against a
     * secret-resolved view of its input, while keeping the persisted task input literal.
     *
     * <p>Some system tasks (e.g. {@code Inline}, {@code SetVariable}) only implement {@code
     * execute(...)} and rely on the default no-op {@code start(...)}; for those, the actual
     * synchronous execution happens here in the decide loop rather than at the {@link
     * #scheduleTask} start hook. See {@link #startSyncSystemTaskWithSecrets} for the {@code
     * start(...)} counterpart.
     */
    private boolean executeSyncSystemTaskWithSecrets(
            WorkflowSystemTask systemTask, WorkflowModel workflow, TaskModel task) {
        Map<String, Object> literalInput = task.getInputData();
        try {
            task.setInputData(parametersUtils.substituteSecrets(literalInput));
            return systemTask.execute(workflow, task, this);
        } finally {
            task.setInputData(literalInput);
        }
    }

    /**
     * Validates a synchronous system task's output schema after execute(), before persistence.
     *
     * <p>A task that completes during scheduling, in start(), never reaches here, and scheduleTask
     * checks input only — so its output schema is stored and never enforced. Same for an async
     * system task. Documented in docs/devguide/how-tos/schema-validation.md.
     */
    private void validateSystemTaskOutput(TaskModel task) {
        if (task.getStatus() != COMPLETED) {
            return;
        }
        try {
            validateSchema(outputSchemaOf(taskDefinitionOrNull(task)), task.getOutputData());
        } catch (SchemaValidationException e) {
            task.setStatus(FAILED_WITH_TERMINAL_ERROR);
            task.setReasonForIncompletion(e.getMessage());
        }
    }

    /** Returns the input schema only when enforcement is on, null otherwise. */
    private static SchemaDef inputSchemaOf(WorkflowDef def) {
        return def == null || !def.isEnforceSchema() ? null : def.getInputSchema();
    }

    private static SchemaDef inputSchemaOf(TaskDef def) {
        return def == null || !def.isEnforceSchema() ? null : def.getInputSchema();
    }

    private static SchemaDef outputSchemaOf(WorkflowDef def) {
        return def == null || !def.isEnforceSchema() ? null : def.getOutputSchema();
    }

    private static SchemaDef outputSchemaOf(TaskDef def) {
        return def == null || !def.isEnforceSchema() ? null : def.getOutputSchema();
    }

    /**
     * Validates a payload against a schema; does nothing when schema is null. The payload is
     * supplied lazily because WorkflowModel getInput/getOutput merge inline and external-storage
     * maps on access, which is wasted work when enforcement is off.
     */
    private void validateSchema(SchemaDef schema, Map<String, Object> payload) {
        schemaService.validate(schema, payload);
    }

    private void addTaskToQueue(final List<TaskModel> tasks) {
        for (TaskModel task : tasks) {
            addTaskToQueue(task);
            // notify TaskStatusListener
            try {
                taskStatusListener.onTaskScheduledIfEnabled(task);
            } catch (Exception e) {
                String errorMsg =
                        String.format(
                                "Error while notifying TaskStatusListener: %s for workflow: %s",
                                task.getTaskId(), task.getWorkflowInstanceId());
                LOGGER.error(errorMsg, e);
            }
        }
    }

    private WorkflowModel terminate(
            final WorkflowModel workflow, TerminateWorkflowException terminateWorkflowException) {
        if (!workflow.getStatus().isTerminal()) {
            workflow.setStatus(terminateWorkflowException.getWorkflowStatus());
        }

        if (terminateWorkflowException.getTask() != null && workflow.getFailedTaskId() == null) {
            workflow.setFailedTaskId(terminateWorkflowException.getTask().getTaskId());
        }

        String failureWorkflow = workflow.getWorkflowDefinition().getFailureWorkflow();
        Integer failureWorkflowVersion =
                workflow.getWorkflowDefinition().getFailureWorkflowVersion();

        if (failureWorkflow != null) {
            if (failureWorkflow.startsWith("$")) {
                String[] paramPathComponents = failureWorkflow.split("\\.");
                // The parameter path must carry at least the "$", the source and the parameter
                // name (e.g. "$.workflow.paramName"). A malformed path cannot be resolved to a
                // failure workflow, so it is dropped instead of failing the termination (#789).
                if (paramPathComponents.length < 3) {
                    LOGGER.warn(
                            "Invalid failureWorkflow format: {}. Expected format: $.workflow.paramName",
                            failureWorkflow);
                    failureWorkflow = null;
                } else {
                    String name = paramPathComponents[2]; // name of the input parameter
                    // The workflow input may be absent and the parameter may carry any type, so
                    // the value is only usable as a failure workflow name when it is a String.
                    // Anything else is dropped instead of failing the termination (#789).
                    Map<String, Object> workflowInput = workflow.getInput();
                    Object resolved = workflowInput != null ? workflowInput.get(name) : null;
                    if (resolved instanceof String) {
                        failureWorkflow = (String) resolved;
                    } else {
                        LOGGER.warn(
                                "failureWorkflow parameter '{}' of workflow {} did not resolve to a"
                                        + " workflow name, no failure workflow is started",
                                name,
                                workflow.getWorkflowId());
                        failureWorkflow = null;
                    }
                }
            }
        }
        if (terminateWorkflowException.getTask() != null) {
            executionDAOFacade.updateTask(terminateWorkflowException.getTask());
        }
        return terminateWorkflow(
                workflow,
                terminateWorkflowException.getMessage(),
                failureWorkflow,
                failureWorkflowVersion);
    }

    private boolean rerunWF(
            String workflowId,
            String taskId,
            Map<String, Object> taskInput,
            Map<String, Object> workflowInput,
            String correlationId) {

        // Get the workflow
        WorkflowModel workflow = executionDAOFacade.getWorkflowModel(workflowId, true);
        if (!workflow.getStatus().isTerminal()) {
            String errorMsg =
                    String.format(
                            "Workflow: %s is not in terminal state, unable to rerun.", workflow);
            LOGGER.error(errorMsg);
            throw new ConflictException(errorMsg);
        }
        // If the task Id is null it implies that the entire workflow has to be rerun
        if (taskId == null) {
            // reset first, so a refused reset leaves the workflow and its tasks unchanged
            drivers.of(workflow).resetForRerun(workflow);
            // remove all tasks
            workflow.getTasks().forEach(task -> executionDAOFacade.removeTask(task.getTaskId()));
            workflow.setTasks(new ArrayList<>());
            // Set workflow as RUNNING
            workflow.setStatus(WorkflowModel.Status.RUNNING);
            // Reset failure reason from previous run to default
            workflow.setReasonForIncompletion(null);
            workflow.setFailedTaskId(null);
            workflow.setFailedReferenceTaskNames(new HashSet<>());
            workflow.setFailedTaskNames(new HashSet<>());

            if (correlationId != null) {
                workflow.setCorrelationId(correlationId);
            }
            if (workflowInput != null) {
                workflow.setInput(workflowInput);
            }

            queueDAO.push(
                    DECIDER_QUEUE,
                    workflow.getWorkflowId(),
                    workflow.getPriority(),
                    properties.getWorkflowOffsetTimeout().getSeconds());
            executionDAOFacade.updateWorkflow(workflow);
            updateAndPushParents(workflow, "reran");
            notifyWorkflowStatusListener(workflow, WorkflowEventType.RERAN);
            decide(workflowId);
            updateAndPushParents(workflow, "reran");
            return true;
        }

        // Now iterate through the tasks and find the "specific" task
        TaskModel rerunFromTask = null;
        for (TaskModel task : workflow.getTasks()) {
            if (task.getTaskId().equals(taskId)) {
                rerunFromTask = task;
                break;
            }
        }

        // If not found look into sub workflows
        if (rerunFromTask == null) {
            for (TaskModel task : workflow.getTasks()) {
                if (task.getTaskType().equalsIgnoreCase(TaskType.TASK_TYPE_SUB_WORKFLOW)) {
                    String subWorkflowId = task.getSubWorkflowId();
                    if (rerunWF(subWorkflowId, taskId, taskInput, null, null)) {
                        // the child's rerun reopened this workflow and saved it: go on from that,
                        // not from the copy read before, which would write the old state back
                        workflow = executionDAOFacade.getWorkflowModel(workflowId, true);
                        String subTaskId = task.getTaskId();
                        rerunFromTask =
                                workflow.getTasks().stream()
                                        .filter(t -> t.getTaskId().equals(subTaskId))
                                        .findFirst()
                                        .orElse(task);
                        break;
                    }
                }
            }
        }

        if (rerunFromTask != null
                && rerunFromTask.getTaskId().equals(taskId)
                && rerunFromTask.isRetried()) {
            // An attempt a retry replaced stands for its task: rerun from the task's latest
            // attempt. Rerunning the old attempt left the new one in place, and a JOIN waiting on
            // the task never settled.
            rerunFromTask = latestAttempt(workflow, rerunFromTask);
            taskId = rerunFromTask.getTaskId();
        }

        if (rerunFromTask != null) {
            if (rerunFromTask.getTaskId().equals(taskId)) {
                drivers.of(workflow).checkCanRerunFrom(rerunFromTask);
            }
            // set workflow as RUNNING
            workflow.setStatus(WorkflowModel.Status.RUNNING);
            // Reset failure reason from previous run to default
            workflow.setReasonForIncompletion(null);
            workflow.setFailedTaskId(null);
            workflow.setFailedReferenceTaskNames(new HashSet<>());
            workflow.setFailedTaskNames(new HashSet<>());

            if (correlationId != null) {
                workflow.setCorrelationId(correlationId);
            }
            if (workflowInput != null) {
                workflow.setInput(workflowInput);
            }
            executionDAOFacade.updateWorkflow(workflow);
            // For direct non-SUB_WORKFLOW reruns, persist the target task as SCHEDULED before
            // updateAndPushParents fires expediteLazyWorkflowEvaluation. Without this early write,
            // an async decider that runs between the workflow-RUNNING write above and the
            // rerunFromTask-SCHEDULED write below can see all tasks as terminal and re-terminate
            // the workflow before PATH 3 gets a chance to reset rerunFromTask.
            if (rerunFromTask.getTaskId().equals(taskId)
                    && !TaskType.TASK_TYPE_SUB_WORKFLOW.equalsIgnoreCase(
                            rerunFromTask.getTaskType())) {
                rerunFromTask.setStatus(SCHEDULED);
                executionDAOFacade.updateTask(rerunFromTask);
            }
            updateAndPushParents(workflow, "reran");
            notifyWorkflowStatusListener(workflow, WorkflowEventType.RETRIED);

            // Recursive rerun targeting a SUB_WORKFLOW task: the child's finalizeRerun →
            // updateAndPushParents already wrote the correct states for this workflow's downstream
            // tasks (JOIN → IN_PROGRESS, sibling tasks → SCHEDULED) into the DB.
            // Writing the stale in-memory task list below would overwrite those correct DB values,
            // reverting JOIN to CANCELED. An async decider triggered by
            // expediteLazyWorkflowEvaluation would then see the CANCELED JOIN and terminate this
            // workflow. Skip the stale write, reset only rerunFromTask, then decide.
            if (!rerunFromTask.getTaskId().equals(taskId)
                    && rerunFromTask
                            .getTaskType()
                            .equalsIgnoreCase(TaskType.TASK_TYPE_SUB_WORKFLOW)) {
                rerunFromTask.setScheduledTime(System.currentTimeMillis());
                rerunFromTask.setStartTime(System.currentTimeMillis());
                rerunFromTask.setUpdateTime(0);
                rerunFromTask.setEndTime(0);
                rerunFromTask.setRetried(false);
                rerunFromTask.setExecuted(false);
                rerunFromTask.setPollCount(0);
                rerunFromTask.setStatus(IN_PROGRESS);
                rerunFromTask.setReasonForIncompletion(null);
                executionDAOFacade.updateTask(rerunFromTask);
                // Push AFTER task reset so async decider sees IN_PROGRESS, not stale FAILED state
                queueDAO.push(
                        DECIDER_QUEUE,
                        workflow.getWorkflowId(),
                        workflow.getPriority(),
                        properties.getWorkflowOffsetTimeout().getSeconds());
                decide(workflow.getWorkflowId());
                return true;
            }

            // update tasks in datastore to update workflow-tasks relationship for archived
            // workflows; exclude rerunFromTask, which is updated individually below — writing its
            // stale FAILED state here would race with the sweeper and can re-terminate the parent
            final String rerunTaskId = rerunFromTask.getTaskId();
            executionDAOFacade.updateTasks(
                    workflow.getTasks().stream()
                            .filter(t -> !t.getTaskId().equals(rerunTaskId))
                            .collect(Collectors.toList()));
            // Direct rerun targeting a SUB_WORKFLOW task: seq-based removal would strip parallel
            // fork branches — instead reset the task in-place, start a fresh child
            // synchronously so the task is IN_PROGRESS immediately, then let finalizeRerun
            // reset all terminal-unsuccessful siblings before the decider runs.
            if (drivers.of(workflow).rerunsSubWorkflowInPlace()
                    && rerunFromTask.getTaskId().equals(taskId)
                    && rerunFromTask
                            .getTaskType()
                            .equalsIgnoreCase(TaskType.TASK_TYPE_SUB_WORKFLOW)) {
                rerunFromTask.setScheduledTime(System.currentTimeMillis());
                rerunFromTask.setStartTime(0);
                rerunFromTask.setUpdateTime(0);
                rerunFromTask.setEndTime(0);
                rerunFromTask.clearOutput();
                rerunFromTask.setRetried(false);
                rerunFromTask.setExecuted(false);
                rerunFromTask.setPollCount(0);
                rerunFromTask.setSubWorkflowId(null);
                rerunFromTask.setStatus(SCHEDULED);
                rerunFromTask.setReasonForIncompletion(null);
                // Start the child workflow synchronously so the task is IN_PROGRESS before we
                // return — tests that read state immediately after rerun() need this.
                systemTaskRegistry
                        .get(TaskType.TASK_TYPE_SUB_WORKFLOW)
                        .start(workflow, rerunFromTask, this);
                if (rerunFromTask.getStatus() == SCHEDULED) {
                    // start() hit a transient error — fall back to async queue processing.
                    addTaskToQueue(rerunFromTask);
                }
                executionDAOFacade.updateTask(rerunFromTask);
                finalizeRerun(workflow, rerunFromTask);
                return true;
            }
            // Remove what the execution did after the "rerunFromTask"
            List<TaskModel> reopenedTasks =
                    new ArrayList<>(drivers.of(workflow).undoAfter(workflow, rerunFromTask));
            // a native workflow's code decides where its flow goes; its driver undid that above
            boolean standard = !NativeWorkflows.isNative(workflow);
            if (standard) {
                reopenLoopHolding(workflow, rerunFromTask);
            }
            // reset fields before restarting the task; a rerun gives the task a fresh total
            // time budget
            rerunFromTask.setScheduledTime(System.currentTimeMillis());
            rerunFromTask.setFirstScheduledTime(rerunFromTask.getScheduledTime());
            rerunFromTask.setStartTime(0);
            rerunFromTask.setUpdateTime(0);
            rerunFromTask.setEndTime(0);
            rerunFromTask.clearOutput();
            rerunFromTask.setRetried(false);
            rerunFromTask.setExecuted(false);
            rerunFromTask.setPollCount(0);
            if (rerunFromTask.getTaskType().equalsIgnoreCase(TaskType.TASK_TYPE_SUB_WORKFLOW)) {
                drivers.of(workflow).rerunSubWorkflowTask(workflow, rerunFromTask, taskInput, this);
            } else {
                if (taskInput != null) {
                    rerunFromTask.setInputData(taskInput);
                }
                if (systemTaskRegistry.isSystemTask(rerunFromTask.getTaskType())
                        && !systemTaskRegistry.get(rerunFromTask.getTaskType()).isAsync()) {
                    // Start the synchronous system task directly
                    systemTaskRegistry
                            .get(rerunFromTask.getTaskType())
                            .start(workflow, rerunFromTask, this);
                } else if (TaskType.FORK_JOIN_DYNAMIC
                        .name()
                        .equalsIgnoreCase(rerunFromTask.getTaskType())) {
                    // FORK_JOIN_DYNAMIC is not in the system task registry and has no queue worker.
                    // Mark it COMPLETED with executed=false so that decide() re-fires getNextTask()
                    // via ForkJoinDynamicTaskMapper, which re-creates the branch tasks from the
                    // original prep task's output stored in the workflow.
                    rerunFromTask.setStatus(COMPLETED);
                } else {
                    // Set the task to rerun as SCHEDULED
                    rerunFromTask.setStatus(SCHEDULED);
                }
            }
            if (standard) {
                // reopened JOINs are saved, then queued once the rerun task is saved
                reopenedTasks.addAll(scheduleForgotten(workflow, rerunFromTask));
            }
            // Write the new state to DB before queueing so any async worker sees SCHEDULED,
            // not the stale CANCELED/FAILED state that was in the DB before this rerun.
            executionDAOFacade.updateTask(rerunFromTask);
            // the tasks the rerun opened again are saved, then queued once the rerun task is saved
            reopenedTasks.forEach(
                    join -> {
                        executionDAOFacade.updateTask(join);
                        addTaskToQueue(join);
                    });
            if (rerunFromTask.getStatus() == SCHEDULED) {
                addTaskToQueue(rerunFromTask);
            }
            if (rerunFromTask.getTaskId().equals(taskId)) {
                // Direct rerun: reset container tasks (DO_WHILE, JOIN) that stayed terminal
                // after seq-based removal, then push parents.
                finalizeRerun(workflow, rerunFromTask);
            } else {
                // Recursive rerun: child workflow already reran; just decide and push parents.
                decide(workflow.getWorkflowId());
                updateAndPushParents(workflow, "reran");
            }
            return true;
        }
        return false;
    }

    private void finalizeRerun(WorkflowModel workflow, TaskModel rerunFromTask) {
        // FORK_JOIN_DYNAMIC rerun: rerunFromTask is the TASK_TYPE_FORK model created by the
        // mapper (task type "FORK", not "FORK_JOIN_DYNAMIC"). Seq-based removal already stripped
        // the branch tasks and JOIN but left the FORK task itself (same seq). Remove it and
        // directly re-invoke the mapper so that branch tasks are re-created — decide()'s
        // getNextTask(FORK) path only returns the JOIN task and never re-expands branches.
        if (TaskType.TASK_TYPE_FORK.equalsIgnoreCase(rerunFromTask.getTaskType())
                && rerunFromTask.getWorkflowTask() != null
                && TaskType.FORK_JOIN_DYNAMIC
                        .name()
                        .equalsIgnoreCase(rerunFromTask.getWorkflowTask().getType())) {
            executionDAOFacade.removeTask(rerunFromTask.getTaskId());
            final String forkTaskId = rerunFromTask.getTaskId();
            workflow.setTasks(
                    workflow.getTasks().stream()
                            .filter(t -> !t.getTaskId().equals(forkTaskId))
                            .collect(Collectors.toList()));
            List<TaskModel> newTasks =
                    deciderService.getTasksToBeScheduled(
                            workflow, rerunFromTask.getWorkflowTask(), 0);
            dedupAndAddTasks(workflow, newTasks);
            scheduleTask(workflow, newTasks);
            queueDAO.push(
                    DECIDER_QUEUE,
                    workflow.getWorkflowId(),
                    workflow.getPriority(),
                    properties.getWorkflowOffsetTimeout().getSeconds());
            decide(workflow.getWorkflowId());
            updateAndPushParents(workflow, "reran");
            return;
        }
        List<TaskModel> tasksToQueue = new ArrayList<>();
        // the tasks this reset; the rerun task and what the rerun reopened are saved and queued
        // already, and saving them again could put back a state a worker has moved on from
        List<TaskModel> reset = new ArrayList<>();
        workflow.getTasks()
                .forEach(
                        task -> {
                            if (drivers.of(workflow).runsAgainOnRerun(task)
                                    && !rerunFromTask
                                            .getReferenceTaskName()
                                            .equals(task.getReferenceTaskName())) {
                                if (TaskType.TASK_TYPE_SUB_WORKFLOW.equalsIgnoreCase(
                                        task.getTaskType())) {
                                    task.setSubWorkflowId(null);
                                    task.getOutputData().remove("subWorkflowId");
                                }
                                if (TaskType.JOIN.toString().equalsIgnoreCase(task.getTaskType())
                                        || TaskType.DO_WHILE
                                                .toString()
                                                .equalsIgnoreCase(task.getTaskType())) {
                                    task.setStatus(IN_PROGRESS);
                                } else if (systemTaskRegistry.isSystemTask(task.getTaskType())
                                        && systemTaskRegistry.get(task.getTaskType()) != null
                                        && !systemTaskRegistry.get(task.getTaskType()).isAsync()) {
                                    task.setStatus(IN_PROGRESS);
                                } else {
                                    task.setStatus(SCHEDULED);
                                    tasksToQueue.add(task);
                                }
                                task.setExecuted(false);
                                task.setStartTime(System.currentTimeMillis());
                                task.setFirstScheduledTime(task.getStartTime());
                                task.setEndTime(0);
                                task.setReasonForIncompletion(null);
                                reset.add(task);
                            }
                        });
        // Write SCHEDULED to DB before queueing so async workers (e.g. SystemTaskWorker)
        // never read a stale CANCELED/FAILED state and silently drop the queue entry.
        executionDAOFacade.updateTasks(reset);
        tasksToQueue.forEach(this::addTaskToQueue);
        // Push AFTER all sibling tasks are reset so async decider never sees stale CANCELED/FAILED
        queueDAO.push(
                DECIDER_QUEUE,
                workflow.getWorkflowId(),
                workflow.getPriority(),
                properties.getWorkflowOffsetTimeout().getSeconds());
        decide(workflow.getWorkflowId());
        updateAndPushParents(workflow, "reran");
    }

    @Override
    public void scheduleNextIteration(TaskModel loopTask, WorkflowModel workflow) {
        // Schedule only first loop over task. Rest will be taken care in Decider
        // Service when this
        // task will get completed.
        List<TaskModel> scheduledLoopOverTasks =
                deciderService.getTasksToBeScheduled(
                        workflow,
                        loopTask.getWorkflowTask().getLoopOver().get(0),
                        loopTask.getRetryCount(),
                        null);
        setTaskDomains(scheduledLoopOverTasks, workflow);
        scheduledLoopOverTasks.forEach(
                t -> {
                    t.setReferenceTaskName(
                            TaskUtils.appendIteration(
                                    t.getReferenceTaskName(), loopTask.getIteration()));
                    t.setIteration(loopTask.getIteration());
                });
        scheduleTask(workflow, scheduledLoopOverTasks);
        workflow.getTasks().addAll(scheduledLoopOverTasks);
    }

    private TaskDef getTaskDefinition(TaskModel task) {
        return task.getTaskDefinition()
                .orElseGet(
                        () ->
                                Optional.ofNullable(
                                                metadataDAO.getTaskDef(
                                                        task.getWorkflowTask().getName()))
                                        .orElseThrow(
                                                () -> {
                                                    String reason =
                                                            String.format(
                                                                    "Invalid task specified. Cannot find task by name %s in the task definitions",
                                                                    task.getWorkflowTask()
                                                                            .getName());
                                                    return new TerminateWorkflowException(reason);
                                                }));
    }

    @VisibleForTesting
    void updateParentWorkflowTask(WorkflowModel subWorkflow) {
        TaskModel subWorkflowTask =
                executionDAOFacade.getTaskModel(subWorkflow.getParentWorkflowTaskId());
        if (subWorkflowTask == null) {
            // orphan sub-workflow: parent task was cleared (e.g. parent workflow restarted)
            return;
        }
        // Generation fence: a rerun replaces the parent's fork generation wholesale — the old
        // SUB_WORKFLOW task rows survive in the task store but are no longer part of the
        // parent's task list. A late terminal event from the superseded generation's child
        // must not propagate through that stale task record, or it fails the parent's fresh
        // generation (observed in CI: parent FAILED citing a task absent from its own task
        // list). Retry has an analogous fence via isRetried(); rerun needs list membership.
        WorkflowModel parentWorkflow =
                executionDAOFacade.getWorkflowModel(subWorkflowTask.getWorkflowInstanceId(), true);
        if (parentWorkflow != null
                && parentWorkflow.getTasks().stream()
                        .noneMatch(t -> t.getTaskId().equals(subWorkflowTask.getTaskId()))) {
            LOGGER.info(
                    "Sub-workflow {} finished but its parent task {} is no longer part of parent {}"
                            + " (superseded by rerun/restart) — dropping stale propagation",
                    subWorkflow.getWorkflowId(),
                    subWorkflowTask.getTaskId(),
                    subWorkflowTask.getWorkflowInstanceId());
            return;
        }
        executeSubworkflowTaskAndSyncData(subWorkflow, subWorkflowTask);
        executionDAOFacade.updateTask(subWorkflowTask);
        if (subWorkflowTask.getStatus().isTerminal()) {
            // This fork branch's sub-workflow just finished; a sibling JOIN waiting on it may now
            // be satisfiable. Nudge it off its exponential-backoff poll so the parent completes
            // promptly instead of stalling until the JOIN's next scheduled evaluation.
            expediteInProgressJoinTasks(subWorkflowTask.getWorkflowInstanceId());
        }
    }

    private void executeSubworkflowTaskAndSyncData(
            WorkflowModel subWorkflow, TaskModel subWorkflowTask) {
        WorkflowSystemTask subWorkflowSystemTask =
                systemTaskRegistry.get(TaskType.TASK_TYPE_SUB_WORKFLOW);
        subWorkflowSystemTask.execute(subWorkflow, subWorkflowTask, this);
    }

    /**
     * Pushes workflow id into the decider queue with a higher priority to expedite evaluation.
     *
     * @param workflowId The workflow to be evaluated at higher priority
     */
    private void expediteLazyWorkflowEvaluation(String workflowId) {
        if (queueDAO.containsMessage(DECIDER_QUEUE, workflowId)) {
            queueDAO.postpone(DECIDER_QUEUE, workflowId, EXPEDITED_PRIORITY, 0);
        } else {
            queueDAO.push(DECIDER_QUEUE, workflowId, EXPEDITED_PRIORITY, 0);
        }

        LOGGER.info("Pushed workflow {} to {} for expedited evaluation", workflowId, DECIDER_QUEUE);
    }

    private static boolean isJoinOnFailedPermissive(List<String> joinOn, WorkflowModel workflow) {
        return joinOn.stream()
                .map(workflow::getTaskByRefName)
                .anyMatch(
                        t ->
                                t.getWorkflowTask().isPermissive()
                                        && !t.getWorkflowTask().isOptional()
                                        && t.getStatus().equals(FAILED));
    }

    @Override
    public String startWorkflow(StartWorkflowInput input) {
        WorkflowDef workflowDefinition = resolveWorkflowDefinition(input);
        String workflowId =
                Optional.ofNullable(input.getWorkflowId()).orElseGet(idGenerator::generate);
        WorkflowModel workflow = createWorkflowModel(input, workflowDefinition, workflowId);

        validateSchema(inputSchemaOf(workflow.getWorkflowDefinition()), workflow.getInput());

        try {
            createAndEvaluate(workflow);
            Monitors.recordWorkflowStartSuccess(
                    workflow.getWorkflowName(),
                    String.valueOf(workflow.getWorkflowVersion()),
                    workflow.getOwnerApp());
            return workflowId;
        } catch (Exception e) {
            Monitors.recordWorkflowStartError(
                    workflowDefinition.getName(), WorkflowContext.get().getClientApp());
            LOGGER.error("Unable to start workflow: {}", workflowDefinition.getName(), e);
            // The workflow is not removed. Only taking the lock or writing the workflow can fail
            // here, so the write may or may not have happened: the outcome is indefinite, and
            // deleting could remove a workflow that was committed, queued and seen by others
            // (Jepsen's "lost workflows" in Orkes Conductor 5.3.2). If it exists, its decider
            // queue entry gets it evaluated; if not, the sweeper drops the entry.
            throw e;
        }
    }

    @Override
    public WorkflowModel startWorkflowIdempotent(StartWorkflowInput input) {
        Preconditions.checkArgument(
                StringUtils.isNotBlank(input.getWorkflowId()),
                "workflowId must be present for idempotent workflow start");

        WorkflowDef workflowDefinition = resolveWorkflowDefinition(input);
        String workflowId = input.getWorkflowId();

        if (!executionLockService.acquireLock(workflowId)) {
            throw new TransientException("Error acquiring lock when creating workflow: {}");
        }

        try {
            try {
                WorkflowModel existingWorkflow =
                        executionDAOFacade.getWorkflowModelFromExecutionDAO(workflowId, false);
                validateIdempotentWorkflowOwnership(input, existingWorkflow);
                return existingWorkflow;
            } catch (NotFoundException e) {
                LOGGER.debug(
                        "No existing workflow found in execution store for idempotent start of workflow id {}, proceeding with creation",
                        workflowId);
            }

            WorkflowModel workflow = createWorkflowModel(input, workflowDefinition, workflowId);
            validateSchema(inputSchemaOf(workflow.getWorkflowDefinition()), workflow.getInput());
            createAndQueueEvaluationWithLock(workflow);

            Monitors.recordWorkflowStartSuccess(
                    workflow.getWorkflowName(),
                    String.valueOf(workflow.getWorkflowVersion()),
                    workflow.getOwnerApp());
            return workflow;
        } catch (Exception e) {
            Monitors.recordWorkflowStartError(
                    workflowDefinition.getName(), WorkflowContext.get().getClientApp());
            LOGGER.error(
                    "Unable to start workflow idempotently: {}", workflowDefinition.getName(), e);

            // Not removed, for the reason given in startWorkflow: a repeat of this start with the
            // same key finds the workflow if it was written.
            throw e;
        } finally {
            executionLockService.releaseLock(workflowId);
        }
    }

    private void validateIdempotentWorkflowOwnership(
            StartWorkflowInput input, WorkflowModel existingWorkflow) {
        if (StringUtils.isBlank(input.getParentWorkflowId())
                && StringUtils.isBlank(input.getParentWorkflowTaskId())) {
            return;
        }

        if (!StringUtils.equals(input.getParentWorkflowId(), existingWorkflow.getParentWorkflowId())
                || !StringUtils.equals(
                        input.getParentWorkflowTaskId(),
                        existingWorkflow.getParentWorkflowTaskId())) {
            String message =
                    String.format(
                            "Workflow id %s already belongs to parent workflow %s task %s, cannot attach to parent workflow %s task %s",
                            existingWorkflow.getWorkflowId(),
                            existingWorkflow.getParentWorkflowId(),
                            existingWorkflow.getParentWorkflowTaskId(),
                            input.getParentWorkflowId(),
                            input.getParentWorkflowTaskId());
            throw new NonTransientException(message);
        }
    }

    private void createAndEvaluate(WorkflowModel workflow) {
        if (!executionLockService.acquireLock(workflow.getWorkflowId())) {
            throw new TransientException("Error acquiring lock when creating workflow: {}");
        }
        try {
            createAndEvaluateWithLock(workflow);
        } finally {
            executionLockService.releaseLock(workflow.getWorkflowId());
        }
    }

    private void createAndEvaluateWithLock(WorkflowModel workflow) {
        executionDAOFacade.createWorkflow(workflow);
        LOGGER.debug(
                "A new instance of workflow: {} created with id: {}",
                workflow.getWorkflowName(),
                workflow.getWorkflowId());
        // From here the workflow exists and is in the decider queue, so the start has happened:
        // a failure in the first evaluation is left to the sweeper instead of failing the start.
        try {
            executionDAOFacade.populateWorkflowAndTaskPayloadData(workflow);
            notifyWorkflowStatusListener(workflow, WorkflowEventType.STARTED);
            decide(workflow);
        } catch (Exception e) {
            LOGGER.error(
                    "Workflow {} was created but its first evaluation failed; the sweeper will retry it",
                    workflow.getWorkflowId(),
                    e);
        }
    }

    private void createAndQueueEvaluationWithLock(WorkflowModel workflow) {
        executionDAOFacade.createWorkflow(workflow);
        LOGGER.debug(
                "A new instance of workflow: {} created with id: {}",
                workflow.getWorkflowName(),
                workflow.getWorkflowId());
        try {
            executionDAOFacade.populateWorkflowAndTaskPayloadData(workflow);
            notifyWorkflowStatusListener(workflow, WorkflowEventType.STARTED);
            expediteLazyWorkflowEvaluation(workflow.getWorkflowId());
        } catch (Exception e) {
            LOGGER.warn(
                    "Unable to expedite evaluation for newly created workflow {}, leaving default decider queue entry in place",
                    workflow.getWorkflowId(),
                    e);
        }
    }

    private WorkflowDef resolveWorkflowDefinition(StartWorkflowInput input) {
        WorkflowDef workflowDefinition;

        if (input.getWorkflowDefinition() == null) {
            workflowDefinition =
                    metadataMapperService.lookupForWorkflowDefinition(
                            input.getName(), input.getVersion());
        } else {
            workflowDefinition = input.getWorkflowDefinition();
        }

        workflowDefinition = metadataMapperService.populateTaskDefinitions(workflowDefinition);
        validateWorkflow(
                workflowDefinition,
                input.getWorkflowInput(),
                input.getExternalInputPayloadStoragePath());
        return workflowDefinition;
    }

    private WorkflowModel createWorkflowModel(
            StartWorkflowInput input, WorkflowDef workflowDefinition, String workflowId) {
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowId(workflowId);
        workflow.setCorrelationId(input.getCorrelationId());
        workflow.setPriority(input.getPriority() == null ? 0 : input.getPriority());
        workflow.setWorkflowDefinition(workflowDefinition);
        workflow.setStatus(WorkflowModel.Status.RUNNING);
        workflow.setParentWorkflowId(input.getParentWorkflowId());
        workflow.setParentWorkflowTaskId(input.getParentWorkflowTaskId());
        workflow.setOwnerApp(WorkflowContext.get().getClientApp());
        workflow.setCreateTime(System.currentTimeMillis());
        workflow.setUpdatedBy(null);
        workflow.setUpdatedTime(null);
        workflow.setEvent(input.getEvent());
        workflow.setTaskToDomain(input.getTaskToDomain());
        Map<String, Object> defaults = workflowDefinition.getVariables();
        workflow.setVariables(defaults == null ? new HashMap<>() : new HashMap<>(defaults));
        drivers.of(workflowDefinition).initialize(workflow);

        Map<String, Object> workflowInput = input.getWorkflowInput();
        if (workflowInput != null && !workflowInput.isEmpty()) {
            Map<String, Object> parsedInput =
                    parametersUtils.getWorkflowInput(workflowDefinition, workflowInput);
            workflow.setInput(parsedInput);
        } else {
            workflow.setExternalInputPayloadStoragePath(input.getExternalInputPayloadStoragePath());
        }
        return workflow;
    }

    /**
     * Performs validations for starting a workflow
     *
     * @throws IllegalArgumentException if the validation fails.
     */
    private void validateWorkflow(
            WorkflowDef workflowDef,
            Map<String, Object> workflowInput,
            String externalStoragePath) {
        // Check if the input to the workflow is not null
        if (workflowInput == null && StringUtils.isBlank(externalStoragePath)) {
            LOGGER.error("The input for the workflow '{}' cannot be NULL", workflowDef.getName());
            Monitors.recordWorkflowStartError(
                    workflowDef.getName(), WorkflowContext.get().getClientApp());

            throw new IllegalArgumentException("NULL input passed when starting workflow");
        }

        // External input is used only when no inline input was supplied. Reject it before the
        // workflow is persisted so an unavailable backend is reported as a client error instead of
        // failing later as a payload download error.
        if ((workflowInput == null || workflowInput.isEmpty())
                && StringUtils.isNotBlank(externalStoragePath)
                && !externalPayloadStorage.isConfigured()) {
            throw new IllegalArgumentException(
                    "External payload storage is not configured on this server");
        }
    }

    private void notifyWorkflowStatusListener(WorkflowModel workflow, WorkflowEventType event) {
        try {
            switch (event) {
                case STARTED:
                    workflowStatusListener.onWorkflowStartedIfEnabled(workflow);
                    break;
                case RERAN:
                    workflowStatusListener.onWorkflowRerunIfEnabled(workflow);
                    break;
                case RETRIED:
                    workflowStatusListener.onWorkflowRetriedIfEnabled(workflow);
                    break;
                case PAUSED:
                    workflowStatusListener.onWorkflowPausedIfEnabled(workflow);
                    break;
                case RESUMED:
                    workflowStatusListener.onWorkflowResumedIfEnabled(workflow);
                    break;
                case RESTARTED:
                    workflowStatusListener.onWorkflowRestartedIfEnabled(workflow);
                    break;
                case COMPLETED:
                    workflowStatusListener.onWorkflowCompletedIfEnabled(workflow);
                    break;
                case TERMINATED:
                    workflowStatusListener.onWorkflowTerminatedIfEnabled(workflow);
                    break;
                case FINALIZED:
                    workflowStatusListener.onWorkflowFinalizedIfEnabled(workflow);
                    break;
                default:
                    return;
            }
        } catch (Exception e) {
            LOGGER.error(
                    "Error while notifying WorkflowStatusListener for workflow: {}",
                    workflow.getWorkflowId(),
                    e);
        }
    }
}
