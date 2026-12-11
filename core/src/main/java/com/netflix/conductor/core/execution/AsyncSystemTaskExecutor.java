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

import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.core.dal.ExecutionDAOFacade;
import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask;
import com.netflix.conductor.core.utils.ParametersUtils;
import com.netflix.conductor.core.utils.QueueUtils;
import com.netflix.conductor.dao.MetadataDAO;
import com.netflix.conductor.dao.QueueDAO;
import com.netflix.conductor.metrics.Monitors;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

@Component
public class AsyncSystemTaskExecutor {

    private final ExecutionDAOFacade executionDAOFacade;
    private final QueueDAO queueDAO;
    private final MetadataDAO metadataDAO;
    private final long queueTaskMessagePostponeSecs;
    private final long systemTaskCallbackTime;
    private final WorkflowExecutor workflowExecutor;
    private final ParametersUtils parametersUtils;

    private static final Logger LOGGER = LoggerFactory.getLogger(AsyncSystemTaskExecutor.class);

    /**
     * Callback cycles' worth of headroom used to size the short reserve for an idempotent {@code
     * start()}: long enough to cover a callback cycle, short enough that a worker that dies
     * mid-{@code start()} is redelivered and retried in seconds rather than after {@code
     * responseTimeout} (#1615).
     */
    private static final int SHORT_RESERVE_CALLBACKS = 2;

    public AsyncSystemTaskExecutor(
            ExecutionDAOFacade executionDAOFacade,
            QueueDAO queueDAO,
            MetadataDAO metadataDAO,
            ConductorProperties conductorProperties,
            WorkflowExecutor workflowExecutor,
            ParametersUtils parametersUtils) {
        this.executionDAOFacade = executionDAOFacade;
        this.queueDAO = queueDAO;
        this.metadataDAO = metadataDAO;
        this.workflowExecutor = workflowExecutor;
        this.systemTaskCallbackTime =
                conductorProperties.getSystemTaskWorkerCallbackDuration().getSeconds();
        this.queueTaskMessagePostponeSecs =
                conductorProperties.getTaskExecutionPostponeDuration().getSeconds();
        this.parametersUtils = parametersUtils;
    }

