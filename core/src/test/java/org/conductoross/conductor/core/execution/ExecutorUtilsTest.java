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
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.core.execution.tasks.SystemTaskRegistry;
import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The next decide is the workflow's earliest deadline (the clocks DeciderService enforces, WAIT
 * expiry, the end of a retry delay), else maxPostpone; a task the sweep repairs or an active
 * SUB_WORKFLOW brings it back every offset.
 */
class ExecutorUtilsTest {

    private static final Duration OFFSET = Duration.ofSeconds(30);
    private static final Duration MAX = Duration.ofSeconds(86400);

    /** The system tasks as OSS runs them: which ones the system task worker polls. */
    private static final SystemTaskRegistry REGISTRY =
            new SystemTaskRegistry(
                    Set.of(
                            systemTask(TaskType.TASK_TYPE_WAIT, true, false),
                            systemTask(TaskType.TASK_TYPE_JOIN, true, false),
                            systemTask(TaskType.TASK_TYPE_HTTP, true, false),
                            systemTask(TaskType.TASK_TYPE_START_WORKFLOW, true, false),
                            systemTask(TaskType.TASK_TYPE_SUB_WORKFLOW, true, true),
                            systemTask(TaskType.TASK_TYPE_HUMAN, false, false),
                            systemTask(TaskType.TASK_TYPE_EVENT, false, false),
                            systemTask(TaskType.TASK_TYPE_DO_WHILE, false, false),
                            systemTask(TaskType.TASK_TYPE_EXCLUSIVE_JOIN, false, false),
                            systemTask(TaskType.TASK_TYPE_FORK_JOIN, false, false),
                            systemTask(TaskType.TASK_TYPE_FORK_JOIN_DYNAMIC, false, false),
                            systemTask(TaskType.TASK_TYPE_DECISION, false, false),
                            systemTask(TaskType.TASK_TYPE_SWITCH, false, false),
                            systemTask(TaskType.TASK_TYPE_SET_VARIABLE, false, false),
                            systemTask(TaskType.TASK_TYPE_INLINE, false, false)));

    private static WorkflowSystemTask systemTask(
            String type, boolean async, boolean alwaysAsyncComplete) {
        return new WorkflowSystemTask(type) {
            @Override
            public boolean isAsync() {
                return async;
            }

            @Override
            public boolean isAsyncComplete(TaskModel task) {
                return alwaysAsyncComplete || super.isAsyncComplete(task);
            }
        };
    }

    private static long postpone(WorkflowModel wf) {
        return computePostpone(wf, OFFSET, MAX).getSeconds();
    }

    private static Duration computePostpone(WorkflowModel wf, Duration offset, Duration max) {
        return computePostpone(wf, offset, max, now());
    }

    /** With the repair rule the decide passes. */
    private static Duration computePostpone(
            WorkflowModel wf, Duration offset, Duration max, long decidedAt) {
        return ExecutorUtils.computePostpone(
                wf,
                offset,
                max,
                decidedAt,
                t -> ExecutorUtils.isTaskRepairable(REGISTRY, t, now()));
    }

    private static Optional<Long> humanWait(WorkflowModel wf) {
        return ExecutorUtils.humanWaitPostpone(wf, OFFSET, MAX, now()).map(Duration::getSeconds);
    }

    private static long now() {
        return System.currentTimeMillis();
    }

    private static void assertAbout(long expected, long actual) {
        assertTrue(
                actual >= expected && actual <= expected + 1,
                "expected ~" + expected + "s, was " + actual);
    }

    // ---- builders ---------------------------------------------------------------------------

    private static WorkflowModel workflow(WorkflowDef def, TaskModel... tasks) {
        WorkflowModel wf = new WorkflowModel();
        wf.setWorkflowId("wf");
        wf.setStatus(WorkflowModel.Status.RUNNING);
        wf.setCreateTime(now());
        wf.setWorkflowDefinition(def);
        wf.setTasks(new ArrayList<>(List.of(tasks)));
        return wf;
    }

    private static WorkflowModel workflow(TaskModel... tasks) {
        return workflow(new WorkflowDef(), tasks);
    }

    private static WorkflowDef timeoutDef(long seconds) {
        WorkflowDef def = new WorkflowDef();
        def.setTimeoutSeconds(seconds);
        return def;
    }

    private static TaskModel task(String type, TaskModel.Status status) {
        TaskModel t = new TaskModel();
        t.setTaskType(type);
        t.setReferenceTaskName(type + "_ref");
        t.setStatus(status);
        return t;
    }

    private static TaskModel done(String type) {
        return task(type, TaskModel.Status.COMPLETED);
    }

