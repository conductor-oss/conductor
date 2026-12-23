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

import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolCallDecision.Input;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.TurnOutputs;
import org.springframework.stereotype.Component;

import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.core.execution.mapper.TaskMapper;
import com.netflix.conductor.core.execution.mapper.TaskMapperContext;
import com.netflix.conductor.core.utils.ParametersUtils;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static com.netflix.conductor.common.metadata.tasks.TaskType.TASK_TYPE_HUMAN;

/**
 * Maps the approval of the tool calls that the call guardrails of a turn let run (CCOR-13900).
 *
 * <p>It maps the task as {@code HUMAN} would, so it runs and is answered as any approval. But it
 * builds the calls that the reviewer approves itself: it works out the calls that run by reference
 * (see {@link ToolCallDecision}), as the decision task of the turn did, and puts them under {@link
 * #TOOL_CALLS}. So the decision task does not store a copy of the calls for the approval.
 */
@Component
public class ToolCallApprovalTaskMapper implements TaskMapper {

    public static final String TASK_TYPE = "AGENT_TOOL_CALL_APPROVAL";

    /**
     * Input parameter: what the decision of the turn reads (see {@link Input#toInput()}). The
     * reviewer does not get it.
     */
    public static final String DECISION = "decision";

    /** The input under which the reviewer gets the calls to approve. */
    public static final String TOOL_CALLS = "tool_calls";

    private final ParametersUtils parametersUtils;

    public ToolCallApprovalTaskMapper(ParametersUtils parametersUtils) {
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
        Input decision = Input.fromInput(input.remove(DECISION));
        TurnOutputs turn =
                TurnOutputs.of(
                        workflow,
                        ToolGuardrailContent.findTurn(
                                workflow, workflowTask.getTaskReferenceName()));
        input.put(TOOL_CALLS, ToolCallDecision.decide(decision, turn).get("toolCalls"));

        // As HumanTaskMapper.
        TaskModel approval = context.createTaskModel();
        approval.setTaskType(TASK_TYPE_HUMAN);
        approval.setInputData(input);
        approval.setStartTime(System.currentTimeMillis());
        approval.setStatus(TaskModel.Status.IN_PROGRESS);
        return List.of(approval);
    }
}