    /**
     * Executes and persists the results of an async {@link WorkflowSystemTask}.
     *
     * @param systemTask The {@link WorkflowSystemTask} to be executed.
     * @param taskId The id of the {@link TaskModel} object.
     */
    public void execute(WorkflowSystemTask systemTask, String taskId) {
        TaskModel task = loadTaskQuietly(taskId);
        if (task == null) {
            LOGGER.error("TaskId: {} could not be found while executing {}", taskId, systemTask);
            try {
                LOGGER.debug(
                        "Cleaning up dead task from queue message: taskQueue={}, taskId={}",
                        systemTask.getTaskType(),
                        taskId);
                queueDAO.remove(systemTask.getTaskType(), taskId);
            } catch (Exception e) {
                LOGGER.error(
                        "Failed to remove dead task from queue message: taskQueue={}, taskId={}",
                        systemTask.getTaskType(),
                        taskId);
            }
            return;
        }

        LOGGER.debug("Task: {} fetched from execution DAO for taskId: {}", task, taskId);
        String queueName = QueueUtils.getQueueName(task);
        if (task.getStatus().isTerminal()) {
            // Tune the SystemTaskWorkerCoordinator's queues - if the queue size is very big this
            // can happen!
            LOGGER.info("Task {}/{} was already completed.", task.getTaskType(), task.getTaskId());
            queueDAO.remove(queueName, task.getTaskId());
            return;
        }

        if (task.getStatus().equals(TaskModel.Status.SCHEDULED)) {
            if (executionDAOFacade.exceedsInProgressLimit(task)) {
                LOGGER.warn(
                        "Concurrent Execution limited for {}:{}", taskId, task.getTaskDefName());
                postponeQuietly(queueName, task);
                return;
            }
            if (task.getRateLimitPerFrequency() > 0
                    && executionDAOFacade.exceedsRateLimitPerFrequency(
                            task, metadataDAO.getTaskDef(task.getTaskDefName()))) {
                LOGGER.warn(
                        "RateLimit Execution limited for {}:{}, limit:{}",
                        taskId,
                        task.getTaskDefName(),
                        task.getRateLimitPerFrequency());
                postponeQuietly(queueName, task);
                return;
            }
        }

        boolean hasTaskExecutionCompleted = false;
        boolean shouldRemoveTaskFromQueue = false;
        String workflowId = task.getWorkflowInstanceId();
        // if we are here the Task object is updated and needs to be persisted regardless of an
        // exception
        try {
            WorkflowModel workflow =
                    executionDAOFacade.getWorkflowModel(
                            workflowId, systemTask.isTaskRetrievalRequired());

            if (workflow.getStatus().isTerminal()) {
                LOGGER.info(
                        "Workflow {} has been completed for {}/{}",
                        workflow.toShortString(),
                        systemTask,
                        task.getTaskId());
                if (!task.getStatus().isTerminal()) {
                    task.setStatus(TaskModel.Status.CANCELED);
                    task.setReasonForIncompletion(
                            String.format(
                                    "Workflow is in %s state", workflow.getStatus().toString()));
                }
                shouldRemoveTaskFromQueue = true;
                return;
            }

            LOGGER.debug(
                    "Executing {}/{} in {} state",
                    task.getTaskType(),
                    task.getTaskId(),
                    task.getStatus());

            boolean isTaskAsyncComplete = systemTask.isAsyncComplete(task);
            if (task.getStatus() == TaskModel.Status.SCHEDULED || !isTaskAsyncComplete) {
                task.incrementPollCount();
            }

            boolean scheduled = task.getStatus() == TaskModel.Status.SCHEDULED;
            if (scheduled || task.getStatus() == TaskModel.Status.IN_PROGRESS) {
                if (scheduled && hasExceededResponseTimeout(task) && !isStartIdempotent(task)) {
                    // A blocking start() never leaves SCHEDULED, so a redelivered SCHEDULED task
                    // past responseTimeout means its run overran: time it out, don't re-run it
                    // (#1321) — unless start() is idempotent, in which case retry it (#1615).
                    // IN_PROGRESS response-timeouts are DeciderService.isResponseTimedOut's
                    // job (it budgets responseTimeout + callbackAfterSeconds).
                    task.setStatus(TaskModel.Status.TIMED_OUT);
                    task.setReasonForIncompletion(
                            "Task did not complete within its responseTimeout of "
                                    + effectiveResponseTimeoutSeconds(task)
                                    + "s");
                    LOGGER.info(
                            "Timing out {}/{}: no response within responseTimeout",
                            task.getTaskType(),
                            task.getTaskId());
                } else {
                    if (scheduled) {
                        // Persist startTime before the reserve, so the reserve runs from after
                        // updateTime: the message cannot come back before updateTime +
                        // responseTimeout, and a redelivery of a run that overran is always seen
                        // as one by hasExceededResponseTimeout (#1321). The pop's lease covers
                        // this write. Status is left unchanged for start()'s SCHEDULED branch.
                        task.setStartTime(System.currentTimeMillis());
                        executionDAOFacade.updateTask(task);
                    }
                    // Keep the message present but invisible for the run so repair can't re-queue
                    // this running task (#1321). If the reserve fails, the message stays leased at
                    // the queue's default unack timeout and would redeliver and run in parallel, so
                    // don't start it: leave the still-SCHEDULED message to redeliver and retry.
                    if (!reserveInflightMessage(queueName, task, systemTask)) {
                        LOGGER.warn(
                                "Could not reserve in-flight message for {}/{}; skipping execution, will retry on redelivery",
                                task.getTaskType(),
                                task.getTaskId());
                        if (scheduled) {
                            // not started: the redelivery must not read it as an overrun
                            task.setStartTime(0);
                        }
                        return;
                    }
                    Map<String, Object> literalInput = task.getInputData();
                    // Secrets substitution only sees task.getInputData(); when input has been
                    // offloaded to external payload storage, getInputData()/setInputData() operate
                    // on a different field and this substitution silently becomes a no-op.
                    if (task.getExternalInputPayloadStoragePath() != null) {
                        LOGGER.warn(
                                "Task {} has externalized input; ${{workflow.secrets.*}} references are not resolved for external payload storage",
                                task.getTaskId());
                    }
                    task.setInputData(parametersUtils.substituteSecrets(literalInput));
                    try {
                        if (scheduled) {
                            Monitors.recordQueueWaitTime(
                                    task.getTaskType(), task.getQueueWaitTime());
                            systemTask.start(workflow, task, workflowExecutor);
                        } else {
                            systemTask.execute(workflow, task, workflowExecutor);
                        }
                    } finally {
                        task.setInputData(literalInput);
                    }
                }
            }

            // Update message in Task queue based on Task status
            // Remove asyncComplete system tasks from the queue that are not in SCHEDULED state
            if (isTaskAsyncComplete && task.getStatus() != TaskModel.Status.SCHEDULED) {
                shouldRemoveTaskFromQueue = true;
                hasTaskExecutionCompleted = true;
            } else if (task.getStatus().isTerminal()) {
                task.setEndTime(System.currentTimeMillis());
                shouldRemoveTaskFromQueue = true;
                hasTaskExecutionCompleted = true;
            } else {
                long callbackAfterSeconds =
                        systemTask
                                .getEvaluationOffset(task, systemTaskCallbackTime)
                                .orElse(systemTaskCallbackTime);
                task.setCallbackAfterSeconds(callbackAfterSeconds);
                queueDAO.postpone(
                        queueName,
                        task.getTaskId(),
                        task.getWorkflowPriority(),
                        callbackAfterSeconds);
                LOGGER.debug("{} postponed in queue: {}", task, queueName);
            }

            LOGGER.debug(
                    "Finished execution of {}/{}-{}",
                    systemTask,
                    task.getTaskId(),
                    task.getStatus());
        } catch (Exception e) {
            Monitors.error(AsyncSystemTaskExecutor.class.getSimpleName(), "executeSystemTask");
            LOGGER.error("Error executing system task - {}, with id: {}", systemTask, taskId, e);
        } finally {
            // This run saves the copy of the task that it loaded. Another run of the same task, or
            // a client's update, may have finished the task since, or the execution was removed:
            // this save then writes nothing, and the task needs no message.
            if (!executionDAOFacade.updateTaskIfNotTerminal(task)) {
                LOGGER.info(
                        "Task {}/{} was finished or removed while this run was in progress; its {} result is not saved",
                        task.getTaskType(),
                        task.getTaskId(),
                        task.getStatus());
                shouldRemoveTaskFromQueue = true;
            } else if (task.getPendingExecutionLogs() != null
                    && !task.getPendingExecutionLogs().isEmpty()) {
                try {
                    var logs = task.getPendingExecutionLogs();
                    logs.forEach(entry -> entry.setTaskId(taskId));
                    executionDAOFacade.addTaskExecLog(logs);
                } catch (RuntimeException e) {
                    LOGGER.warn("Could not index execution logs for task {}", taskId, e);
                }
            }
            if (shouldRemoveTaskFromQueue) {
                queueDAO.remove(queueName, task.getTaskId());
                LOGGER.debug("{} removed from queue: {}", task, queueName);
            }
            // if the current task execution has completed, then the workflow needs to be evaluated
            if (hasTaskExecutionCompleted) {
                workflowExecutor.decide(workflowId);
            }
        }
    }

