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

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.conductoross.conductor.core.execution.NativeWorkflows;
import org.conductoross.conductor.core.execution.WorkflowDrivers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.netflix.conductor.annotations.Trace;
import com.netflix.conductor.annotations.VisibleForTesting;
import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.common.utils.TaskUtils;
import com.netflix.conductor.core.exception.TerminateWorkflowException;
import com.netflix.conductor.core.execution.mapper.TaskMapper;
import com.netflix.conductor.core.execution.mapper.TaskMapperContext;
import com.netflix.conductor.core.execution.tasks.SystemTaskRegistry;
import com.netflix.conductor.core.utils.ExternalPayloadStorageUtils;
import com.netflix.conductor.core.utils.IDGenerator;
import com.netflix.conductor.core.utils.ParametersUtils;
import com.netflix.conductor.dao.MetadataDAO;
import com.netflix.conductor.metrics.Monitors;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static com.netflix.conductor.common.metadata.tasks.TaskType.TERMINATE;
import static com.netflix.conductor.common.metadata.tasks.TaskType.USER_DEFINED;
import static com.netflix.conductor.model.TaskModel.Status.*;

/**
 * Decider evaluates the state of the workflow by inspecting the current state along with the
 * blueprint. The result of the evaluation is either to schedule further tasks, complete/fail the
 * workflow or do nothing.
 */
@Service
@Trace
public class DeciderService {

    private static final Logger LOGGER = LoggerFactory.getLogger(DeciderService.class);

    private final IDGenerator idGenerator;
    private final ParametersUtils parametersUtils;
    private final MetadataDAO metadataDAO;
    private final SystemTaskRegistry systemTaskRegistry;
    private final long taskPendingTimeThresholdMins;

    // false: a response timeout times out the attempt only, whatever the timeout policy
    @Value("${conductor.app.responseTimeoutFollowsTimeoutPolicy:false}")
    private boolean responseTimeoutFollowsTimeoutPolicy;

    private final Map<String, TaskMapper> taskMappers;
    private final WorkflowDrivers drivers;

    public DeciderService(
            IDGenerator idGenerator,
            ParametersUtils parametersUtils,
            MetadataDAO metadataDAO,
            ExternalPayloadStorageUtils externalPayloadStorageUtils,
            SystemTaskRegistry systemTaskRegistry,
            WorkflowDrivers drivers,
            @Qualifier("taskMappersByTaskType") Map<String, TaskMapper> taskMappers,
            @Qualifier("annotatedTaskSystems") Map<String, TaskMapper> annotatedTaskSystems,
            @Value("${conductor.app.taskPendingTimeThreshold:60m}")
                    Duration taskPendingTimeThreshold) {
        this.idGenerator = idGenerator;
        this.drivers = drivers;
        this.metadataDAO = metadataDAO;
        this.parametersUtils = parametersUtils;
        this.taskMappers = taskMappers;
        this.taskPendingTimeThresholdMins = taskPendingTimeThreshold.toMinutes();
        this.systemTaskRegistry = systemTaskRegistry;
        LOGGER.info("taskMappers: {}", taskMappers.keySet());
        LOGGER.info("annotatedTaskMappers: {}", annotatedTaskSystems.keySet());
        // Add annotated mappers only if no existing mapper is registered for that task
        // type
        // Existing mappers take precedence over annotated ones
        annotatedTaskSystems.forEach(
                (taskType, mapper) -> {
                    if (this.taskMappers.putIfAbsent(taskType, mapper) != null) {
                        LOGGER.info(
                                "Skipping annotated mapper for '{}' - existing mapper already registered",
                                taskType);
                    }
                });
    }

    public DeciderOutcome decide(WorkflowModel workflow) throws TerminateWorkflowException {

        // In case of a new workflow the list of tasks will be empty.
        final List<TaskModel> tasks = workflow.getTasks();
        // Filter the list of tasks and include only tasks that are not executed,
        // not passed over (isPassedOver) and not ready for rerun.
        // For a new workflow, the list of unprocessedTasks will be empty
        List<TaskModel> unprocessedTasks =
                tasks.stream()
                        .filter(t -> !isPassedOver(t) && !t.isExecuted())
                        .collect(Collectors.toList());

        List<TaskModel> tasksToBeScheduled = new LinkedList<>();
        if (unprocessedTasks.isEmpty()) {
            // this is the flow that the new workflow will go through
            tasksToBeScheduled = startWorkflow(workflow);
            if (tasksToBeScheduled == null) {
                tasksToBeScheduled = new LinkedList<>();
            }
        }
        return decide(workflow, tasksToBeScheduled);
    }