    private static TaskModel withDef(
            TaskModel t, long responseTimeout, long timeout, Integer pollTimeout) {
        TaskDef def = new TaskDef("def_" + t.getReferenceTaskName());
        def.setResponseTimeoutSeconds(responseTimeout);
        def.setTimeoutSeconds(timeout);
        def.setPollTimeoutSeconds(pollTimeout);
        WorkflowTask wt = new WorkflowTask();
        wt.setTaskReferenceName(t.getReferenceTaskName());
        wt.setTaskDefinition(def);
        t.setWorkflowTask(wt);
        return t;
    }

    private static TaskModel indefiniteWait() {
        TaskModel t = task(TaskType.TASK_TYPE_WAIT, TaskModel.Status.IN_PROGRESS);
        t.setStartTime(now());
        t.setWaitTimeout(0);
        return t;
    }

    private static TaskModel finiteWait(long secondsFromNow) {
        return waitUntil(now() + secondsFromNow * 1000);
    }

    private static TaskModel waitUntil(long waitTimeout) {
        TaskModel t = task(TaskType.TASK_TYPE_WAIT, TaskModel.Status.IN_PROGRESS);
        t.setStartTime(now());
        t.setWaitTimeout(waitTimeout);
        return t;
    }

    private static TaskModel inProgress(String type) {
        TaskModel t = task(type, TaskModel.Status.IN_PROGRESS);
        t.setStartTime(now());
        t.setUpdateTime(now());
        if (TaskType.TASK_TYPE_SUB_WORKFLOW.equals(type)) {
            t.setSubWorkflowId("child-" + System.nanoTime());
        }
        return t;
    }

    /** A HUMAN task in progress since {@code startTime}, with {@code timeout} in its definition. */
    private static TaskModel human(long startTime, long timeout) {
        TaskModel t = task(TaskType.TASK_TYPE_HUMAN, TaskModel.Status.IN_PROGRESS);
        t.setStartTime(startTime);
        t.setUpdateTime(startTime);
        return timeout > 0 ? withDef(t, 0, timeout, 0) : t;
    }

    private static TaskModel scheduled(String ref, int pollTimeout, long scheduledSecondsAgo) {
        TaskModel t = task("WORKER", TaskModel.Status.SCHEDULED);
        t.setReferenceTaskName(ref);
        t.setScheduledTime(now() - scheduledSecondsAgo * 1000);
        return withDef(t, 0, 0, pollTimeout);
    }

    private static TaskModel running(
            String ref, long responseTimeout, long timeout, long updatedSecondsAgo) {
        TaskModel t = inProgress("WORKER");
        t.setReferenceTaskName(ref);
        t.setUpdateTime(now() - updatedSecondsAgo * 1000);
        return withDef(t, responseTimeout, timeout, 0);
    }

    // ---- no deadline and nothing queued: park for maxPostpone ---------------------------------

    @Test
    void indefiniteWait_parks() {
        assertEquals(MAX.getSeconds(), postpone(workflow(indefiniteWait())));
    }

    @Test
    void inProgressWorkerWithoutTimeouts_parks() {
        assertEquals(MAX.getSeconds(), postpone(workflow(withDef(inProgress("WORKER"), 0, 0, 0))));
    }

    @Test
    void twoInProgress_withoutTimeouts_park() {
        assertEquals(
                MAX.getSeconds(), postpone(workflow(running("a", 0, 0, 0), running("b", 0, 0, 0))));
    }

    @Test
    void inProgressHumanWithoutTimeout_parks() {
        assertEquals(MAX.getSeconds(), postpone(workflow(human(now(), 0))));
    }

    @Test
    @DisplayName("an async-complete EVENT in progress (message published) parks")
    void asyncCompleteEvent_parks() {
        TaskModel event = inProgress(TaskType.TASK_TYPE_EVENT);
        event.getInputData().put("asyncComplete", true);
        assertEquals(MAX.getSeconds(), postpone(workflow(event)));
    }

    // ---- queued work: the sweep re-pushes a lost message, so it runs every offset -------------

    @Test
    void scheduledWorker_isSweptEveryOffset() {
        TaskModel t = withDef(task("WORKER", TaskModel.Status.SCHEDULED), 0, 0, 0);
        t.setScheduledTime(now());
        assertEquals(OFFSET.getSeconds(), postpone(workflow(t)));
    }

    @Test
    void scheduledAsyncSystemTask_isSweptEveryOffset() {
        assertEquals(
                OFFSET.getSeconds(),
                postpone(workflow(task(TaskType.TASK_TYPE_HTTP, TaskModel.Status.SCHEDULED))));
    }

