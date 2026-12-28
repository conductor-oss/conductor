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
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.Before;
import org.junit.Test;

import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.core.execution.tasks.SystemTaskRegistry;
import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask;
import com.netflix.conductor.dao.ExecutionDAO;
import com.netflix.conductor.dao.QueueDAO;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.service.ExecutionLockService;

import tools.jackson.databind.ObjectMapper;

import static com.netflix.conductor.core.utils.Utils.DECIDER_QUEUE;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class WorkflowSweeperTest {

    private static final String WORKFLOW_ID = "workflow-id";

    private Executor sweeperExecutor;
    private QueueDAO queueDAO;
    private WorkflowExecutor workflowExecutor;
    private ExecutionDAO executionDAO;
    private ConductorProperties properties;
    private SweeperProperties sweeperProperties;
    private SystemTaskRegistry systemTaskRegistry;
    private ObjectMapper objectMapper;
    private ExecutionLockService executionLockService;
    private WorkflowSweeper workflowSweeper;

    @Before
    public void setUp() {
        sweeperExecutor = mock(Executor.class);
        queueDAO = mock(QueueDAO.class);
        workflowExecutor = mock(WorkflowExecutor.class);
        executionDAO = mock(ExecutionDAO.class);
        properties = mock(ConductorProperties.class);
        sweeperProperties = mock(SweeperProperties.class);
        systemTaskRegistry = mock(SystemTaskRegistry.class);
        objectMapper = mock(ObjectMapper.class);
        executionLockService = mock(ExecutionLockService.class);

        when(properties.getWorkflowOffsetTimeout()).thenReturn(Duration.ofSeconds(30));
        when(properties.getMaxPostponeDurationSeconds()).thenReturn(Duration.ofSeconds(3600));
        when(properties.getLockLeaseTime()).thenReturn(Duration.ofSeconds(60));
        when(properties.getSweeperThreadCount()).thenReturn(0);
        when(sweeperProperties.getShutdownTimeout()).thenReturn(30_000L);

        workflowSweeper =
                new WorkflowSweeper(
                        sweeperExecutor,
                        queueDAO,
                        workflowExecutor,
                        executionDAO,
                        properties,
                        sweeperProperties,
                        systemTaskRegistry,
                        objectMapper,
                        executionLockService,
                        WorkflowDriversFixture.standardOnly());
    }

    /**
     * The sweeper took the workflow's decider message and could not get its lock: the holder may be
     * a server that was killed, which keeps the lock until its lease ends. The workflow is looked
     * at again after half the lock's lease, not when the taken message's own unack lease is found
     * to be over.
     */
    @Test
    public void sweepComesBackWhenTheLockIsHeld() {
        when(executionLockService.acquireLock(WORKFLOW_ID)).thenReturn(false);

        workflowSweeper.sweep(WORKFLOW_ID);

        verify(queueDAO).push(DECIDER_QUEUE, WORKFLOW_ID, 0, 30L);
        verify(workflowExecutor, never()).decide(anyString());
        verify(executionLockService, never()).releaseLock(WORKFLOW_ID);
    }

    @Test
    public void sweepDoesNotRepushTerminalTasks() {
        TaskModel completedTask =
                newTask("completed-task", TaskType.TASK_TYPE_SIMPLE, TaskModel.Status.COMPLETED);
        TaskModel runningWaitTask =
                newTask("wait-task", TaskType.TASK_TYPE_WAIT, TaskModel.Status.IN_PROGRESS);
        runningWaitTask.setWaitTimeout(System.currentTimeMillis() + 60_000);
        WorkflowModel workflow = newWorkflow(List.of(completedTask, runningWaitTask));

        when(executionLockService.acquireLock(WORKFLOW_ID)).thenReturn(true);
        when(workflowExecutor.getWorkflow(WORKFLOW_ID, true)).thenReturn(workflow);
        when(workflowExecutor.decide(WORKFLOW_ID)).thenReturn(workflow);
        when(systemTaskRegistry.isSystemTask(anyString())).thenReturn(false);
        when(queueDAO.containsMessage(TaskType.TASK_TYPE_WAIT, runningWaitTask.getTaskId()))
                .thenReturn(true);

        workflowSweeper.sweep(WORKFLOW_ID);

        verify(queueDAO, never()).push(TaskType.TASK_TYPE_SIMPLE, completedTask.getTaskId(), 0L);
        verify(executionLockService).releaseLock(WORKFLOW_ID);
    }

    @Test
    public void sweepDoesNotRepushNonRepairableInProgressSimpleTask() {
        TaskModel simpleInProgressTask =
                newTask("simple-task", TaskType.TASK_TYPE_SIMPLE, TaskModel.Status.IN_PROGRESS);
        WorkflowModel workflow = newWorkflow(List.of(simpleInProgressTask));

        when(executionLockService.acquireLock(WORKFLOW_ID)).thenReturn(true);
        when(workflowExecutor.getWorkflow(WORKFLOW_ID, true)).thenReturn(workflow);
        when(workflowExecutor.decide(WORKFLOW_ID)).thenReturn(workflow);
        when(systemTaskRegistry.isSystemTask(anyString())).thenReturn(false);

        workflowSweeper.sweep(WORKFLOW_ID);

        verify(queueDAO, never())
                .push(TaskType.TASK_TYPE_SIMPLE, simpleInProgressTask.getTaskId(), 0L);
        verify(executionLockService).releaseLock(WORKFLOW_ID);
    }

    @Test
    public void sweepDoesNotRequeueATaskAWorkerPolledInTheMeantime() {
        // The decide snapshot says SCHEDULED, but a worker polled the task since: its message is
        // gone and it is IN_PROGRESS. Re-queueing it would hand it to a second worker.
        TaskModel scheduledTask =
                newTask("polled-task", TaskType.TASK_TYPE_SIMPLE, TaskModel.Status.SCHEDULED);
        WorkflowModel workflow = newWorkflow(List.of(scheduledTask));
        TaskModel polled =
                newTask("polled-task", TaskType.TASK_TYPE_SIMPLE, TaskModel.Status.IN_PROGRESS);

        when(executionLockService.acquireLock(WORKFLOW_ID)).thenReturn(true);
        when(workflowExecutor.getWorkflow(WORKFLOW_ID, true)).thenReturn(workflow);
        when(workflowExecutor.decide(WORKFLOW_ID)).thenReturn(workflow);
        when(systemTaskRegistry.isSystemTask(anyString())).thenReturn(false);
        when(queueDAO.containsMessage(TaskType.TASK_TYPE_SIMPLE, "polled-task")).thenReturn(false);
        when(executionDAO.getTask("polled-task")).thenReturn(polled);

        workflowSweeper.sweep(WORKFLOW_ID);

        verify(queueDAO, never()).push(anyString(), anyString(), anyLong());
    }

    @Test
    public void sweepRepushesRepairableScheduledTaskWhenMessageMissing() {
        TaskModel scheduledTask =
                newTask("scheduled-task", TaskType.TASK_TYPE_SIMPLE, TaskModel.Status.SCHEDULED);
        scheduledTask.setCallbackAfterSeconds(7L);
        WorkflowModel workflow = newWorkflow(List.of(scheduledTask));

        when(executionLockService.acquireLock(WORKFLOW_ID)).thenReturn(true);
        when(workflowExecutor.getWorkflow(WORKFLOW_ID, true)).thenReturn(workflow);
        when(workflowExecutor.decide(WORKFLOW_ID)).thenReturn(workflow);
        when(systemTaskRegistry.isSystemTask(anyString())).thenReturn(false);
        when(queueDAO.containsMessage(TaskType.TASK_TYPE_SIMPLE, scheduledTask.getTaskId()))
                .thenReturn(false);
        when(executionDAO.getTask(scheduledTask.getTaskId())).thenReturn(scheduledTask);

        workflowSweeper.sweep(WORKFLOW_ID);

        verify(queueDAO, times(1))
                .push(
                        TaskType.TASK_TYPE_SIMPLE,
                        scheduledTask.getTaskId(),
                        scheduledTask.getCallbackAfterSeconds());
        verify(executionLockService).releaseLock(WORKFLOW_ID);
    }

    @Test
    public void sweepRepairsSubWorkflowTaskWhenSubWorkflowIsTerminal() {
        TaskModel subWorkflowTask =
                newTask(
                        "sub-workflow-task",
                        TaskType.TASK_TYPE_SUB_WORKFLOW,
                        TaskModel.Status.IN_PROGRESS);
        subWorkflowTask.setSubWorkflowId("sub-workflow-id");
        WorkflowModel workflow = newWorkflow(List.of(subWorkflowTask));

        WorkflowSystemTask workflowSystemTask = mock(WorkflowSystemTask.class);
        WorkflowModel subWorkflow = new WorkflowModel();
        subWorkflow.setStatus(WorkflowModel.Status.COMPLETED);
        subWorkflow.setOutput(Map.of("result", "ok"));
        WorkflowModel terminalWorkflow = new WorkflowModel();
        terminalWorkflow.setWorkflowId(WORKFLOW_ID);
        terminalWorkflow.setStatus(WorkflowModel.Status.COMPLETED);

        when(executionLockService.acquireLock(WORKFLOW_ID)).thenReturn(true);
        when(workflowExecutor.getWorkflow(WORKFLOW_ID, true)).thenReturn(workflow);
        when(workflowExecutor.decide(WORKFLOW_ID)).thenReturn(workflow, terminalWorkflow);
        when(systemTaskRegistry.isSystemTask(TaskType.TASK_TYPE_SUB_WORKFLOW)).thenReturn(true);
        when(systemTaskRegistry.get(TaskType.TASK_TYPE_SUB_WORKFLOW))
                .thenReturn(workflowSystemTask);
        when(workflowSystemTask.isAsync()).thenReturn(true);
        when(workflowSystemTask.isAsyncComplete(subWorkflowTask)).thenReturn(true);
        when(executionDAO.getWorkflow("sub-workflow-id", false)).thenReturn(subWorkflow);

        workflowSweeper.sweep(WORKFLOW_ID);

        verify(executionDAO).updateTask(subWorkflowTask);
        verify(workflowExecutor, times(2)).decide(WORKFLOW_ID);
        verify(queueDAO, never()).push(anyString(), anyString(), anyLong());
        verify(executionLockService).releaseLock(WORKFLOW_ID);
    }

    @Test
    public void sweepDoesNotRepushInFlightAsyncSystemTaskWhenMessagePresent() {
        // Core #1321 invariant: a running async system task keeps its queue message, so repair must
        // leave it alone. Regression guard for the duplicate execution reported in #202 / #630 —
        // before the poll-level-reserve fix the message was removed at poll and repair re-queued
        // the
        // in-flight task, running it a second time.
        TaskModel httpTask =
                newTask("http-task", TaskType.TASK_TYPE_HTTP, TaskModel.Status.IN_PROGRESS);
        WorkflowModel workflow = newWorkflow(List.of(httpTask));

        WorkflowSystemTask httpSystemTask = mock(WorkflowSystemTask.class);
        when(executionLockService.acquireLock(WORKFLOW_ID)).thenReturn(true);
        when(workflowExecutor.getWorkflow(WORKFLOW_ID, true)).thenReturn(workflow);
        when(workflowExecutor.decide(WORKFLOW_ID)).thenReturn(workflow);
        when(systemTaskRegistry.isSystemTask(TaskType.TASK_TYPE_HTTP)).thenReturn(true);
        when(systemTaskRegistry.get(TaskType.TASK_TYPE_HTTP)).thenReturn(httpSystemTask);
        when(httpSystemTask.isAsync()).thenReturn(true);
        when(httpSystemTask.isAsyncComplete(httpTask)).thenReturn(false);
        // the task is in flight and its message is still present (reserved by the executor)
        when(queueDAO.containsMessage(TaskType.TASK_TYPE_HTTP, httpTask.getTaskId()))
                .thenReturn(true);

        workflowSweeper.sweep(WORKFLOW_ID);

        // it was treated as repairable (containsMessage was queried) but, because the message is
        // present, it was NOT re-queued — no second execution.
        verify(queueDAO).containsMessage(TaskType.TASK_TYPE_HTTP, httpTask.getTaskId());
        verify(queueDAO, never()).push(anyString(), anyString(), anyLong());
        verify(executionLockService).releaseLock(WORKFLOW_ID);
    }

    @Test
    public void stopDrainsInFlightSweepWithoutInterrupting() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        WorkflowSweeper sweeper = newSweeper(executor);
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean(false);
        AtomicBoolean completed = new AtomicBoolean(false);
        executor.execute(
                () -> {
                    started.countDown();
                    try {
                        Thread.sleep(500);
                        completed.set(true);
                    } catch (InterruptedException e) {
                        interrupted.set(true);
                    }
                });
        assertTrue(started.await(5, TimeUnit.SECONDS));

        sweeper.stop();

        assertTrue(executor.isTerminated());
        assertTrue(completed.get());
        assertFalse(interrupted.get());
    }

    @Test
    public void stopWithCallbackDrainsOffCallerThread() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        WorkflowSweeper sweeper = newSweeper(executor);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch releaseSweep = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean(false);
        executor.execute(
                () -> {
                    started.countDown();
                    try {
                        releaseSweep.await();
                    } catch (InterruptedException e) {
                        interrupted.set(true);
                    }
                });
        assertTrue(started.await(5, TimeUnit.SECONDS));
        CountDownLatch callbackRan = new CountDownLatch(1);

        // Spring's lifecycle thread must not block on the in-flight sweep
        sweeper.stop(callbackRan::countDown);

        assertFalse(sweeper.isRunning());
        assertTrue(executor.isShutdown());
        assertFalse(
                "Callback must wait for the drain", callbackRan.await(100, TimeUnit.MILLISECONDS));

        releaseSweep.countDown();

        assertTrue(callbackRan.await(5, TimeUnit.SECONDS));
        assertTrue(executor.isTerminated());
        assertFalse(interrupted.get());
    }

    @Test
    public void stopWithCallbackRunsCallbackImmediatelyWhenExecutorIsNotExecutorService() {
        AtomicBoolean callbackRan = new AtomicBoolean(false);

        workflowSweeper.stop(() -> callbackRan.set(true));

        assertTrue(callbackRan.get());
    }

    @Test
    public void stopSkipsRemainingWorkflowsInPoppedBatch() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        when(properties.getSweeperThreadCount()).thenReturn(1);
        when(sweeperProperties.getSweepBatchSize()).thenReturn(2);
        when(sweeperProperties.getQueuePopTimeout()).thenReturn(10);
        when(queueDAO.pop(eq(DECIDER_QUEUE), anyInt(), anyInt()))
                .thenReturn(List.of("wf-1", "wf-2"));
        CountDownLatch sweepStarted = new CountDownLatch(1);
        CountDownLatch releaseSweep = new CountDownLatch(1);
        when(executionLockService.acquireLock("wf-1"))
                .thenAnswer(
                        invocation -> {
                            sweepStarted.countDown();
                            releaseSweep.await();
                            return false;
                        });
        WorkflowSweeper sweeper = newSweeper(executor);
        sweeper.start();
        assertTrue(sweepStarted.await(5, TimeUnit.SECONDS));

        Thread stopper = new Thread(sweeper::stop);
        stopper.start();
        while (sweeper.isRunning()) {
            Thread.sleep(10);
        }
        Thread.sleep(100);
        releaseSweep.countDown();
        stopper.join(5_000);

        assertTrue(executor.isTerminated());
        verify(executionLockService, never()).acquireLock("wf-2");
    }

    private WorkflowSweeper newSweeper(Executor executor) {
        return new WorkflowSweeper(
                executor,
                queueDAO,
                workflowExecutor,
                executionDAO,
                properties,
                sweeperProperties,
                systemTaskRegistry,
                objectMapper,
                executionLockService,
                WorkflowDriversFixture.standardOnly());
    }

    private WorkflowModel newWorkflow(List<TaskModel> tasks) {
        WorkflowModel workflowModel = new WorkflowModel();
        workflowModel.setWorkflowId(WORKFLOW_ID);
        workflowModel.setStatus(WorkflowModel.Status.RUNNING);
        workflowModel.setTasks(tasks);
        return workflowModel;
    }

    private TaskModel newTask(String taskId, String taskType, TaskModel.Status status) {
        TaskModel task = new TaskModel();
        task.setTaskId(taskId);
        task.setTaskType(taskType);
        task.setStatus(status);
        task.setReferenceTaskName(taskId);
        return task;
    }
}
