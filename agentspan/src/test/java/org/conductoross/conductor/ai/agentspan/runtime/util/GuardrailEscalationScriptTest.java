/*
 * Copyright 2025 Conductor Authors.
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

import java.util.List;
import java.util.Map;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.core.events.ScriptEvaluator;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Engine-level validation of {@link JavaScriptBuilder#customGuardrailNormalizeScript()}.
 *
 * <ul>
 *   <li>executes the real script via GraalJS -- no LLM, no workflow executor
 *   <li>same evaluator as production ({@code evaluatorType: graaljs})
 *   <li>proves escalation logic itself, independent of compiler wiring ({@code
 *       GuardrailCompilerTest})
 * </ul>
 *
 * <p>Regression coverage:
 *
 * <ul>
 *   <li>tool-guardrail retry never escalated (compiler fed constant iteration "1")
 *   <li>upstream pair -- agent-level iteration ref + fix->raise-only-when-no-fixed-output
 *   <li>compiler wires the retry count of the guardrail as iteration (not the loop turn) -- this
 *       script turns {@code iteration >= max_retries} into {@code on_fail: 'raise'}
 * </ul>
 */
class GuardrailEscalationScriptTest {

    private Context graalCtx;

    @BeforeEach
    void setUp() {
        graalCtx = Context.newBuilder("js").allowAllAccess(true).build();
    }

    @AfterEach
    void tearDown() {
        graalCtx.close();
    }

    private Value normalize(String dollarJs) {
        String script =
                "var $ = " + dollarJs + "; " + JavaScriptBuilder.customGuardrailNormalizeScript();
        return graalCtx.eval("js", script);
    }

    // ── retry -> raise escalation (the G12 fix this validates) ────────

    @Test
    void retryBelowMaxRetriesStaysRetryAndContinues() {
        Value result =
                normalize(
                        "{worker_output: {on_fail: 'retry'}, guardrail_name: 'g', "
                                + "default_on_fail: 'retry', iteration: 2, max_retries: 3}");

        assertThat(result.getMember("on_fail").asString()).isEqualTo("retry");
        assertThat(result.getMember("should_continue").asBoolean()).isTrue();
    }

    @Test
    void retryAtMaxRetriesEscalatesToRaiseAndStops() {
        Value result =
                normalize(
                        "{worker_output: {on_fail: 'retry'}, guardrail_name: 'g', "
                                + "default_on_fail: 'retry', iteration: 3, max_retries: 3}");

        assertThat(result.getMember("on_fail").asString()).isEqualTo("raise");
        assertThat(result.getMember("should_continue").asBoolean()).isFalse();
    }

    @Test
    void retryPastMaxRetriesAlsoEscalates() {
        Value result =
                normalize(
                        "{worker_output: {on_fail: 'retry'}, guardrail_name: 'g', "
                                + "default_on_fail: 'retry', iteration: 25, max_retries: 3}");

        assertThat(result.getMember("on_fail").asString()).isEqualTo("raise");
    }

    // ── fix -> raise only when there is no fixed_output (the 190c727f guard) ──

    @Test
    void fixWithFixedOutputNeverEscalatesRegardlessOfIteration() {
        Value result =
                normalize(
                        "{worker_output: {on_fail: 'fix', fixed_output: 'REDACTED'}, "
                                + "guardrail_name: 'g', default_on_fail: 'retry', "
                                + "iteration: 99, max_retries: 1}");

        assertThat(result.getMember("on_fail").asString()).isEqualTo("fix");
        assertThat(result.getMember("fixed_output").asString()).isEqualTo("REDACTED");
    }

    @Test
    void fixWithoutFixedOutputEscalatesToRaise() {
        Value result =
                normalize(
                        "{worker_output: {on_fail: 'fix'}, guardrail_name: 'g', "
                                + "default_on_fail: 'retry', iteration: 1, max_retries: 3}");

        assertThat(result.getMember("on_fail").asString()).isEqualTo("raise");
    }

    // ── tripwire-style (e.g. OpenAI-guardrails) raw output takes the same coercion ──

