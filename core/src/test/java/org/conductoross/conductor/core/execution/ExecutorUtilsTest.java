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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.core.execution.tasks.SystemTaskRegistry;
import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.conductoross.conductor.core.execution.ExecutorUtils.FALLBACK_POSTPONE_SECONDS;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A workflow is next checked at its earliest deadline: the timeouts the decide enforces, the end of
 * a WAIT, and the regular check of a task that waits on a queue message. With no deadline it is
 * checked after the longest postpone. The shape of the workflow (FORK, DO_WHILE) does not shorten
 * that on its own.
 */
public class ExecutorUtilsTest {

    private static final Duration OFFSET = Duration.ofSeconds(30);
    private static final Duration MAX = Duration.ofSeconds(86400);
    private static final String WORKER = "WORKER";
    private static final long DAY = 86_400_000L;

    private static final SystemTaskRegistry REGISTRY = registry();

    // ---- no deadline: checked after the longest postpone ------------------------------------

    @Test
    public void indefiniteWait_parks() {
        assertEquals(MAX.getSeconds(), postpone(workflow(indefiniteWait())));
    }

    @Test
    public void inProgressHuman_parks() {
        assertEquals(MAX.getSeconds(), postpone(workflow(inProgress(TaskType.TASK_TYPE_HUMAN))));
    }

    @Test
    public void scheduledHuman_parks() {
        assertEquals(
                MAX.getSeconds(),
                postpone(workflow(task(TaskType.TASK_TYPE_HUMAN, TaskModel.Status.SCHEDULED))));
    }

    @Test
    public void asyncCompleteEventWithoutTimeout_parks() {
        TaskModel event = inProgress(TaskType.TASK_TYPE_EVENT);
        event.getInputData().put("asyncComplete", true);
        assertEquals(MAX.getSeconds(), postpone(workflow(event)));
    }

    @Test
    public void inProgressEvent_parks() {
        // the message is published: not a start that failed
        assertEquals(MAX.getSeconds(), postpone(workflow(inProgress(TaskType.TASK_TYPE_EVENT))));
    }

    @Test
    public void inProgressWorkerWithoutTimeouts_parks() {
        assertEquals(MAX.getSeconds(), postpone(workflow(withDef(inProgress(WORKER), 0, 0, 0))));
    }

    @Test
    public void twoInProgress_withoutTimeouts_park() {
        assertEquals(
                MAX.getSeconds(), postpone(workflow(running("a", 0, 0, 0), running("b", 0, 0, 0))));
    }

    @Test
    public void containersAroundParkedLeaves_park() {
        // DO_WHILE and FORK around an indefinite WAIT and a task a worker holds
        assertEquals(
                MAX.getSeconds(),
                postpone(
                        workflow(
                                forkDef(),
                                inProgress(TaskType.TASK_TYPE_DO_WHILE),
                                done(TaskType.TASK_TYPE_FORK_JOIN),
                                done(TaskType.TASK_TYPE_SET_VARIABLE),
                                indefiniteWait(),
                                inProgress(WORKER))));
    }

    // ---- tasks that wait on a queue message: checked every offset ----------------------------

    @Test
    public void scheduledWorker_isSweptEveryOffset() {
        TaskModel task = withDef(task(WORKER, TaskModel.Status.SCHEDULED), 0, 0, 0);
        task.setScheduledTime(now());
        assertEquals(OFFSET.getSeconds(), postpone(workflow(task)));
    }

    @Test
    public void asyncSystemTask_isSweptEveryOffset() {
        assertEquals(
                OFFSET.getSeconds(),
                postpone(workflow(task(TaskType.TASK_TYPE_HTTP, TaskModel.Status.SCHEDULED))));
        // its message is also what brings it back while it runs
        assertEquals(OFFSET.getSeconds(), postpone(workflow(inProgress(TaskType.TASK_TYPE_HTTP))));
    }

    @Test
    public void neverPolledTaskWithTimeoutsButNoPollTimeout_isSweptEveryOffset() {
        TaskModel task = withDef(task(WORKER, TaskModel.Status.SCHEDULED), 120, 120, 0);
        task.setScheduledTime(now() - 39 * DAY);
        assertEquals(OFFSET.getSeconds(), postpone(workflow(task)));
    }

    @Test
    public void passedRetryDelay_neverPolled_isSweptEveryOffset() {
        TaskModel task = task(WORKER, TaskModel.Status.SCHEDULED);
        task.setScheduledTime(now() - 3_600_000);
        task.setCallbackAfterSeconds(60);
        assertEquals(OFFSET.getSeconds(), postpone(workflow(task)));
    }

