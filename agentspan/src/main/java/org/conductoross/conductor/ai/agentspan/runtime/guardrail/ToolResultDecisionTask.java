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

import java.util.LinkedHashMap;
import java.util.Map;

import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.TurnOutputs;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolResultDecision.Input;
import org.conductoross.conductor.ai.agentspan.runtime.util.JavaScriptBuilder;
import org.springframework.stereotype.Component;

import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

/**
 * Applies the result guardrails of a turn (CCOR-13900), as the INLINE task of {@link
 * JavaScriptBuilder#applyToolResultsScript()} did, from data that it reads by reference (see {@link
 * ToolResultDecision}).
 *
 * <p>Its output is that of the INLINE task without {@code joinOutput}: the map {@link
 * JavaScriptBuilder#TOOL_RESULT_OVERRIDES}, which the history mapper reads. The state merge works
 * out the results after the guardrails by reference (see {@link ToolStateMergeTask}).
 */
@Component(ToolResultDecisionTask.TASK_TYPE)
public class ToolResultDecisionTask extends InlineByReferenceTask {

    public static final String TASK_TYPE = "AGENT_TOOL_RESULT_DECISION";

    /** Input: what the decision reads (see {@link Input#toInput()}). */
    public static final String DECISION = "decision";

    public ToolResultDecisionTask() {
        super(TASK_TYPE);
    }

    @Override
    protected Object computeResult(WorkflowModel workflow, TaskModel task) {
        Map<String, Object> applied =
                ToolResultDecision.apply(
                        Input.fromInput(task.getInputData().get(DECISION)),
                        TurnOutputs.of(workflow, task));
        Map<String, Object> result = new LinkedHashMap<>(applied);
        result.remove("joinOutput");
        return result;
    }
}
