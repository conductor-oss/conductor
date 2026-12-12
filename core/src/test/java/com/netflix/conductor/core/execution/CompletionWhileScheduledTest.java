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
package com.netflix.conductor.core.execution;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.conductoross.conductor.core.execution.NativeContinuationService;
import org.conductoross.conductor.core.execution.WorkflowDriversFixture;
import org.conductoross.conductor.service.SchemaService;
import org.junit.Before;
import org.junit.Test;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.tasks.TaskResult;
import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.common.utils.ExternalPayloadStorage;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.core.dal.ExecutionDAOFacade;
import com.netflix.conductor.core.execution.tasks.Human;
import com.netflix.conductor.core.execution.tasks.SystemTaskRegistry;
import com.netflix.conductor.core.listener.TaskStatusListener;
import com.netflix.conductor.core.listener.WorkflowStatusListener;
import com.netflix.conductor.core.metadata.MetadataMapperService;
import com.netflix.conductor.core.utils.ExternalPayloadStorageUtils;
import com.netflix.conductor.core.utils.IDGenerator;
import com.netflix.conductor.core.utils.ParametersUtils;
import com.netflix.conductor.dao.ConcurrentExecutionLimitDAO;
import com.netflix.conductor.dao.ExecutionDAO;
import com.netflix.conductor.dao.IndexDAO;
import com.netflix.conductor.dao.MetadataDAO;
import com.netflix.conductor.dao.PollDataDAO;
import com.netflix.conductor.dao.QueueDAO;
import com.netflix.conductor.dao.RateLimitingDAO;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.service.ExecutionLockService;

import tools.jackson.databind.ObjectMapper;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A HUMAN task is started by the decide that schedules it. {@code scheduleTask} saves the new
 * tasks, SCHEDULED, starts each synchronous system task (HUMAN: IN_PROGRESS), and saves it again,
 * with {@code ExecutionDAOFacade.updateTask}: the whole row, whatever is stored.
 *
 * <p>Between the two saves the task is visible, and a client that completes it as soon as it
 * appears ({@code POST /tasks/{workflowId}/{taskRefName}/COMPLETED}) is answered with the task id:
 * its completion is saved (the update's own save is conditional, {@code updateTaskIfNotTerminal},
 * and the stored task has not finished). The decide's second save then puts the task back
 * IN_PROGRESS, with no output. Nothing completes it again: the execution waits on it for good.
 *
 * <p>The store keeps rows as the persistence modules do: a read returns a copy, a save replaces the
 * whole row. The completion is sent where the race puts it, right after the tasks are created.
 */
public class CompletionWhileScheduledTest {

    private static final String WF = "wf-1";

    private final ObjectMapper json = new ObjectMapperProvider().getObjectMapper();
    private final Map<String, String> rows = new ConcurrentHashMap<>();
    private String workflowRow;
    private WorkflowExecutorOps executor;
    private TaskModel approval;

    private void save(TaskModel task) {
        rows.put(task.getTaskId(), json.writeValueAsString(task));
    }

    private TaskModel read(String taskId) {
        String row = rows.get(taskId);
        return row == null ? null : json.readValue(row, TaskModel.class);
    }

    private WorkflowModel readWorkflow() {
        WorkflowModel workflow = json.readValue(workflowRow, WorkflowModel.class);
        List<TaskModel> tasks = new ArrayList<>();
        rows.keySet().forEach(id -> tasks.add(read(id)));
        workflow.setTasks(tasks);
        return workflow;
    }