    private DeciderOutcome decide(final WorkflowModel workflow, List<TaskModel> preScheduledTasks)
            throws TerminateWorkflowException {

        DeciderOutcome outcome = new DeciderOutcome();

        if (workflow.getStatus().isTerminal()) {
            // you cannot evaluate a terminal workflow
            LOGGER.debug(
                    "Workflow {} is already finished. Reason: {}",
                    workflow,
                    workflow.getReasonForIncompletion());
            return outcome;
        }

        checkWorkflowTimeout(workflow);

        if (workflow.getStatus().equals(WorkflowModel.Status.PAUSED)) {
            LOGGER.debug("Workflow " + workflow.getWorkflowId() + " is paused");
            return outcome;
        }

        List<TaskModel> pendingTasks = new ArrayList<>();
        Set<String> executedTaskRefNames = new HashSet<>();
        boolean hasSuccessfulTerminateTask = false;
        // A retry is added after the attempt it replaces, so the last task of a reference name
        // is its latest attempt
        Map<String, TaskModel> latestAttempts = new HashMap<>();
        for (TaskModel task : workflow.getTasks()) {
            latestAttempts.put(task.getReferenceTaskName(), task);
        }
        for (TaskModel task : workflow.getTasks()) {

            // Filter the list of tasks and include only tasks that are not retried, not
            // executed and not passed over (isPassedOver).
            // This list will be empty for a new workflow being started
            if (!task.isRetried() && !isPassedOver(task) && !task.isExecuted()) {
                pendingTasks.add(task);
            } else if (isRetryLost(task, latestAttempts)) {
                LOGGER.warn(
                        "Task {}/{} of workflow {} is marked retried but has no later attempt; retrying it again",
                        task.getReferenceTaskName(),
                        task.getTaskId(),
                        workflow.getWorkflowId());
                pendingTasks.add(task);
            }

            // Get all the tasks that have not completed their lifecycle yet
            // This list will be empty for a new workflow
            if (task.isExecuted()) {
                executedTaskRefNames.add(task.getReferenceTaskName());
            }

            if (TERMINATE.name().equals(task.getTaskType())
                    && task.getStatus().isTerminal()
                    && task.getStatus().isSuccessful()) {
                hasSuccessfulTerminateTask = true;
                outcome.terminateTask = task;
            }
        }

        Map<String, TaskModel> tasksToBeScheduled = new LinkedHashMap<>();

        preScheduledTasks.forEach(
                preScheduledTask -> {
                    tasksToBeScheduled.put(
                            preScheduledTask.getReferenceTaskName(), preScheduledTask);
                });

        // A TERMINATE that ran ends the workflow as it says, whatever else failed: a retry
        // reopens the cancelled tasks, and judging them first ended the workflow TERMINATED
        // instead.
        if (hasSuccessfulTerminateTask) {
            pendingTasks.clear();
        }

        // A new workflow does not enter this code branch
        for (TaskModel pendingTask : pendingTasks) {

            if (systemTaskRegistry.isSystemTask(pendingTask.getTaskType())
                    && !pendingTask.getStatus().isTerminal()) {
                tasksToBeScheduled.putIfAbsent(pendingTask.getReferenceTaskName(), pendingTask);
                executedTaskRefNames.remove(pendingTask.getReferenceTaskName());
            }

            Optional<TaskDef> taskDefinition = pendingTask.getTaskDefinition();
            if (taskDefinition.isEmpty()) {
                taskDefinition =
                        Optional.ofNullable(
                                        workflow.getWorkflowDefinition()
                                                .getTaskByRefName(
                                                        pendingTask.getReferenceTaskName()))
                                .map(WorkflowTask::getTaskDefinition);
            }

            if (taskDefinition.isPresent()) {
                // Total timeout is checked first: if the overall budget is exhausted any
                // per-attempt timeout check is moot.
                checkTotalTimeout(taskDefinition.get(), pendingTask);
                checkTaskTimeout(taskDefinition.get(), pendingTask);
                checkTaskPollTimeout(taskDefinition.get(), pendingTask);
                // If the task has not been updated for "responseTimeoutSeconds" then mark task
                // as
                // TIMED_OUT
                if (isResponseTimedOut(taskDefinition.get(), pendingTask)) {
                    timeoutTask(taskDefinition.get(), pendingTask);
                }
            }

            if (pendingTask.getStatus().isTerminal() && !pendingTask.getStatus().isSuccessful()) {
                WorkflowTask workflowTask = pendingTask.getWorkflowTask();
                if (workflowTask == null) {
                    workflowTask =
                            workflow.getWorkflowDefinition()
                                    .getTaskByRefName(pendingTask.getReferenceTaskName());
                }

                Optional<TaskModel> retryTask =
                        retry(taskDefinition.orElse(null), workflowTask, pendingTask, workflow);
                if (retryTask.isPresent()) {
                    tasksToBeScheduled.put(retryTask.get().getReferenceTaskName(), retryTask.get());
                    executedTaskRefNames.remove(retryTask.get().getReferenceTaskName());
                    outcome.tasksToBeUpdated.add(pendingTask);
                } else if (!(pendingTask.getWorkflowTask() != null
                        && pendingTask.getWorkflowTask().isPermissive()
                        && !pendingTask.getWorkflowTask().isOptional())) {
                    drivers.of(workflow).completeWithErrors(pendingTask);
                }
            }

            if (!pendingTask.isExecuted()
                    && !pendingTask.isRetried()
                    && pendingTask.getStatus().isTerminal()) {
                pendingTask.setExecuted(true);
                List<TaskModel> nextTasks = getNextTask(workflow, pendingTask);
                if (pendingTask.isLoopOverTask()
                        && !TaskType.DO_WHILE.name().equals(pendingTask.getTaskType())
                        && !nextTasks.isEmpty()) {
                    nextTasks = filterNextLoopOverTasks(nextTasks, pendingTask, workflow);
                }
                nextTasks.forEach(
                        nextTask ->
                                tasksToBeScheduled.putIfAbsent(
                                        nextTask.getReferenceTaskName(), nextTask));
                outcome.tasksToBeUpdated.add(pendingTask);
                LOGGER.debug(
                        "Scheduling Tasks from {}, next = {} for workflowId: {}",
                        pendingTask.getTaskDefName(),
                        nextTasks.stream()
                                .map(TaskModel::getTaskDefName)
                                .collect(Collectors.toList()),
                        workflow.getWorkflowId());
            }
        }

        // All the tasks that need to scheduled are added to the outcome, in case of
        List<TaskModel> unScheduledTasks =
                tasksToBeScheduled.values().stream()
                        .filter(task -> !executedTaskRefNames.contains(task.getReferenceTaskName()))
                        .collect(Collectors.toList());
        if (!unScheduledTasks.isEmpty()) {
            LOGGER.debug(
                    "Scheduling Tasks: {} for workflow: {}",
                    unScheduledTasks.stream()
                            .map(TaskModel::getTaskDefName)
                            .collect(Collectors.toList()),
                    workflow.getWorkflowId());
            outcome.tasksToBeScheduled.addAll(unScheduledTasks);
        }
        if (hasSuccessfulTerminateTask
                || (outcome.tasksToBeScheduled.isEmpty() && checkForWorkflowCompletion(workflow))) {
            LOGGER.debug("Marking workflow: {} as complete.", workflow);
            List<TaskModel> permissiveTasksTerminalNonSuccessful =
                    workflow.getTasks().stream()
                            .filter(t -> t.getWorkflowTask() != null)
                            .filter(t -> t.getWorkflowTask().isPermissive())
                            .filter(t -> !t.getWorkflowTask().isOptional())
                            .collect(
                                    Collectors.toMap(
                                            TaskModel::getReferenceTaskName,
                                            t -> t,
                                            (t1, t2) ->
                                                    t1.getRetryCount() > t2.getRetryCount()
                                                            ? t1
                                                            : t2))
                            .values()
                            .stream()
                            .filter(
                                    t ->
                                            t.getStatus().isTerminal()
                                                    && !t.getStatus().isSuccessful())
                            .toList();
            if (!permissiveTasksTerminalNonSuccessful.isEmpty()) {
                final String errMsg =
                        permissiveTasksTerminalNonSuccessful.stream()
                                .map(
                                        t ->
                                                String.format(
                                                        "Task %s failed with status: %s and reason: '%s'",
                                                        t.getTaskId(),
                                                        t.getStatus(),
                                                        t.getReasonForIncompletion()))
                                .collect(Collectors.joining(". "));
                throw new TerminateWorkflowException(errMsg);
            }
            outcome.isComplete = true;
        }

        return outcome;
    }