    @Test
    @DisplayName(
            "a never-polled task with task/response timeouts but no poll timeout is swept every offset")
    void neverPolledTaskWithTimeoutsButNoPollTimeout_isSweptEveryOffset() {
        TaskModel t = withDef(task("HEARTBEAT_POLL", TaskModel.Status.SCHEDULED), 120, 120, 0);
        t.setScheduledTime(now() - 39L * 86_400_000);
        assertEquals(OFFSET.getSeconds(), postpone(workflow(t)));
    }

    @Test
    @DisplayName(
            "a JOIN in progress is moved by its queue message, so a FORK is swept every offset")
    void forkWithPendingJoin_isSweptEveryOffset() {
        assertEquals(
                OFFSET.getSeconds(),
                postpone(
                        workflow(
                                done(TaskType.TASK_TYPE_FORK_JOIN),
                                finiteWait(600),
                                inProgress(TaskType.TASK_TYPE_JOIN))));
    }

    @Test
    @DisplayName(
            "an active SUB_WORKFLOW is revisited every offset: the sweep repairs a parent whose child ended")
    void activeSubWorkflow_isRevisitedEveryOffset() {
        assertEquals(
                OFFSET.getSeconds(),
                postpone(workflow(inProgress(TaskType.TASK_TYPE_SUB_WORKFLOW))));
        TaskModel sub = withDef(inProgress(TaskType.TASK_TYPE_SUB_WORKFLOW), 0, 1200, 0);
        assertEquals(OFFSET.getSeconds(), postpone(workflow(sub, indefiniteWait())));
    }

    @Test
    void isTaskRepairable_isTheSweepersRule() {
        SystemTaskRegistry r = REGISTRY;
        long now = now();
        assertTrue(
                ExecutorUtils.isTaskRepairable(r, task("WORKER", TaskModel.Status.SCHEDULED), now));
        assertFalse(
                ExecutorUtils.isTaskRepairable(r, inProgress("WORKER"), now),
                "a polled worker task is bounded by its response timeout");
        assertTrue(
                ExecutorUtils.isTaskRepairable(
                        r, task(TaskType.TASK_TYPE_HTTP, TaskModel.Status.SCHEDULED), now));
        assertTrue(
                ExecutorUtils.isTaskRepairable(r, inProgress(TaskType.TASK_TYPE_JOIN), now),
                "the system task worker moves a JOIN only when it pops its message");
        assertTrue(ExecutorUtils.isTaskRepairable(r, finiteWait(600), now));
        assertTrue(
                ExecutorUtils.isTaskRepairable(
                        r, task(TaskType.TASK_TYPE_SUB_WORKFLOW, TaskModel.Status.SCHEDULED), now));
        assertFalse(
                ExecutorUtils.isTaskRepairable(r, inProgress(TaskType.TASK_TYPE_SUB_WORKFLOW), now),
                "a started child completes its parent task itself");
        TaskModel asyncCompleteHttp = inProgress(TaskType.TASK_TYPE_HTTP);
        asyncCompleteHttp.getInputData().put("asyncComplete", true);
        assertFalse(ExecutorUtils.isTaskRepairable(r, asyncCompleteHttp, now));
        assertFalse(ExecutorUtils.isTaskRepairable(r, human(now, 0), now));
        assertFalse(
                ExecutorUtils.isTaskRepairable(
                        r, task(TaskType.TASK_TYPE_EVENT, TaskModel.Status.SCHEDULED), now),
                "a sync system task is run by the decide");
        assertFalse(ExecutorUtils.isTaskRepairable(r, done("WORKER"), now));
        assertFalse(ExecutorUtils.isTaskRepairable(r, done(TaskType.TASK_TYPE_JOIN), now));
    }

    // ---- deadlines decide() enforces, on the same clocks ---------------------------------------

    @Test
    @DisplayName(
            "response timeout runs from updateTime plus callbackAfter, as in isResponseTimedOut")
    void responseTimeout_fromUpdateTime() {
        TaskModel t = withDef(inProgress("WORKER"), 50, 0, 0);
        t.setStartTime(now() - 600_000);
        t.setUpdateTime(now() - 10_000);
        assertAbout(40, postpone(workflow(t)));
        t.setCallbackAfterSeconds(30);
        assertAbout(70, postpone(workflow(t)));
    }

    @Test
    @DisplayName("an ALERT_ONLY response timeout that passed is not checked again in a loop")
    void alertOnlyPastResponseTimeout_isNotSweptAtOnce() {
        TaskModel t = running("a", 5, 0, 20);
        t.getWorkflowTask().getTaskDefinition().setTimeoutPolicy(TaskDef.TimeoutPolicy.ALERT_ONLY);
        assertTrue(postpone(workflow(t)) >= OFFSET.getSeconds());
    }

