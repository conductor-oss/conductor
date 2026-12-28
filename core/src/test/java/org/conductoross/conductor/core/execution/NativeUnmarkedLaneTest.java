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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.common.metadata.tasks.TaskContinuation;
import org.conductoross.conductor.common.run.NativeState;
import org.junit.Before;
import org.junit.Test;

import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.core.execution.tasks.Join;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * A task the code waits on gets its continuation's marker in the decide that scheduled it, saved
 * with the workflow row after the task is queued. In between, a worker can finish the task, and a
 * reader of the execution without the workflow lock (the JOIN's own evaluation) sees it ended with
 * no marker. Its lane still has code to run: the continuation after that task.
 */
public class NativeUnmarkedLaneTest {

    private WorkflowModel workflow;
    private TaskModel left;
    private TaskModel right;
    private TaskModel join;

    @Before
    public void setUp() {
        // async(left lane), async(right lane), join(both): a fork, its two lanes, a JOIN on them
        WorkflowTask fork = entry("fork", TaskType.TASK_TYPE_FORK_JOIN, "main", 1);
        fork.setForkTasks(
                List.of(
                        new ArrayList<>(
                                List.of(entry("left", TaskType.TASK_TYPE_SIMPLE, "fork_1.0", 1))),
                        new ArrayList<>(
                                List.of(
                                        entry(
                                                "right",
                                                TaskType.TASK_TYPE_SIMPLE,
                                                "fork_1.1",
                                                1)))));
        WorkflowTask joinEntry = entry("fork_join", TaskType.TASK_TYPE_JOIN, "main", 2);
        WorkflowDef def = new WorkflowDef();
        def.setName("native");
        def.getMetadata().put("native", Map.of("sdk", "test"));
        def.setTasks(new ArrayList<>(List.of(fork, joinEntry)));
        workflow = new WorkflowModel();
        workflow.setWorkflowId("wf");
        workflow.setWorkflowDefinition(def);
        workflow.setNativeState(new NativeState());

        left = task(fork.getForkTasks().get(0).get(0), TaskModel.Status.COMPLETED);
        right = task(fork.getForkTasks().get(1).get(0), TaskModel.Status.COMPLETED);
        join = task(joinEntry, TaskModel.Status.IN_PROGRESS);
        join.setInputData(new HashMap<>(Map.of("joinOn", List.of())));
        workflow.getTasks().addAll(List.of(left, right, join));

        // the left lane's code ran to its end after its task
        workflow.getNativeState().getMarkers().put(left.getTaskId(), ended());
    }

    private static WorkflowTask entry(String ref, String type, String lane, int continuation) {
        WorkflowTask entry = new WorkflowTask();
        entry.setName(ref);
        entry.setTaskReferenceName(ref);
        entry.setType(type);
        entry.getMetadata().put("lane", lane);
        entry.getMetadata().put("continuation", continuation);
        return entry;
    }

    private static TaskModel task(WorkflowTask entry, TaskModel.Status status) {
        TaskModel task = new TaskModel();
        task.setTaskId("id-" + entry.getTaskReferenceName());
        task.setReferenceTaskName(entry.getTaskReferenceName());
        task.setTaskType(entry.getType());
        task.setWorkflowTask(entry);
        task.setStatus(status);
        return task;
    }

    private static TaskContinuation ended() {
        TaskContinuation marker = new TaskContinuation();
        marker.setEndTime(1);
        marker.setDone(true);
        return marker;
    }

    @Test
    public void aJoinWaitsForALaneWhoseTaskEndedBeforeItsMarkerWasSaved() {
        // the right lane's task ended, and its marker is not on this copy of the workflow yet
        assertFalse(Join.isReady(workflow, join));
        assertFalse(new Join(new ConductorProperties()).execute(workflow, join, null));
    }

    @Test
    public void aJoinWaitsForALaneWhoseContinuationHasNotRun() {
        workflow.getNativeState().getMarkers().put(right.getTaskId(), new TaskContinuation());
        assertFalse(Join.isReady(workflow, join));
    }

    @Test
    public void aJoinEndsWhenEveryLaneRanToItsEnd() {
        workflow.getNativeState().getMarkers().put(right.getTaskId(), ended());
        assertTrue(Join.isReady(workflow, join));
    }

    @Test
    public void aLaneWhoseTaskEndedBeforeItsMarkerWasSavedStillHasCodeToRun() {
        assertTrue(NativeWorkflows.hasUnappliedLane(workflow));
        workflow.getNativeState().getMarkers().put(right.getTaskId(), ended());
        workflow.getNativeState().getMarkers().put(join.getTaskId(), ended());
        assertFalse(NativeWorkflows.hasUnappliedLane(workflow));
    }
}
