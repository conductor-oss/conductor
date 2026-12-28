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

    // ── The excerpt of a failed check (CCOR-13900) ─────────────────────────────

    /** A passing verdict has no excerpt: it stores nothing of the content. */
    @Test
    void passingVerdictHasNoMatch() {
        assertThat(check("No marker here.")).doesNotContainKey("match");
    }

    /**
     * Block mode: the excerpt has up to 80 characters on each side of the match, and the match
     * masked. It says where the match is and how long it is.
     */
    @Test
    void blockedTextIsMaskedInTheExcerpt() {
        String content = "a".repeat(100) + "MARKER42" + "b".repeat(100);

        assertThat(check(content).get("match"))
                .isEqualTo(
                        Map.of(
                                "pattern",
                                0,
                                "at",
                                100,
                                "length",
                                8,
                                "excerpt",
                                "..."
                                        + "a".repeat(80)
                                        + "[match: 8 chars]"
                                        + "b".repeat(80)
                                        + "..."));
    }

    /** No {@code ...} on a side where the excerpt reaches the start or the end of the text. */
    @Test
    void excerptAtTheStartOrTheEndOfTheTextHasNoEllipsisThere() {
        assertThat(excerptOf(check("MARKER1 short tail"))).isEqualTo("[match: 7 chars] short tail");
        assertThat(excerptOf(check("head MARKER1"))).isEqualTo("head [match: 7 chars]");
    }

    @Test
    void longMatchIsMaskedWhole() {
        String content = "x MARKER" + "9".repeat(500) + " y";

        Map<?, ?> match = (Map<?, ?>) check(content).get("match");

        assertThat(match.get("length")).isEqualTo(506);
        assertThat(match.get("excerpt")).isEqualTo("x [match: 506 chars] y");
    }

    /**
     * The context of the excerpt can hold other matches: of the same pattern, or of another block
     * pattern. Each is masked too. The first pattern that matches, in pattern order, is the one
     * that the excerpt is about.
     */
    @Test
    void everyMatchOfEveryBlockPatternIsMaskedInTheExcerpt() {
        String content = "pre SECRET-abc mid MARKER1 post MARKER22 end";

        Map<?, ?> match = (Map<?, ?>) checkWith(TWO_PATTERNS, "block", content).get("match");

        assertThat(match.get("pattern")).isEqualTo(0);
        assertThat(match.get("at")).isEqualTo(content.indexOf("MARKER1"));
        assertThat(match.get("excerpt"))
                .isEqualTo("pre [match: 10 chars] mid [match: 7 chars] post [match: 8 chars] end");
    }

    /** A match that starts before the context and runs into it is masked whole. */
    @Test
    void matchThatRunsIntoTheContextIsMaskedWhole() {
        String content = "SECRET-" + "q".repeat(100) + " MARKER1";

        assertThat(excerptOf(checkWith(TWO_PATTERNS, "block", content)))
                .isEqualTo("[match: 107 chars] [match: 7 chars]");
    }

    /** Masks can make the excerpt longer than its text: it is cut to 200 characters at most. */
    @Test
    void excerptIsAtMost200Characters() {
        String content = "SECRET-a.".repeat(20) + "MARKER1" + ".SECRET-b".repeat(20);

        String excerpt = excerptOf(checkWith(TWO_PATTERNS, "block", content));

        assertThat(excerpt.length()).isLessThanOrEqualTo(200);
        assertThat(excerpt).startsWith("...").endsWith("...").contains("[match: 7 chars]");
        assertThat(excerpt.replaceAll("\\[match: \\d+ chars]", "")).doesNotContain("SECRET");
    }

    /**
     * A text with very many matches before the one of the excerpt: the excerpt gives the masked
     * match only, so that it never shows an unmasked match that it did not look for.
     */
    @Test
    void excerptWithTooManyMatchesToMaskGivesTheMaskOnly() {
        String content = "SECRET-y ".repeat(15000) + "MARKER1";

        assertThat(excerptOf(checkWith(TWO_PATTERNS, "block", content)))
                .isEqualTo("...[match: 7 chars]");
    }

    /** Allow mode: nothing matched, so the excerpt is the start of the text. */
    @Test
    void allowModeShowsTheStartOfTheText() {
        String allowOk = "[\"^OK\"]";

        assertThat(checkWith(allowOk, "allow", "x".repeat(200)).get("match"))
                .isEqualTo(mapWithNullPattern("x".repeat(160) + "..."));
        assertThat(checkWith(allowOk, "allow", "nope").get("match"))
                .isEqualTo(mapWithNullPattern("nope"));
    }

    /** Content that is not a string is checked as its JSON text, and excerpted from that text. */
    @Test
    void jsonContentIsExcerptedFromItsJsonText() {
        Map<?, ?> match = (Map<?, ?>) check(Map.of("result", "has MARKER7 inside")).get("match");

        assertThat(match.get("excerpt")).isEqualTo("{\"result\":\"has [match: 7 chars] inside\"}");
        assertThat(match.get("at")).isEqualTo("{\"result\":\"has ".length());
    }

    private static final String TWO_PATTERNS = "[\"MARKER\\\\d+\", \"SECRET-[a-z]+\"]";

    private static String excerptOf(Map<String, Object> verdict) {
        assertThat(verdict.get("passed")).isEqualTo(false);
        return String.valueOf(((Map<?, ?>) verdict.get("match")).get("excerpt"));
    }

    private static Map<String, Object> mapWithNullPattern(String excerpt) {
        Map<String, Object> match = new HashMap<>();
        match.put("pattern", null);
        match.put("excerpt", excerpt);
        return match;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> checkWith(String patternsJson, String mode, Object content) {
        Map<String, Object> input = new HashMap<>();
        input.put("content", content);
        input.put("iteration", 0);
        input.put("toolCalls", List.of());
        String script =
                JavaScriptBuilder.regexGuardrailScript(
                        patternsJson, mode, "raise", "Not allowed.", 3, "check");
        return (Map<String, Object>) ScriptEvaluator.eval(script, input);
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
