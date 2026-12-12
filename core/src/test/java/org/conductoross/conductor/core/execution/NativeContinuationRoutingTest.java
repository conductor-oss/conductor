/*
 * Copyright 2026 Conductor Authors.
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

import java.lang.reflect.Constructor;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.conductoross.conductor.service.SchemaService;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.tasks.TaskContinuation;
import com.netflix.conductor.common.metadata.tasks.TaskResult;
import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.common.run.NativeState;
import com.netflix.conductor.common.utils.ExternalPayloadStorage;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.core.dal.ExecutionDAOFacade;
import com.netflix.conductor.core.exception.ConflictException;
import com.netflix.conductor.core.exception.TransientException;
import com.netflix.conductor.core.execution.DeciderService;
import com.netflix.conductor.core.execution.WorkflowDriversFixture;
import com.netflix.conductor.core.execution.WorkflowExecutorOps;
import com.netflix.conductor.core.execution.mapper.TaskMapper;
import com.netflix.conductor.core.execution.tasks.SystemTaskRegistry;
import com.netflix.conductor.core.listener.TaskStatusListener;
import com.netflix.conductor.core.listener.WorkflowStatusListener;
import com.netflix.conductor.core.metadata.MetadataMapperService;
import com.netflix.conductor.core.utils.IDGenerator;
import com.netflix.conductor.core.utils.ParametersUtils;
import com.netflix.conductor.dao.MetadataDAO;
import com.netflix.conductor.dao.QueueDAO;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.service.ExecutionLockService;

import tools.jackson.databind.ObjectMapper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * How {@link WorkflowExecutorOps#updateTask} tells a native continuation's completion from the
 * result of a task the code paused on, and which execution a completion applies to.
 *
 * <p>A worker task's own output can have a key named {@code protocol} (a URL's scheme, say). That
 * key alone does not make the update a continuation's completion: the task completes as its worker
 * set it. And a completion whose synthetic id names one execution applies only to that execution,
 * whatever {@code workflowInstanceId} says.
 */
public class NativeContinuationRoutingTest {

    private static final String WF = "wf-a";
    private static final String OTHER_WF = "wf-b";
    private static final String TASK_ID = "id-fetch";

    private final ObjectMapper json = new ObjectMapperProvider().getObjectMapper();
    private final Map<String, WorkflowModel> workflows = new HashMap<>();
    private TaskModel awaited;
    private ExecutionDAOFacade dao;
    private ExecutionLockService locks;
    private WorkflowExecutorOps executor;

    @Before
    public void setUp() {
        workflows.put(WF, nativeWorkflow(WF));
        workflows.put(OTHER_WF, nativeWorkflow(OTHER_WF));

        // the code paused on a SIMPLE task; its worker is running it, so the continuation that
        // waits on it (main#2) has not been offered
        WorkflowTask entry = new WorkflowTask();
        entry.setName("fetch");
        entry.setTaskReferenceName("fetch");
        entry.setType(TaskType.TASK_TYPE_SIMPLE);
        entry.getMetadata().put("lane", "main");
        entry.getMetadata().put("continuation", 2);
        awaited = new TaskModel();
        awaited.setTaskId(TASK_ID);
        awaited.setReferenceTaskName("fetch");
        awaited.setTaskDefName("fetch");
        awaited.setTaskType("fetch");
        awaited.setWorkflowInstanceId(WF);
        awaited.setWorkflowTask(entry);
        awaited.setStatus(TaskModel.Status.IN_PROGRESS);
        workflows.get(WF).getTasks().add(awaited);
        workflows.get(WF).getNativeState().getMarkers().put(TASK_ID, new TaskContinuation());

        dao = mock(ExecutionDAOFacade.class);
        when(dao.getWorkflowModel(anyString(), anyBoolean()))
                .thenAnswer(i -> workflows.get(i.<String>getArgument(0)));
        when(dao.getTaskModel(TASK_ID)).thenReturn(awaited);
        when(dao.updateTaskIfNotTerminal(any())).thenReturn(true);

        locks = mock(ExecutionLockService.class);
        when(locks.acquireLock(anyString())).thenReturn(true);

        ConductorProperties properties = new ConductorProperties();
        properties.setLockLeaseTime(Duration.ofSeconds(30));
        NativeContinuationService nativeService =
                new NativeContinuationService(
                        json,
                        properties,
                        new NativeFragmentValidator(
                                json,
                                properties,
                                mock(MetadataMapperService.class),
                                new HashMap<String, TaskMapper>()));
        // a decide finds nothing to schedule: these tests are about what an update applies to
        DeciderService decider = mock(DeciderService.class);
        when(decider.decide(any())).thenAnswer(i -> nothingToDo());
        executor =
                new WorkflowExecutorOps(
                        decider,
                        mock(MetadataDAO.class),
                        mock(QueueDAO.class),
                        mock(MetadataMapperService.class),
                        mock(WorkflowStatusListener.class),
                        mock(TaskStatusListener.class),
                        dao,
                        properties,
                        locks,
                        mock(SystemTaskRegistry.class),
                        mock(ParametersUtils.class),
                        mock(IDGenerator.class),
                        Optional.empty(),
                        mock(SchemaService.class),
                        nativeService,
                        WorkflowDriversFixture.standardOnly(),
                        mock(ExternalPayloadStorage.class));
    }