    @Test
    void tripwireTriggeredRetryEscalatesAtMaxRetries() {
        Value result =
                normalize(
                        "{worker_output: {tripwire_triggered: true, output_info: 'blocked'}, "
                                + "guardrail_name: 'g', default_on_fail: 'retry', "
                                + "iteration: 2, max_retries: 2}");

        assertThat(result.getMember("on_fail").asString()).isEqualTo("raise");
        assertThat(result.getMember("should_continue").asBoolean()).isFalse();
    }

    @Test
    void tripwireNotTriggeredPassesRegardlessOfIteration() {
        Value result =
                normalize(
                        "{worker_output: {tripwire_triggered: false}, guardrail_name: 'g', "
                                + "default_on_fail: 'retry', iteration: 99, max_retries: 1}");

        assertThat(result.getMember("passed").asBoolean()).isTrue();
        assertThat(result.getMember("on_fail").isNull()).isTrue();
    }

    @Test
    void camelCaseTripwireIsReadToo() {
        Value triggered =
                normalize(
                        "{worker_output: {tripwireTriggered: true, outputInfo: 'pii'}, "
                                + "guardrail_name: 'g', default_on_fail: 'retry', iteration: 0, "
                                + "max_retries: 3}");
        assertThat(triggered.getMember("passed").asBoolean()).isFalse();
        assertThat(triggered.getMember("on_fail").asString()).isEqualTo("retry");
        assertThat(triggered.getMember("message").asString()).isEqualTo("pii");

        Value clear =
                normalize(
                        "{worker_output: {tripwireTriggered: false}, guardrail_name: 'g', "
                                + "default_on_fail: 'retry', iteration: 0, max_retries: 3}");
        assertThat(clear.getMember("passed").asBoolean()).isTrue();
    }

    @Test
    void tripwireThatIsNotTrueOrFalseHasNoVerdictAndRaises() {
        for (String field : new String[] {"tripwire_triggered", "tripwireTriggered"}) {
            for (String value : new String[] {"'true'", "'false'", "1", "0", "null"}) {
                Value result =
                        normalize(
                                "{worker_output: {"
                                        + field
                                        + ": "
                                        + value
                                        + ", output_info: 'pii'}, guardrail_name: 'g', "
                                        + "default_on_fail: 'retry', iteration: 0, max_retries: 3}");
                String as = field + "=" + value;
                assertThat(result.getMember("passed").asBoolean()).as(as).isFalse();
                assertThat(result.getMember("on_fail").asString()).as(as).isEqualTo("raise");
                assertThat(result.getMember("should_continue").asBoolean()).as(as).isFalse();
                assertThat(result.getMember("message").asString())
                        .as(as)
                        .isEqualTo(
                                "g returned no verdict: its tripwire_triggered field is not true or false");
            }
        }
    }

    @Test
    void tripwireOutputWithoutTripwireTriggeredHasNoVerdictAndRaises() {
        for (String output :
                new String[] {
                    "{output_info: {reason: 'pii'}}", "{outputInfo: 'pii'}", "{output_info: null}"
                }) {
            Value result =
                    normalize(
                            "{worker_output: "
                                    + output
                                    + ", guardrail_name: 'g', default_on_fail: 'retry', "
                                    + "iteration: 0, max_retries: 3}");
            assertThat(result.getMember("passed").asBoolean()).as(output).isFalse();
            assertThat(result.getMember("on_fail").asString()).as(output).isEqualTo("raise");
            assertThat(result.getMember("message").asString())
                    .as(output)
                    .isEqualTo("g returned no verdict: its output has no tripwire_triggered field");
        }
    }

    @Test
    void tripwireSpellingsThatDisagreeTriggerTheTripwire() {
        Value result =
                normalize(
                        "{worker_output: {tripwire_triggered: false, tripwireTriggered: true}, "
                                + "guardrail_name: 'g', default_on_fail: 'retry', iteration: 0, "
                                + "max_retries: 3}");

        assertThat(result.getMember("passed").asBoolean()).isFalse();
        assertThat(result.getMember("on_fail").asString()).isEqualTo("retry");
    }

