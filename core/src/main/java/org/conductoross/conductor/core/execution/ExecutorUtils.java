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
     * How soon a workflow is checked again when it is due now, or when something the decide should
     * have done is still outstanding.
     */
    public static final long FALLBACK_POSTPONE_SECONDS = 30;

    /** Tasks the decide starts itself: a SCHEDULED one is a start that did not complete. */
    private static final Set<String> STARTED_BY_DECIDE_TYPES =
            Set.of(TASK_TYPE_SUB_WORKFLOW, TASK_TYPE_START_WORKFLOW, TASK_TYPE_EVENT);

    /** Tasks only a decide moves on: nothing outside the workflow completes them. */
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
     * How long until the workflow next needs a decide: the time to its earliest deadline, capped at
     * {@code maxPostpone}.
     *
     * <p>A deadline is a moment at which a decide would act with no event to trigger it:
     *
     * <ul>
     *   <li>the workflow's timeout, from its creation or its last retry;
     *   <li>a task's timeout, total timeout, poll timeout or response timeout;
     *   <li>the end of a SCHEDULED task's start delay or callback delay;
     *   <li>the end of a WAIT;
     *   <li>{@code workflowOffsetTimeout} from now for a task the sweep repairs ({@code
     *       repairable}), and for a sub-workflow that has not finished.
     * </ul>
     *
     * <p>A deadline that had already passed when the decide ran ({@code decidedAt}) is not counted:
     * the decide saw it and left the task as it is, so sweeping again at once would change nothing.
     *
     * <p>When the only thing outstanding is work the decide itself does (a start that did not
     * complete, a workflow whose tasks are all terminal or containers), the workflow is retried
     * after {@link #FALLBACK_POSTPONE_SECONDS}, and less often the longer it has stayed unchanged.
     *
     * <p>With no deadline at all the workflow waits for an event, and is checked after {@code
     * maxPostpone}.
     *
     * @param workflowModel the workflow as the decide left it
     * @param workflowOffsetTimeout how often a repairable task is checked
     * @param maxPostpone the longest the workflow goes unchecked; {@code workflowOffsetTimeout}
     *     when zero or negative
     * @param decidedAt when the decide that produced this state started
     * @param repairable the tasks the sweep puts back on their queue when their message is missing
     */
    public static Duration computePostpone(
            WorkflowModel workflowModel,
            Duration workflowOffsetTimeout,
            Duration maxPostpone,
            long decidedAt,
            Predicate<TaskModel> repairable) {
        long now = System.currentTimeMillis();
        long maxSeconds =
                maxPostpone.getSeconds() > 0
                        ? maxPostpone.getSeconds()
                        : workflowOffsetTimeout.getSeconds();

        // A retry of work the decide does itself: soon after a change, less often while stuck.
        long unchangedSeconds = Math.max(0, (decidedAt - lastChange(workflowModel)) / 1000);
        long retrySeconds =
                Math.min(Math.max(FALLBACK_POSTPONE_SECONDS, unchangedSeconds), maxSeconds);
        long retryAt = now + 1000L * retrySeconds;

        long earliest = Long.MAX_VALUE;
        // Nothing but terminal tasks and containers: only another decide moves the workflow on.
        if (workflowModel.getTasks().stream()
                .allMatch(
                        t ->
                                t.getStatus().isTerminal()
                                        || (t.getTaskType() != null
                                                && DECIDE_ONLY_TYPES.contains(t.getTaskType())))) {
            earliest = retryAt;
        }
        earliest = earlier(earliest, workflowDeadline(workflowModel), decidedAt);
        for (TaskModel task : workflowModel.getTasks()) {
            TaskModel.Status status = task.getStatus();
            if (status.isTerminal()) {
                continue;
            }
            String type = task.getTaskType();
            if (type != null
                    && STARTED_BY_DECIDE_TYPES.contains(type)
                    && (status == TaskModel.Status.SCHEDULED
                            || (TASK_TYPE_SUB_WORKFLOW.equals(type)
                                    && StringUtils.isBlank(task.getSubWorkflowId())))) {
                // the decide could not start it
                earliest = Math.min(earliest, retryAt);
            }
            if (TASK_TYPE_SUB_WORKFLOW.equals(type)) {
                // the sweep is what notices a child that finished without telling its parent
                earliest = Math.min(earliest, now + workflowOffsetTimeout.toMillis());
            }
            if (status == TaskModel.Status.SCHEDULED
                    && (task.getStartDelayInSeconds() > 0 || task.getCallbackAfterSeconds() > 0)) {
                // held back for a retry delay or a callback: due when the delay ends
                earliest =
                        earlier(
                                earliest,
                                task.getScheduledTime()
                                        + 1000L
                                                * (task.getStartDelayInSeconds()
                                                        + task.getCallbackAfterSeconds()),
                                decidedAt);
            }
            if (repairable.test(task)) {
                earliest = earlier(earliest, now + workflowOffsetTimeout.toMillis(), decidedAt);
            }
            TaskDef taskDef = resolveTaskDef(workflowModel, task);
            if (taskDef != null) {
                long startDelayMillis = 1000L * task.getStartDelayInSeconds();
                long callbackMillis = 1000L * task.getCallbackAfterSeconds();
                if (taskDef.getTimeoutSeconds() > 0 && task.getStartTime() > 0) {
                    earliest =
                            earlier(
                                    earliest,
                                    task.getStartTime()
                                            + startDelayMillis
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
                    earliest =
                            earlier(
                                    earliest,
                                    task.getScheduledTime()
                                            + startDelayMillis
                                            + 1000L * pollTimeoutSeconds
                                            + callbackMillis,
                                    decidedAt);
                }
                if (status == TaskModel.Status.IN_PROGRESS
                        && taskDef.getResponseTimeoutSeconds() > 0) {
                    earliest =
                            earlier(
                                    earliest,
                                    task.getUpdateTime()
                                            + 1000L * taskDef.getResponseTimeoutSeconds()
                                            + callbackMillis,
                                    decidedAt);
                }
            }
            if (status == TaskModel.Status.IN_PROGRESS && TASK_TYPE_WAIT.equals(type)) {
                if (task.getWaitTimeout() > 0) {
                    earliest = earlier(earliest, task.getWaitTimeout(), decidedAt);
                } else if (wasGivenAFiniteBoundary(task)) {
                    // a WAIT with a duration or a date but no timer: the decide sets the timer
                    earliest = Math.min(earliest, retryAt);
                }
            }
        }
        long seconds;
        if (earliest == Long.MAX_VALUE) {
            seconds = maxSeconds;
        } else if (earliest <= now) {
            // due while the decide ran
            seconds = Math.min(FALLBACK_POSTPONE_SECONDS, maxSeconds);
        } else {
            seconds = Math.min((earliest - now + 999) / 1000, maxSeconds);
        }
        log.trace("Workflow {} is next checked in {}s", workflowModel.getWorkflowId(), seconds);
        return Duration.ofSeconds(seconds);
    }

    /**
     * True for a task the sweep puts back on its queue when its message is missing: a task waiting
     * to be picked up, or one whose message is what brings it back to be evaluated.
     *
     * <ul>
     *   <li>A system task that runs in the decide is never queued.
     *   <li>An async system task is queued while SCHEDULED, and while IN_PROGRESS unless something
     *       outside completes it. A WAIT needs its message only once its timer has ended.
     *   <li>Any other task is queued while SCHEDULED, and when its wait timeout has passed.
     * </ul>
     */
    public static boolean isTaskRepairable(
            SystemTaskRegistry systemTaskRegistry, TaskModel task, long now) {
        if (systemTaskRegistry.isSystemTask(task.getTaskType())) {
            WorkflowSystemTask systemTask = systemTaskRegistry.get(task.getTaskType());
            if (!systemTask.isAsync()) {
                return false;
            }
            if (task.getStatus() == TaskModel.Status.SCHEDULED) {
                return true;
            }
            if (task.getStatus() != TaskModel.Status.IN_PROGRESS
                    || systemTask.isAsyncComplete(task)) {
                return false;
            }
            return !TASK_TYPE_WAIT.equals(task.getTaskType())
                    || (task.getWaitTimeout() > 0 && now >= task.getWaitTimeout());
        }
        return task.getStatus() == TaskModel.Status.SCHEDULED
                || (!task.getStatus().isTerminal()
                        && task.getWaitTimeout() > 0
                        && now - task.getWaitTimeout() > 1000);
    }

    /** The earlier of the two, ignoring a deadline that is unset or that the decide already saw. */
    private static long earlier(long earliest, long deadline, long decidedAt) {
        return deadline <= 0 || deadline < decidedAt ? earliest : Math.min(earliest, deadline);
    }

    /** When any task of the workflow last changed. */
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

    /** When the workflow times out, from its creation or its last retry; 0 for no timeout. */
    private static long workflowDeadline(WorkflowModel workflow) {
        WorkflowDef def = workflow.getWorkflowDefinition();
        if (def == null || def.getTimeoutSeconds() <= 0) {
            return 0;
        }
        Long createTime = workflow.getCreateTime();
        long baseline =
                workflow.getLastRetriedTime() > 0
                        ? workflow.getLastRetriedTime()
                        : (createTime != null ? createTime : 0);
        return baseline > 0 ? baseline + 1000L * def.getTimeoutSeconds() : 0;
    }

    /** The task's definition, from the task or else from the workflow definition. */
    private static TaskDef resolveTaskDef(WorkflowModel workflow, TaskModel task) {
        TaskDef taskDef = task.getTaskDefinition().orElse(null);
        if (taskDef == null && workflow.getWorkflowDefinition() != null) {
            WorkflowTask workflowTask =
                    workflow.getWorkflowDefinition().getTaskByRefName(task.getReferenceTaskName());
            taskDef = workflowTask != null ? workflowTask.getTaskDefinition() : null;
        }
        return taskDef;
    }

    /** True for a WAIT that was given a duration or a date to wait until. */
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
     * blocked on external human input and may remain in this state indefinitely, so it should be
     * removed from the decider queue rather than re-swept on every offset.
     */
    public static boolean hasInProgressHumanTask(WorkflowModel workflow) {
        return workflow.getTasks().stream()
                .anyMatch(
                        task ->
                                TaskType.TASK_TYPE_HUMAN.equals(task.getTaskType())
                                        && task.getStatus() == TaskModel.Status.IN_PROGRESS);
    }
}
