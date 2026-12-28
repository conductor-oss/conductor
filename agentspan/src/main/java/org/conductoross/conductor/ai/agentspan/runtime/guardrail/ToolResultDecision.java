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
 * The results of a turn after the result guardrails of the tools (CCOR-13900).
 *
 * <p>It runs {@link JavaScriptBuilder#applyToolResultsScript()}, the script of the INLINE task that
 * applied the verdicts, in memory. It reads the data of that script where the turn stored it: the
 * JOIN output, the calls that ran, and the verdict, human review and content of each guardrail
 * pipeline (see {@link ToolGuardrailContent}). So it gives the results that task gave, and no task
 * stores a copy of them for it.
 */
public final class ToolResultDecision {

    private static final String APPLY = JavaScriptBuilder.applyToolResultsScript();

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ToolResultDecision() {}

    /**
     * What the decision reads: where the calls that ran are (for their reference names and tool
     * names), where the results are (the JOIN output), and the result guardrail pipeline of each
     * tool that has result guardrails.
     */
    public record Input(Location calls, Location results, List<Pipeline> pipelines) {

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
                            ToolGuardrailContent.withId(results),
                            pipelines.stream().map(Pipeline::withIdExpressions).toList());
            return MAPPER.convertValue(withIds, new TypeReference<Map<String, Object>>() {});
        }

        /** The outputs of the turn that this input reads, from its calls on (CCOR-13900). */
        public TurnOutputs readTurn(WorkflowModel workflow) {
            List<Location> locations = new ArrayList<>();
            locations.add(calls);
            locations.add(results);
            pipelines.forEach(pipeline -> locations.addAll(pipeline.locations()));
            return TurnOutputs.of(workflow, calls, locations);
        }

        /** The input in a task input value that {@link #toInput()} made. */
        public static Input fromInput(Object input) {
            return MAPPER.convertValue(input, Input.class);
        }
    }

    /**
     * The results after the guardrails of {@code input}, a decision input of a resolved task input
     * ({@link Input#toInput()}), in the turn that it reads.
     */
    public static Map<String, Object> apply(Object input, WorkflowModel workflow) {
        Input decision = Input.fromInput(input);
        return apply(decision, decision.readTurn(workflow));
    }

    /**
     * The results after the guardrails, as the INLINE task gave them: {@code joinOutput} (the JOIN
     * output with the replaced results), the summary {@link ToolGuardrailContent#DECISIONS} and
     * {@link JavaScriptBuilder#TOOL_RESULT_OVERRIDES} (the text that replaced each result).
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> apply(Input input, TurnOutputs outputs) {
        Object calls = ToolGuardrailContent.readValue(input.calls(), outputs);
        List<Map<String, Object>> groups = new ArrayList<>();
        for (Pipeline pipeline : input.pipelines()) {
            groups.add(ToolGuardrailContent.readGroupForDecision(pipeline, calls, outputs));
        }
        Map<String, Object> scriptInput = new HashMap<>();
        scriptInput.put("joinOutput", ToolGuardrailContent.readValue(input.results(), outputs));
        scriptInput.put("toolCalls", calls);
        scriptInput.put("groups", groups);
        Map<String, Object> decision =
                new LinkedHashMap<>(
                        (Map<String, Object>) ToolGuardrailContent.evaluate(APPLY, scriptInput));
        decision.put(
                ToolGuardrailContent.DECISIONS,
                ToolGuardrailContent.nameDecisions(
                        decision.get(ToolGuardrailContent.DECISIONS), input.pipelines(), outputs));
        return decision;
    }
}
