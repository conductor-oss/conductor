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
package com.netflix.conductor.rest.controllers;

import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;
import org.springframework.http.ResponseEntity;

import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskResult;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.service.TaskService;
import com.netflix.conductor.service.WorkflowService;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * How {@code POST /api/tasks/update-v2} tells a native continuation's completion, which hands back
 * the worker's next continuation without waiting, from a task's own result, which polls the task's
 * type for the next task. A task's output can have a key named {@code protocol} (a URL's scheme,
 * say): that key alone does not make it a continuation's completion.
 */
public class TaskResourceNativeRoutingTest {

    private TaskService taskService;
    private TaskResource taskResource;

    @Before
    public void setUp() {
        taskService = mock(TaskService.class);
        taskResource = new TaskResource(taskService, mock(WorkflowService.class));
    }

    private static TaskResult result(Map<String, Object> output) {
        TaskResult result = new TaskResult();
        result.setTaskId("123");
        result.setWorkerId("worker-1");
        result.setStatus(TaskResult.Status.COMPLETED);
        result.setOutputData(output);
        return result;
    }

    private static TaskModel completed(String taskType) {
        TaskModel task = new TaskModel();
        task.setTaskId("123");
        task.setTaskType(taskType);
        task.setStatus(TaskModel.Status.COMPLETED);
        return task;
    }

    @Test
    public void aTaskWhoseOutputHasAProtocolFieldPollsItsOwnTypeForTheNextTask() {
        when(taskService.updateTask(any(TaskResult.class))).thenReturn(completed("endpoint"));
        Task next = new Task();
        next.setTaskId("124");
        when(taskService.poll("endpoint", "worker-1", null)).thenReturn(next);

        ResponseEntity<Task> response =
                taskResource.updateTaskV2(
                        result(Map.of("host", "example.com", "protocol", "https")));

        verify(taskService, never()).batchPoll(anyString(), anyString(), any(), anyInt(), anyInt());
        assertEquals(ResponseEntity.ok(next), response);
    }

    @Test
    public void aContinuationsCompletionHandsBackTheNextContinuationWithoutWaiting() {
        // control: the full shape is a completion
        when(taskService.updateTask(any(TaskResult.class))).thenReturn(completed("orders.v1.code"));
        Task next = new Task();
        next.setTaskId("125");
        when(taskService.batchPoll("orders.v1.code", "worker-1", null, 1, 0))
                .thenReturn(List.of(next));

        ResponseEntity<Task> response =
                taskResource.updateTaskV2(
                        result(Map.of("protocol", 2, "n", 3, "retryCount", 0, "done", true)));

        verify(taskService, never()).poll(anyString(), anyString(), any());
        assertEquals(ResponseEntity.ok(next), response);
    }
}
