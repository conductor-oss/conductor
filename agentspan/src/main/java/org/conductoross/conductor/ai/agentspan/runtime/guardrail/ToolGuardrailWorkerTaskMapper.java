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

import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Pipeline;
import org.springframework.stereotype.Component;

import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.core.execution.mapper.SimpleTaskMapper;
import com.netflix.conductor.core.execution.mapper.TaskMapper;
import com.netflix.conductor.core.execution.mapper.TaskMapperContext;
import com.netflix.conductor.core.utils.ParametersUtils;
import com.netflix.conductor.dao.MetadataDAO;
import com.netflix.conductor.model.TaskModel;

/**
 * Maps the worker task of a custom or external guardrail of a tool (CCOR-13900).
 *
 * <p>It maps the task as {@code SIMPLE} would: the worker polls it under its name, with the task
 * definition that a {@code SIMPLE} task gets. But it builds the content input itself: it works out
 * the content that the guardrail checks by reference (see {@link ToolGuardrailContent}), so no task
 * before the worker stores a copy for it. The worker gets the content under {@link
 * #CONTENT_INPUTS}, as before.
 */
@Component
public class ToolGuardrailWorkerTaskMapper implements TaskMapper {

    public static final String TASK_TYPE = "AGENT_TOOL_GUARDRAIL_WORKER";

    /**
     * Input parameter: where the content comes from, and the guardrails of the tool before this one
     * (see {@link Pipeline#toInput()}). The worker does not get it.
     */
    public static final String PIPELINE = "pipeline";

    /** The inputs under which a guardrail worker gets the content it checks. */
    public static final List<String> CONTENT_INPUTS =
            List.of("content", "input", "input_text", "output", "agentOutput", "agent_output");

    private final SimpleTaskMapper simpleTaskMapper;
    private final MetadataDAO metadataDAO;

    public ToolGuardrailWorkerTaskMapper(ParametersUtils parametersUtils, MetadataDAO metadataDAO) {
        this.simpleTaskMapper = new SimpleTaskMapper(parametersUtils);
        this.metadataDAO = metadataDAO;
    }

    @Override
    public String getTaskType() {
        return TASK_TYPE;
    }

    /** A retry builds the content again, from the same data of the turn. */
    @Override
    public boolean rebuildsInputOnRetry() {
        return true;
    }

    /**
     * The task as {@link SimpleTaskMapper} maps it, with the definition that a {@code SIMPLE} task
     * gets, and with the content in its input in place of the pipeline.
     */
    @Override
    public List<TaskModel> getMappedTasks(TaskMapperContext context) {
        giveSimpleTaskDefinition(context.getWorkflowTask());
        TaskModel task = simpleTaskMapper.getMappedTasks(context).get(0);

        Map<String, Object> input = new HashMap<>(task.getInputData());
        String content =
                ToolGuardrailContent.computeContentForMappedTask(
                        input.remove(PIPELINE), context.getWorkflowModel());
        CONTENT_INPUTS.forEach(name -> input.put(name, content));
        task.setInputData(input);
        return List.of(task);
    }

    /**
     * Gives the worker task the task definition that Conductor gives a {@code SIMPLE} task: the
     * registered definition of the worker, or the defaults. Conductor gives a task of another type
     * without a registered definition no retries and no response timeout, and a guardrail worker
     * must keep the retries it had as a {@code SIMPLE} task.
     */
    private TaskDef giveSimpleTaskDefinition(WorkflowTask workflowTask) {
        TaskDef definition = metadataDAO.getTaskDef(workflowTask.getName());
        if (definition == null) {
            definition = new TaskDef(workflowTask.getName());
            TaskDef adHoc = workflowTask.getTaskDefinition();
            if (adHoc != null) {
                definition.setTimeoutPolicy(adHoc.getTimeoutPolicy());
            }
        }
        workflowTask.setTaskDefinition(definition);
        return definition;
    }
}