    @Test
    @DisplayName("an async-complete task has no response deadline, as in isResponseTimedOut")
    void asyncCompleteTask_ignoresResponseTimeout() {
        TaskModel t = withDef(inProgress(TaskType.TASK_TYPE_EVENT), 50, 0, 0);
        t.getInputData().put("asyncComplete", true);
        assertEquals(MAX.getSeconds(), postpone(workflow(t)));
    }

    @Test
    @DisplayName(
            "task timeout runs from the start, not before the start delay, as in checkTaskTimeout")
    void taskTimeout_fromStartTime() {
        TaskModel t = withDef(inProgress("WORKER"), 0, 100, 0);
        t.setStartTime(now() - 40_000);
        assertAbout(60, postpone(workflow(t)));
        // polled after its delay: the delay is not added again
        t.setScheduledTime(now() - 70_000);
        t.setStartDelayInSeconds(20);
        assertAbout(60, postpone(workflow(t)));
        // started when scheduled: runs once the delay is over
        t.setScheduledTime(now() - 40_000);
        assertAbout(80, postpone(workflow(t)));
    }

    @Test
    @DisplayName("total timeout runs from firstScheduledTime, as in checkTotalTimeout")
    void totalTimeout_fromFirstScheduledTime() {
        TaskModel t = withDef(inProgress("WORKER"), 0, 0, 0);
        t.getWorkflowTask().getTaskDefinition().setTotalTimeoutSeconds(300);
        t.setFirstScheduledTime(now() - 100_000);
        assertAbout(200, postpone(workflow(t)));
        t.setFirstScheduledTime(0);
        assertEquals(MAX.getSeconds(), postpone(workflow(t)), "a task from before the field");
    }

    @Test
    @DisplayName("poll timeout runs from scheduledTime, SCHEDULED only")
    void pollTimeout_fromScheduledTime() {
        TaskModel t = withDef(task("WORKER", TaskModel.Status.SCHEDULED), 0, 0, 40);
        t.setScheduledTime(now() - 30_000);
        assertAbout(10, postpone(workflow(t)));
    }

    @Test
    @DisplayName("poll timeout of a task a worker put back runs from its callback")
    void pollTimeout_fromAWorkersCallback() {
        TaskModel t = withDef(task("WORKER", TaskModel.Status.SCHEDULED), 0, 0, 20);
        t.setScheduledTime(now() - 300_000);
        t.setStartTime(now() - 290_000);
        t.setUpdateTime(now() - 10_000);
        t.setCallbackAfterSeconds(5);
        assertAbout(15, postpone(workflow(t)));
    }

    @Test
    @DisplayName("a SCHEDULED task has no response deadline: decide() only checks it IN_PROGRESS")
    void scheduledTask_ignoresResponseTimeout() {
        TaskModel t = withDef(task("WORKER", TaskModel.Status.SCHEDULED), 12, 0, 0);
        t.setScheduledTime(now());
        assertEquals(OFFSET.getSeconds(), postpone(workflow(t)));
    }

    @Test
    @DisplayName("0 means no timeout: timeout 3600 with poll 0 is not collapsed to 0")
    void zeroTimeoutsAreIgnored() {
        assertAbout(3600, postpone(workflow(withDef(inProgress("WORKER"), 0, 3600, 0))));
    }

    @Test
    void taskDefResolvedFromTheWorkflowDefinition() {
        TaskModel t = inProgress("WORKER");
        TaskDef def = new TaskDef("worker");
        def.setTimeoutSeconds(200);
        WorkflowTask wt = new WorkflowTask();
        wt.setTaskReferenceName(t.getReferenceTaskName());
        wt.setTaskDefinition(def);
        WorkflowDef wfDef = new WorkflowDef();
        wfDef.setTasks(new ArrayList<>(List.of(wt)));
        assertAbout(200, postpone(workflow(wfDef, t)));
    }

    @Test
    void workflowTimeout_fromCreateTimeOrLastRetry() {
        WorkflowModel wf = workflow(timeoutDef(300), indefiniteWait());
        wf.setCreateTime(now() - 100_000);
        assertAbout(200, postpone(wf));
        wf.setLastRetriedTime(now() - 10_000);
        assertAbout(290, postpone(wf));
    }

    @Test
    void earliestDeadlineWins_inAnyOrder() {
        TaskModel worker = withDef(inProgress("WORKER"), 30, 0, 0);
        assertAbout(30, postpone(workflow(finiteWait(2700), worker)));
        assertAbout(30, postpone(workflow(worker, finiteWait(2700))));
    }