    @VisibleForTesting
    List<TaskModel> filterNextLoopOverTasks(
            List<TaskModel> tasks, TaskModel pendingTask, WorkflowModel workflow) {

        // Update the task reference name and iteration
        tasks.forEach(
                nextTask -> {
                    nextTask.setReferenceTaskName(
                            TaskUtils.appendIteration(
                                    nextTask.getReferenceTaskName(), pendingTask.getIteration()));
                    nextTask.setIteration(pendingTask.getIteration());
                });

        List<String> tasksInWorkflow =
                workflow.getTasks().stream()
                        .filter(
                                runningTask ->
                                        runningTask.getStatus().equals(TaskModel.Status.IN_PROGRESS)
                                                || runningTask.getStatus().isTerminal())
                        .map(TaskModel::getReferenceTaskName)
                        .collect(Collectors.toList());

        return tasks.stream()
                .filter(
                        runningTask ->
                                !tasksInWorkflow.contains(runningTask.getReferenceTaskName()))
                .collect(Collectors.toList());
    }

    private List<TaskModel> startWorkflow(WorkflowModel workflow)
            throws TerminateWorkflowException {
        final WorkflowDef workflowDef = workflow.getWorkflowDefinition();

        LOGGER.debug("Starting workflow: {}", workflow);

        // The tasks will be empty in case of new workflow
        List<TaskModel> tasks = workflow.getTasks();
        // Check if the workflow is a re-run case or if it is a new workflow execution
        if (workflow.getReRunFromWorkflowId() == null || tasks.isEmpty()) {

            if (workflowDef.getTasks().isEmpty()) {
                return drivers.of(workflow).startWithNoTasks();
            }

            WorkflowTask taskToSchedule =
                    workflowDef
                            .getTasks()
                            .get(0); // Nothing is running yet - so schedule the first task
            taskToSchedule = passOverSkipped(workflow, taskToSchedule);

            // In case of a new workflow, the first non-skippable task will be scheduled
            return getTasksToBeScheduled(workflow, taskToSchedule, 0);
        }

        // Get the first task to schedule
        TaskModel rerunFromTask =
                tasks.stream()
                        .findFirst()
                        .map(
                                task -> {
                                    task.setStatus(SCHEDULED);
                                    task.setRetried(true);
                                    task.setRetryCount(0);
                                    return task;
                                })
                        .orElseThrow(
                                () -> {
                                    String reason =
                                            String.format(
                                                    "The workflow %s is marked for re-run from %s but could not find the starting task",
                                                    workflow.getWorkflowId(),
                                                    workflow.getReRunFromWorkflowId());
                                    return new TerminateWorkflowException(reason);
                                });

        return Collections.singletonList(rerunFromTask);
    }

    /**
     * Updates the workflow output.
     *
     * @param workflow the workflow instance
     * @param task if not null, the output of this task will be copied to workflow output if no
     *     output parameters are specified in the workflow definition if null, the output of the
     *     last task in the workflow will be copied to workflow output of no output parameters are
     *     specified in the workflow definition
     */
    void updateWorkflowOutput(final WorkflowModel workflow, TaskModel task) {
        drivers.of(workflow).updateOutput(workflow, task);
    }

    /**
     * A task is marked retried and its next attempt is created in separate writes. A failed task
     * that is marked retried and is still the latest attempt of its reference name is one whose
     * next attempt was never stored. It is handed to {@link #retry} again, which schedules the
     * attempt or ends the workflow when no retries are left.
     */
    private boolean isRetryLost(TaskModel task, Map<String, TaskModel> latestAttempts) {
        return task.isRetried()
                && task.getStatus().isTerminal()
                && !task.getStatus().isSuccessful()
                && task == latestAttempts.get(task.getReferenceTaskName());
    }

    public boolean checkForWorkflowCompletion(final WorkflowModel workflow)
            throws TerminateWorkflowException {
        return drivers.of(workflow)
                .isComplete(workflow, () -> checkTasksForWorkflowCompletion(workflow));
    }