    /**
     * The same cases with the input types of the server: the worker output is a Java map, and the
     * script runs in the engine of the INLINE task (ScriptEvaluator, restricted host access).
     */
    @Test
    @SuppressWarnings("unchecked")
    void tripwireWithoutABooleanFromAWorkerOnTheServerHasNoVerdict() {
        for (Map<String, Object> workerOutput :
                List.of(
                        Map.<String, Object>of("tripwire_triggered", "true", "output_info", "pii"),
                        Map.<String, Object>of("output_info", Map.of("reason", "pii")))) {
            Map<String, Object> result =
                    (Map<String, Object>)
                            ScriptEvaluator.eval(
                                    JavaScriptBuilder.customGuardrailNormalizeScript(),
                                    Map.of(
                                            "worker_output",
                                            workerOutput,
                                            "guardrail_name",
                                            "pii_check",
                                            "default_on_fail",
                                            "retry",
                                            "max_retries",
                                            3));
            assertThat(result.get("passed")).as("%s", workerOutput).isEqualTo(false);
            assertThat(result.get("on_fail")).as("%s", workerOutput).isEqualTo("raise");
        }
    }

    // ── pass-through cases unaffected by iteration/max_retries ────────

    @Test
    void explicitPassIsNeverEscalated() {
        Value result =
                normalize(
                        "{worker_output: {passed: true, on_fail: 'pass'}, guardrail_name: 'g', "
                                + "default_on_fail: 'retry', iteration: 99, max_retries: 0}");

        assertThat(result.getMember("passed").asBoolean()).isTrue();
        assertThat(result.getMember("should_continue").asBoolean()).isFalse();
    }

    @Test
    void passingGuardrailWithFixPolicyPassesWithoutEscalatingToRaise() {
        // SDK custom guardrail returns passed: true along with configured on_fail: 'fix'
        Value result =
                normalize(
                        "{worker_output: {passed: true, on_fail: 'fix'}, guardrail_name: 'g', "
                                + "default_on_fail: 'retry', iteration: 99, max_retries: 1}");

        assertThat(result.getMember("passed").asBoolean()).isTrue();
        assertThat(result.getMember("on_fail").isNull()).isTrue();
        assertThat(result.getMember("should_continue").asBoolean()).isFalse();
    }

    @Test
    void passingGuardrailWithRetryPolicyPassesWithoutInjectingRetry() {
        Value result =
                normalize(
                        "{worker_output: {passed: true, on_fail: 'retry'}, guardrail_name: 'g', "
                                + "default_on_fail: 'retry', iteration: 99, max_retries: 1}");

        assertThat(result.getMember("passed").asBoolean()).isTrue();
        assertThat(result.getMember("on_fail").isNull()).isTrue();
        assertThat(result.getMember("should_continue").asBoolean()).isFalse();
    }

    @Test
    void passingGuardrailWithRaisePolicyPassesWithoutTerminating() {
        Value result =
                normalize(
                        "{worker_output: {passed: true, on_fail: 'raise'}, guardrail_name: 'g', "
                                + "default_on_fail: 'retry', iteration: 99, max_retries: 1}");

        assertThat(result.getMember("passed").asBoolean()).isTrue();
        assertThat(result.getMember("on_fail").isNull()).isTrue();
        assertThat(result.getMember("should_continue").asBoolean()).isFalse();
    }

    @Test
    void failingGuardrailWithExplicitPassedFalseAndFixPolicyAppliesFix() {
        Value result =
                normalize(
                        "{worker_output: {passed: false, on_fail: 'fix', fixed_output: 'REDACTED'}, "
                                + "guardrail_name: 'g', default_on_fail: 'retry', iteration: 1, max_retries: 3}");

        assertThat(result.getMember("passed").asBoolean()).isFalse();
        assertThat(result.getMember("on_fail").asString()).isEqualTo("fix");
        assertThat(result.getMember("fixed_output").asString()).isEqualTo("REDACTED");
        assertThat(result.getMember("should_continue").asBoolean()).isFalse();
    }

    @Test
    void failingGuardrailWithoutOnFailFollowsDefaultOnFailRaise() {
        Value result =
                normalize(
                        "{worker_output: {passed: false}, guardrail_name: 'g', "
                                + "default_on_fail: 'raise', iteration: 0, max_retries: 3}");

        assertThat(result.getMember("passed").asBoolean()).isFalse();
        assertThat(result.getMember("on_fail").asString()).isEqualTo("raise");
        assertThat(result.getMember("should_continue").asBoolean()).isFalse();
    }