    @Test
    void terminalTasksContributeNothing() {
        TaskModel done = withDef(inProgress("WORKER"), 5, 0, 0);
        done.setStatus(TaskModel.Status.COMPLETED);
        assertAbout(600, postpone(workflow(done, finiteWait(600))));
    }

    @Test
    @DisplayName(
            "an ALERT_ONLY workflow timeout passed before the decide parks (decide only logs it)")
    void passedAlertOnlyWorkflowTimeout_parks() {
        WorkflowDef def = timeoutDef(60);
        def.setTimeoutPolicy(WorkflowDef.TimeoutPolicy.ALERT_ONLY);
        WorkflowModel wf = workflow(def, indefiniteWait());
        wf.setCreateTime(now() - 3_600_000);
        assertEquals(MAX.getSeconds(), postpone(wf));
    }

    @Test
    @DisplayName("an ALERT_ONLY task timeout passed before the decide parks")
    void passedAlertOnlyTaskTimeout_parks() {
        TaskModel t = withDef(inProgress("WORKER"), 0, 60, 0);
        t.getWorkflowTask().getTaskDefinition().setTimeoutPolicy(TaskDef.TimeoutPolicy.ALERT_ONLY);
        t.setStartTime(now() - 3_600_000);
        assertEquals(MAX.getSeconds(), postpone(workflow(t)));
    }

    @Test
    @DisplayName("a deadline that passed during the decide is checked again in an offset")
    void deadlinePassedDuringTheDecide_isDueSoon() {
        TaskModel t = withDef(inProgress("WORKER"), 0, 10, 0);
        t.setStartTime(now() - 10_500);
        assertEquals(
                OFFSET.getSeconds(),
                computePostpone(workflow(t), OFFSET, MAX, now() - 1_000).getSeconds());
    }

    @Test
    void workflowTimeoutPassedDuringTheDecide_isDueSoon() {
        WorkflowModel wf = workflow(timeoutDef(60), indefiniteWait());
        wf.setCreateTime(now() - 60_500);
        assertEquals(
                OFFSET.getSeconds(), computePostpone(wf, OFFSET, MAX, now() - 2_000).getSeconds());
    }

    @Test
    void deadlineBeyondMaxPostpone_isCapped() {
        assertEquals(MAX.getSeconds(), postpone(workflow(finiteWait(48 * 3600))));
    }

    @Test
    @DisplayName("maxPostpone <= 0 falls back to the offset as the cap")
    void disabledMaxPostpone_capsAtTheOffset() {
        assertEquals(
                OFFSET.getSeconds(),
                computePostpone(workflow(indefiniteWait()), OFFSET, Duration.ZERO).getSeconds());
    }

    @Test
    @DisplayName("a SCHEDULED task held for a retry delay wakes when the delay ends")
    void delayedScheduledTask_wakesWhenItsDelayEnds() {
        TaskModel t = task(TaskType.TASK_TYPE_INLINE, TaskModel.Status.SCHEDULED);
        t.setScheduledTime(now());
        t.setCallbackAfterSeconds(45);
        assertAbout(45, postpone(workflow(t)));
        // a retry delay is set as both the start delay and the callback: counted once
        t.setStartDelayInSeconds(45);
        assertAbout(45, postpone(workflow(t)));
    }

    // ---- several pending tasks: the earliest wins ---------------------------------------------

    @Test
    void scheduledAndInProgress_offsetSooner() {
        assertEquals(
                OFFSET.getSeconds(),
                postpone(workflow(scheduled("a", 1200, 0), running("b", 600, 0, 0))));
    }

    @Test
    void scheduledAndInProgress_pollTimeoutSooner() {
        assertAbout(20, postpone(workflow(scheduled("a", 20, 0), running("b", 600, 0, 0))));
    }

    @Test
    void scheduledAndInProgress_responseTimeoutSooner() {
        assertAbout(10, postpone(workflow(scheduled("a", 1200, 0), running("b", 600, 0, 590))));
    }

    @Test
    void twoInProgress_soonerResponseTimeoutWins() {
        assertAbout(120, postpone(workflow(running("a", 600, 0, 0), running("b", 120, 0, 0))));
    }

    @Test
    void twoInProgress_elapsedTimeCounts() {
        assertAbout(100, postpone(workflow(running("a", 600, 0, 500), running("b", 120, 0, 0))));
    }

    @Test
    void inProgressWithoutResponseTimeout_otherDecides() {
        assertAbout(600, postpone(workflow(running("a", 0, 0, 0), running("b", 600, 0, 0))));
    }