    private boolean checkTasksForWorkflowCompletion(final WorkflowModel workflow)
            throws TerminateWorkflowException {

        Map<String, TaskModel.Status> taskStatusMap = new HashMap<>();
        List<TaskModel> nonExecutedTasks = new ArrayList<>();
        for (TaskModel task : workflow.getTasks()) {
            taskStatusMap.put(task.getReferenceTaskName(), task.getStatus());
            if (!task.getStatus().isTerminal()) {
                return false;
            }

            // If there is a TERMINATE task that has been executed successfuly then the
            // workflow
            // should be marked as completed.
            if (TERMINATE.name().equals(task.getTaskType())
                    && task.getStatus().isTerminal()
                    && task.getStatus().isSuccessful()) {
                return true;
            }
            if (!task.isRetried() || !task.isExecuted()) {
                nonExecutedTasks.add(task);
            }
        }

        // If there are no tasks executed, then we are not done yet
        if (taskStatusMap.isEmpty()) {
            return false;
        }

        List<WorkflowTask> workflowTasks = workflow.getWorkflowDefinition().getTasks();

        for (WorkflowTask wftask : workflowTasks) {
            TaskModel.Status status = taskStatusMap.get(wftask.getTaskReferenceName());
            if (status == null || !status.isTerminal()) {
                return false;
            }
            // A task that did not succeed is retried, ends the workflow, or (optional) is
            // turned into COMPLETED_WITH_ERRORS before this point. One that is still failed
            // here never got its next attempt, and the workflow is not complete. The caller
            // judges permissive tasks after this returns true.
            if (!status.isSuccessful() && !wftask.isOptional() && !wftask.isPermissive()) {
                return false;
            }
        }

        boolean noPendingSchedule =
                nonExecutedTasks.stream()
                        .parallel()
                        .noneMatch(
                                wftask -> {
                                    String next = getNextTasksToBeScheduled(workflow, wftask);
                                    return next != null && !taskStatusMap.containsKey(next);
                                });

        return noPendingSchedule;
    }

    List<TaskModel> getNextTask(WorkflowModel workflow, TaskModel task) {
        final WorkflowDef workflowDef = workflow.getWorkflowDefinition();

        // Get the following task after the last completed task
        if (systemTaskRegistry.isSystemTask(task.getTaskType())
                && (TaskType.TASK_TYPE_DECISION.equals(task.getTaskType())
                        || TaskType.TASK_TYPE_SWITCH.equals(task.getTaskType()))) {
            if (task.getInputData().get("hasChildren") != null) {
                return Collections.emptyList();
            }
        }

        String taskReferenceName =
                task.isLoopOverTask()
                        ? TaskUtils.removeIterationFromTaskRefName(task.getReferenceTaskName())
                        : task.getReferenceTaskName();
        WorkflowTask taskToSchedule =
                passOverSkipped(workflow, workflowDef.getNextTask(taskReferenceName));
        if (taskToSchedule != null && TaskType.DO_WHILE.name().equals(taskToSchedule.getType())) {
            // check if already has this DO_WHILE task, ignore it if it already exists
            String nextTaskReferenceName = taskToSchedule.getTaskReferenceName();
            if (workflow.getTasks().stream()
                    .anyMatch(
                            runningTask ->
                                    runningTask
                                            .getReferenceTaskName()
                                            .equals(nextTaskReferenceName))) {
                return Collections.emptyList();
            }
        }
        if (taskToSchedule != null) {
            return getTasksToBeScheduled(workflow, taskToSchedule, 0);
        }

        return Collections.emptyList();
    }

    private String getNextTasksToBeScheduled(WorkflowModel workflow, TaskModel task) {
        final WorkflowDef def = workflow.getWorkflowDefinition();

        String taskReferenceName = task.getReferenceTaskName();
        WorkflowTask taskToSchedule = passOverSkipped(workflow, def.getNextTask(taskReferenceName));
        return taskToSchedule == null ? null : taskToSchedule.getTaskReferenceName();
    }