    @Test
    void failingGuardrailWithoutOnFailFollowsDefaultOnFailRetry() {
        Value result =
                normalize(
                        "{worker_output: {passed: false}, guardrail_name: 'g', "
                                + "default_on_fail: 'retry', iteration: 1, max_retries: 3}");

        assertThat(result.getMember("passed").asBoolean()).isFalse();
        assertThat(result.getMember("on_fail").asString()).isEqualTo("retry");
        assertThat(result.getMember("should_continue").asBoolean()).isTrue();
    }

    @Test
    void nonBooleanPassedDoesNotCountAsPass() {
        Value nullPassed =
                normalize(
                        "{worker_output: {passed: null, on_fail: 'raise'}, guardrail_name: 'g', "
                                + "default_on_fail: 'retry', iteration: 0, max_retries: 3}");
        assertThat(nullPassed.getMember("passed").asBoolean()).isFalse();
        assertThat(nullPassed.getMember("on_fail").asString()).isEqualTo("raise");

        Value zeroPassed =
                normalize(
                        "{worker_output: {passed: 0, on_fail: 'raise'}, guardrail_name: 'g', "
                                + "default_on_fail: 'retry', iteration: 0, max_retries: 3}");
        assertThat(zeroPassed.getMember("passed").asBoolean()).isFalse();
        assertThat(zeroPassed.getMember("on_fail").asString()).isEqualTo("raise");
    }

    // ── an output without a verdict fails closed (decision D10) ──────────
    //
    // A custom guardrail worker that does not use an SDK wrapper can return any shape. Without a
    // verdict the server must not let the content through, and a retry would get the same answer,
    // so the result is raise. These tests run the normalize script of custom guardrails only. An
    // external guardrail does not go through it, so they do not cover external guardrails (see
    // Known issues in specs/agent-guardrails/tool-guardrails.md).

    @Test
    void passedThatIsNotTrueOrFalseHasNoVerdictAndRaises() {
        for (String passed : new String[] {"'yes'", "'true'", "1", "null"}) {
            Value result =
                    normalize(
                            "{worker_output: {passed: "
                                    + passed
                                    + ", on_fail: 'retry'}, guardrail_name: 'g', "
                                    + "default_on_fail: 'retry', iteration: 0, max_retries: 3}");
            assertThat(result.getMember("passed").asBoolean()).as(passed).isFalse();
            assertThat(result.getMember("on_fail").asString()).as(passed).isEqualTo("raise");
            assertThat(result.getMember("message").asString())
                    .as(passed)
                    .isEqualTo("g returned no verdict: its passed field is not true or false");
        }
    }

    @Test
    void nullWorkerOutputHasNoVerdictAndRaises() {
        assertNoVerdict("null");
    }

    @Test
    void emptyObjectHasNoVerdictAndRaises() {
        assertNoVerdict("{}");
    }

    @Test
    void objectWithUnknownFieldsHasNoVerdictAndRaises() {
        assertNoVerdict("{allowed: false, reason: 'card number'}");
        assertNoVerdict("{valid: true}");
    }

    @Test
    void outputThatIsNotAnObjectHasNoVerdictAndRaises() {
        assertNoVerdict("false");
        assertNoVerdict("'BLOCK'");
        assertNoVerdict("0");
    }

    @Test
    void resultWrapperWithoutAVerdictRaises() {
        assertNoVerdict("{result: false}");
        assertNoVerdict("{result: null}");
        assertNoVerdict("{result: {}}");
    }

    @Test
    void fixedOutputWithoutPassedOrOnFailHasNoVerdictAndRaises() {
        assertNoVerdict("{fixed_output: 'redacted'}");
        assertNoVerdict("{on_fail: null}");
    }

    @Test
    void noVerdictRaisesWhateverTheConfiguredOnFail() {
        for (String onFail : new String[] {"retry", "fix", "human", "raise"}) {
            Value result =
                    normalize(
                            "{worker_output: {}, guardrail_name: 'no_pii', default_on_fail: '"
                                    + onFail
                                    + "', iteration: 0, max_retries: 3}");
            assertThat(result.getMember("on_fail").asString()).as(onFail).isEqualTo("raise");
        }
    }

