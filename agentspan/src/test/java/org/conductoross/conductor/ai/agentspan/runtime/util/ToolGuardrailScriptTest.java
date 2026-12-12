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
package org.conductoross.conductor.ai.agentspan.runtime.util;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.netflix.conductor.core.events.ScriptEvaluator;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs the tool guardrail scripts in the production evaluator, with Java collections as input (as
 * the INLINE task gives them).
 */
class ToolGuardrailScriptTest {

    @SuppressWarnings("unchecked")
    private static Map<String, Object> eval(String script, Map<String, Object> input) {
        return (Map<String, Object>) ScriptEvaluator.eval(script, input);
    }

    private static Map<String, Object> toolCall(String name, Map<String, Object> args) {
        Map<String, Object> call = new HashMap<>();
        call.put("name", name);
        call.put("taskReferenceName", "call_1");
        call.put("inputParameters", new HashMap<>(args));
        return call;
    }

    private static Map<String, Object> guard(String onFail, Object fixedOutput) {
        Map<String, Object> g = new HashMap<>();
        g.put("passed", false);
        g.put("on_fail", onFail);
        g.put("message", "Blocked.");
        g.put("fixed_output", fixedOutput);
        g.put("guardrail_name", "g");
        return g;
    }

    private static Map<String, Object> passed() {
        return new HashMap<>(Map.of("passed", true, "on_fail", "pass"));
    }

    // ── resolveGuardedToolCallsScript ───────────────────────────────────

    @Test
    void passedGuardrailsRunTheOriginalCalls() {
        Map<String, Object> out =
                eval(
                        JavaScriptBuilder.resolveGuardedToolCallsScript(),
                        Map.of(
                                "toolCalls", List.of(toolCall("db", Map.of("q", "SELECT 1"))),
                                "guards", List.of(passed())));

        assertThat(out.get("run")).isEqualTo(true);
        assertThat(String.valueOf(out.get("toolCalls"))).contains("SELECT 1");
    }

    @Test
    void retrySkipsTheCalls() {
        Map<String, Object> out =
                eval(
                        JavaScriptBuilder.resolveGuardedToolCallsScript(),
                        Map.of(
                                "toolCalls", List.of(toolCall("db", Map.of("q", "DROP TABLE x"))),
                                "guards", List.of(guard("retry", null))));

        assertThat(out.get("run")).isEqualTo(false);
    }

    @Test
    void fixRunsTheCallsWithTheFixedArguments() {
        Map<String, Object> out =
                eval(
                        JavaScriptBuilder.resolveGuardedToolCallsScript(),
                        Map.of(
                                "toolCalls",
                                List.of(
                                        toolCall(
                                                "proc",
                                                Map.of("data", "DANGER", "method", "proc"))),
                                "guards",
                                List.of(
                                        guard(
                                                "fix",
                                                "Tool: proc\nArguments: {\"data\":\"SAFE\"}\n---"))));

        assertThat(out.get("run")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> args =
                (Map<String, Object>)
                        ((Map<String, Object>) ((List<?>) out.get("toolCalls")).get(0))
                                .get("inputParameters");
        assertThat(args).containsEntry("data", "SAFE").containsEntry("method", "proc");
    }

    @Test
    void fixThatCannotBeParsedSkipsTheCalls() {
        Map<String, Object> out =
                eval(
                        JavaScriptBuilder.resolveGuardedToolCallsScript(),
                        Map.of(
                                "toolCalls", List.of(toolCall("proc", Map.of("data", "DANGER"))),
                                "guards", List.of(guard("fix", "something else"))));

        assertThat(out.get("run")).isEqualTo(false);
    }

    // ── formatToolResultsScript ─────────────────────────────────────────

    private static Map<String, Object> joinEntry(String tool, Object result) {
        Map<String, Object> entry = new HashMap<>();
        entry.put("_agent_tool_name", tool);
        entry.put("_agent_tool_output", new HashMap<>(Map.of("result", result)));
        return entry;
    }

    @Test
    void oneToolResultIsFormattedAsItsText() {
        Map<String, Object> join = new HashMap<>();
        join.put("call_1_0__1", joinEntry("fetch", "SENSITIVE data"));

        Map<String, Object> out =
                eval(JavaScriptBuilder.formatToolResultsScript(), Map.of("joinOutput", join));

        assertThat(out.get("formatted")).isEqualTo("SENSITIVE data");
    }

    @Test
    void severalToolResultsAreFormattedAsBlocks() {
        Map<String, Object> join = new HashMap<>();
        join.put("call_1_0__1", joinEntry("fetch", "one"));
        join.put("call_2_0__1", joinEntry("lookup", Map.of("ssn", "123")));

        Map<String, Object> out =
                eval(JavaScriptBuilder.formatToolResultsScript(), Map.of("joinOutput", join));

        assertThat((String) out.get("formatted"))
                .contains("Tool: fetch\nResult: one")
                .contains("Tool: lookup\nResult: {\"result\":{\"ssn\":\"123\"}}");
    }

    // ── applyToolOutputGuardrailsScript ─────────────────────────────────

    private static Map<String, Object> apply(Map<String, Object> guard) {
        Map<String, Object> join = new HashMap<>();
        join.put("call_1_0__1", joinEntry("fetch", "SENSITIVE data"));
        Map<String, Object> input = new HashMap<>();
        input.put("joinOutput", join);
        input.put("guards", new ArrayList<>(List.of(guard)));
        input.put("overrides", new HashMap<>(Map.of("call_0_0__1", "earlier")));
        return eval(JavaScriptBuilder.applyToolOutputGuardrailsScript(), input);
    }

    @Test
    @SuppressWarnings("unchecked")
    void fixReplacesTheToolResultAndRecordsTheOverride() {
        Map<String, Object> out = apply(guard("fix", "[REDACTED] data"));

        assertThat(String.valueOf(out.get("joinOutput")))
                .contains("[REDACTED] data")
                .doesNotContain("SENSITIVE");
        assertThat((Map<String, Object>) out.get("overrides"))
                .containsEntry("call_1_0__1", "[REDACTED] data")
                .containsEntry("call_0_0__1", "earlier");
    }

    @Test
    void retryReplacesTheToolResultWithABlockedMessage() {
        Map<String, Object> out = apply(guard("retry", null));

        assertThat(String.valueOf(out.get("joinOutput")))
                .contains("blocked by guardrail g: Blocked.")
                .doesNotContain("SENSITIVE");
    }

    @Test
    @SuppressWarnings("unchecked")
    void passedGuardrailKeepsTheToolResult() {
        Map<String, Object> out = apply(passed());

        assertThat(String.valueOf(out.get("joinOutput"))).contains("SENSITIVE data");
        assertThat((Map<String, Object>) out.get("overrides")).doesNotContainKey("call_1_0__1");
    }
}