    @VisibleForTesting
    Optional<TaskModel> retry(
            TaskDef taskDefinition,
            WorkflowTask workflowTask,
            TaskModel task,
            WorkflowModel workflow)
            throws TerminateWorkflowException {

        int retryCount = task.getRetryCount();

        if (taskDefinition == null) {
            taskDefinition = metadataDAO.getTaskDef(task.getTaskDefName());
        }

        final int expectedRetryCount =
                taskDefinition == null
                        ? 0
                        : Optional.ofNullable(workflowTask)
                                .map(WorkflowTask::getRetryCount)
                                .orElse(taskDefinition.getRetryCount());
        if (!task.getStatus().isRetriable()
                || TaskType.isBuiltIn(task.getTaskType())
                || expectedRetryCount <= retryCount) {
            if (workflowTask != null
                    && (workflowTask.isOptional() || workflowTask.isPermissive())) {
                return Optional.empty();
            }
            WorkflowModel.Status status;
            switch (task.getStatus()) {
                case CANCELED:
                    status = WorkflowModel.Status.TERMINATED;
                    break;
                case TIMED_OUT:
                    status = WorkflowModel.Status.TIMED_OUT;
                    break;
                default:
                    status = WorkflowModel.Status.FAILED;
                    break;
            }
            updateWorkflowOutput(workflow, task);
            final String errMsg =
                    String.format(
                            "Task %s failed with status: %s and reason: '%s'",
                            task.getTaskId(), status, task.getReasonForIncompletion());
            throw new TerminateWorkflowException(errMsg, status, task);
        }

        // Guard: stop retrying if the total time budget across all attempts is exhausted. This is
        // checked here (not only in checkTotalTimeout) so that a task that failed or timed out
        // does not get re-queued once the total budget is gone. The budget is a hard limit under
        // every timeout policy. No attempt follows, so the task ends like one with no retries
        // left and keeps its status.
        if (taskDefinition.getTotalTimeoutSeconds() > 0 && task.getFirstScheduledTime() > 0) {
            long totalElapsedSeconds =
                    (System.currentTimeMillis() - task.getFirstScheduledTime()) / 1000;
            if (totalElapsedSeconds >= taskDefinition.getTotalTimeoutSeconds()) {
                boolean timeOutWorkflow =
                        taskDefinition.getTimeoutPolicy() == TaskDef.TimeoutPolicy.TIME_OUT_WF;
                if (!timeOutWorkflow
                        && workflowTask != null
                        && (workflowTask.isOptional() || workflowTask.isPermissive())) {
                    return Optional.empty();
                }
                final String errMsg =
                        String.format(
                                "Task %s/%s exceeded total timeout of %d seconds "
                                        + "(elapsed %d seconds across all attempts). "
                                        + "No further retries will be attempted.",
                                task.getTaskId(),
                                task.getTaskDefName(),
                                taskDefinition.getTotalTimeoutSeconds(),
                                totalElapsedSeconds);
                WorkflowModel.Status totalTimeoutStatus =
                        task.getStatus() == TaskModel.Status.TIMED_OUT
                                ? WorkflowModel.Status.TIMED_OUT
                                : WorkflowModel.Status.FAILED;
                updateWorkflowOutput(workflow, task);
                throw new TerminateWorkflowException(errMsg, totalTimeoutStatus, task);
            }
        }

        // retry... - but not immediately - put a delay...
        int startDelay = taskDefinition.getRetryDelaySeconds();
        switch (taskDefinition.getRetryLogic()) {
            case FIXED:
                startDelay = taskDefinition.getRetryDelaySeconds();
                startDelay = applyMaxRetryDelayCap(startDelay, taskDefinition);
                break;
            case LINEAR_BACKOFF:
                int linearRetryDelaySeconds =
                        taskDefinition.getRetryDelaySeconds()
                                * taskDefinition.getBackoffScaleFactor()
                                * (task.getRetryCount() + 1);
                // Reset integer overflow to max value
                startDelay =
                        linearRetryDelaySeconds < 0 ? Integer.MAX_VALUE : linearRetryDelaySeconds;
                startDelay = applyMaxRetryDelayCap(startDelay, taskDefinition);
                break;
            case EXPONENTIAL_BACKOFF:
                int exponentialRetryDelaySeconds =
                        taskDefinition.getRetryDelaySeconds()
                                * (int) Math.pow(2, task.getRetryCount());
                // Reset integer overflow to max value
                startDelay =
                        exponentialRetryDelaySeconds < 0
                                ? Integer.MAX_VALUE
                                : exponentialRetryDelaySeconds;
                startDelay = applyMaxRetryDelayCap(startDelay, taskDefinition);
                break;
        }

        task.setRetried(true);

        // Compute ms-precision total delay: base delay in seconds + random jitter in [0,
        // maxJitterMs]
        long jitterMs = 0;
        if (taskDefinition.getBackoffJitterMs() > 0) {
            jitterMs =
                    ThreadLocalRandom.current()
                            .nextLong(0, taskDefinition.getBackoffJitterMs() + 1);
        }
        long totalDelayMs = (long) startDelay * 1000 + jitterMs;

        TaskModel rescheduled = task.copy();
        resetRetriedTaskRuntimeState(rescheduled);
        rescheduled.setStartDelayInSeconds(startDelay);
        rescheduled.setCallbackAfterSeconds(startDelay);
        rescheduled.setCallbackAfterMs(totalDelayMs);
        rescheduled.setRetryCount(task.getRetryCount() + 1);
        rescheduled.setRetried(false);
        rescheduled.setTaskId(idGenerator.generate());
        rescheduled.setRetriedTaskId(task.getTaskId());
        rescheduled.setStatus(SCHEDULED);
        rescheduled.setPollCount(0);
        rescheduled.setInputData(new HashMap<>(task.getInputData()));
        rescheduled.setReasonForIncompletion(task.getReasonForIncompletion());
        rescheduled.setSubWorkflowId(null);
        rescheduled.setSeq(0);
        rescheduled.setScheduledTime(0);
        rescheduled.setStartTime(0);
        rescheduled.setEndTime(0);
        rescheduled.setWorkerId(null);

        if (StringUtils.isNotBlank(task.getExternalInputPayloadStoragePath())) {
            rescheduled.setExternalInputPayloadStoragePath(
                    task.getExternalInputPayloadStoragePath());
        } else {
            rescheduled.addInput(task.getInputData());
        }
        if (workflowTask != null && workflow.getWorkflowDefinition().getSchemaVersion() > 1) {
            Optional<Map<String, Object>> rebuilt =
                    rebuildInputForRetry(workflow, workflowTask, taskDefinition, rescheduled);
            if (rebuilt.isPresent()) {
                // As for a newly scheduled task: the mapper gives the whole input, and a large
                // input goes to external storage again when the task is created.
                rescheduled.setInputData(rebuilt.get());
                rescheduled.setExternalInputPayloadStoragePath(null);
            } else {
                Map<String, Object> taskInput =
                        parametersUtils.getTaskInputV2(
                                workflowTask.getInputParameters(),
                                workflow,
                                rescheduled.getTaskId(),
                                taskDefinition);
                rescheduled.addInput(taskInput);
            }
        }
        // for the schema version 1, we do not have to recompute the inputs
        return Optional.of(rescheduled);
    }

