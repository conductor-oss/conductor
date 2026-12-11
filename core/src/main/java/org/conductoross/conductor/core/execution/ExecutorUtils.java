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

import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

import org.apache.commons.lang3.StringUtils;

import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.core.execution.tasks.SystemTaskRegistry;
import com.netflix.conductor.core.execution.tasks.Wait;
import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask;
import com.netflix.conductor.core.utils.QueueUtils;
import com.netflix.conductor.dao.QueueDAO;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import lombok.extern.slf4j.Slf4j;

import static com.netflix.conductor.common.metadata.tasks.TaskType.TASK_TYPE_DECISION;
import static com.netflix.conductor.common.metadata.tasks.TaskType.TASK_TYPE_DO_WHILE;
import static com.netflix.conductor.common.metadata.tasks.TaskType.TASK_TYPE_EVENT;
import static com.netflix.conductor.common.metadata.tasks.TaskType.TASK_TYPE_EXCLUSIVE_JOIN;
import static com.netflix.conductor.common.metadata.tasks.TaskType.TASK_TYPE_FORK_JOIN;
import static com.netflix.conductor.common.metadata.tasks.TaskType.TASK_TYPE_FORK_JOIN_DYNAMIC;
import static com.netflix.conductor.common.metadata.tasks.TaskType.TASK_TYPE_JOIN;
import static com.netflix.conductor.common.metadata.tasks.TaskType.TASK_TYPE_START_WORKFLOW;
import static com.netflix.conductor.common.metadata.tasks.TaskType.TASK_TYPE_SUB_WORKFLOW;
import static com.netflix.conductor.common.metadata.tasks.TaskType.TASK_TYPE_SWITCH;
import static com.netflix.conductor.common.metadata.tasks.TaskType.TASK_TYPE_WAIT;

@Slf4j
public class ExecutorUtils {

    /**
     * Started inside a decide when they run synchronously (an EVENT, a SUB_WORKFLOW with {@code
     * conductor.app.subWorkflowSync}): a start that failed leaves them SCHEDULED, and only another
     * decide retries it. When they run on a queue instead, the repair rule covers them.
     */
    private static final Set<String> STARTED_BY_DECIDE_TYPES =
            Set.of(TASK_TYPE_SUB_WORKFLOW, TASK_TYPE_START_WORKFLOW, TASK_TYPE_EVENT);

    /** Containers resolved from other tasks' state; a decide is what moves them. */
    private static final Set<String> DECIDE_ONLY_TYPES =
            Set.of(
                    TASK_TYPE_JOIN,
                    TASK_TYPE_EXCLUSIVE_JOIN,
                    TASK_TYPE_DO_WHILE,
                    TASK_TYPE_FORK_JOIN,
                    TASK_TYPE_FORK_JOIN_DYNAMIC,
                    TASK_TYPE_DECISION,
                    TASK_TYPE_SWITCH);

