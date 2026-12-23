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

import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Pipeline;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.TurnOutputs;
import org.springframework.stereotype.Component;

import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.core.execution.mapper.TaskMapper;
import com.netflix.conductor.core.execution.mapper.TaskMapperContext;
import com.netflix.conductor.core.utils.ParametersUtils;
import com.netflix.conductor.dao.MetadataDAO;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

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

    private final ParametersUtils parametersUtils;
    private final MetadataDAO metadataDAO;

    public ToolGuardrailWorkerTaskMapper(ParametersUtils parametersUtils, MetadataDAO metadataDAO) {
        this.parametersUtils = parametersUtils;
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

    @Override
    public List<TaskModel> getMappedTasks(TaskMapperContext context) {
        WorkflowTask workflowTask = context.getWorkflowTask();
        WorkflowModel workflow = context.getWorkflowModel();
        TaskDef taskDefinition = giveSimpleTaskDefinition(workflowTask);

        Map<String, Object> input =
                parametersUtils.getTaskInput(
                        workflowTask.getInputParameters(),
                        workflow,
                        taskDefinition,
                        context.getTaskId());
        Pipeline pipeline = Pipeline.fromInput(input.remove(PIPELINE));
        String content =
                ToolGuardrailContent.computeContentBefore(
                                pipeline,
                                pipeline.checks().size(),
                                TurnOutputs.of(
                                        workflow,
                                        findTurn(workflow, workflowTask.getTaskReferenceName())))
                        .text();
        CONTENT_INPUTS.forEach(name -> input.put(name, content));

        // As SimpleTaskMapper.
        TaskModel task = context.createTaskModel();
        task.setTaskType(workflowTask.getName());
        task.setStartDelayInSeconds(workflowTask.getStartDelay());
        task.setInputData(input);
        task.setStatus(TaskModel.Status.SCHEDULED);
        task.setRetryCount(context.getRetryCount());
        task.setCallbackAfterSeconds(workflowTask.getStartDelay());
        task.setResponseTimeoutSeconds(taskDefinition.getResponseTimeoutSeconds());
        task.setRetriedTaskId(context.getRetryTaskId());
        task.setRateLimitPerFrequency(taskDefinition.getRateLimitPerFrequency());
        task.setRateLimitFrequencyInSeconds(taskDefinition.getRateLimitFrequencyInSeconds());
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

    /**
     * The current turn of the agent loop that runs the task {@code ref}, or 0 when no loop runs it.
     * Conductor gives a task of a loop its iteration after the mapper built it.
     */
    static int findTurn(WorkflowModel workflow, String ref) {
        int turn = 0;
        for (TaskModel task : workflow.getTasks()) {
            if (TaskType.TASK_TYPE_DO_WHILE.equals(task.getTaskType())
                    && task.getWorkflowTask() != null
                    && task.getWorkflowTask().has(ref)) {
                turn = task.getIteration();
            }
        }
        return turn;
    }
}