    /**
     * The input of a retried task whose mapper builds part of it ({@link
     * TaskMapper#rebuildsInputOnRetry()}). The mapper runs again, as it did when the task was first
     * scheduled, so the retry keeps what the mapper added to the input parameters. Empty when the
     * mapper does not opt in, and when the rebuild fails. The caller then resolves the input
     * parameters, as for any other task.
     *
     * @param retried the new attempt; its task id, retry count and retried task id are set
     */
    public Optional<Map<String, Object>> rebuildInputForRetry(
            WorkflowModel workflow,
            WorkflowTask workflowTask,
            TaskDef taskDefinition,
            TaskModel retried) {
        if (workflowTask == null) {
            return Optional.empty();
        }
        TaskMapper mapper = taskMappers.get(workflowTask.getType());
        if (mapper == null || !mapper.rebuildsInputOnRetry()) {
            return Optional.empty();
        }
        try {
            Map<String, Object> input =
                    parametersUtils.getTaskInput(
                            workflowTask.getInputParameters(),
                            workflow,
                            taskDefinition,
                            retried.getTaskId());
            TaskMapperContext context =
                    TaskMapperContext.newBuilder()
                            .withWorkflowModel(workflow)
                            .withTaskDefinition(taskDefinition)
                            .withWorkflowTask(workflowTask)
                            .withTaskInput(input)
                            .withRetryCount(retried.getRetryCount())
                            .withRetryTaskId(retried.getRetriedTaskId())
                            .withTaskId(retried.getTaskId())
                            .withDeciderService(this)
                            .build();
            List<TaskModel> mapped = mapper.getMappedTasks(context);
            if (mapped.size() == 1) {
                return Optional.of(new HashMap<>(mapped.get(0).getInputData()));
            }
            LOGGER.error(
                    "retry_input_rebuild_failed workflowId={} taskId={} taskType={}: the mapper"
                            + " returned {} tasks, expected 1; resolving the input parameters"
                            + " instead",
                    workflow.getWorkflowId(),
                    retried.getTaskId(),
                    workflowTask.getType(),
                    mapped.size());
        } catch (Exception e) {
            LOGGER.error(
                    "retry_input_rebuild_failed workflowId={} taskId={} taskType={}: resolving the"
                            + " input parameters instead",
                    workflow.getWorkflowId(),
                    retried.getTaskId(),
                    workflowTask.getType(),
                    e);
        }
        Monitors.error(DeciderService.class.getSimpleName(), "rebuildInputForRetry");
        return Optional.empty();
    }

    private void resetRetriedTaskRuntimeState(TaskModel task) {
        task.setUpdateTime(0);
        task.setScheduledTime(0);
        task.setStartTime(0);
        task.setEndTime(0);
        task.setWorkerId(null);
        task.setCallbackAfterMs(0);
        task.setOutputData(new HashMap<>());
        task.setExternalOutputPayloadStoragePath(null);
        task.setOutputMessage(null);
        task.getInputData().remove("subWorkflowId");
    }

    @VisibleForTesting
    void checkWorkflowTimeout(WorkflowModel workflow) {
        WorkflowDef workflowDef = workflow.getWorkflowDefinition();
        if (workflowDef == null) {
            LOGGER.warn("Missing workflow definition : {}", workflow.getWorkflowId());
            return;
        }
        if (workflow.getStatus().isTerminal() || workflowDef.getTimeoutSeconds() <= 0) {
            return;
        }

        long timeout = 1000L * workflowDef.getTimeoutSeconds();
        long now = System.currentTimeMillis();
        long elapsedTime =
                workflow.getLastRetriedTime() > 0
                        ? now - workflow.getLastRetriedTime()
                        : now - workflow.getCreateTime();

        if (elapsedTime < timeout) {
            return;
        }

        String reason =
                String.format(
                        "Workflow timed out after %d seconds. Timeout configured as %d seconds. "
                                + "Timeout policy configured to %s",
                        elapsedTime / 1000L,
                        workflowDef.getTimeoutSeconds(),
                        workflowDef.getTimeoutPolicy().name());

        switch (workflowDef.getTimeoutPolicy()) {
            case ALERT_ONLY:
                LOGGER.info("{} {}", workflow.getWorkflowId(), reason);
                Monitors.recordWorkflowTermination(
                        workflow.getWorkflowName(),
                        WorkflowModel.Status.TIMED_OUT,
                        workflow.getOwnerApp());
                return;
            case TIME_OUT_WF:
                throw new TerminateWorkflowException(reason, WorkflowModel.Status.TIMED_OUT);
        }
    }

    /**
     * Enforces {@link TaskDef#getTotalTimeoutSeconds()} — a hard wall-clock budget that spans the
     * entire lifetime of the task including all retry delays, not just a single attempt.
     *
     * <p>When the budget is exceeded the task is timed out via the same {@link
     * #timeoutTaskWithTimeoutPolicy} path used for per-attempt timeouts, so the configured {@link
     * TaskDef.TimeoutPolicy} still applies (ALERT_ONLY logs, RETRY sets TIMED_OUT which then fails
     * permanently in {@link #retry}, TIME_OUT_WF terminates the workflow).
     *
     * <p>Tasks created before {@code firstScheduledTime} was introduced (value == 0) are skipped to
     * preserve backward compatibility.
     */
    @VisibleForTesting
    void checkTotalTimeout(TaskDef taskDef, TaskModel task) {
        if (taskDef == null
                || taskDef.getTotalTimeoutSeconds() <= 0
                || task.getStatus().isTerminal()
                || task.getFirstScheduledTime() <= 0) {
            return;
        }
        long totalElapsedSeconds =
                (System.currentTimeMillis() - task.getFirstScheduledTime()) / 1000;
        if (totalElapsedSeconds < taskDef.getTotalTimeoutSeconds()) {
            return;
        }
        String reason =
                String.format(
                        "Task %s/%s exceeded total timeout of %d seconds "
                                + "(elapsed %d seconds across all attempts including retry delays). "
                                + "Timeout policy: %s",
                        task.getTaskDefName(),
                        task.getTaskId(),
                        taskDef.getTotalTimeoutSeconds(),
                        totalElapsedSeconds,
                        taskDef.getTimeoutPolicy().name());
        timeoutTaskWithTimeoutPolicy(reason, taskDef, task);
    }