    @Test
    void inProgress_taskTimeoutSoonerThanResponseTimeout() {
        assertAbout(300, postpone(workflow(running("a", 600, 300, 0))));
    }

    @Test
    void inProgress_workflowTimeoutSooner() {
        assertAbout(
                100,
                postpone(
                        workflow(
                                timeoutDef(100),
                                running("a", 600, 0, 0),
                                running("b", 900, 0, 0))));
    }

    @Test
    void inProgress_waitSooner() {
        assertAbout(60, postpone(workflow(running("a", 600, 0, 0), finiteWait(60))));
    }

    @Test
    void inProgress_beyondMaxPostpone_capped() {
        assertEquals(
                3600,
                computePostpone(
                                workflow(running("a", 7200, 0, 0), running("b", 5000, 0, 0)),
                                OFFSET,
                                Duration.ofSeconds(3600))
                        .getSeconds());
    }

    // ---- WAIT ---------------------------------------------------------------------------------

    @Test
    @DisplayName("a WAIT wakes at its timer, not at the offset")
    void finiteWait_wakesAtItsTimer() {
        assertAbout(5, postpone(workflow(finiteWait(5))));
        assertAbout(120, postpone(workflow(finiteWait(120))));
    }

    @Test
    @DisplayName("a WAIT with part of a second left is checked once it has ended, not before")
    void finiteWait_subSecondRemainder_roundsUp() {
        assertEquals(1, postpone(workflow(waitUntil(now() + 400))));
    }

    @Test
    @DisplayName("an hour-long WAIT with a 5s task timeout wakes at the timeout")
    void longWaitWithShortTaskTimeout_wakesAtTheTimeout() {
        assertAbout(5, postpone(workflow(withDef(finiteWait(3600), 0, 5, 0))));
    }

    @Test
    @DisplayName("a workflow timeout during a long WAIT wakes at the workflow timeout")
    void workflowTimeoutDuringALongWait_wakesAtTheWorkflowTimeout() {
        WorkflowModel wf = workflow(timeoutDef(10), finiteWait(3600));
        assertAbout(10, postpone(wf));
    }

    @Test
    @DisplayName(
            "a WAIT due in the decide's own millisecond is still pending (Wait completes only after it)")
    void waitDueInTheDecidesOwnMillisecond_isNotDropped() {
        TaskModel t = finiteWait(0);
        assertEquals(
                OFFSET.getSeconds(),
                computePostpone(workflow(t), OFFSET, MAX, t.getWaitTimeout()).getSeconds());
    }

    @Test
    @DisplayName(
            "a WAIT past its timer still in progress is checked every offset until its queue completes it")
    void waitPastItsTimer_isSweptEveryOffset() {
        TaskModel w = task(TaskType.TASK_TYPE_WAIT, TaskModel.Status.IN_PROGRESS);
        w.setStartTime(now() - 90L * 86_400_000);
        w.setUpdateTime(now() - 90L * 86_400_000);
        w.setWaitTimeout(now() - 60L * 86_400_000);
        assertEquals(OFFSET.getSeconds(), postpone(workflow(w)));
    }

    @Test
    @DisplayName("a WAIT with a duration but no waitTimeout lost its timer write: retried soon")
    void waitThatLostItsTimer_isDueSoon() {
        TaskModel w = indefiniteWait();
        w.setInputData(new HashMap<>(Map.of("duration", "1 s")));
        assertEquals(OFFSET.getSeconds(), postpone(workflow(w)));
    }

    @Test
    @DisplayName("a WAIT that lost its timer, nothing changed for a day: stuck, parks")
    void waitThatLostItsTimer_stuck_parks() {
        TaskModel w = task(TaskType.TASK_TYPE_WAIT, TaskModel.Status.IN_PROGRESS);
        w.setStartTime(now() - 86_400_000);
        w.setUpdateTime(now() - 86_400_000);
        w.setInputData(new HashMap<>(Map.of("duration", "1 s")));
        assertEquals(MAX.getSeconds(), postpone(workflow(w)));
    }

    // ---- containers: only a decide advances them ------------------------------------------------

    @Test
    void exclusiveJoinWithBranchDone_isDueSoon() {
        TaskModel join = inProgress(TaskType.TASK_TYPE_EXCLUSIVE_JOIN);
        assertEquals(
                OFFSET.getSeconds(),
                postpone(
                        workflow(
                                done(TaskType.TASK_TYPE_DECISION),
                                done(TaskType.TASK_TYPE_SIMPLE),
                                join)));
    }

    @Test
    void doWhileWithIterationDone_isDueSoon() {
        assertEquals(
                OFFSET.getSeconds(),
                postpone(
                        workflow(
                                inProgress(TaskType.TASK_TYPE_DO_WHILE),
                                done(TaskType.TASK_TYPE_SIMPLE))));
    }

