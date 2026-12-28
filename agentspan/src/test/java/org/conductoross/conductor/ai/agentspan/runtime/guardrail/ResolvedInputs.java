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
package org.conductoross.conductor.ai.agentspan.runtime.guardrail;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.core.utils.ParametersUtils;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

/**
 * Test help for the readers of a tool guardrail block (CCOR-13900): a task input as the engine
 * resolves it when it schedules the task. The readers name each task they read with {@code
 * ${ref.taskId}}, which the engine resolves to the task of that reference that ran last.
 */
public final class ResolvedInputs {

    private static final ParametersUtils PARAMETERS =
            new ParametersUtils(new ObjectMapperProvider().getObjectMapper());

    private ResolvedInputs() {}

    /**
     * {@code input} resolved against {@code workflow}, as the engine resolves the input of a task
     * that it schedules now. The tasks of the workflow get ids first ({@link #giveIds}).
     */
    public static Map<String, Object> resolve(Map<String, Object> input, WorkflowModel workflow) {
        giveIds(workflow);
        if (workflow.getWorkflowDefinition() == null) {
            workflow.setWorkflowDefinition(new WorkflowDef());
        }
        return PARAMETERS.getTaskInputV2(new HashMap<>(input), workflow, null, null);
    }

    /**
     * Gives each task of {@code workflow} without an id its reference name, then {@code -id}, and
     * without a {@code seq} its place in the list: a test adds the tasks in the order they ran.
     */
    public static void giveIds(WorkflowModel workflow) {
        List<TaskModel> tasks = workflow.getTasks();
        for (int i = 0; i < tasks.size(); i++) {
            TaskModel task = tasks.get(i);
            if (task.getTaskId() == null) {
                task.setTaskId(task.getReferenceTaskName() + "-id");
            }
            if (task.getSeq() == 0) {
                task.setSeq(i + 1);
            }
        }
    }
}