    @Test
    public void pendingJoin_isSweptEveryOffset() {
        // a JOIN is evaluated from its queue message, whatever else is pending beside it
        TaskModel join = inProgress(TaskType.TASK_TYPE_JOIN);
        assertEquals(OFFSET.getSeconds(), postpone(workflow(forkDef(), finiteWait(600), join)));
        assertEquals(OFFSET.getSeconds(), postpone(workflow(forkDef(), indefiniteWait(), join)));
        assertEquals(
                OFFSET.getSeconds(),
                postpone(
                        workflow(
                                forkDef(),
                                running("a", 600, 0, 0),
                                running("b", 120, 0, 0),
                                join)));
        assertEquals(
                OFFSET.getSeconds(),
                postpone(
                        workflow(
                                forkDef(),
                                done(TaskType.TASK_TYPE_FORK_JOIN),
                                done(TaskType.TASK_TYPE_SIMPLE),
                                done(TaskType.TASK_TYPE_SUB_WORKFLOW),
                                join)));
    }

    @Test
    public void pendingJoin_stuck_isStillSweptEveryOffset() {
        TaskModel branch = task(TaskType.TASK_TYPE_SIMPLE, TaskModel.Status.COMPLETED);
        branch.setEndTime(now() - DAY);
        TaskModel join = task(TaskType.TASK_TYPE_JOIN, TaskModel.Status.IN_PROGRESS);
        join.setStartTime(now() - DAY);
        join.setUpdateTime(now() - DAY);
        assertEquals(OFFSET.getSeconds(), postpone(workflow(forkDef(), branch, join)));
    }

    @Test
    public void runningSubWorkflow_isSweptEveryOffset() {
        // the sweep is what notices a child that finished without telling its parent
        assertEquals(
                OFFSET.getSeconds(),
                postpone(workflow(inProgress(TaskType.TASK_TYPE_SUB_WORKFLOW))));
        assertEquals(
                OFFSET.getSeconds(),
                postpone(
                        workflow(
                                done(TaskType.TASK_TYPE_SET_VARIABLE),
                                done(TaskType.TASK_TYPE_SWITCH),
                                inProgress(TaskType.TASK_TYPE_SUB_WORKFLOW))));
        assertEquals(
                OFFSET.getSeconds(),
                postpone(
                        workflow(
                                inProgress(TaskType.TASK_TYPE_DO_WHILE),
                                done(TaskType.TASK_TYPE_SUB_WORKFLOW),
                                done(TaskType.TASK_TYPE_INLINE),
                                inProgress(TaskType.TASK_TYPE_SUB_WORKFLOW))));
        assertEquals(
                OFFSET.getSeconds(),
                postpone(
                        workflow(
                                done(TaskType.TASK_TYPE_FORK_JOIN),
                                inProgress(TaskType.TASK_TYPE_SUB_WORKFLOW),
                                finiteWait(3600))));
    }

    // ---- deadlines the decide enforces, on the same clocks -----------------------------------

    @Test
    public void finiteWait_wakesAtItsTimer() {
        assertAbout(120, postpone(workflow(finiteWait(120))));
    }

    @Test
    public void waitWithLessThanASecondLeft_isCheckedAfterItEnds() {
        TaskModel wait = finiteWait(0);
        wait.setWaitTimeout(now() + 400);
        assertEquals(1, postpone(workflow(wait)));
    }

    @Test
    public void waitDueInTheDecidesOwnMillisecond_isNotDropped() {
        // a WAIT completes only when now is past its timer, so one equal to decidedAt is pending
        TaskModel wait = finiteWait(0);
        assertEquals(
                FALLBACK_POSTPONE_SECONDS, postpone(workflow(wait), MAX, wait.getWaitTimeout()));
    }

    @Test
    public void waitWhoseTimerHasEnded_isSweptEveryOffset() {
        // its message completes it; the sweep puts the message back when it is missing
        TaskModel wait = task(TaskType.TASK_TYPE_WAIT, TaskModel.Status.IN_PROGRESS);
        wait.setStartTime(now() - 90 * DAY);
        wait.setUpdateTime(now() - 90 * DAY);
        wait.setWaitTimeout(now() - 60 * DAY);
        assertEquals(OFFSET.getSeconds(), postpone(workflow(wait)));
    }

    @Test
    public void forkWithFiniteWait_wakesAtItsTimer() {
        // the FORK does not set the pace
        assertAbout(
                600,
                postpone(
                        workflow(
                                forkDef(),
                                done(TaskType.TASK_TYPE_FORK_JOIN),
                                finiteWait(600),
                                indefiniteWait())));
    }