    @Test
    @DisplayName("DO_WHILE around a WAIT parked indefinitely parks too")
    void doWhileAroundAParkedLeaf_parks() {
        assertEquals(
                MAX.getSeconds(),
                postpone(workflow(inProgress(TaskType.TASK_TYPE_DO_WHILE), indefiniteWait())));
    }

    @Test
    @DisplayName("a container pending 5 minutes after the last change is retried in ~5 minutes")
    void containerOnly_backsOffWithTimeUnchanged() {
        TaskModel branch = done(TaskType.TASK_TYPE_SIMPLE);
        branch.setEndTime(now() - 300_000);
        TaskModel loop = task(TaskType.TASK_TYPE_DO_WHILE, TaskModel.Status.IN_PROGRESS);
        loop.setStartTime(now() - 600_000);
        long p = postpone(workflow(branch, loop));
        assertTrue(p >= 299 && p <= 301, "expected ~300s, was " + p);
    }

    @Test
    void containerOnly_stuck_parks() {
        TaskModel branch = done(TaskType.TASK_TYPE_SIMPLE);
        branch.setEndTime(now() - 86_400_000);
        TaskModel loop = task(TaskType.TASK_TYPE_DO_WHILE, TaskModel.Status.IN_PROGRESS);
        loop.setStartTime(now() - 86_400_000);
        loop.setUpdateTime(now() - 86_400_000);
        assertEquals(MAX.getSeconds(), postpone(workflow(branch, loop)));
    }

    @Test
    @DisplayName("a stuck container backing off still wakes at a workflow timeout due in 5 min")
    void stuckContainer_workflowTimeoutStillWins() {
        TaskModel branch = done(TaskType.TASK_TYPE_SIMPLE);
        branch.setEndTime(now() - 2 * 86_400_000L);
        TaskModel loop = task(TaskType.TASK_TYPE_DO_WHILE, TaskModel.Status.IN_PROGRESS);
        loop.setStartTime(now() - 2 * 86_400_000L);
        assertAbout(300, postpone(workflow(timeoutDef(300), branch, loop)));
    }

    @Test
    @DisplayName("running, every task terminal, a task just finished: retried soon")
    void allTasksTerminal_justChanged_isDueSoon() {
        TaskModel done = done(TaskType.TASK_TYPE_SIMPLE);
        done.setEndTime(now());
        assertEquals(OFFSET.getSeconds(), postpone(workflow(done)));
    }

    @Test
    void allTasksTerminal_stuck_parks() {
        TaskModel done = done(TaskType.TASK_TYPE_SIMPLE);
        done.setEndTime(now() - 86_400_000);
        assertEquals(MAX.getSeconds(), postpone(workflow(done)));
    }

    @Test
    void allTasksTerminal_stuck_workflowTimeoutStillWins() {
        TaskModel done = done(TaskType.TASK_TYPE_SIMPLE);
        done.setEndTime(now() - 2 * 86_400_000L);
        assertAbout(300, postpone(workflow(timeoutDef(300), done)));
    }

    @Test
    void lostWaitTimer_workflowTimeoutStillWins() {
        TaskModel w = task(TaskType.TASK_TYPE_WAIT, TaskModel.Status.IN_PROGRESS);
        w.setStartTime(now() - 2 * 86_400_000L);
        w.setUpdateTime(now() - 2 * 86_400_000L);
        w.setInputData(new HashMap<>(Map.of("duration", "1 s")));
        assertAbout(300, postpone(workflow(timeoutDef(300), w)));
    }

    // ---- started by the decide: SCHEDULED after it means the start failed ----------------------

    @Test
    @DisplayName("an EVENT still SCHEDULED after a decide: retried soon")
    void eventStartFailed_isDueSoon() {
        TaskModel t = task(TaskType.TASK_TYPE_EVENT, TaskModel.Status.SCHEDULED);
        t.setScheduledTime(now());
        assertEquals(OFFSET.getSeconds(), postpone(workflow(t)));
    }

    @Test
    @DisplayName(
            "a start that keeps failing with nothing changed for a day: parks instead of hammering")
    void startStillFailing_parks() {
        TaskModel t = task(TaskType.TASK_TYPE_EVENT, TaskModel.Status.SCHEDULED);
        t.setScheduledTime(now() - 2 * 86_400_000L);
        assertEquals(MAX.getSeconds(), postpone(workflow(t)));
    }