    @Test
    void sdkPassShapesStillPass() {
        // Every SDK wrapper sends passed and on_fail: 'pass' for a pass.
        Value sdkPass =
                normalize(
                        "{worker_output: {passed: true, message: '', on_fail: 'pass', fixed_output: null, "
                                + "guardrail_name: 'g', should_continue: false}, guardrail_name: 'g', "
                                + "default_on_fail: 'raise', iteration: 0, max_retries: 3}");
        assertThat(sdkPass.getMember("passed").asBoolean()).isTrue();

        Value onFailPass =
                normalize(
                        "{worker_output: {on_fail: 'pass'}, guardrail_name: 'g', "
                                + "default_on_fail: 'raise', iteration: 0, max_retries: 3}");
        assertThat(onFailPass.getMember("passed").asBoolean()).isTrue();

        Value wrappedPass =
                normalize(
                        "{worker_output: {result: {passed: true}}, guardrail_name: 'g', "
                                + "default_on_fail: 'raise', iteration: 0, max_retries: 3}");
        assertThat(wrappedPass.getMember("passed").asBoolean()).isTrue();
    }

    private void assertNoVerdict(String workerOutput) {
        Value result =
                normalize(
                        "{worker_output: "
                                + workerOutput
                                + ", guardrail_name: 'no_pii', default_on_fail: 'retry', "
                                + "iteration: 0, max_retries: 3}");

        assertThat(result.getMember("passed").asBoolean()).as(workerOutput).isFalse();
        assertThat(result.getMember("on_fail").asString()).as(workerOutput).isEqualTo("raise");
        assertThat(result.getMember("should_continue").asBoolean()).as(workerOutput).isFalse();
        assertThat(result.getMember("message").asString())
                .as(workerOutput)
                .isEqualTo("no_pii returned no verdict: its output has no passed or on_fail field");
    }

    // ── composition with the tool-call-turn short-circuit (Issue #1323 / PR #1352) ──
    //
    // compileGuardrailTasks binds both toolCalls (short-circuit, #1352) and
    // iteration/max_retries (escalation, this file) into the same normalize INLINE.
    // - short-circuit must win: tool-call turn = mid-tool-use, never raise
    // - even if iteration has already crossed max_retries
    // - matches script order: toolCalls check runs before escalate() is consulted

    @Test
    void toolCallTurnShortCircuitsPassEvenWhenIterationExceedsMaxRetries() {
        Value result =
                normalize(
                        "{worker_output: {on_fail: 'retry'}, guardrail_name: 'g', "
                                + "default_on_fail: 'retry', iteration: 5, max_retries: 1, "
                                + "toolCalls: [{name: 'search'}]}");

        assertThat(result.getMember("passed").asBoolean())
                .as("a tool-call turn must pass regardless of retry escalation state")
                .isTrue();
        assertThat(result.getMember("on_fail").isNull()).isTrue();
        assertThat(result.getMember("should_continue").asBoolean()).isFalse();
    }

    @Test
    void emptyToolCallsArrayDoesNotShortCircuitAndEscalationStillFires() {
        Value result =
                normalize(
                        "{worker_output: {on_fail: 'retry'}, guardrail_name: 'g', "
                                + "default_on_fail: 'retry', iteration: 3, max_retries: 3, "
                                + "toolCalls: []}");

        assertThat(result.getMember("on_fail").asString())
                .as(
                        "an empty toolCalls array is a genuine final turn -- escalation must still fire")
                .isEqualTo("raise");
    }

    // ── retry count of a guardrail (iteration) ─────────────────────────

    private Value run(String script, String dollarJs) {
        return graalCtx.eval("js", "var $ = " + dollarJs + "; " + script);
    }

    @Test
    void retryCountIsZeroBeforeTheFirstRetry() {
        assertThat(run(JavaScriptBuilder.guardrailRetriesScript(), "{retries: null}").asInt())
                .isZero();
        assertThat(run(JavaScriptBuilder.guardrailRetriesScript(), "{}").asInt()).isZero();
        assertThat(run(JavaScriptBuilder.guardrailRetriesScript(), "{retries: 2}").asInt())
                .isEqualTo(2);
    }

    @Test
    void retryCountGoesUpByOneOnEachRetry() {
        assertThat(run(JavaScriptBuilder.guardrailRetriesUpScript(), "{retries: null}").asInt())
                .isEqualTo(1);
        assertThat(run(JavaScriptBuilder.guardrailRetriesUpScript(), "{retries: 2}").asInt())
                .isEqualTo(3);
    }
}