    /**
     * How long until the workflow next needs a decide: its earliest deadline, else {@code
     * maxPostpone}.
     *
     * <p>The deadlines are the clocks {@code DeciderService} enforces (workflow timeout, task
     * timeout, total timeout, poll timeout, response timeout) plus WAIT expiry and the end of a
     * retry delay; see {@link #nextDeadline}. Besides those, the workflow is checked every {@code
     * workflowOffsetTimeout} while
     *
     * <ul>
     *   <li>a task waits on a queue message ({@code repairable}), because the sweep is what
     *       re-pushes a lost message; a WAIT whose timer is still running is left to its timer,
     *   <li>a SUB_WORKFLOW is active, because the sweep is what repairs a parent task whose child
     *       already ended,
     * </ul>
     *
     * and a decide is retried, backing off for as long as nothing changes, when a start the decide
     * makes did not take, when only containers are pending, or when a WAIT lost its timer.
     * Everything else that moves a workflow forward (task updates, a child ending) enqueues its own
     * decide.
     *
     * @param decidedAt when the decide that precedes this call started: a deadline before it was
     *     seen by that decide, which acted on it or chose not to (ALERT_ONLY)
     * @param repairable a task the sweep repairs, see {@link #isTaskRepairable}
     */
    public static Duration computePostpone(
            WorkflowModel workflowModel,
            Duration workflowOffsetTimeout,
            Duration maxPostpone,
            long decidedAt,
            Predicate<TaskModel> repairable) {
        long now = System.currentTimeMillis();
        long offsetSeconds = Math.max(1, workflowOffsetTimeout.getSeconds());
        long maxSeconds = maxSeconds(workflowOffsetTimeout, maxPostpone);
        // A decide that missed a change is retried soon, backing off as long as nothing changes:
        // a race gets quick retries and a stuck workflow reaches maxPostpone. It is one more
        // deadline, so a sooner one still wins.
        long unchangedSeconds = Math.max(0, (decidedAt - lastChange(workflowModel)) / 1000);
        long retryAt =
                now + 1000L * Math.min(Math.max(offsetSeconds, unchangedSeconds), maxSeconds);
        long revisitAt = now + 1000L * offsetSeconds;

        long earliest = nextDeadline(workflowModel, decidedAt);
        // Nothing pending but containers (or nothing at all): no task update or child ending will
        // come to trigger the decide that advances them.
        if (workflowModel.getTasks().stream()
                .allMatch(
                        t ->
                                t.getStatus().isTerminal()
                                        || isOneOf(DECIDE_ONLY_TYPES, t.getTaskType()))) {
            earliest = Math.min(earliest, retryAt);
        }
        for (TaskModel task : workflowModel.getTasks()) {
            TaskModel.Status status = task.getStatus();
            if (status.isTerminal()) {
                continue;
            }
            if (isOneOf(STARTED_BY_DECIDE_TYPES, task.getTaskType())
                    && (status == TaskModel.Status.SCHEDULED
                            || (TASK_TYPE_SUB_WORKFLOW.equals(task.getTaskType())
                                    && StringUtils.isBlank(task.getSubWorkflowId())))) {
                earliest = Math.min(earliest, retryAt);
            }
            if (TASK_TYPE_SUB_WORKFLOW.equals(task.getTaskType())) {
                earliest = Math.min(earliest, revisitAt);
            }
            if (repairable.test(task) && !waitTimerRunning(task, now)) {
                earliest = Math.min(earliest, revisitAt);
            }
            if (status == TaskModel.Status.IN_PROGRESS
                    && TASK_TYPE_WAIT.equals(task.getTaskType())
                    && task.getWaitTimeout() <= 0
                    && wasGivenAFiniteBoundary(task)) {
                // The mapper derives waitTimeout from duration/until, so this is a lost write: the
                // wait was due, not indefinite.
                earliest = Math.min(earliest, retryAt);
            }
        }
        Duration postpone = toPostpone(earliest, now, offsetSeconds, maxSeconds);
        log.trace(
                "postpone for workflow {} is {}s",
                workflowModel.getWorkflowId(),
                postpone.getSeconds());
        return postpone;
    }

    /**
     * How long until a workflow waiting on a HUMAN task must be decided even if nobody answers: its
     * earliest deadline ({@link #nextDeadline}), capped at {@code maxPostpone}. Empty when it has
     * none, so the workflow need not stay in the decider queue: the HUMAN task's update re-queues
     * it. Unlike {@link #computePostpone}, nothing else brings it back, so a workflow parked on a
     * HUMAN task is not swept on a cadence.
     */
    public static Optional<Duration> humanWaitPostpone(
            WorkflowModel workflowModel,
            Duration workflowOffsetTimeout,
            Duration maxPostpone,
            long decidedAt) {
        long earliest = nextDeadline(workflowModel, decidedAt);
        if (earliest == Long.MAX_VALUE) {
            return Optional.empty();
        }
        return Optional.of(
                toPostpone(
                        earliest,
                        System.currentTimeMillis(),
                        Math.max(1, workflowOffsetTimeout.getSeconds()),
                        maxSeconds(workflowOffsetTimeout, maxPostpone)));
    }

