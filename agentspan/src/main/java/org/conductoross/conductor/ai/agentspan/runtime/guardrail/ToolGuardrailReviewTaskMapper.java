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
import org.springframework.stereotype.Component;

import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.core.execution.mapper.TaskMapper;
import com.netflix.conductor.core.execution.mapper.TaskMapperContext;
import com.netflix.conductor.core.utils.ParametersUtils;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static com.netflix.conductor.common.metadata.tasks.TaskType.TASK_TYPE_HUMAN;

/**
 * Maps the human review of a tool guardrail (CCOR-13900).
 *
 * <p>It maps the task as {@code HUMAN} would, so it runs and is answered as any human task. But it
 * builds the content that the reviewer sees itself: it works out the content that the guardrail
 * checked by reference (see {@link ToolGuardrailContent}) and puts it under {@link #REVIEWED}, so
 * no task before the review stores a copy for it.
 */
@Component
public class ToolGuardrailReviewTaskMapper implements TaskMapper {

    public static final String TASK_TYPE = "AGENT_TOOL_GUARDRAIL_REVIEW";

    /**
     * Input parameter: where the content comes from, and the guardrails of the tool before the one
     * under review (see {@link Pipeline#toInput()}). The reviewer does not get it.
     */
    public static final String PIPELINE = "pipeline";

    /** The input under which the reviewer gets the content that the guardrail checked. */
    public static final String REVIEWED = "llm_output";

    private final ParametersUtils parametersUtils;

    public ToolGuardrailReviewTaskMapper(ParametersUtils parametersUtils) {
        this.parametersUtils = parametersUtils;
    }

    @Override
    public String getTaskType() {
        return TASK_TYPE;
    }

    @Override
    public List<TaskModel> getMappedTasks(TaskMapperContext context) {
        WorkflowTask workflowTask = context.getWorkflowTask();
        WorkflowModel workflow = context.getWorkflowModel();
        Map<String, Object> input =
                parametersUtils.getTaskInputV2(
                        workflowTask.getInputParameters(), workflow, context.getTaskId(), null);
        input.put(
                REVIEWED,
                ToolGuardrailContent.computeContentForMappedTask(
                        input.remove(PIPELINE), workflow, workflowTask.getTaskReferenceName()));

        // As HumanTaskMapper.
        TaskModel review = context.createTaskModel();
        review.setTaskType(TASK_TYPE_HUMAN);
        review.setInputData(input);
        review.setStartTime(System.currentTimeMillis());
        review.setStatus(TaskModel.Status.IN_PROGRESS);
        return List.of(review);
    }
}
