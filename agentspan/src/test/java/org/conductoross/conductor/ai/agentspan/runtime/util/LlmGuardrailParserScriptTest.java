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

import java.util.Map;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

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
}