    /**
     * The earliest moment, as epoch millis, at which a decide has something to enforce: the
     * workflow timeout and, for each pending task, its timeout, total timeout, poll timeout,
     * response timeout, WAIT expiry and the end of a retry delay, each measured as {@code
     * DeciderService} measures it. A deadline before {@code decidedAt} was seen by that decide and
     * is left out. {@link Long#MAX_VALUE} when there is none.
     */
    public static long nextDeadline(WorkflowModel workflowModel, long decidedAt) {
        long earliest = earlier(Long.MAX_VALUE, workflowDeadline(workflowModel), decidedAt);
        for (TaskModel task : workflowModel.getTasks()) {
            TaskModel.Status status = task.getStatus();
            if (status.isTerminal()) {
                continue;
            }
            long startDelayMillis = 1000L * task.getStartDelayInSeconds();
            long callbackMillis = 1000L * task.getCallbackAfterSeconds();
            if (status == TaskModel.Status.SCHEDULED
                    && (startDelayMillis > 0 || callbackMillis > 0)) {
                earliest =
                        earlier(
                                earliest,
                                // a delay is set as both: the task is queued once, for it
                                task.getScheduledTime()
                                        + Math.max(startDelayMillis, callbackMillis),
                                decidedAt);
            }
            TaskDef taskDef = resolveTaskDef(workflowModel, task);
            if (taskDef != null) {
                if (taskDef.getTimeoutSeconds() > 0 && task.getStartTime() > 0) {
                    earliest =
                            earlier(
                                    earliest,
                                    Math.max(
                                                    task.getStartTime(),
                                                    task.getScheduledTime() + startDelayMillis)
                                            + 1000L * taskDef.getTimeoutSeconds(),
                                    decidedAt);
                }
                if (taskDef.getTotalTimeoutSeconds() > 0 && task.getFirstScheduledTime() > 0) {
                    earliest =
                            earlier(
                                    earliest,
                                    task.getFirstScheduledTime()
                                            + 1000L * taskDef.getTotalTimeoutSeconds(),
                                    decidedAt);
                }
                Integer pollTimeoutSeconds = taskDef.getPollTimeoutSeconds();
                if (status == TaskModel.Status.SCHEDULED
                        && pollTimeoutSeconds != null
                        && pollTimeoutSeconds > 0) {
                    long pollableSince = task.getScheduledTime() + startDelayMillis;
                    if (task.getStartTime() > 0) {
                        pollableSince =
                                Math.max(pollableSince, task.getUpdateTime() + callbackMillis);
                    }
                    earliest =
                            earlier(
                                    earliest,
                                    pollableSince + 1000L * pollTimeoutSeconds,
                                    decidedAt);
                }
                if (status == TaskModel.Status.IN_PROGRESS
                        && taskDef.getResponseTimeoutSeconds() > 0
                        && !task.isAsyncComplete()
                        && !TASK_TYPE_SUB_WORKFLOW.equals(task.getTaskType())) {
                    earliest =
                            earlier(
                                    earliest,
                                    task.getUpdateTime()
                                            + 1000L * taskDef.getResponseTimeoutSeconds()
                                            + callbackMillis,
                                    decidedAt);
                }
            }
            if (status == TaskModel.Status.IN_PROGRESS
                    && TASK_TYPE_WAIT.equals(task.getTaskType())
                    && task.getWaitTimeout() > 0) {
                earliest = earlier(earliest, task.getWaitTimeout(), decidedAt);
            }
        }
        return earliest;
    }

    /**
     * A non-terminal task the sweep repairs by re-pushing its queue message when it is missing: an
     * async system task that is SCHEDULED, or IN_PROGRESS and not completed from outside (a JOIN, a
     * WAIT, which the system task worker moves only when it pops them); any other task that is
     * SCHEDULED or past its wait timeout. A sync system task other than those is run by the decide.
     */
    public static boolean isTaskRepairable(
            SystemTaskRegistry systemTaskRegistry, TaskModel task, long now) {
        if (systemTaskRegistry.isSystemTask(task.getTaskType())) {
            WorkflowSystemTask workflowSystemTask = systemTaskRegistry.get(task.getTaskType());
            return workflowSystemTask.isAsync()
                    && (!workflowSystemTask.isAsyncComplete(task)
                            || task.getStatus() == TaskModel.Status.SCHEDULED)
                    && (task.getStatus() == TaskModel.Status.IN_PROGRESS
                            || task.getStatus() == TaskModel.Status.SCHEDULED);
        }
        return task.getStatus() == TaskModel.Status.SCHEDULED
                || (!task.getStatus().isTerminal()
                        && task.getWaitTimeout() > 0
                        && now - task.getWaitTimeout() > 1000);
    }

    /**
     * A WAIT in progress whose timer has not run out, or that has none: its queue message does
     * nothing before the timer, so a lost one is repaired when the timer wakes the workflow, not on
     * a cadence.
     */
    private static boolean waitTimerRunning(TaskModel task, long now) {
        return TASK_TYPE_WAIT.equals(task.getTaskType())
                && task.getStatus() == TaskModel.Status.IN_PROGRESS
                && (task.getWaitTimeout() <= 0 || task.getWaitTimeout() > now);
    }

