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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolCallDecision.Input;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.TurnOutputs;
import org.conductoross.conductor.ai.agentspan.runtime.util.JavaScriptBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

/**
 * Decides which tool calls of a turn run (CCOR-13900), as the INLINE task of {@link
 * JavaScriptBuilder#resolveToolCallsScript()} did, from data that it reads by reference (see {@link
 * ToolCallDecision}).
 *
 * <p>Its output has the keys of the output of that task, but it names the calls instead of copying
 * them: {@link #CALLS} gives the reference name and the tool name of each call that runs, and
 * {@link #FIXED_CALLS} the reference name of each call that a guardrail fixed. The task that builds
 * the fork input, and the history mapper, work out the arguments by reference (see {@link
 * ToolForkInputTask} and {@link #computeFixedCalls}). With {@link #KEEP_CALLS}, the output also has
 * {@code toolCalls}, the calls with their arguments, for the approval gate, which gets them as
 * input.
 */
@Component(ToolCallDecisionTask.TASK_TYPE)
public class ToolCallDecisionTask extends InlineByReferenceTask {

    public static final String TASK_TYPE = "AGENT_TOOL_CALL_DECISION";

    /** Input: what the decision reads (see {@link Input#toInput()}). */
    public static final String DECISION = "decision";

    /** Input: true when the output keeps {@code toolCalls}, the calls that run with arguments. */
    public static final String KEEP_CALLS = "keep_calls";

    /** Output key under {@code result}: the reference name and tool name of each call that runs. */
    public static final String CALLS = "calls";

    /** Output key under {@code result}: the reference name of each call that a guardrail fixed. */
    public static final String FIXED_CALLS = "fixed_calls";

    private static final Logger LOGGER = LoggerFactory.getLogger(ToolCallDecisionTask.class);

    public ToolCallDecisionTask() {
        super(TASK_TYPE);
    }

    @Override
    protected Object computeResult(WorkflowModel workflow, TaskModel task) {
        Map<String, Object> input = task.getInputData();
        Map<String, Object> decision =
                ToolCallDecision.decide(
                        Input.fromInput(input.get(DECISION)), TurnOutputs.of(workflow, task));
        Map<String, Object> result = new LinkedHashMap<>(decision);
        result.put(CALLS, nameCalls(decision.get("toolCalls")));
        // The fixed arguments stay where the guardrail stored them (CCOR-13900).
        Object fixed = result.remove(JavaScriptBuilder.TOOL_CALL_OVERRIDES);
        result.put(FIXED_CALLS, fixed instanceof Map<?, ?> map ? namesOf(map) : List.of());
        if (!Boolean.TRUE.equals(input.get(KEEP_CALLS))) {
            result.remove("toolCalls");
        }
        return result;
    }

    /**
     * The arguments that each fixed call of the turn of {@code task} ran with, by call reference,
     * worked out again by reference: the map {@link JavaScriptBuilder#TOOL_CALL_OVERRIDES} that
     * {@code task}, a completed decision task, did not store. Empty when no guardrail fixed a call,
     * and when it cannot be worked out: the model then sees the arguments it sent.
     */
    public static Map<String, Object> computeFixedCalls(WorkflowModel workflow, TaskModel task) {
        if (!(task.getOutputData().get("result") instanceof Map<?, ?> result)
                || !(result.get(FIXED_CALLS) instanceof List<?> fixed)
                || fixed.isEmpty()) {
            return Map.of();
        }
        try {
            Map<String, Object> decision =
                    ToolCallDecision.decide(
                            Input.fromInput(task.getInputData().get(DECISION)),
                            TurnOutputs.of(workflow, task));
            Map<String, Object> calls = new HashMap<>();
            if (decision.get(JavaScriptBuilder.TOOL_CALL_OVERRIDES) instanceof Map<?, ?> map) {
                map.forEach((ref, arguments) -> calls.put(String.valueOf(ref), arguments));
            }
            return calls;
        } catch (RuntimeException e) {
            LOGGER.error(
                    "Cannot work out the fixed tool calls of task {} in workflow {}",
                    task.getTaskId(),
                    workflow.getWorkflowId(),
                    e);
            return Map.of();
        }
    }

    private static List<String> namesOf(Map<?, ?> map) {
        return map.keySet().stream().map(String::valueOf).toList();
    }

    /** The reference name and the tool name of each call, without its arguments. */
    private static List<Map<String, Object>> nameCalls(Object toolCalls) {
        List<Map<String, Object>> names = new ArrayList<>();
        if (toolCalls instanceof List<?> calls) {
            for (Object call : calls) {
                if (call instanceof Map<?, ?> map) {
                    Map<String, Object> name = new HashMap<>();
                    name.put("taskReferenceName", map.get("taskReferenceName"));
                    name.put("name", map.get("name"));
                    names.add(name);
                }
            }
        }
        return names;
    }
}
