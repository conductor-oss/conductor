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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.core.execution.evaluators.GraalJSEvaluator;

import static org.assertj.core.api.Assertions.assertThat;

class StateMergeScriptTest {

    private static Value merge(Context context, Map<String, Object> join) {
        context.getBindings("js").putMember("join", join);
        return context.eval(
                "js",
                "var $={currentState:{done:['a']},joinOutput:join};"
                        + JavaScriptBuilder.stateMergeScript());
    }

    @Test
    void toolResultsHoldThisTurnOnly() {
        try (Context context = Context.newBuilder("js").allowAllAccess(true).build()) {
            Value first =
                    merge(
                            context,
                            Map.of(
                                    "read_file_0",
                                    Map.of(
                                            "_agent_tool_name",
                                            "read_file",
                                            "content",
                                            "page one")));
            Value second =
                    merge(
                            context,
                            Map.of(
                                    "web_search_0",
                                    Map.of("_agent_tool_name", "web_search", "hits", 3)));

            assertThat(first.getMember("toolResults").getArraySize()).isEqualTo(1);
            Value results = second.getMember("toolResults");
            assertThat(results.getArraySize()).isEqualTo(1);
            assertThat(results.getArrayElement(0).getMember("name").asString())
                    .isEqualTo("web_search");
        }
    }

    @Test
    void largeResultsStayInTheTaskOutput() {
        try (Context context = Context.newBuilder("js").allowAllAccess(true).build()) {
            Value out =
                    merge(
                            context,
                            Map.of(
                                    "read_file_0",
                                    Map.of("_agent_tool_name", "read_file", "content", "short"),
                                    "read_file_1",
                                    Map.of(
                                            "_agent_tool_name",
                                            "read_file",
                                            "content",
                                            "x".repeat(2000))));
            Value results = out.getMember("toolResults");
            assertThat(results.getArraySize()).isEqualTo(2);
            for (int i = 0; i < 2; i++) {
                Value entry = results.getArrayElement(i);
                String ref = entry.getMember("taskReferenceName").asString();
                assertThat(entry.getMember("name").asString()).isEqualTo("read_file");
                if (ref.equals("read_file_0")) {
                    assertThat(entry.getMember("size").asInt()).isLessThan(1024);
                    Map<?, ?> output = entry.getMember("output").asHostObject();
                    assertThat(output.get("content")).isEqualTo("short");
                } else {
                    assertThat(ref).isEqualTo("read_file_1");
                    assertThat(entry.getMember("size").asInt()).isGreaterThan(2000);
                    assertThat(entry.hasMember("output")).isFalse();
                    assertThat(entry.hasMember("preview")).isFalse();
                }
            }
        }
    }

    @Test
    void sizeIsTheLengthOfTheRuleText() {
        Map<String, Object> small = new LinkedHashMap<>();
        small.put("text", "quote \" slash \\ tab \t line \n bell \u0007 caf\u00e9");
        small.put("count", 3);
        small.put("ratio", 1.5);
        small.put("ok", true);
        small.put("missing", null);
        small.put("rows", List.of(Map.of("id", 1), List.of("a", "b")));
        Map<String, Object> large = new LinkedHashMap<>(small);
        large.put("content", "line\n".repeat(600));
        String largeText = "said \"ok\"\n" + "word ".repeat(300);

        try (Context context = Context.newBuilder("js").allowAllAccess(true).build()) {
            Map<String, Object> join = new LinkedHashMap<>();
            join.put("small_0", small);
            join.put("large_0", large);
            join.put("text_0", largeText);
            Value results = merge(context, join).getMember("toolResults");

            // A map's text is its Java form; a string is its own text.
            Value smallEntry = results.getArrayElement(0);
            assertThat(smallEntry.getMember("size").asInt()).isEqualTo(small.toString().length());
            assertThat(smallEntry.hasMember("output")).isTrue();

            Value largeEntry = results.getArrayElement(1);
            assertThat(largeEntry.getMember("size").asInt()).isEqualTo(large.toString().length());
            assertThat(largeEntry.hasMember("output")).isFalse();

            Value textEntry = results.getArrayElement(2);
            assertThat(textEntry.getMember("size").asInt()).isEqualTo(largeText.length());
            assertThat(textEntry.hasMember("output")).isFalse();
            for (int i = 0; i < 3; i++) {
                assertThat(results.getArrayElement(i).hasMember("matched"))
                        .as("no rules, no matches")
                        .isFalse();
            }
        }
    }