    private static boolean isOneOf(Set<String> types, String taskType) {
        return taskType != null && types.contains(taskType);
    }

    private static long maxSeconds(Duration workflowOffsetTimeout, Duration maxPostpone) {
        return Math.max(
                1,
                maxPostpone.getSeconds() > 0
                        ? maxPostpone.getSeconds()
                        : workflowOffsetTimeout.getSeconds());
    }

    /** Seconds from now to {@code earliest}, rounded up and capped; a passed one is retried. */
    private static Duration toPostpone(
            long earliest, long now, long offsetSeconds, long maxSeconds) {
        if (earliest == Long.MAX_VALUE) {
            return Duration.ofSeconds(maxSeconds);
        }
        // Passed during the decide (it started before the deadline): check again soon.
        if (earliest <= now) {
            return Duration.ofSeconds(Math.min(offsetSeconds, maxSeconds));
        }
        return Duration.ofSeconds(Math.min((earliest - now + 999) / 1000, maxSeconds));
    }

    /** A deadline at or after {@code decidedAt} is still pending; one before it was seen. */
    private static long earlier(long earliest, long deadline, long decidedAt) {
        return deadline <= 0 || deadline < decidedAt ? earliest : Math.min(earliest, deadline);
    }

    /** The latest moment any task changed. */
    private static long lastChange(WorkflowModel workflow) {
        long last = 0;
        for (TaskModel t : workflow.getTasks()) {
            last =
                    Math.max(
                            last,
                            Math.max(
                                    Math.max(t.getUpdateTime(), t.getEndTime()),
                                    Math.max(t.getStartTime(), t.getScheduledTime())));
        }
        return last;
    }

    /** As in DeciderService.checkWorkflowTimeout; 0 when no timeout is configured. */
    private static long workflowDeadline(WorkflowModel workflow) {
        WorkflowDef def = workflow.getWorkflowDefinition();
        if (def == null || def.getTimeoutSeconds() <= 0) {
            return 0;
        }
        Long createTime = workflow.getCreateTime();
        long since =
                workflow.getLastRetriedTime() > 0
                        ? workflow.getLastRetriedTime()
                        : (createTime != null ? createTime : 0);
        return since > 0 ? since + 1000L * def.getTimeoutSeconds() : 0;
    }

    /** As in DeciderService: the task's own definition, else the workflow definition's. */
    private static TaskDef resolveTaskDef(WorkflowModel workflow, TaskModel task) {
        TaskDef taskDef = task.getTaskDefinition().orElse(null);
        if (taskDef == null && workflow.getWorkflowDefinition() != null) {
            WorkflowTask workflowTask =
                    workflow.getWorkflowDefinition().getTaskByRefName(task.getReferenceTaskName());
            taskDef = workflowTask != null ? workflowTask.getTaskDefinition() : null;
        }
        return taskDef;
    }

    /** True when a WAIT was configured with duration/until, i.e. it is finite by definition. */
    private static boolean wasGivenAFiniteBoundary(TaskModel task) {
        if (task.getInputData() == null) {
            return false;
        }
        Object duration = task.getInputData().get(Wait.DURATION_INPUT);
        Object until = task.getInputData().get(Wait.UNTIL_INPUT);
        return (duration != null && !duration.toString().isBlank())
                || (until != null && !until.toString().isBlank());
    }

    /** Puts a task on its queue with no delay: moves its message to now, or adds one. */
    public static void expedite(QueueDAO queueDAO, TaskModel task) {
        String queueName = QueueUtils.getQueueName(task);
        if (queueDAO.containsMessage(queueName, task.getTaskId())) {
            queueDAO.postpone(queueName, task.getTaskId(), task.getWorkflowPriority(), 0);
        } else {
            queueDAO.push(queueName, task.getTaskId(), task.getWorkflowPriority(), 0);
        }
    }

    /**
     * Returns true when the workflow has at least one IN_PROGRESS HUMAN task. Such a workflow is
     * blocked on external human input and may remain in this state indefinitely, so it is decided
     * again only at a deadline ({@link #humanWaitPostpone}) or when the task is updated.
     */
    public static boolean hasInProgressHumanTask(WorkflowModel workflow) {
        return workflow.getTasks().stream()
                .anyMatch(
                        task ->
                                TaskType.TASK_TYPE_HUMAN.equals(task.getTaskType())
                                        && task.getStatus() == TaskModel.Status.IN_PROGRESS);
    }
}