    @Test
    public void responseTimeout_fromUpdateTime() {
        // from updateTime plus callbackAfterSeconds, as the decide measures it
        TaskModel task = withDef(inProgress(WORKER), 50, 0, 0);
        task.setStartTime(now() - 600_000);
        task.setUpdateTime(now() - 10_000);
        assertAbout(40, postpone(workflow(task)));
        task.setCallbackAfterSeconds(30);
        assertAbout(70, postpone(workflow(task)));
    }

    @Test
    public void taskTimeout_fromStartTime() {
        // from startTime plus startDelay, as the decide measures it
        TaskModel task = withDef(inProgress(WORKER), 0, 100, 0);
        task.setStartTime(now() - 40_000);
        assertAbout(60, postpone(workflow(task)));
        task.setStartDelayInSeconds(20);
        assertAbout(80, postpone(workflow(task)));
    }

    @Test
    public void totalTimeout_fromTheFirstAttempt() {
        TaskModel task = withDef(inProgress(WORKER), 0, 0, 0);
        task.getTaskDefinition().orElseThrow().setTotalTimeoutSeconds(1000);
        task.setFirstScheduledTime(now() - 400_000);
        assertAbout(600, postpone(workflow(task)));
    }

    @Test
    public void pollTimeout_fromScheduledTime() {
        TaskModel task = withDef(task(WORKER, TaskModel.Status.SCHEDULED), 0, 0, 40);
        task.setScheduledTime(now() - 30_000);
        assertAbout(10, postpone(workflow(task)));
    }

    @Test
    public void scheduledTask_ignoresResponseTimeout() {
        // the decide checks the response timeout only while the task is IN_PROGRESS
        TaskModel task = withDef(task(WORKER, TaskModel.Status.SCHEDULED), 12, 0, 0);
        task.setScheduledTime(now());
        assertEquals(OFFSET.getSeconds(), postpone(workflow(task)));
    }

    @Test
    public void zeroTimeoutsAreIgnored() {
        // 0 is no timeout: a timeout of 3600 with a poll timeout of 0 is 3600
        assertAbout(3600, postpone(workflow(withDef(inProgress(WORKER), 0, 3600, 0))));
    }

    @Test
    public void taskDefResolvedFromTheWorkflowDefinition() {
        TaskModel task = inProgress(WORKER);
        TaskDef def = new TaskDef("worker");
        def.setTimeoutSeconds(200);
        WorkflowTask workflowTask = new WorkflowTask();
        workflowTask.setTaskReferenceName(task.getReferenceTaskName());
        workflowTask.setTaskDefinition(def);
        WorkflowDef workflowDef = new WorkflowDef();
        workflowDef.setTasks(new ArrayList<>(List.of(workflowTask)));
        assertAbout(200, postpone(workflow(workflowDef, task)));
    }

    @Test
    public void workflowTimeout_fromCreateTimeOrLastRetry() {
        WorkflowModel workflow = workflow(timeoutDef(300), indefiniteWait());
        workflow.setCreateTime(now() - 100_000);
        assertAbout(200, postpone(workflow));
        workflow.setLastRetriedTime(now() - 10_000);
        assertAbout(290, postpone(workflow));
    }

    @Test
    public void subWorkflowWithTimeout_wakesAtIt() {
        TaskModel sub = withDef(inProgress(TaskType.TASK_TYPE_SUB_WORKFLOW), 0, 20, 0);
        assertAbout(20, postpone(workflow(sub)));
    }

    @Test
    public void joinWithTimeout_wakesAtIt() {
        TaskModel join = withDef(inProgress(TaskType.TASK_TYPE_JOIN), 0, 20, 0);
        assertAbout(20, postpone(workflow(forkDef(), indefiniteWait(), join)));
    }

    @Test
    public void delayedScheduledTask_wakesWhenItsDelayEnds() {
        TaskModel task = task(TaskType.TASK_TYPE_INLINE, TaskModel.Status.SCHEDULED);
        task.setScheduledTime(now());
        task.setCallbackAfterSeconds(45);
        assertAbout(45, postpone(workflow(task)));
        task.setStartDelayInSeconds(15);
        assertAbout(60, postpone(workflow(task)));
    }

    @Test
    public void terminalTasksContributeNothing() {
        TaskModel finished = withDef(inProgress(WORKER), 5, 0, 0);
        finished.setStatus(TaskModel.Status.COMPLETED);
        assertAbout(600, postpone(workflow(finished, finiteWait(600))));
    }

