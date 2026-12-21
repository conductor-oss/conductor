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
package com.netflix.conductor.core.execution.mapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/**
 * A native task made in a loop of the code names that loop as its parent, as a task in a DO_WHILE
 * names its DO_WHILE; its iteration is left at 0 (03-server-changes.md, the parent row).
 */
public class NativeParentLoopTest {

    private static TaskModel taskFor(boolean nativeWorkflow, Map<String, Object> entryMetadata) {
        WorkflowDef def = new WorkflowDef();
        def.setName("wf");
        if (nativeWorkflow) {
            def.setMetadata(new HashMap<>(Map.of("native", Map.of("protocol", 2))));
        }
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(def);
        workflow.setWorkflowId("wf-1");

        WorkflowTask entry = new WorkflowTask();
        entry.setName("process");
        entry.setTaskReferenceName("process_4");
        entry.setType("SIMPLE");
        entry.setMetadata(new HashMap<>(entryMetadata));

        return TaskMapperContext.newBuilder()
                .withWorkflowModel(workflow)
                .withWorkflowTask(entry)
                .withTaskId("t-1")
                .build()
                .createTaskModel();
    }

    @Test
    public void aNativeTaskInALoopOfTheCodeNamesTheInnermostLoopAsItsParent() {
        TaskModel task =
                taskFor(
                        true,
                        Map.of(
                                "loops", List.of("transfers", "process_items"),
                                "passes", List.of(1, 3)));
        assertEquals("process_items", task.getParentTaskReferenceName());
        assertEquals(0, task.getIteration());
    }

    @Test
    public void aNativeTaskOutsideALoopHasNoParent() {
        assertNull(taskFor(true, Map.of()).getParentTaskReferenceName());
        assertNull(taskFor(true, Map.of("loops", List.of())).getParentTaskReferenceName());
    }

    @Test
    public void aJsonWorkflowsTaskGetsNoParentFromItsMetadata() {
        TaskModel task = taskFor(false, Map.of("loops", List.of("process_items")));
        assertNull(task.getParentTaskReferenceName());
        assertEquals(0, task.getIteration());
    }
}
