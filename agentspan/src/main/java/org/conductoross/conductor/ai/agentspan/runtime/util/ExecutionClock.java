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
package org.conductoross.conductor.ai.agentspan.runtime.util;

import java.util.stream.LongStream;

import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.run.Workflow;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

/** The start of an agent run and the limits stamped on its definition. */
public final class ExecutionClock {

    private ExecutionClock() {}

    /**
     * The start of the run: the earliest start of a task the workflow still has. A restart or a
     * rerun of the whole workflow removes every task, so the time starts again; a rerun from a task
     * keeps the tasks before it, and a retry keeps all, so the time goes on. A workflow with no
     * started task yet starts at its creation.
     */
    public static long startOf(WorkflowModel workflow) {
        return earliest(
                workflow.getTasks().stream().mapToLong(TaskModel::getStartTime),
                workflow.getCreateTime());
    }

    /** {@link #startOf(WorkflowModel)} of a workflow read from storage. */
    public static long startOf(Workflow workflow) {
        return earliest(
                workflow.getTasks().stream().mapToLong(Task::getStartTime),
                workflow.getCreateTime());
    }

    /** The limits stamped on an agent's definition, or null. */
    public static ExecutionLimits limitsOf(WorkflowDef def) {
        if (def == null || def.getMetadata() == null) {
            return null;
        }
        return ExecutionLimits.fromMap(def.getMetadata().get(ExecutionLimits.METADATA_KEY));
    }

    private static long earliest(LongStream taskStarts, Long createTime) {
        return taskStarts
                .filter(start -> start > 0)
                .min()
                .orElse(createTime == null ? 0 : createTime);
    }
}