    /**
     * Extend the popped message's unack lease so it stays reserved (unacked, not redelivered) for
     * the duration of the invocation (issue #1321), sized by {@link #reserveSeconds}. Returns
     * {@code false} if the reserve failed, in which case the caller must not start the task: the
     * message is still leased at only the queue's default unack timeout and would otherwise
     * redeliver and run a second time in parallel.
     */
    private boolean reserveInflightMessage(
            String queueName, TaskModel task, WorkflowSystemTask systemTask) {
        try {
            // One second more than the run is allowed: a queue that stores its due time to the
            // whole second (MySQL) can otherwise give the message back just before
            // hasExceededResponseTimeout sees the run as overrun.
            queueDAO.setUnackTimeout(
                    queueName, task.getTaskId(), (reserveSeconds(task, systemTask) + 1) * 1000L);
            return true;
        } catch (Exception e) {
            LOGGER.error(
                    "Error reserving in-flight message for task: {} in queue: {}",
                    task.getTaskId(),
                    queueName,
                    e);
            return false;
        }
    }

    /**
     * True if {@code start()} can safely be re-run: {@code SubWorkflow} derives the child id from
     * parentWorkflowId + taskId + retryCount and {@code startWorkflowIdempotent} locks on it.
     */
    private static boolean isStartIdempotent(TaskModel task) {
        return TaskType.TASK_TYPE_SUB_WORKFLOW.equals(task.getTaskType());
    }

    /**
     * How long to reserve the message for while {@code start()} runs. The reserve also bounds how
     * long a task stays stranded when its worker dies mid-{@code start()}, so an idempotent {@code
     * start()} gets a short window and recovers in seconds instead of waiting out {@code
     * responseTimeout} (#1615). Others keep the full timeout so a long run is never redelivered and
     * executed twice (#1321).
     */
    private long reserveSeconds(TaskModel task, WorkflowSystemTask systemTask) {
        return isStartIdempotent(task) || systemTask.isExecuteIdempotent()
                ? SHORT_RESERVE_CALLBACKS * systemTaskCallbackTime
                : effectiveResponseTimeoutSeconds(task);
    }

    /** The task's {@code responseTimeoutSeconds}, or the default {@link TaskDef#ONE_HOUR}. */
    private long effectiveResponseTimeoutSeconds(TaskModel task) {
        return task.getResponseTimeoutSeconds() > 0
                ? task.getResponseTimeoutSeconds()
                : TaskDef.ONE_HOUR;
    }

    /**
     * True if the task has already started (startTime set) and has not been updated within its
     * responseTimeout — i.e. a redelivered message belongs to a run that overran its allowed time
     * and should be timed out rather than re-executed. Only meaningful for a SCHEDULED task (a
     * blocking start() that never returned); the caller gates on that. Requires updateTime > 0: a
     * just-scheduled task whose mapper set startTime (e.g. JOIN) has updateTime == 0 and must not
     * be treated as overrun.
     */
    private boolean hasExceededResponseTimeout(TaskModel task) {
        return task.getStartTime() > 0
                && task.getUpdateTime() > 0
                && (System.currentTimeMillis() - task.getUpdateTime())
                        >= effectiveResponseTimeoutSeconds(task) * 1000L;
    }

    private void postponeQuietly(String queueName, TaskModel task) {
        try {
            queueDAO.postpone(
                    queueName,
                    task.getTaskId(),
                    task.getWorkflowPriority(),
                    queueTaskMessagePostponeSecs);
        } catch (Exception e) {
            LOGGER.error("Error postponing task: {} in queue: {}", task.getTaskId(), queueName);
        }
    }

    private TaskModel loadTaskQuietly(String taskId) {
        try {
            return executionDAOFacade.getTaskModel(taskId);
        } catch (Exception e) {
            return null;
        }
    }
}
