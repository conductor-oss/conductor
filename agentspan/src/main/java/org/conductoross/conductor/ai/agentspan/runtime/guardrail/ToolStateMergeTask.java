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
import java.util.Map;

import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.TurnOutputs;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolResultDecision.Input;
import org.conductoross.conductor.ai.agentspan.runtime.util.JavaScriptBuilder;
import org.springframework.stereotype.Component;

import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

/**
 * Merges the tool results of a turn into the agent state, after the result guardrails of the tools
 * (CCOR-13900). It runs the script of the INLINE task that it replaces ({@link
 * JavaScriptBuilder#stateMergeScript()}) with the same input, except {@code joinOutput}: it works
 * out the results after the guardrails by reference (see {@link ToolResultDecision}), as the
 * decision task of the turn did, instead of getting a copy of them.
 */
@Component(ToolStateMergeTask.TASK_TYPE)
public class ToolStateMergeTask extends InlineByReferenceTask {

    public static final String TASK_TYPE = "AGENT_TOOL_STATE_MERGE";

    /** Input: what the result decision of the turn reads (see {@link Input#toInput()}). */
    public static final String DECISION = "decision";

    /** Input: the script of the state merge INLINE task. */
    public static final String EXPRESSION = "expression";

    public ToolStateMergeTask() {
        super(TASK_TYPE);
    }

    @Override
    protected Object computeResult(WorkflowModel workflow, TaskModel task) {
        Map<String, Object> input = task.getInputData();
        Map<String, Object> applied =
                ToolResultDecision.apply(
                        Input.fromInput(input.get(DECISION)), TurnOutputs.of(workflow, task));
        Map<String, Object> scriptInput = new HashMap<>(input);
        scriptInput.remove(DECISION);
        scriptInput.put("joinOutput", applied.get("joinOutput"));
        return ToolGuardrailContent.evaluate((String) input.get(EXPRESSION), scriptInput);
    }
}
