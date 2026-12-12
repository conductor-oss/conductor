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
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.conductoross.conductor.common.run.NativeState;
import org.junit.Before;
import org.junit.Test;

import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Which JOINs a rerun of a native execution opens again. */
public class NativeRerunPlannerTest {

    private final NativeRerunPlanner planner = new NativeRerunPlanner();
    private WorkflowModel workflow;
    private TaskModel laneA;
    private TaskModel laneB;
    private TaskModel join;

    @Before
    public void setUp() {
        // a fork with the lanes a and b, then its JOIN
        WorkflowTask fork = entry("fork", TaskType.TASK_TYPE_FORK_JOIN);
        fork.setForkTasks(
                List.of(
                        new ArrayList<>(List.of(entry("a", TaskType.TASK_TYPE_SIMPLE))),
                        new ArrayList<>(List.of(entry("b", TaskType.TASK_TYPE_SIMPLE)))));
        WorkflowTask joinEntry = entry("join", TaskType.TASK_TYPE_JOIN);
        WorkflowDef def = new WorkflowDef();
        def.setName("native");
        def.getMetadata().put("native", Map.of("sdk", "test"));
        def.setTasks(new ArrayList<>(List.of(fork, joinEntry)));
        workflow = new WorkflowModel();
        workflow.setWorkflowId("wf");
        workflow.setWorkflowDefinition(def);
        workflow.setNativeState(new NativeState());

        laneA = task(fork.getForkTasks().get(0).get(0), TaskModel.Status.COMPLETED, 2);
        laneB = task(fork.getForkTasks().get(1).get(0), TaskModel.Status.FAILED, 3);
        join = task(joinEntry, TaskModel.Status.COMPLETED, 4);
        workflow.getTasks()
                .addAll(List.of(task(fork, TaskModel.Status.COMPLETED, 1), laneA, laneB, join));
    }

    /**
     * Every task of a native execution is optional, so that the code can catch its failure: a lane
     * that failed ends its JOIN COMPLETED_WITH_ERRORS. A retry of the execution reruns the failed
     * lane, and the JOIN must wait for it again, as it does when it had COMPLETED; left closed, the
     * code finds the JOIN done while a lane it joined runs again, and the execution never ends.
     */
    @Test
    public void aRerunOfALaneOpensItsJoinThatCompletedWithErrors() {
        join.setStatus(TaskModel.Status.COMPLETED_WITH_ERRORS);
        join.setReasonForIncompletion("b/id-b completed with errors");

        List<TaskModel> reopened = rerunFrom(laneB);

        assertEquals(List.of(join), reopened);
        assertEquals(TaskModel.Status.IN_PROGRESS, join.getStatus());
        assertNull(join.getReasonForIncompletion());
    }

    @Test
    public void aRerunOfALaneOpensItsJoinThatCompleted() {
        List<TaskModel> reopened = rerunFrom(laneB);

        assertEquals(List.of(join), reopened);
        assertEquals(TaskModel.Status.IN_PROGRESS, join.getStatus());
    }

    @Test
    public void aJoinThatFailedIsLeftToTheRetryOfFailedTasks() {
        join.setStatus(TaskModel.Status.FAILED);

        List<TaskModel> reopened = rerunFrom(laneB);

        assertTrue(reopened.isEmpty());
        assertEquals(TaskModel.Status.FAILED, join.getStatus());
    }

    private List<TaskModel> rerunFrom(TaskModel task) {
        NativeRerunPlanner.RerunPlan nothingDropped =
                new NativeRerunPlanner.RerunPlan(Set.of(), Set.of(), Set.of(), Map.of());
        return planner.adjustRerun(workflow, task, nothingDropped, new ArrayList<>());
    }

    private static WorkflowTask entry(String ref, String type) {
        WorkflowTask entry = new WorkflowTask();
        entry.setName(ref);
        entry.setTaskReferenceName(ref);
        entry.setType(type);
        entry.getMetadata().put("lane", "main");
        return entry;
    }

    private static TaskModel task(WorkflowTask entry, TaskModel.Status status, int seq) {
        TaskModel task = new TaskModel();
        task.setTaskId("id-" + entry.getTaskReferenceName());
        task.setReferenceTaskName(entry.getTaskReferenceName());
        task.setTaskType(entry.getType());
        task.setWorkflowTask(entry);
        task.setSeq(seq);
        task.setStatus(status);
        return task;
    }
}