    @Test
    public void deadlineBeyondMaxPostpone_isCapped() {
        assertEquals(MAX.getSeconds(), postpone(workflow(finiteWait(48 * 3600))));
    }

    @Test
    public void disabledMaxPostpone_capsAtTheOffset() {
        assertEquals(OFFSET.getSeconds(), postpone(workflow(indefiniteWait()), Duration.ZERO));
    }

    @Test
    public void nullTaskType_doesNotThrow() {
        TaskModel task = withDef(task(null, TaskModel.Status.SCHEDULED), 0, 0, 15);
        task.setScheduledTime(now());
        assertAbout(15, postpone(workflow(task)));
    }

    // ---- deadlines that have passed ----------------------------------------------------------

    @Test
    public void passedAlertOnlyWorkflowTimeout_parks() {
        // the decide saw it and only logged it
        WorkflowDef def = timeoutDef(60);
        def.setTimeoutPolicy(WorkflowDef.TimeoutPolicy.ALERT_ONLY);
        WorkflowModel workflow = workflow(def, indefiniteWait());
        workflow.setCreateTime(now() - 3_600_000);
        assertEquals(MAX.getSeconds(), postpone(workflow));
    }

    @Test
    public void passedAlertOnlyTaskTimeout_parks() {
        TaskModel task = withDef(inProgress(WORKER), 0, 60, 0);
        task.getWorkflowTask()
                .getTaskDefinition()
                .setTimeoutPolicy(TaskDef.TimeoutPolicy.ALERT_ONLY);
        task.setStartTime(now() - 3_600_000);
        assertEquals(MAX.getSeconds(), postpone(workflow(task)));
    }

    @Test
    public void deadlinePassedDuringTheDecide_isDueNow() {
        // the decide started before the deadline, so it has not acted on it
        TaskModel task = withDef(inProgress(WORKER), 0, 10, 0);
        task.setStartTime(now() - 10_500);
        assertEquals(FALLBACK_POSTPONE_SECONDS, postpone(workflow(task), MAX, now() - 1_000));
    }

    @Test
    public void workflowTimeoutPassedDuringTheDecide_isDueNow() {
        WorkflowModel workflow = workflow(timeoutDef(60), indefiniteWait());
        workflow.setCreateTime(now() - 60_500);
        assertEquals(FALLBACK_POSTPONE_SECONDS, postpone(workflow, MAX, now() - 2_000));
    }

    // ---- several pending tasks: the earliest deadline wins -----------------------------------

    @Test
    public void earliestDeadlineWins_inAnyOrder() {
        TaskModel worker = withDef(inProgress(WORKER), 30, 0, 0);
        assertAbout(30, postpone(workflow(finiteWait(2700), worker)));
        assertAbout(30, postpone(workflow(worker, finiteWait(2700))));
    }

    @Test
    public void scheduledAndInProgress_offsetSooner() {
        assertEquals(
                OFFSET.getSeconds(),
                postpone(workflow(scheduled("a", 1200, 0), running("b", 600, 0, 0))));
    }

    @Test
    public void scheduledAndInProgress_pollTimeoutSooner() {
        assertAbout(20, postpone(workflow(scheduled("a", 20, 0), running("b", 600, 0, 0))));
    }

    @Test
    public void scheduledAndInProgress_responseTimeoutSooner() {
        assertAbout(10, postpone(workflow(scheduled("a", 1200, 0), running("b", 600, 0, 590))));
    }

    @Test
    public void twoInProgress_soonerResponseTimeoutWins() {
        assertAbout(120, postpone(workflow(running("a", 600, 0, 0), running("b", 120, 0, 0))));
    }

    @Test
    public void twoInProgress_elapsedTimeCounts() {
        // 600 - 500 = 100s left is sooner than a fresh 120s
        assertAbout(100, postpone(workflow(running("a", 600, 0, 500), running("b", 120, 0, 0))));
    }

    @Test
    public void inProgressWithoutResponseTimeout_otherDecides() {
        assertAbout(600, postpone(workflow(running("a", 0, 0, 0), running("b", 600, 0, 0))));
    }

    @Test
    public void inProgress_taskTimeoutSoonerThanResponseTimeout() {
        assertAbout(300, postpone(workflow(running("a", 600, 300, 0))));
    }

    @Test
    public void inProgress_workflowTimeoutSooner() {
        assertAbout(
                100,
                postpone(
                        workflow(
                                timeoutDef(100),
                                running("a", 600, 0, 0),
                                running("b", 900, 0, 0))));
    }

