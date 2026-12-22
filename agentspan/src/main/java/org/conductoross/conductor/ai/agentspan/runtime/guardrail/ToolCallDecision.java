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
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Check;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Content;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Location;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Pipeline;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.TurnOutputs;
import org.conductoross.conductor.ai.agentspan.runtime.util.JavaScriptBuilder;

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
         * This input as the value of a task input: maps and lists of task names and paths, with no
         * {@code ${...}} expression (see {@link Pipeline#toInput()}).
         */
        public Map<String, Object> toInput() {
            return MAPPER.convertValue(this, new TypeReference<Map<String, Object>>() {});
        }

        /** The input in a task input value that {@link #toInput()} made. */
        public static Input fromInput(Object input) {
            return MAPPER.convertValue(input, Input.class);
        }
    }

    /**
     * The decision, as the INLINE task gave it: {@code run}, {@code toolCalls} (the calls that run,
     * with the arguments that a guardrail fixed), {@code blocked}, and the maps {@link
     * JavaScriptBuilder#TOOL_CALL_OVERRIDES} and {@link JavaScriptBuilder#BLOCKED_CALLS}.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> decide(Input input, TurnOutputs outputs) {
        List<Map<String, Object>> groups = new ArrayList<>();
        for (Pipeline pipeline : input.pipelines()) {
            Content content =
                    ToolGuardrailContent.computeContentBefore(
                            pipeline, pipeline.checks().size(), outputs);
            List<Object> guards = new ArrayList<>();
            List<Object> humans = new ArrayList<>();
            for (Check check : pipeline.checks()) {
                guards.add(ToolGuardrailContent.readValue(check.verdict(), outputs));
                // As the INLINE task got it: an empty value for a guardrail without human review.
                humans.add(
                        check.review() == null
                                ? ""
                                : ToolGuardrailContent.readValue(check.review(), outputs));
            }
            Map<String, Object> group = new HashMap<>();
            group.put("tool", pipeline.tool());
            group.put("guards", guards);
            group.put("humans", humans);
            group.put("content", content.text());
            group.put("changed", content.changed());
            groups.add(group);
        }
        Map<String, Object> scriptInput = new HashMap<>();
        scriptInput.put("toolCalls", ToolGuardrailContent.readValue(input.calls(), outputs));
        scriptInput.put("groups", groups);
        return (Map<String, Object>) ToolGuardrailContent.evaluate(RESOLVE, scriptInput);
    }
}
