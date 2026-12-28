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

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.core.events.ScriptEvaluator;

import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** Runs the LLM guardrail parser script on judge outputs. */
class LlmGuardrailParserScriptTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String JUDGE_REJECTS =
            "{\"passed\": false, \"reason\": \"It contains alice@example.com.\"}";
    private Context graalCtx;

    @BeforeEach
    void setUp() {
        graalCtx = Context.newBuilder("js").allowAllAccess(true).build();
    }

    @AfterEach
    void tearDown() {
        graalCtx.close();
    }

    private Map<?, ?> parse(String script, String judgeOutput) throws Exception {
        String input = MAPPER.writeValueAsString(Map.of("llm_result", judgeOutput, "iteration", 1));
        Value v = graalCtx.eval("js", "var $ = " + input + "; JSON.stringify(" + script + ");");
        return MAPPER.readValue(v.asString(), Map.class);
    }

    @Test
    void withoutAFailMessageTheJudgesReasonIsTheMessage() throws Exception {
        Map<?, ?> verdict =
                parse(
                        JavaScriptBuilder.llmGuardrailParserScript("retry", 3, "no_pii"),
                        JUDGE_REJECTS);

        assertThat(verdict.get("passed")).isEqualTo(false);
        assertThat(verdict.get("message")).isEqualTo("It contains alice@example.com.");
    }

    @Test
    void aFailMessageReplacesTheJudgesReason() throws Exception {
        Map<?, ?> verdict =
                parse(
                        JavaScriptBuilder.llmGuardrailParserScript(
                                "retry", 3, "no_pii", "the result breaks this policy: No PII."),
                        JUDGE_REJECTS);

        assertThat(verdict.get("passed")).isEqualTo(false);
        assertThat(verdict.get("message")).isEqualTo("the result breaks this policy: No PII.");
        assertThat(verdict.get("judge_reason")).isEqualTo("It contains alice@example.com.");
        assertThat(verdict.get("on_fail")).isEqualTo("retry");
    }

    @Test
    void aPassIsUnchangedByAFailMessage() throws Exception {
        Map<?, ?> verdict =
                parse(
                        JavaScriptBuilder.llmGuardrailParserScript(
                                "retry", 3, "no_pii", "the result breaks this policy: No PII."),
                        "{\"passed\": true, \"reason\": \"fine\"}");

        assertThat(verdict.get("passed")).isEqualTo(true);
        assertThat(verdict.get("message")).isEqualTo("");
    }

    // ── only the boolean true is a pass ──────────────────────────────────
    //
    // The judge's reply reaches the parser as a map when the server parsed the JSON of the reply.
    // These tests run the script through the engine of the INLINE task (ScriptEvaluator, with its
    // restricted host access), with the input types that the engine gets at runtime.

    private static final String NO_VERDICT =
            "no_pii returned no verdict: its passed field is not true or false";

    @Test
    void passedThatIsNotABooleanFailsAndFollowsOnFail() {
        for (Object passed : new Object[] {"false", "true", "yes", 1, 0}) {
            Map<String, Object> verdict =
                    parseOnServer(Map.of("passed", passed, "reason", "It contains an SSN."), 1);

            assertThat(verdict.get("passed")).as("passed=%s", passed).isEqualTo(false);
            assertThat(verdict.get("on_fail")).as("passed=%s", passed).isEqualTo("retry");
            assertThat(verdict.get("should_continue")).as("passed=%s", passed).isEqualTo(true);
            assertThat(verdict.get("message")).as("passed=%s", passed).isEqualTo(NO_VERDICT);
        }
    }

    @Test
    void replyWithoutPassedFails() {
        Map<String, Object> nullPassed = new HashMap<>();
        nullPassed.put("passed", null);
        nullPassed.put("reason", "fine");

        for (Map<String, Object> reply :
                List.<Map<String, Object>>of(Map.of("reason", "fine"), nullPassed)) {
            Map<String, Object> verdict = parseOnServer(reply, 1);

            assertThat(verdict.get("passed")).as("%s", reply).isEqualTo(false);
            assertThat(verdict.get("on_fail")).as("%s", reply).isEqualTo("retry");
            assertThat(verdict.get("message")).as("%s", reply).isEqualTo(NO_VERDICT);
        }
    }

    @Test
    void replyThatIsNotAnObjectFails() {
        for (Object reply : new Object[] {"not json", "false", "true", "42", 42, true}) {
            Map<String, Object> verdict = parseOnServer(reply, 1);

            assertThat(verdict.get("passed")).as("reply=%s", reply).isEqualTo(false);
            assertThat(verdict.get("on_fail")).as("reply=%s", reply).isEqualTo("retry");
            assertThat(verdict.get("message"))
                    .as("reply=%s", reply)
                    .isEqualTo("Unparseable LLM response");
        }
        Map<String, Object> verdict = parseOnServer(null, 1);
        assertThat(verdict.get("passed")).isEqualTo(false);
        assertThat(verdict.get("on_fail")).isEqualTo("retry");
    }

    @Test
    void replyWithoutAVerdictRaisesWhenTheRetriesAreUsedUp() {
        Map<String, Object> verdict = parseOnServer(Map.of("passed", "false"), 3);

        assertThat(verdict.get("passed")).isEqualTo(false);
        assertThat(verdict.get("on_fail")).isEqualTo("raise");
        assertThat(verdict.get("should_continue")).isEqualTo(false);
    }

    @Test
    void booleanVerdictsKeepTheirMeaning() {
        Map<String, Object> pass = parseOnServer(Map.of("passed", true, "reason", "fine"), 1);
        assertThat(pass.get("passed")).isEqualTo(true);
        assertThat(pass.get("on_fail")).isEqualTo("pass");

        Map<String, Object> fail =
                parseOnServer(Map.of("passed", false, "reason", "It contains an SSN."), 1);
        assertThat(fail.get("passed")).isEqualTo(false);
        assertThat(fail.get("on_fail")).isEqualTo("retry");
        assertThat(fail.get("message")).isEqualTo("It contains an SSN.");
    }

    @Test
    void textReplyWithAJsonVerdictIsParsed() throws Exception {
        assertThat(parseOnServer("{\"passed\": true}", 1).get("passed")).isEqualTo(true);
        assertThat(parseOnServer("{\"passed\": \"true\"}", 1).get("passed")).isEqualTo(false);
        String script = JavaScriptBuilder.llmGuardrailParserScript("retry", 3, "no_pii");
        assertThat(parse(script, "{\"passed\": \"false\"}").get("passed")).isEqualTo(false);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseOnServer(Object judgeReply, int iteration) {
        Map<String, Object> input = new HashMap<>();
        input.put("llm_result", judgeReply);
        input.put("iteration", iteration);
        return (Map<String, Object>)
                ScriptEvaluator.eval(
                        JavaScriptBuilder.llmGuardrailParserScript("retry", 3, "no_pii"), input);
    }
}