    @Test
    public void inProgress_waitSooner() {
        assertAbout(60, postpone(workflow(running("a", 600, 0, 0), finiteWait(60))));
    }

    @Test
    public void inProgress_insideAForkWithAPendingExclusiveJoin() {
        assertAbout(
                120,
                postpone(
                        workflow(
                                forkDef(),
                                running("a", 600, 0, 0),
                                running("b", 120, 0, 0),
                                inProgress(TaskType.TASK_TYPE_EXCLUSIVE_JOIN))));
    }

    @Test
    public void inProgress_beyondMaxPostpone_capped() {
        assertEquals(
                3600,
                postpone(
                        workflow(running("a", 7200, 0, 0), running("b", 5000, 0, 0)),
                        Duration.ofSeconds(3600)));
    }

    // ---- only containers pending: nothing but a decide moves the workflow on -----------------

    @Test
    public void exclusiveJoinWithBranchDone_isDueNow() {
        assertEquals(
                FALLBACK_POSTPONE_SECONDS,
                postpone(
                        workflow(
                                done(TaskType.TASK_TYPE_DECISION),
                                done(TaskType.TASK_TYPE_SIMPLE),
                                inProgress(TaskType.TASK_TYPE_EXCLUSIVE_JOIN))));
    }

    @Test
    public void doWhileWithIterationDone_isDueNow() {
        assertEquals(
                FALLBACK_POSTPONE_SECONDS,
                postpone(
                        workflow(
                                inProgress(TaskType.TASK_TYPE_DO_WHILE),
                                done(TaskType.TASK_TYPE_SIMPLE),
                                done(TaskType.TASK_TYPE_SUB_WORKFLOW))));
    }

    @Test
    public void nestedContainersOnly_isDueNow() {
        assertEquals(
                FALLBACK_POSTPONE_SECONDS,
                postpone(
                        workflow(
                                inProgress(TaskType.TASK_TYPE_DO_WHILE),
                                done(TaskType.TASK_TYPE_FORK_JOIN_DYNAMIC),
                                done(TaskType.TASK_TYPE_SUB_WORKFLOW),
                                inProgress(TaskType.TASK_TYPE_EXCLUSIVE_JOIN))));
    }

    @Test
    public void containerOnly_backsOffWithTimeUnchanged() {
        // still pending 5 minutes after the last change: retried in about 5 minutes
        TaskModel iteration = task(TaskType.TASK_TYPE_SIMPLE, TaskModel.Status.COMPLETED);
        iteration.setEndTime(now() - 300_000);
        TaskModel loop = task(TaskType.TASK_TYPE_DO_WHILE, TaskModel.Status.IN_PROGRESS);
        loop.setStartTime(now() - 600_000);
        assertAbout(300, postpone(workflow(iteration, loop)));
    }

    @Test
    public void containerMissedTwice_isRetriedSoonAgain() {
        // missed at first and again 30s later: retried in about 30s, not parked
        TaskModel iteration = task(TaskType.TASK_TYPE_SIMPLE, TaskModel.Status.COMPLETED);
        iteration.setEndTime(now() - 31_000);
        TaskModel loop = inProgress(TaskType.TASK_TYPE_DO_WHILE);
        loop.setStartTime(now() - 60_000);
        loop.setUpdateTime(now() - 60_000);
        assertAbout(31, postpone(workflow(iteration, loop)));
    }

    @Test
    public void containerOnly_stuck_parks() {
        TaskModel iteration = task(TaskType.TASK_TYPE_SIMPLE, TaskModel.Status.COMPLETED);
        iteration.setEndTime(now() - DAY);
        TaskModel loop = task(TaskType.TASK_TYPE_DO_WHILE, TaskModel.Status.IN_PROGRESS);
        loop.setStartTime(now() - DAY);
        loop.setUpdateTime(now() - DAY);
        assertEquals(MAX.getSeconds(), postpone(workflow(iteration, loop)));
    }

    @Test
    public void allTasksTerminal_justChanged_isDueNow() {
        TaskModel finished = task(TaskType.TASK_TYPE_SIMPLE, TaskModel.Status.COMPLETED);
        finished.setEndTime(now());
        assertEquals(FALLBACK_POSTPONE_SECONDS, postpone(workflow(finished)));
    }

    @Test
    public void allTasksTerminal_stuck_parks() {
        TaskModel finished = task(TaskType.TASK_TYPE_SIMPLE, TaskModel.Status.COMPLETED);
        finished.setEndTime(now() - DAY);
        assertEquals(MAX.getSeconds(), postpone(workflow(finished)));
    }

    // ---- a retry of a stuck state never hides a sooner deadline ------------------------------

