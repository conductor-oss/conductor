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

import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolCallDecision.Input;
import org.springframework.stereotype.Component;

import com.netflix.conductor.core.execution.mapper.HumanTaskMapper;
import com.netflix.conductor.core.execution.mapper.TaskMapper;
import com.netflix.conductor.core.execution.mapper.TaskMapperContext;
import com.netflix.conductor.core.utils.ParametersUtils;
import com.netflix.conductor.model.TaskModel;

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

    private final HumanTaskMapper humanTaskMapper;

    public ToolCallApprovalTaskMapper(ParametersUtils parametersUtils) {
        this.humanTaskMapper = new HumanTaskMapper(parametersUtils);
    }

    @Override
    public String getTaskType() {
        return TASK_TYPE;
    }

    /**
     * The task as {@link HumanTaskMapper} maps it, with the calls that run in its input in place of
     * what the decision reads.
     */
    @Override
    public List<TaskModel> getMappedTasks(TaskMapperContext context) {
        TaskModel approval = humanTaskMapper.getMappedTasks(context).get(0);
        Map<String, Object> input = new HashMap<>(approval.getInputData());
        input.put(
                TOOL_CALLS,
                ToolCallDecision.decide(input.remove(DECISION), context.getWorkflowModel())
                        .get("toolCalls"));
        approval.setInputData(input);
        return List.of(approval);
    }
}
