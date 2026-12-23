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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.TurnOutputs;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolResultDecision.Input;
import org.conductoross.conductor.ai.agentspan.runtime.util.JavaScriptBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

/**
 * Applies the result guardrails of a turn (CCOR-13900), as the INLINE task of {@link
 * JavaScriptBuilder#applyToolResultsScript()} did, from data that it reads by reference (see {@link
 * ToolResultDecision}).
 *
 * <p>Its output names the results that a guardrail replaced, instead of copying what replaced them
 * ({@link #REPLACED_RESULTS}). The state merge and the history mapper work out the results after
 * the guardrails by reference (see {@link ToolStateMergeTask} and {@link #computeReplacedResults}).
 */
@Component(ToolResultDecisionTask.TASK_TYPE)
public class ToolResultDecisionTask extends InlineByReferenceTask {

    public static final String TASK_TYPE = "AGENT_TOOL_RESULT_DECISION";

    /** Input: what the decision reads (see {@link Input#toInput()}). */
    public static final String DECISION = "decision";

    /**
     * Output key under {@code result}: the key in the JOIN output of each result that a guardrail
     * replaced, with its fix or with a message that it was blocked.
     */
    public static final String REPLACED_RESULTS = "replaced_results";

    /**
     * What the model sees in place of a replaced result when the replacement cannot be worked out:
     * never the result itself, which a guardrail rejected or fixed.
     */
    static final String UNAVAILABLE = "[A guardrail replaced this result.]";

    private static final Logger LOGGER = LoggerFactory.getLogger(ToolResultDecisionTask.class);

    public ToolResultDecisionTask() {
        super(TASK_TYPE);
    }

    @Override
    protected Object computeResult(WorkflowModel workflow, TaskModel task) {
        Map<String, Object> applied =
                ToolResultDecision.apply(
                        Input.fromInput(task.getInputData().get(DECISION)),
                        TurnOutputs.of(workflow, task));
        Map<String, Object> result = new LinkedHashMap<>();
        Object replaced = applied.get(JavaScriptBuilder.TOOL_RESULT_OVERRIDES);
        result.put(
                REPLACED_RESULTS,
                replaced instanceof Map<?, ?> map
                        ? map.keySet().stream().map(String::valueOf).toList()
                        : List.of());
        return result;
    }

    /**
     * The text that replaced each replaced result of the turn of {@code task}, by key in the JOIN
     * output, worked out again by reference: the map {@link
     * JavaScriptBuilder#TOOL_RESULT_OVERRIDES} that {@code task}, a completed decision task, did
     * not store. When it cannot be worked out, each replaced result gets {@link #UNAVAILABLE}.
     */
    public static Map<String, Object> computeReplacedResults(
            WorkflowModel workflow, TaskModel task) {
        if (!(task.getOutputData().get("result") instanceof Map<?, ?> result)
                || !(result.get(REPLACED_RESULTS) instanceof List<?> replaced)
                || replaced.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> texts = new HashMap<>();
        try {
            Map<String, Object> applied =
                    ToolResultDecision.apply(
                            Input.fromInput(task.getInputData().get(DECISION)),
                            TurnOutputs.of(workflow, task));
            if (applied.get(JavaScriptBuilder.TOOL_RESULT_OVERRIDES) instanceof Map<?, ?> map) {
                map.forEach((key, text) -> texts.put(String.valueOf(key), text));
            }
        } catch (RuntimeException e) {
            LOGGER.error(
                    "Cannot work out the replaced tool results of task {} in workflow {}",
                    task.getTaskId(),
                    workflow.getWorkflowId(),
                    e);
        }
        // Fail closed: a result that the decision replaced never shows as it was.
        replaced.forEach(key -> texts.putIfAbsent(String.valueOf(key), UNAVAILABLE));
        return texts;
    }
}