    @Test
    public void stuckContainer_workflowTimeoutStillWins() {
        TaskModel iteration = task(TaskType.TASK_TYPE_SIMPLE, TaskModel.Status.COMPLETED);
        iteration.setEndTime(now() - 2 * DAY);
        TaskModel loop = task(TaskType.TASK_TYPE_DO_WHILE, TaskModel.Status.IN_PROGRESS);
        loop.setStartTime(now() - 2 * DAY);
        assertAbout(300, postpone(workflow(timeoutDef(300), iteration, loop)));
    }

    @Test
    public void stuckAllTerminal_workflowTimeoutStillWins() {
        TaskModel finished = task(TaskType.TASK_TYPE_SIMPLE, TaskModel.Status.COMPLETED);
        finished.setEndTime(now() - 2 * DAY);
        assertAbout(300, postpone(workflow(timeoutDef(300), finished)));
    }

    @Test
    public void failedStart_siblingDeadlineStillWins() {
        TaskModel event = task(TaskType.TASK_TYPE_EVENT, TaskModel.Status.SCHEDULED);
        event.setScheduledTime(now() - 2 * DAY);
        // The last change was 500s ago, so the start is retried in about 500s. The worker's 600s
        // response timeout from that same update is due in about 100s.
        TaskModel worker = withDef(inProgress(WORKER), 600, 0, 0);
        worker.setStartTime(now() - 500_000);
        worker.setUpdateTime(now() - 500_000);
        assertAbout(100, postpone(workflow(event, worker)));
    }

    @Test
    public void lostWaitTimer_workflowTimeoutStillWins() {
        TaskModel wait = task(TaskType.TASK_TYPE_WAIT, TaskModel.Status.IN_PROGRESS);
        wait.setStartTime(now() - 2 * DAY);
        wait.setUpdateTime(now() - 2 * DAY);
        wait.setInputData(new HashMap<>(Map.of("duration", "1 s")));
        assertAbout(300, postpone(workflow(timeoutDef(300), wait)));
    }

    // ---- started by the decide: still SCHEDULED means the start did not complete -------------

    @Test
    public void subWorkflowStartFailed_isDueNow() {
        TaskModel sub = task(TaskType.TASK_TYPE_SUB_WORKFLOW, TaskModel.Status.SCHEDULED);
        sub.setScheduledTime(now());
        assertEquals(FALLBACK_POSTPONE_SECONDS, postpone(workflow(sub)));
    }

    @Test
    public void subWorkflowWithoutChild_isDueNow() {
        TaskModel sub = task(TaskType.TASK_TYPE_SUB_WORKFLOW, TaskModel.Status.IN_PROGRESS);
        sub.setStartTime(now());
        sub.setUpdateTime(now());
        assertEquals(FALLBACK_POSTPONE_SECONDS, postpone(workflow(sub)));
    }

    @Test
    public void startWorkflowAndEventStartFailed_isDueNow() {
        for (String type : List.of(TaskType.TASK_TYPE_START_WORKFLOW, TaskType.TASK_TYPE_EVENT)) {
            TaskModel task = task(type, TaskModel.Status.SCHEDULED);
            task.setScheduledTime(now());
            assertEquals(type, FALLBACK_POSTPONE_SECONDS, postpone(workflow(task)));
        }
    }

    @Test
    public void startStillFailing_afterTheRetry_parks() {
        // nothing has changed for two days: checked less often
        TaskModel event = task(TaskType.TASK_TYPE_EVENT, TaskModel.Status.SCHEDULED);
        event.setScheduledTime(now() - 2 * DAY);
        assertEquals(MAX.getSeconds(), postpone(workflow(event)));
    }

    // ---- a WAIT with a duration but no timer: the write of the timer was lost ----------------

    @Test
    public void waitThatLostItsTimer_isDueNow() {
        TaskModel wait = indefiniteWait();
        wait.setInputData(new HashMap<>(Map.of("duration", "1 s")));
        assertEquals(FALLBACK_POSTPONE_SECONDS, postpone(workflow(wait)));
    }

    @Test
    public void waitThatLostItsTimer_stuck_parks() {
        TaskModel wait = task(TaskType.TASK_TYPE_WAIT, TaskModel.Status.IN_PROGRESS);
        wait.setStartTime(now() - DAY);
        wait.setUpdateTime(now() - DAY);
        wait.setInputData(new HashMap<>(Map.of("duration", "1 s")));
        assertEquals(MAX.getSeconds(), postpone(workflow(wait)));
    }

    // ---- the repair rule ---------------------------------------------------------------------