    void checkTaskTimeout(TaskDef taskDef, TaskModel task) {

        if (taskDef == null) {
            LOGGER.warn(
                    "Missing task definition for task:{}/{} in workflow:{}",
                    task.getTaskId(),
                    task.getTaskDefName(),
                    task.getWorkflowInstanceId());
            return;
        }
        if (task.getStatus().isTerminal()
                || taskDef.getTimeoutSeconds() <= 0
                || task.getStartTime() <= 0) {
            return;
        }

        long timeout = 1000L * taskDef.getTimeoutSeconds();
        long now = System.currentTimeMillis();
        long elapsedTime =
                now - (task.getStartTime() + ((long) task.getStartDelayInSeconds() * 1000L));

        if (elapsedTime < timeout) {
            return;
        }

        String reason =
                String.format(
                        "Task timed out after %d seconds. Timeout configured as %d seconds. "
                                + "Timeout policy configured to %s",
                        elapsedTime / 1000L,
                        taskDef.getTimeoutSeconds(),
                        taskDef.getTimeoutPolicy().name());
        timeoutTaskWithTimeoutPolicy(reason, taskDef, task);
    }

    @VisibleForTesting
    void checkTaskPollTimeout(TaskDef taskDef, TaskModel task) {
        if (taskDef == null) {
            LOGGER.warn(
                    "Missing task definition for task:{}/{} in workflow:{}",
                    task.getTaskId(),
                    task.getTaskDefName(),
                    task.getWorkflowInstanceId());
            return;
        }
        if (taskDef.getPollTimeoutSeconds() == null
                || taskDef.getPollTimeoutSeconds() <= 0
                || !task.getStatus().equals(SCHEDULED)) {
            return;
        }

        final long pollTimeout = 1000L * taskDef.getPollTimeoutSeconds();
        final long adjustedPollTimeout = pollTimeout + task.getCallbackAfterSeconds() * 1000L;
        final long now = System.currentTimeMillis();
        final long pollElapsedTime =
                now - (task.getScheduledTime() + ((long) task.getStartDelayInSeconds() * 1000L));

        if (pollElapsedTime < adjustedPollTimeout) {
            return;
        }

        String reason =
                String.format(
                        "Task poll timed out after %d seconds. Poll timeout configured as %d seconds. Timeout policy configured to %s",
                        pollElapsedTime / 1000L,
                        pollTimeout / 1000L,
                        taskDef.getTimeoutPolicy().name());
        timeoutTaskWithTimeoutPolicy(reason, taskDef, task);
    }

    void timeoutTaskWithTimeoutPolicy(String reason, TaskDef taskDef, TaskModel task) {
        Monitors.recordTaskTimeout(task.getTaskDefName());
        applyTimeoutPolicy(reason, taskDef, task);
    }

    private void applyTimeoutPolicy(String reason, TaskDef taskDef, TaskModel task) {
        switch (taskDef.getTimeoutPolicy()) {
            case ALERT_ONLY:
                LOGGER.info(reason);
                return;
            case RETRY:
                task.setStatus(TIMED_OUT);
                task.setReasonForIncompletion(reason);
                return;
            case TIME_OUT_WF:
                task.setStatus(TIMED_OUT);
                task.setReasonForIncompletion(reason);
                throw new TerminateWorkflowException(reason, WorkflowModel.Status.TIMED_OUT, task);
        }
    }

    @VisibleForTesting
    boolean isResponseTimedOut(TaskDef taskDefinition, TaskModel task) {
        if (taskDefinition == null) {
            LOGGER.warn(
                    "missing task type : {}, workflowId= {}",
                    task.getTaskDefName(),
                    task.getWorkflowInstanceId());
            return false;
        }

        if (task.getStatus().isTerminal() || isAyncCompleteSystemTask(task)) {
            return false;
        }

        // calculate pendingTime
        long now = System.currentTimeMillis();
        long callbackTime = 1000L * task.getCallbackAfterSeconds();
        long referenceTime =
                task.getUpdateTime() > 0 ? task.getUpdateTime() : task.getScheduledTime();
        long pendingTime = now - (referenceTime + callbackTime);
        Monitors.recordTaskPendingTime(task.getTaskType(), task.getWorkflowType(), pendingTime);
        long thresholdMS = taskPendingTimeThresholdMins * 60 * 1000;
        if (pendingTime > thresholdMS) {
            LOGGER.warn(
                    "Task: {} of type: {} in workflow: {}/{} is in pending state for longer than {} ms",
                    task.getTaskId(),
                    task.getTaskType(),
                    task.getWorkflowInstanceId(),
                    task.getWorkflowType(),
                    thresholdMS);
        }

        if (!task.getStatus().equals(IN_PROGRESS)
                || taskDefinition.getResponseTimeoutSeconds() == 0) {
            return false;
        }

        LOGGER.debug(
                "Evaluating responseTimeOut for Task: {}, with Task Definition: {}",
                task,
                taskDefinition);
        long responseTimeout = 1000L * taskDefinition.getResponseTimeoutSeconds();
        long adjustedResponseTimeout = responseTimeout + callbackTime;
        long noResponseTime = now - task.getUpdateTime();

        if (noResponseTime < adjustedResponseTimeout) {
            LOGGER.debug(
                    "Current responseTime: {} has not exceeded the configured responseTimeout of {} for the Task: {} with Task Definition: {}",
                    pendingTime,
                    responseTimeout,
                    task,
                    taskDefinition);
            return false;
        }

        Monitors.recordTaskResponseTimeout(task.getTaskDefName());
        return true;
    }