    private static DeciderService.DeciderOutcome nothingToDo() throws Exception {
        Constructor<DeciderService.DeciderOutcome> outcome =
                DeciderService.DeciderOutcome.class.getDeclaredConstructor();
        outcome.setAccessible(true);
        return outcome.newInstance();
    }

    /** A running native execution whose first continuation (main#1) is offered and leased. */
    private static WorkflowModel nativeWorkflow(String workflowId) {
        WorkflowDef def = new WorkflowDef();
        def.setName("native_routing");
        def.setVersion(1);
        def.getMetadata().put("native", new HashMap<>(Map.of("continuationTimeoutSeconds", 30)));
        def.setTasks(new ArrayList<>());
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowId(workflowId);
        workflow.setWorkflowDefinition(def);
        workflow.setStatus(WorkflowModel.Status.RUNNING);
        NativeState state = new NativeState();
        TaskContinuation bootstrap = new TaskContinuation();
        bootstrap.setLeased(true);
        state.setBootstrap(bootstrap);
        workflow.setNativeState(state);
        return workflow;
    }

    private static TaskResult result(String taskId, String workflowId, Map<String, Object> out) {
        TaskResult result = new TaskResult();
        result.setTaskId(taskId);
        result.setWorkflowInstanceId(workflowId);
        result.setWorkerId("worker-1");
        result.setStatus(TaskResult.Status.COMPLETED);
        result.setOutputData(new HashMap<>(out));
        return result;
    }

    // ------------------------------------------------------------------ a task's own output

    @Test
    public void aTaskWhoseOutputHasAProtocolFieldCompletesAsItsWorkerSetIt() {
        Map<String, Object> output = Map.of("host", "example.com", "protocol", "https");

        TaskModel updated;
        try {
            updated = executor.updateTask(result(TASK_ID, WF, output));
        } catch (ConflictException e) {
            throw new AssertionError(
                    "the task's own result was taken for a continuation's completion and refused"
                            + " (409): "
                            + e.getMessage(),
                    e);
        }

        ArgumentCaptor<TaskModel> saved = ArgumentCaptor.forClass(TaskModel.class);
        verify(dao).updateTaskIfNotTerminal(saved.capture());
        assertEquals(TASK_ID, saved.getValue().getTaskId());
        assertEquals(TaskModel.Status.COMPLETED, saved.getValue().getStatus());
        assertEquals(output, saved.getValue().getOutputData());
        assertEquals(TASK_ID, updated.getTaskId());
        // the continuation that waits on the task is untouched: it is offered once the task ends
        TaskContinuation marker = workflows.get(WF).getNativeState().getMarkers().get(TASK_ID);
        assertFalse(marker.isLeased());
        assertFalse(marker.isApplied());
        verify(dao, never()).updateWorkflow(any());
    }

    @Test
    public void aContinuationsCompletionOfAnAwaitedTaskIsStillTreatedAsOne() {
        // control: the full shape is a completion. Its continuation is not leased, so it is
        // refused as stale; it is never applied to the task
        TaskResult completion =
                result(TASK_ID, WF, Map.of("protocol", 2, "n", 2, "retryCount", 0, "done", true));

        assertThrows(ConflictException.class, () -> executor.updateTask(completion));
        verify(dao, never()).updateTaskIfNotTerminal(any());
        assertEquals(TaskModel.Status.IN_PROGRESS, awaited.getStatus());
    }

    // ------------------------------------------------------------------ the execution it names

    @Test
    public void aCompletionOfOneExecutionsFirstContinuationIsNotAppliedToAnother() {
        // A's first continuation, sent with B's workflow id
        TaskResult misdirected =
                result(
                        NativeWorkflows.syntheticId(WF, NativeWorkflows.MAIN_LANE),
                        OTHER_WF,
                        Map.of(
                                "protocol",
                                2,
                                "n",
                                1,
                                "retryCount",
                                0,
                                "fragment",
                                List.of(),
                                "done",
                                true,
                                "result",
                                Map.of("from", WF)));

        RuntimeException thrown = null;
        try {
            executor.updateTask(misdirected);
        } catch (RuntimeException e) {
            thrown = e;
        }

        // nothing of B was locked, read for the completion or written
        verify(locks, never()).acquireLock(OTHER_WF);
        verify(dao, never()).updateWorkflow(any());
        assertTrue(
                "B's first continuation is still leased, not applied",
                workflows.get(OTHER_WF).getNativeState().getBootstrap().isLeased());
        assertTrue(
                "refused as a bad request, got " + thrown,
                thrown instanceof IllegalArgumentException);
    }

    @Test
    public void aCompletionOfAnExecutionsFirstContinuationGoesToThatExecution() {
        // control: the id and the workflow id agree. The lock is held elsewhere, so the
        // completion is asked to retry; it was routed to A
        when(locks.acquireLock(WF)).thenReturn(false);
        TaskResult completion =
                result(
                        NativeWorkflows.syntheticId(WF, NativeWorkflows.MAIN_LANE),
                        WF,
                        Map.of("protocol", 2, "n", 1, "retryCount", 0, "done", true));

        assertThrows(TransientException.class, () -> executor.updateTask(completion));
        verify(locks).acquireLock(eq(WF));
        verify(locks, never()).acquireLock(OTHER_WF);
    }
}