    @Test
    void matchedListsTheRulesTheWholeResultContains() {
        Map<String, Object> large = new LinkedHashMap<>();
        large.put("body", "x".repeat(2000));
        large.put("status", "approved");
        large.put("tags", List.of("a", "b"));
        List<Map<String, String>> rules =
                List.of(
                        Map.of("toolName", "review", "resultContains", "APPROVED"),
                        Map.of("toolName", "review", "resultContains", "status=approved"),
                        Map.of("toolName", "review", "resultContains", "tags=[a, b]"),
                        Map.of("toolName", "review", "resultContains", "declined"),
                        Map.of("toolName", "other", "resultContains", "approved"));

        try (Context context = Context.newBuilder("js").allowAllAccess(true).build()) {
            Map<String, Object> join = new LinkedHashMap<>();
            join.put("review_0", Map.of("_agent_tool_name", "review", "_agent_tool_output", large));
            join.put(
                    "search_0",
                    Map.of("_agent_tool_name", "search", "_agent_tool_output", "approved"));
            context.getBindings("js").putMember("join", join);
            context.getBindings("js").putMember("rules", rules);
            Value results =
                    context.eval(
                                    "js",
                                    "var $={currentState:{},joinOutput:join,toolResultRules:rules};"
                                            + JavaScriptBuilder.stateMergeScript())
                            .getMember("toolResults");

            // The rule text is the Java text of the whole map, matched ignoring case.
            Value review = results.getArrayElement(0);
            assertThat(review.hasMember("output")).isFalse();
            assertThat(review.getMember("matched").as(List.class))
                    .containsExactly("APPROVED", "status=approved", "tags=[a, b]");
            assertThat(results.getArrayElement(1).hasMember("matched"))
                    .as("no rule watches this tool")
                    .isFalse();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void ruleTextIsTheJavaTextUnderTheServerHostAccessPolicy() {
        // The server runs scripts with restricted host access, which hides Java toString.
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "approved");
        result.put("count", 3);
        result.put("missing", null);
        result.put("tags", List.of("a", "b"));
        result.put("rows", List.of(Map.of("id", 1)));
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("currentState", new LinkedHashMap<>());
        input.put(
                "joinOutput",
                Map.of(
                        "review_0",
                        Map.of("_agent_tool_name", "review", "_agent_tool_output", result)));
        input.put(
                "toolResultRules",
                List.of(
                        Map.of("toolName", "review", "resultContains", "status=approved"),
                        Map.of("toolName", "review", "resultContains", "tags=[a, b]"),
                        Map.of("toolName", "review", "resultContains", "rows=[{id=1}]"),
                        Map.of("toolName", "review", "resultContains", "object")));

        Map<String, Object> merged =
                (Map<String, Object>)
                        new GraalJSEvaluator()
                                .evaluate(JavaScriptBuilder.stateMergeScript(), input);

        Map<String, Object> review = ((List<Map<String, Object>>) merged.get("toolResults")).get(0);
        assertThat(((Number) review.get("size")).intValue()).isEqualTo(result.toString().length());
        assertThat((List<Object>) review.get("matched"))
                .containsExactly("status=approved", "tags=[a, b]", "rows=[{id=1}]");
    }

    /**
     * After the result guardrails, the state merge reads the results that the apply task replaced,
     * when it replaced some, and the JOIN output otherwise (CCOR-13900).
     */
    @Test
    @SuppressWarnings("unchecked")
    void stateMergeReadsTheAppliedResultsWhenThereAreSome() {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("currentState", Map.of());
        input.put("joinOutput", Map.of("c1_0", toolOutput("lookup", "SECRET-1")));
        input.put("appliedJoinOutput", Map.of("c1_0", toolOutput("lookup", "[blocked]")));

        String merged =
                String.valueOf(
                        ((Map<String, Object>)
                                        new GraalJSEvaluator()
                                                .evaluate(
                                                        JavaScriptBuilder.stateMergeScript(),
                                                        input))
                                .get("toolResults"));

        assertThat(merged).contains("[blocked]").doesNotContain("SECRET-1");
    }

    @Test
    @SuppressWarnings("unchecked")
    void stateMergeReadsTheJoinOutputWhenTheApplyTaskReplacedNothing() {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("currentState", Map.of());
        input.put("joinOutput", Map.of("c1_0", toolOutput("lookup", "row 1")));
        input.put("appliedJoinOutput", null);

        String merged =
                String.valueOf(
                        ((Map<String, Object>)
                                        new GraalJSEvaluator()
                                                .evaluate(
                                                        JavaScriptBuilder.stateMergeScript(),
                                                        input))
                                .get("toolResults"));

        assertThat(merged).contains("row 1");
    }

    private static Map<String, Object> toolOutput(String tool, String result) {
        return Map.of("_agent_tool_name", tool, "_agent_tool_output", Map.of("result", result));
    }

    @Test
    void stateUpdatesMergeIntoTheCurrentState() {
        try (Context context = Context.newBuilder("js").allowAllAccess(true).build()) {
            Value out =
                    merge(
                            context,
                            Map.of(
                                    "note_0",
                                    Map.of(
                                            "_agent_tool_name",
                                            "note",
                                            "_state_updates",
                                            Map.of("done", java.util.List.of("b"), "topic", "x"))));
            Value state = out.getMember("mergedState");
            assertThat(state.getMember("done").getArraySize()).isEqualTo(2);
            assertThat(state.getMember("topic").asString()).isEqualTo("x");
        }
    }
}
