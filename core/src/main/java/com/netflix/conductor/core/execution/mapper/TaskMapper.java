/*
 * Copyright 2022 Conductor Authors.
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

import java.util.List;

import com.netflix.conductor.core.exception.TerminateWorkflowException;
import com.netflix.conductor.model.TaskModel;

public interface TaskMapper {

    String getTaskType();

    List<TaskModel> getMappedTasks(TaskMapperContext taskMapperContext)
            throws TerminateWorkflowException;

    /**
     * Whether a retry of this mapper's task runs the mapper again to build the retried task's
     * input.
     *
     * <p>A retry copies the failed task and resolves its input parameters again. That loses any
     * input the mapper added beyond the parameters, for example the conversation that an LLM task
     * mapper builds from earlier tasks. A mapper that returns {@code true} rebuilds that input
     * instead. It must map exactly one task and have no side effects, because a retry discards
     * everything except the mapped task's input. Mappers that create other tasks (forks, loops,
     * sub-workflows) must keep the default.
     */
    default boolean rebuildsInputOnRetry() {
        return false;
    }
}