    @VisibleForTesting
    void timeoutTask(TaskDef taskDef, TaskModel task) {
        String reason =
                "responseTimeout: "
                        + taskDef.getResponseTimeoutSeconds()
                        + " exceeded for the taskId: "
                        + task.getTaskId()
                        + " with Task Definition: "
                        + task.getTaskDefName();
        LOGGER.debug(reason);
        if (!responseTimeoutFollowsTimeoutPolicy) {
            task.setStatus(TIMED_OUT);
            task.setReasonForIncompletion(reason);
            return;
        }
        // isResponseTimedOut already counted task_response_timeout
        applyTimeoutPolicy(reason, taskDef, task);
    }

    @VisibleForTesting
    void setResponseTimeoutFollowsTimeoutPolicy(boolean responseTimeoutFollowsTimeoutPolicy) {
        this.responseTimeoutFollowsTimeoutPolicy = responseTimeoutFollowsTimeoutPolicy;
    }

    public List<TaskModel> getTasksToBeScheduled(
            WorkflowModel workflow, WorkflowTask taskToSchedule, int retryCount) {
        return getTasksToBeScheduled(workflow, taskToSchedule, retryCount, null);
    }

    public List<TaskModel> getTasksToBeScheduled(
            WorkflowModel workflow,
            WorkflowTask taskToSchedule,
            int retryCount,
            String retriedTaskId) {
        // A skipped task counts as finished when the flow reaches it, wherever that is: the
        // first task, the next one in a list, a fork's branch or a switch's case. Schedule what
        // follows it instead.
        WorkflowTask reached = passOverSkipped(workflow, taskToSchedule);
        if (reached == null) {
            return new LinkedList<>();
        }
        if (reached != taskToSchedule) {
            return getTasksToBeScheduled(workflow, reached, retryCount, retriedTaskId);
        }
        Map<String, Object> input =
                parametersUtils.getTaskInput(
                        taskToSchedule.getInputParameters(), workflow, null, null);

        String type = taskToSchedule.getType();

        // get tasks already scheduled (in progress/terminal) for this workflow instance
        List<String> tasksInWorkflow =
                workflow.getTasks().stream()
                        .filter(
                                runningTask ->
                                        runningTask.getStatus().equals(TaskModel.Status.IN_PROGRESS)
                                                || runningTask.getStatus().isTerminal())
                        .map(TaskModel::getReferenceTaskName)
                        .collect(Collectors.toList());

        String taskId = idGenerator.generate();
        TaskMapperContext taskMapperContext =
                TaskMapperContext.newBuilder()
                        .withWorkflowModel(workflow)
                        .withTaskDefinition(taskToSchedule.getTaskDefinition())
                        .withWorkflowTask(taskToSchedule)
                        .withTaskInput(input)
                        .withRetryCount(retryCount)
                        .withRetryTaskId(retriedTaskId)
                        .withTaskId(taskId)
                        .withDeciderService(this)
                        .build();

        // For static forks, each branch of the fork creates a join task upon completion
        // for
        // dynamic forks, a join task is created with the fork and also with each branch
        // of the
        // fork.
        // A new task must only be scheduled if a task, with the same reference name is
        // not already
        // in this workflow instance
        return taskMappers
                .getOrDefault(type, taskMappers.get(USER_DEFINED.name()))
                .getMappedTasks(taskMapperContext)
                .stream()
                .filter(task -> !tasksInWorkflow.contains(task.getReferenceTaskName()))
                .collect(Collectors.toList());
    }

    private int applyMaxRetryDelayCap(int delaySeconds, TaskDef taskDef) {
        int cap = taskDef.getMaxRetryDelaySeconds();
        return (cap > 0 && delaySeconds > cap) ? cap : delaySeconds;
    }

    /** The given task, or the first one after it that an operator has not skipped. */
    private WorkflowTask passOverSkipped(WorkflowModel workflow, WorkflowTask task) {
        while (task != null
                && task.getTaskReferenceName() != null
                && isTaskSkipped(task, workflow)) {
            task = workflow.getWorkflowDefinition().getNextTask(task.getTaskReferenceName());
        }
        return task;
    }

    /**
     * Whether the decider passes over a task: a SKIPPED one, unless its entry names a native
     * continuation. Such a task is evaluated like a completed one.
     */
    private static boolean isPassedOver(TaskModel task) {
        return task.getStatus().equals(SKIPPED) && !NativeWorkflows.isAwaited(task);
    }

    private boolean isTaskSkipped(WorkflowTask taskToSchedule, WorkflowModel workflow) {
        try {
            boolean isTaskSkipped = false;
            if (taskToSchedule != null) {
                TaskModel t = workflow.getTaskByRefName(taskToSchedule.getTaskReferenceName());
                if (t == null) {
                    isTaskSkipped = false;
                } else if (t.getStatus().equals(SKIPPED)) {
                    isTaskSkipped = true;
                }
            }
            return isTaskSkipped;
        } catch (Exception e) {
            throw new TerminateWorkflowException(e.getMessage());
        }
    }

    private boolean isAyncCompleteSystemTask(TaskModel task) {
        return systemTaskRegistry.isSystemTask(task.getTaskType())
                && systemTaskRegistry.get(task.getTaskType()).isAsyncComplete(task);
    }

    public static class DeciderOutcome {

        List<TaskModel> tasksToBeScheduled = new LinkedList<>();
        List<TaskModel> tasksToBeUpdated = new LinkedList<>();
        boolean isComplete;
        TaskModel terminateTask;

        private DeciderOutcome() {}
    }
}