    @Test
    public void isTaskRepairable_matchesTheSweepersRule() {
        long now = now();
        assertTrue(repairable(task(WORKER, TaskModel.Status.SCHEDULED), now));
        assertFalse("a worker holds it", repairable(inProgress(WORKER), now));
        assertFalse(repairable(done(WORKER), now));

        assertTrue(repairable(task(TaskType.TASK_TYPE_HTTP, TaskModel.Status.SCHEDULED), now));
        assertTrue(
                "its message brings it back to be evaluated",
                repairable(inProgress(TaskType.TASK_TYPE_HTTP), now));
        assertTrue(repairable(inProgress(TaskType.TASK_TYPE_JOIN), now));

        assertTrue(
                repairable(task(TaskType.TASK_TYPE_SUB_WORKFLOW, TaskModel.Status.SCHEDULED), now));
        assertFalse(
                "its child completes it",
                repairable(inProgress(TaskType.TASK_TYPE_SUB_WORKFLOW), now));

        assertFalse(
                "the decide runs it",
                repairable(task(TaskType.TASK_TYPE_EVENT, TaskModel.Status.SCHEDULED), now));
        assertFalse(repairable(inProgress(TaskType.TASK_TYPE_EVENT), now));
        assertFalse(repairable(inProgress(TaskType.TASK_TYPE_HUMAN), now));
        assertFalse(repairable(inProgress(TaskType.TASK_TYPE_DO_WHILE), now));

        assertFalse(repairable(indefiniteWait(), now));
        assertFalse("its timer is still running", repairable(finiteWait(600), now));
        TaskModel overdueWait = finiteWait(0);
        overdueWait.setWaitTimeout(now - 5_000);
        assertTrue("its message completes it", repairable(overdueWait, now));
    }

    @Test
    public void hasInProgressHumanTaskTrueForInProgressHuman() {
        WorkflowModel workflow =
                workflow(
                        task(TaskType.TASK_TYPE_SIMPLE, TaskModel.Status.COMPLETED),
                        task(TaskType.TASK_TYPE_HUMAN, TaskModel.Status.IN_PROGRESS));
        assertTrue(ExecutorUtils.hasInProgressHumanTask(workflow));
    }

    @Test
    public void hasInProgressHumanTaskFalseWhenNoInProgressHuman() {
        WorkflowModel noHuman =
                workflow(task(TaskType.TASK_TYPE_SIMPLE, TaskModel.Status.IN_PROGRESS));
        assertFalse(ExecutorUtils.hasInProgressHumanTask(noHuman));

        WorkflowModel terminalHuman =
                workflow(task(TaskType.TASK_TYPE_HUMAN, TaskModel.Status.COMPLETED));
        assertFalse(ExecutorUtils.hasInProgressHumanTask(terminalHuman));
    }

    // ---- helpers ----------------------------------------------------------------------------

    private static long postpone(WorkflowModel workflow) {
        return postpone(workflow, MAX);
    }

    private static long postpone(WorkflowModel workflow, Duration max) {
        return postpone(workflow, max, now());
    }

    /** With the repair rule the decide passes. */
    private static long postpone(WorkflowModel workflow, Duration max, long decidedAt) {
        return ExecutorUtils.computePostpone(
                        workflow, OFFSET, max, decidedAt, task -> repairable(task, now()))
                .getSeconds();
    }

    private static boolean repairable(TaskModel task, long now) {
        return ExecutorUtils.isTaskRepairable(REGISTRY, task, now);
    }

    private static long now() {
        return System.currentTimeMillis();
    }

    private static void assertAbout(long expected, long actual) {
        assertTrue(
                "expected about " + expected + "s, was " + actual,
                actual >= expected - 1 && actual <= expected + 1);
    }

    private static WorkflowModel workflow(TaskModel... tasks) {
        return workflow(new WorkflowDef(), tasks);
    }

    private static WorkflowModel workflow(WorkflowDef def, TaskModel... tasks) {
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowId("workflowId");
        workflow.setStatus(WorkflowModel.Status.RUNNING);
        workflow.setCreateTime(now());
        workflow.setWorkflowDefinition(def);
        workflow.setTasks(new ArrayList<>(List.of(tasks)));
        return workflow;
    }

    /** A definition with a FORK_JOIN in it. */
    private static WorkflowDef forkDef() {
        WorkflowTask fork = new WorkflowTask();
        fork.setTaskReferenceName("fork_ref");
        fork.setType(TaskType.TASK_TYPE_FORK_JOIN);
        WorkflowDef def = new WorkflowDef();
        def.setTasks(new ArrayList<>(List.of(fork)));
        return def;
    }

