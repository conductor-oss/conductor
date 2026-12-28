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

import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Location;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Pipeline;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.TurnOutputs;
import org.conductoross.conductor.ai.agentspan.runtime.util.JavaScriptBuilder;

import com.netflix.conductor.model.WorkflowModel;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Which tool calls of a turn run, decided from the verdicts of the call guardrails of the tools
 * (CCOR-13900).
 *
 * <p>It runs {@link JavaScriptBuilder#resolveToolCallsScript()}, the script of the INLINE task that
 * made this decision, in memory. It reads the data of that script where the turn stored it: the
 * calls of the model, and the verdict, human review and content of each guardrail pipeline (see
 * {@link ToolGuardrailContent}). So it decides as that task did, and no task stores a copy of the
 * calls for it.
 */
public final class ToolCallDecision {

    private static final String RESOLVE = JavaScriptBuilder.resolveToolCallsScript();

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ToolCallDecision() {}

    /**
     * What the decision reads: where the calls of the model are, and the call guardrail pipeline of
     * each tool that has call guardrails.
     */
    public record Input(Location calls, List<Pipeline> pipelines) {

        public Input {
            pipelines = pipelines == null ? List.of() : List.copyOf(pipelines);
        }

        /**
         * This input as the value of a task input: maps and lists of task names and paths, and an
         * expression for the id of each task (see {@link Pipeline#toInput()}).
         */
        public Map<String, Object> toInput() {
            Input withIds =
                    new Input(
                            ToolGuardrailContent.withId(calls),
                            pipelines.stream().map(Pipeline::withIdExpressions).toList());
            return MAPPER.convertValue(withIds, new TypeReference<Map<String, Object>>() {});
        }

        /** The outputs of the turn that this input reads, from its calls on (CCOR-13900). */
        public TurnOutputs readTurn(WorkflowModel workflow) {
            List<Location> locations = new ArrayList<>();
            locations.add(calls);
            pipelines.forEach(pipeline -> locations.addAll(pipeline.locations()));
            return TurnOutputs.of(workflow, calls, locations);
        }

        /** The input in a task input value that {@link #toInput()} made. */
        public static Input fromInput(Object input) {
            return MAPPER.convertValue(input, Input.class);
        }
    }

    /**
     * The decision of {@code input}, a decision input of a resolved task input ({@link
     * Input#toInput()}), in the turn that it reads.
     */
    public static Map<String, Object> decide(Object input, WorkflowModel workflow) {
        Input decision = Input.fromInput(input);
        return decide(decision, decision.readTurn(workflow));
    }

    /**
     * The decision, as the INLINE task gave it: {@code run}, {@code toolCalls} (the calls that run,
     * with the arguments that a guardrail fixed), {@code blocked}, the summary {@link
     * ToolGuardrailContent#DECISIONS}, and the maps {@link JavaScriptBuilder#TOOL_CALL_OVERRIDES}
     * and {@link JavaScriptBuilder#BLOCKED_CALLS}.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> decide(Input input, TurnOutputs outputs) {
        Object calls = ToolGuardrailContent.readValue(input.calls(), outputs);
        List<Map<String, Object>> groups = new ArrayList<>();
        for (Pipeline pipeline : input.pipelines()) {
            groups.add(ToolGuardrailContent.readGroupForDecision(pipeline, calls, outputs));
        }
        Map<String, Object> scriptInput = new HashMap<>();
        scriptInput.put("toolCalls", calls);
        scriptInput.put("groups", groups);
        Map<String, Object> decision =
                new LinkedHashMap<>(
                        (Map<String, Object>) ToolGuardrailContent.evaluate(RESOLVE, scriptInput));
        decision.put(
                ToolGuardrailContent.DECISIONS,
                ToolGuardrailContent.nameDecisions(
                        decision.get(ToolGuardrailContent.DECISIONS), input.pipelines(), outputs));
        return decision;
    }
}
