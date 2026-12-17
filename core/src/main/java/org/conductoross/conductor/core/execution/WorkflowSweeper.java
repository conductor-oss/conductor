/*
 * Copyright 2025 Conductor Authors.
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
package org.conductoross.conductor.core.execution;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.core.LifecycleAwareComponent;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.core.exception.NotFoundException;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.core.execution.tasks.SystemTaskRegistry;
import com.netflix.conductor.core.utils.QueueUtils;
import com.netflix.conductor.core.utils.Utils;
import com.netflix.conductor.dao.ExecutionDAO;
import com.netflix.conductor.dao.QueueDAO;
import com.netflix.conductor.metrics.Monitors;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.service.ExecutionLockService;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

import static com.netflix.conductor.core.config.SchedulerConfiguration.SWEEPER_EXECUTOR_NAME;
import static com.netflix.conductor.core.utils.Utils.DECIDER_QUEUE;

@Component
@Slf4j
@ConditionalOnProperty(
        name = "conductor.app.sweeper.enabled",
        havingValue = "true",
        matchIfMissing = true)
public class WorkflowSweeper extends LifecycleAwareComponent {

    private final QueueDAO queueDAO;
    private final SweeperProperties sweeperProperties;
    private final WorkflowExecutor workflowExecutor;
    private final ExecutionDAO executionDAO;
    private final Duration worflowOffsetTimeout;
    private final Executor sweeperExecutor;
    private final ConductorProperties properties;
    private final ObjectMapper objectMapper;
    private SystemTaskRegistry systemTaskRegistry;
    private final ExecutionLockService executionLockService;
    private final WorkflowDrivers drivers;
    private final Clock clock = Clock.systemDefaultZone();
    private AtomicBoolean stop = new AtomicBoolean(false);

    public WorkflowSweeper(
            @Qualifier(SWEEPER_EXECUTOR_NAME) Executor sweeperExecutor,
            QueueDAO queueDAO,
            WorkflowExecutor workflowExecutor,
            ExecutionDAO executionDAO,
            ConductorProperties properties,
            SweeperProperties sweeperProperties,
            SystemTaskRegistry systemTaskRegistry,
            ObjectMapper objectMapper,
            ExecutionLockService executionLockService,
            WorkflowDrivers drivers) {
        this.queueDAO = queueDAO;
        this.drivers = drivers;
        this.executionDAO = executionDAO;
        this.sweeperProperties = sweeperProperties;
        this.workflowExecutor = workflowExecutor;
        this.worflowOffsetTimeout = properties.getWorkflowOffsetTimeout();
        this.sweeperExecutor = sweeperExecutor;
        this.properties = properties;
        this.systemTaskRegistry = systemTaskRegistry;
        this.objectMapper = objectMapper;
        this.executionLockService = executionLockService;
        log.info("Initializing sweeper with {} threads", properties.getSweeperThreadCount());
        for (int i = 0; i < properties.getSweeperThreadCount(); i++) {
            sweeperExecutor.execute(this::pollAndSweep);
        }
    }

    private final Predicate<TaskModel> isTaskRepairable =
            task -> ExecutorUtils.isTaskRepairable(systemTaskRegistry, task, clock.millis());

    private void pollAndSweep() {
        try {
            while (!stop.get()) {
                try {
                    if (!isRunning()) {
                        // not started yet
                        sleepWhenIdle();
                    } else {
                        List<String> workflowIds =
                                queueDAO.pop(
                                        DECIDER_QUEUE,
                                        sweeperProperties.getSweepBatchSize(),
                                        sweeperProperties.getQueuePopTimeout());
                        log.trace("Found {} workflows to sweep", workflowIds.size());
                        if (workflowIds.isEmpty()) {
                            sleepWhenIdle();
                        } else {
                            workflowIds.forEach(this::sweepOrHandBack);
                        }
                    }
                } catch (Throwable e) {
                    log.warn("Error while running sweeper {}", e.getMessage(), e);
                }
            }
        } catch (Throwable e) {
            log.error("Error polling for sweep entries {}", e.getMessage(), e);
        }
    }

    private void sweepOrHandBack(String entry) {
        if (stop.get()) {
            // Taking the entry hid it for its unack time. Make it due now, so another server
            // sweeps it.
            queueDAO.setUnackTimeout(DECIDER_QUEUE, entry, 0);
            return;
        }
        Monitors.getTimer("workflowSweeper").record(() -> sweepEntry(entry));
    }

    /**
     * Sweeps the workflow a decider queue entry is for. A retry entry is removed first: nothing
     * else removes it, and a decide that finds the lock held during this sweep adds it again.
     */
    void sweepEntry(String entry) {
        String workflowId = Utils.workflowIdFromQueueEntry(entry);
        if (!workflowId.equals(entry)) {
            queueDAO.remove(DECIDER_QUEUE, entry);
        }
        sweep(workflowId);
    }

    public CompletableFuture<Void> sweepAsync(String workflowId) {
        sweep(workflowId);
        return CompletableFuture.completedFuture(null);
    }

    public void sweep(String workflowId) {
        if (!executionLockService.acquireLock(workflowId)) {
            // Whoever holds the lock may be gone: a server killed while it decided the workflow
            // keeps the lock until its lease ends. The decider message was taken to get here, and
            // left as it is it comes back only when its own unack lease is found to be over, a
            // minute or two later. Look again when the lock's lease can have ended.
            long backoffSeconds = lockBackoffSeconds();
            log.error(
                    "Couldn't acquire lock to sweep workflow {}, will try after {} seconds",
                    workflowId,
                    backoffSeconds);
            retryLater(workflowId, backoffSeconds);
            return;
        }
        log.info("Running sweeper for workflow {}", workflowId);

        try {
            WorkflowModel workflow = workflowExecutor.getWorkflow(workflowId, true);
            if (workflow == null || workflow.getStatus().isTerminal()) {
                queueDAO.remove(DECIDER_QUEUE, workflowId);
                return;
            }

            String tasks =
                    workflow.getTasks().stream()
                            .map(t -> t.getReferenceTaskName() + ":" + t.getStatus())
                            .toList()
                            .toString();
            workflow = workflowExecutor.decide(workflowId);
            if (workflow == null) {
                // couldn't get a lock
                // Let's try again... with the lockTime timeout / 2
                long backoffSeconds = lockBackoffSeconds();
                log.info(
                        "can't get a lock on {}, will try after {} seconds",
                        workflowId,
                        backoffSeconds);
                retryLater(workflowId, backoffSeconds);
                return;
            }
            if (workflow.getStatus().isTerminal()) {
                queueDAO.remove(DECIDER_QUEUE, workflow.getWorkflowId());
                return;
            }

            String tasksAfterDecide =
                    workflow.getTasks().stream()
                            .map(t -> t.getReferenceTaskName() + ":" + t.getStatus())
                            .toList()
                            .toString();

            // Workflow has not completed and decide did not change the status of the tasks
            // Every task that is running MUST be in the queue
            if (tasks.equals(tasksAfterDecide)) {
                long now = System.currentTimeMillis();
                AtomicBoolean repairedSubWorkflowTask = new AtomicBoolean(false);
                workflow.getTasks()
                        .forEach(
                                task -> {
                                    if (isTaskRepairable.test(task)) {
                                        String queueName = QueueUtils.getQueueName(task);
                                        if (!queueDAO.containsMessage(
                                                queueName, task.getTaskId())) {
                                            log.warn(
                                                    "Going to repair the task {} / {}, with status {}, workflow = {}, timeout = {}, now-wait = {}",
                                                    task.getTaskId(),
                                                    task.getReferenceTaskName(),
                                                    task.getStatus(),
                                                    workflowId,
                                                    task.getWaitTimeout(),
                                                    (now - task.getWaitTimeout()));
                                            Monitors.recordQueueMessageRepushFromRepairService(
                                                    task.getTaskDefName());
                                            // Another repair path can restore the message between
                                            // detection and repush; avoid duplicating it. Re-read
                                            // the task too: the status above comes from the
                                            // snapshot loaded for decide, and a worker may have
                                            // polled the task since, removing its message and
                                            // moving it to IN_PROGRESS. Re-queueing it then hands
                                            // it to a second worker (Jepsen's concurrent task
                                            // execution in Orkes Conductor 5.3.2).
                                            TaskModel latest =
                                                    executionDAO.getTask(task.getTaskId());
                                            if (latest != null
                                                    && isTaskRepairable.test(latest)
                                                    && !queueDAO.containsMessage(
                                                            queueName, task.getTaskId())) {
                                                // A task with a wait timeout is put back for the
                                                // time it has left, not for a full new delay.
                                                long offsetSeconds =
                                                        task.getWaitTimeout() > 0
                                                                ? Math.max(
                                                                        0,
                                                                        (task.getWaitTimeout()
                                                                                        - now)
                                                                                / 1000)
                                                                : task.getCallbackAfterSeconds();
                                                queueDAO.push(
                                                        queueName, task.getTaskId(), offsetSeconds);
                                                removeIfFinished(queueName, task.getTaskId());
                                            }
                                        }
                                    } else if (TaskType.TASK_TYPE_SUB_WORKFLOW.equals(
                                                    task.getTaskType())
                                            && task.getStatus() == TaskModel.Status.IN_PROGRESS) {
                                        WorkflowModel subWorkflow =
                                                executionDAO.getWorkflow(
                                                        task.getSubWorkflowId(), false);
                                        if (subWorkflow == null) {
                                            log.warn(
                                                    "Sub workflow {} not found for task {} in workflow {}",
                                                    task.getSubWorkflowId(),
                                                    task.getTaskId(),
                                                    task.getWorkflowInstanceId());
                                            return;
                                        }
                                        if (subWorkflow.getStatus().isTerminal()) {
                                            log.info(
                                                    "Repairing sub workflow task {} for sub workflow {} in workflow {}",
                                                    task.getTaskId(),
                                                    task.getSubWorkflowId(),
                                                    task.getWorkflowInstanceId());
                                            repairSubWorkflowTask(task, subWorkflow);
                                            repairedSubWorkflowTask.set(true);
                                        }
                                    }
                                });

                if (repairedSubWorkflowTask.get()) {
                    workflow = workflowExecutor.decide(workflowId);
                    if (workflow != null && workflow.getStatus().isTerminal()) {
                        queueDAO.remove(DECIDER_QUEUE, workflow.getWorkflowId());
                        return;
                    }
                }
            }

            // Workflow is in running status, there MUST be at-least one task that is not terminal
            // (scheduled, in progress)
            if (drivers.of(workflow).isStalled(workflow)) {
                // Workflow is in RUNNING status but there are no tasks that are running
                // This can happen in case of the database failures where the task scheduling failed
                // after the last task was completed
                // To fix, we reset the executed flag of the last task and re-run decide
                forceSetLastTaskAsNotExecuted(workflow);
                workflow = workflowExecutor.decide(workflowId);
            }

            // If parent workflow exists, call repair on that too - meaning ensure the parent is in
            // the decider queue
            if (workflow != null && StringUtils.isNotBlank(workflow.getParentWorkflowId())) {
                ensureWorkflowExistsInDecider(workflow.getParentWorkflowId());
            }
        } catch (NotFoundException nfe) {
            log.error("Error running sweep for {}, error = {}", workflowId, nfe.getMessage(), nfe);
            queueDAO.remove(DECIDER_QUEUE, workflowId);
        } catch (Throwable e) {
            log.error("Error running sweep for {}, error = {}", workflowId, e.getMessage(), e);
        } finally {
            executionLockService.releaseLock(workflowId);
        }
    }

    /**
     * Asks for another sweep on the workflow's retry entry. The workflow's own entry is left to the
     * decide holding the lock, which moves it to the workflow's next deadline when it finishes. A
     * retry already asked for is kept: it may be due sooner.
     */
    private void retryLater(String workflowId, long backoffSeconds) {
        queueDAO.pushIfNotExists(
                DECIDER_QUEUE, Utils.deciderRetryEntry(workflowId), backoffSeconds);
    }

    /**
     * Takes a task's message off its queue again when the task finished while it was being put
     * back: the update that finished it removed the message before this one was added.
     */
    private void removeIfFinished(String queueName, String taskId) {
        try {
            TaskModel task = executionDAO.getTask(taskId);
            if (task == null || task.getStatus().isTerminal()) {
                queueDAO.remove(queueName, taskId);
            }
        } catch (Exception e) {
            log.warn("Could not check task {} after putting it back on {}", taskId, queueName, e);
        }
    }

    /** How long to wait for a lock that was not free: half its lease, a second at least. */
    private long lockBackoffSeconds() {
        long backoffMillis = Math.max(1, properties.getLockLeaseTime().toMillis() / 2);
        long backoffSeconds = Math.max(1, Duration.ofMillis(backoffMillis).toSeconds());
        long maxPostponeSeconds = properties.getMaxPostponeDurationSeconds().getSeconds();
        if (maxPostponeSeconds > 0 && backoffSeconds > maxPostponeSeconds) {
            backoffSeconds = maxPostponeSeconds;
        }
        return backoffSeconds;
    }

    private void repairSubWorkflowTask(TaskModel task, WorkflowModel subWorkflow) {
        switch (subWorkflow.getStatus()) {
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
                log.warn(
                        "Skipping repair for sub workflow task {} in workflow {} because sub workflow {} has unsupported terminal status {}",
                        task.getTaskId(),
                        task.getWorkflowInstanceId(),
                        task.getSubWorkflowId(),
                        subWorkflow.getStatus());
                return;
        }
        task.addOutput(subWorkflow.getOutput());
        executionDAO.updateTask(task);
    }

    private void forceSetLastTaskAsNotExecuted(WorkflowModel workflow) {
        if (workflow.getTasks() != null && !workflow.getTasks().isEmpty()) {
            TaskModel taskModel = workflow.getTasks().getLast();
            log.warn(
                    "Force setting isExecuted to false for last task - {} - {} - {} - {} for workflow {}",
                    taskModel.getTaskId(),
                    taskModel.getReferenceTaskName(),
                    taskModel.getStatus(),
                    taskModel.getTaskDefName(),
                    taskModel.getWorkflowInstanceId());
            try {
                log.debug(
                        "workflow {} JSON {}",
                        workflow.getWorkflowId(),
                        objectMapper.writeValueAsString(workflow));
            } catch (Exception e) {
                log.error("Could not warn about workflow {}", workflow.getWorkflowId(), e);
            }
            taskModel.setExecuted(false);
            executionDAO.updateWorkflow(workflow);
        }
    }

    private void ensureWorkflowExistsInDecider(String workflowId) {
        String queueName = Utils.DECIDER_QUEUE;
        if (!queueDAO.containsMessage(queueName, workflowId)) {
            queueDAO.push(queueName, workflowId, worflowOffsetTimeout.getSeconds());
            Monitors.recordQueueMessageRepushFromRepairService(queueName);
        }
    }

    private void sleepWhenIdle() {
        long sleepMillis = Math.max(10, sweeperProperties.getQueuePopTimeout());
        try {
            Thread.sleep(sleepMillis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void doStop() {
        stop.set(true);
        if (sweeperExecutor instanceof ExecutorService executorService) {
            // sweeps that are running finish; the workflows they hold are not left half decided
            executorService.shutdown();
        }
    }

    /**
     * Stops taking workflows and waits, at most one lock lease, for the sweeps that are running.
     * The wait is on its own thread, so other components stop meanwhile.
     */
    @Override
    public void stop(Runnable callback) {
        stop();
        if (!(sweeperExecutor instanceof ExecutorService executorService)) {
            callback.run();
            return;
        }
        Thread.ofVirtual()
                .name("sweeper-drain")
                .start(
                        () -> {
                            try {
                                if (!executorService.awaitTermination(
                                        properties.getLockLeaseTime().toMillis(),
                                        TimeUnit.MILLISECONDS)) {
                                    log.warn("Workflow sweeper is still busy, stopping anyway");
                                }
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            } finally {
                                callback.run();
                            }
                        });
    }
}