    @Test
    @DisplayName("a failed start backing off still wakes at a sibling's sooner response timeout")
    void failedStart_siblingDeadlineStillWins() {
        TaskModel event = task(TaskType.TASK_TYPE_EVENT, TaskModel.Status.SCHEDULED);
        event.setScheduledTime(now() - 2 * 86_400_000L);
        TaskModel worker = withDef(inProgress("WORKER"), 600, 0, 0);
        worker.setStartTime(now() - 500_000);
        worker.setUpdateTime(now() - 500_000);
        assertAbout(100, postpone(workflow(event, worker)));
    }

    @Test
    @DisplayName("a SUB_WORKFLOW with no child yet, or SCHEDULED, is retried soon")
    void subWorkflowNotStarted_isDueSoon() {
        TaskModel scheduled = task(TaskType.TASK_TYPE_SUB_WORKFLOW, TaskModel.Status.SCHEDULED);
        scheduled.setScheduledTime(now());
        assertEquals(OFFSET.getSeconds(), postpone(workflow(scheduled)));
        TaskModel noChild = task(TaskType.TASK_TYPE_SUB_WORKFLOW, TaskModel.Status.IN_PROGRESS);
        noChild.setStartTime(now());
        assertEquals(OFFSET.getSeconds(), postpone(workflow(noChild)));
    }

    @Test
    void nullTaskType_doesNotThrow() {
        TaskModel t = withDef(task(null, TaskModel.Status.SCHEDULED), 0, 0, 15);
        t.setScheduledTime(now());
        assertAbout(15, postpone(workflow(t)));
    }

    // ---- a workflow waiting on a HUMAN task: back at its deadline, else out of the queue ------

    @Test
    @DisplayName("a HUMAN wait with no timeout anywhere has no deadline: it leaves the queue")
    void humanWithoutTimeouts_hasNoDeadline() {
        assertEquals(Optional.empty(), humanWait(workflow(human(now(), 0))));
    }

    @Test
    @DisplayName("a HUMAN task's own timeout brings the workflow back")
    void humanTaskTimeout_isTheDeadline() {
        assertAbout(5, humanWait(workflow(human(now(), 5))).orElseThrow());
        assertAbout(20, humanWait(workflow(human(now() - 40_000, 60))).orElseThrow());
    }

    @Test
    @DisplayName("the workflow timeout brings a workflow blocked on HUMAN back")
    void workflowTimeoutWhileBlockedOnHuman_isTheDeadline() {
        WorkflowModel wf = workflow(timeoutDef(60), human(now(), 0));
        wf.setCreateTime(now() - 50_000);
        assertAbout(10, humanWait(wf).orElseThrow());
        wf.setLastRetriedTime(now() - 5_000);
        assertAbout(55, humanWait(wf).orElseThrow());
    }

    @Test
    @DisplayName("the earliest of the HUMAN and workflow timeouts wins")
    void humanWait_earliestTimeoutWins() {
        WorkflowModel wf = workflow(timeoutDef(600), human(now(), 300), human(now(), 5));
        assertAbout(5, humanWait(wf).orElseThrow());
    }

    @Test
    @DisplayName("a JOIN beside the HUMAN task does not bring it back on a cadence")
    void humanInAFork_noCadence() {
        assertEquals(
                Optional.empty(),
                humanWait(
                        workflow(
                                done(TaskType.TASK_TYPE_FORK_JOIN),
                                human(now(), 0),
                                inProgress(TaskType.TASK_TYPE_JOIN))));
    }

    @Test
    @DisplayName("a sibling task's deadline brings a workflow blocked on HUMAN back")
    void humanWithASiblingDeadline_isTheDeadline() {
        assertAbout(
                120, humanWait(workflow(human(now(), 0), running("b", 120, 0, 0))).orElseThrow());
    }

    @Test
    void humanWaitDeadline_isCapped() {
        assertEquals(
                MAX.getSeconds(),
                humanWait(workflow(human(now(), 3 * 86400))).orElseThrow().longValue());
    }

    @Test
    void humanThatEnded_hasNoDeadline() {
        TaskModel answered = human(now(), 5);
        answered.setStatus(TaskModel.Status.COMPLETED);
        assertEquals(Optional.empty(), humanWait(workflow(answered)));
    }

    @Test
    void hasInProgressHumanTask() {
        assertTrue(
                ExecutorUtils.hasInProgressHumanTask(
                        workflow(done(TaskType.TASK_TYPE_SIMPLE), human(now(), 0))));
        assertFalse(ExecutorUtils.hasInProgressHumanTask(workflow(inProgress("WORKER"))));
        assertFalse(ExecutorUtils.hasInProgressHumanTask(workflow(done(TaskType.TASK_TYPE_HUMAN))));
    }
}