    private static WorkflowDef timeoutDef(long seconds) {
        WorkflowDef def = new WorkflowDef();
        def.setTimeoutSeconds(seconds);
        return def;
    }

    private static TaskModel task(String type, TaskModel.Status status) {
        TaskModel task = new TaskModel();
        task.setTaskType(type);
        task.setReferenceTaskName(type + "_ref");
        task.setTaskId("taskId-" + type + "-" + status);
        task.setStatus(status);
        return task;
    }

    private static TaskModel done(String type) {
        return task(type, TaskModel.Status.COMPLETED);
    }

    private static TaskModel inProgress(String type) {
        TaskModel task = task(type, TaskModel.Status.IN_PROGRESS);
        task.setStartTime(now());
        task.setUpdateTime(now());
        if (TaskType.TASK_TYPE_SUB_WORKFLOW.equals(type)) {
            task.setSubWorkflowId("child"); // a started child, as the decide leaves it
        }
        return task;
    }

    private static TaskModel scheduled(String ref, int pollTimeout, long scheduledSecondsAgo) {
        TaskModel task = task(WORKER, TaskModel.Status.SCHEDULED);
        task.setReferenceTaskName(ref);
        task.setScheduledTime(now() - scheduledSecondsAgo * 1000);
        return withDef(task, 0, 0, pollTimeout);
    }

    private static TaskModel running(
            String ref, long responseTimeout, long timeout, long updatedSecondsAgo) {
        TaskModel task = inProgress(WORKER);
        task.setReferenceTaskName(ref);
        task.setUpdateTime(now() - updatedSecondsAgo * 1000);
        return withDef(task, responseTimeout, timeout, 0);
    }

    private static TaskModel withDef(
            TaskModel task, long responseTimeout, long timeout, Integer pollTimeout) {
        TaskDef def = new TaskDef("def_" + task.getReferenceTaskName());
        def.setResponseTimeoutSeconds(responseTimeout);
        def.setTimeoutSeconds(timeout);
        def.setPollTimeoutSeconds(pollTimeout);
        WorkflowTask workflowTask = new WorkflowTask();
        workflowTask.setTaskReferenceName(task.getReferenceTaskName());
        workflowTask.setTaskDefinition(def);
        task.setWorkflowTask(workflowTask);
        return task;
    }

    private static TaskModel indefiniteWait() {
        TaskModel task = task(TaskType.TASK_TYPE_WAIT, TaskModel.Status.IN_PROGRESS);
        task.setStartTime(now());
        return task;
    }

    private static TaskModel finiteWait(long secondsFromNow) {
        TaskModel task = indefiniteWait();
        task.setWaitTimeout(now() + secondsFromNow * 1000);
        return task;
    }

    /** The system tasks as the server has them: which are queued, and which something else ends. */
    private static SystemTaskRegistry registry() {
        SystemTaskRegistry registry = mock(SystemTaskRegistry.class);
        register(registry, TaskType.TASK_TYPE_HTTP, true, false);
        register(registry, TaskType.TASK_TYPE_JOIN, true, false);
        register(registry, TaskType.TASK_TYPE_WAIT, true, false);
        register(registry, TaskType.TASK_TYPE_START_WORKFLOW, true, false);
        register(registry, TaskType.TASK_TYPE_SUB_WORKFLOW, true, true);
        for (String sync :
                List.of(
                        TaskType.TASK_TYPE_HUMAN,
                        TaskType.TASK_TYPE_EVENT,
                        TaskType.TASK_TYPE_DO_WHILE,
                        TaskType.TASK_TYPE_EXCLUSIVE_JOIN,
                        TaskType.TASK_TYPE_FORK_JOIN,
                        TaskType.TASK_TYPE_FORK_JOIN_DYNAMIC,
                        TaskType.TASK_TYPE_DECISION,
                        TaskType.TASK_TYPE_SWITCH,
                        TaskType.TASK_TYPE_INLINE,
                        TaskType.TASK_TYPE_SET_VARIABLE)) {
            register(registry, sync, false, false);
        }
        return registry;
    }

    private static void register(
            SystemTaskRegistry registry, String type, boolean async, boolean asyncComplete) {
        WorkflowSystemTask systemTask = mock(WorkflowSystemTask.class);
        when(systemTask.isAsync()).thenReturn(async);
        when(systemTask.isAsyncComplete(any())).thenReturn(asyncComplete);
        when(registry.isSystemTask(type)).thenReturn(true);
        when(registry.get(type)).thenReturn(systemTask);
    }
}
