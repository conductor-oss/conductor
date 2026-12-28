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

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.netflix.conductor.core.events.ScriptEvaluator;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The regex guardrail checks the text of the content, also when the content is not a string. An
 * agent's answer that is valid JSON reaches the guardrail as a map: the server parses JSON-shaped
 * replies. Runs the generated script through the engine of the INLINE task, with the input types
 * that the engine gets at runtime.
 */
class RegexGuardrailContentTest {

    private static final String BLOCK_MARKER = "[\"MARKER\\\\d+\"]";

    @Test
    void answerParsedAsJsonIsCheckedAsText() {
        // The model echoed a tool result: {"result":"The marker value is MARKER42, query: test"}.
        Map<String, Object> answer = Map.of("result", "The marker value is MARKER42, query: test");

        Map<String, Object> verdict = check(answer);

        assertThat(verdict.get("passed")).isEqualTo(false);
        assertThat(verdict.get("on_fail")).isEqualTo("raise");
    }

    @Test
    void nestedListsAndMapsAreCheckedAsText() {
        Map<String, Object> answer = Map.of("items", List.of(Map.of("code", "MARKER7")));

        assertThat(check(answer).get("passed")).isEqualTo(false);
    }

    @Test
    void parsedAnswerWithoutTheBlockedTextPasses() {
        assertThat(check(Map.of("result", "No marker here.")).get("passed")).isEqualTo(true);
    }

    @Test
    void textAnswerIsCheckedAsBefore() {
        assertThat(check("The marker value is MARKER42.").get("passed")).isEqualTo(false);
        assertThat(check("No marker here.").get("passed")).isEqualTo(true);
    }

    /**
     * Every verdict says how many characters the guardrail tested ({@code checked_chars}): a
     * guardrail that reads its content by reference does not store it, so this shows that it saw
     * the content (CCOR-13900).
     */
    @Test
    void everyVerdictSaysHowManyCharactersItChecked() {
        assertThat(checkedChars(check("No marker here."))).isEqualTo("No marker here.".length());
        assertThat(checkedChars(check("The marker value is MARKER42.")))
                .isEqualTo("The marker value is MARKER42.".length());
        // Content that is not a string is tested as its JSON text.
        assertThat(checkedChars(check(Map.of("result", "No marker here."))))
                .isEqualTo("{\"result\":\"No marker here.\"}".length());
    }

    /** An output guardrail does not judge a tool-call turn: it checked nothing. */
    @Test
    void toolCallTurnChecksNoCharacters() {
        Map<String, Object> input = new HashMap<>();
        input.put("content", "");
        input.put("iteration", 0);
        input.put("toolCalls", List.of(Map.of("name", "db")));

        Map<String, Object> verdict = evaluate(input);

        assertThat(verdict.get("passed")).isEqualTo(true);
        assertThat(checkedChars(verdict)).isZero();
    }

    private static int checkedChars(Map<String, Object> verdict) {
        assertThat(verdict).containsKey("checked_chars");
        return ((Number) verdict.get("checked_chars")).intValue();
    }

    private static Map<String, Object> check(Object content) {
        Map<String, Object> input = new HashMap<>();
        input.put("content", content);
        input.put("iteration", 0);
        input.put("toolCalls", List.of());
        return evaluate(input);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> evaluate(Map<String, Object> input) {
        String script =
                JavaScriptBuilder.regexGuardrailScript(
                        BLOCK_MARKER, "block", "raise", "Contains a marker.", 3, "no_marker");
        return (Map<String, Object>) ScriptEvaluator.eval(script, input);
    }
}