    @Before
    public void setUp() {
        // a standard workflow (no native code): one HUMAN task
        WorkflowTask entry = new WorkflowTask();
        entry.setName("approval");
        entry.setTaskReferenceName("approval");
        entry.setType(TaskType.TASK_TYPE_HUMAN);
        WorkflowDef def = new WorkflowDef();
        def.setName("expense");
        def.setVersion(1);
        def.setTasks(new ArrayList<>(List.of(entry)));
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowId(WF);
        workflow.setWorkflowDefinition(def);
        workflow.setStatus(WorkflowModel.Status.RUNNING);
        workflowRow = json.writeValueAsString(workflow);

        approval = new TaskModel();
        approval.setTaskId("id-approval");
        approval.setReferenceTaskName("approval");
        approval.setTaskDefName("approval");
        approval.setTaskType(TaskType.TASK_TYPE_HUMAN);
        approval.setWorkflowInstanceId(WF);
        approval.setWorkflowTask(entry);
        approval.setStatus(TaskModel.Status.SCHEDULED);

        ExecutionDAO store = mock(ExecutionDAO.class);
        when(store.getTask(anyString())).thenAnswer(i -> read(i.getArgument(0)));
        when(store.getWorkflow(anyString(), anyBoolean())).thenAnswer(i -> readWorkflow());
        doAnswer(
                        i -> {
                            save(i.getArgument(0));
                            return null;
                        })
                .when(store)
                .updateTask(any());
        when(store.updateTaskIfNotTerminal(any()))
                .thenAnswer(
                        i -> {
                            TaskModel task = i.getArgument(0);
                            synchronized (rows) {
                                TaskModel stored = read(task.getTaskId());
                                if (stored == null || stored.getStatus().isTerminal()) {
                                    return false;
                                }
                                save(task);
                                return true;
                            }
                        });
        when(store.createTasks(any()))
                .thenAnswer(
                        i -> {
                            List<TaskModel> created = i.getArgument(0);
                            created.forEach(this::save);
                            // the task is visible now, SCHEDULED: the person answers at once
                            answer();
                            return created;
                        });

        ConductorProperties properties = mock(ConductorProperties.class);
        when(properties.getLockLeaseTime()).thenReturn(Duration.ofSeconds(30));
        ExecutionDAOFacade dao =
                new ExecutionDAOFacade(
                        store,
                        mock(QueueDAO.class),
                        mock(IndexDAO.class),
                        mock(RateLimitingDAO.class),
                        mock(ConcurrentExecutionLimitDAO.class),
                        mock(PollDataDAO.class),
                        json,
                        new ConductorProperties(),
                        mock(ExternalPayloadStorageUtils.class));
        ParametersUtils parameters = mock(ParametersUtils.class);
        when(parameters.substituteSecrets(any())).thenAnswer(i -> i.getArgument(0));
        executor =
                new WorkflowExecutorOps(
                        mock(DeciderService.class),
                        mock(MetadataDAO.class),
                        mock(QueueDAO.class),
                        mock(MetadataMapperService.class),
                        mock(WorkflowStatusListener.class),
                        mock(TaskStatusListener.class),
                        dao,
                        properties,
                        mock(ExecutionLockService.class),
                        new SystemTaskRegistry(Set.of(new Human())),
                        parameters,
                        mock(IDGenerator.class),
                        Optional.empty(),
                        mock(SchemaService.class),
                        mock(NativeContinuationService.class),
                        WorkflowDriversFixture.standardOnly(),
                        mock(ExternalPayloadStorage.class));
    }

    /** The person's answer, through the task update API (as {@code POST /tasks/...} sends it). */
    private void answer() {
        TaskResult result = new TaskResult();
        result.setWorkflowInstanceId(WF);
        result.setTaskId("id-approval");
        result.setStatus(TaskResult.Status.COMPLETED);
        result.getOutputData().put("approved", true);
        executor.updateTask(result);
        // what the client was told: its completion is saved
        assertEquals(TaskModel.Status.COMPLETED, read("id-approval").getStatus());
    }

    @Test
    public void aCompletionSavedWhileTheDecideStartsAHumanTaskIsKept() {
        WorkflowModel workflow = readWorkflow();
        executor.scheduleTask(workflow, new ArrayList<>(List.of(approval)));

        TaskModel stored = read("id-approval");
        assertEquals(
                "the decide that started the HUMAN task saved it over the completion it was sent",
                TaskModel.Status.COMPLETED,
                stored.getStatus());
        assertEquals(true, stored.getOutputData().get("approved"));
        // the decide goes on with the task as the completion left it
        assertEquals(TaskModel.Status.COMPLETED, approval.getStatus());
        assertEquals(true, approval.getOutputData().get("approved"));
    }
}
