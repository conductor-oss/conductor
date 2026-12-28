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
package org.conductoross.conductor.ai.agentspan.runtime.compiler;

import java.util.List;

import org.conductoross.conductor.common.metadata.agent.TerminationConfig;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.metadata.workflow.WorkflowTask;

import static org.assertj.core.api.Assertions.*;

class TerminationCompilerTest {

    @Test
    void testTextMention() {
        TerminationConfig config =
                TerminationConfig.builder()
                        .type("text_mention")
                        .text("DONE")
                        .caseSensitive(false)
                        .build();

        WorkflowTask task = TerminationCompiler.compileTermination(config, "agent", "agent_llm");

        // Termination is now a SIMPLE worker task (Python runtime evaluates the condition)
        assertThat(task.getType()).isEqualTo("SIMPLE");
        assertThat(task.getName()).isEqualTo("agent_termination");
        assertThat(task.getTaskReferenceName()).isEqualTo("agent_termination");
        assertThat(task.getInputParameters()).containsKey("result");
        assertThat(task.getInputParameters()).containsKey("iteration");
    }

    @Test
    void testStopMessage() {
        TerminationConfig config =
                TerminationConfig.builder().type("stop_message").stopMessage("TERMINATE").build();

        WorkflowTask task = TerminationCompiler.compileTermination(config, "agent", "agent_llm");
        assertThat(task.getType()).isEqualTo("SIMPLE");
        assertThat(task.getName()).isEqualTo("agent_termination");
        // Input binds to LLM output and loop iteration
        assertThat((String) task.getInputParameters().get("result")).contains("agent_llm");
        assertThat((String) task.getInputParameters().get("iteration")).contains("agent_loop");
    }

    @Test
    void testMaxMessage() {
        TerminationConfig config =
                TerminationConfig.builder().type("max_message").maxMessages(10).build();

        WorkflowTask task = TerminationCompiler.compileTermination(config, "agent", "agent_llm");
        assertThat(task.getType()).isEqualTo("SIMPLE");
        assertThat(task.getName()).isEqualTo("agent_termination");
    }

    @Test
    void aTerminationThatReadsUsageGetsItFromTheLoopsTokenCheck() {
        TerminationConfig config =
                and(
                        TerminationConfig.builder().type("max_message").maxMessages(10).build(),
                        TerminationConfig.builder()
                                .type("token_usage")
                                .maxTotalTokens(1000)
                                .build());

        WorkflowTask task = TerminationCompiler.compileTermination(config, "agent", "agent_llm");

        assertThat(task.getInputParameters())
                .containsEntry("token_usage", "${agent_loop_token_stop_when.output.token_usage}")
                .containsEntry(
                        "elapsed_seconds", "${agent_loop_token_stop_when.output.elapsed_seconds}");
    }

    @Test
    void aConversationTerminationThatReadsTheTimeGetsTheOutputsOfItsLoop() {
        TerminationConfig config =
                and(
                        TerminationConfig.builder().type("text_mention").text("DONE").build(),
                        TerminationConfig.builder().type("time_limit").maxSeconds(60).build());

        WorkflowTask task =
                TerminationCompiler.compileTerminationForConversation(config, "team", "team_loop");

        assertThat(task.getInputParameters())
                .containsEntry("token_usage", "${team_loop_token_stop_when.output.token_usage}")
                .containsEntry(
                        "elapsed_seconds", "${team_loop_token_stop_when.output.elapsed_seconds}");
    }

    @Test
    void aTerminationThatReadsNoUsageGetsNoCheckOutputs() {
        TerminationConfig text =
                TerminationConfig.builder().type("text_mention").text("DONE").build();

        assertThat(
                        TerminationCompiler.compileTermination(text, "agent", "agent_llm")
                                .getInputParameters())
                .doesNotContainKeys("token_usage", "elapsed_seconds");
        assertThat(
                        TerminationCompiler.compileTerminationForConversation(
                                        text, "team", "team_loop")
                                .getInputParameters())
                .doesNotContainKeys("token_usage", "elapsed_seconds");
    }

    private static TerminationConfig and(TerminationConfig... conditions) {
        return TerminationConfig.builder().type("and").conditions(List.of(conditions)).build();
    }

    @Test
    void onlyExecutionLimitsNeedNoWorker() {
        TerminationConfig tokens =
                TerminationConfig.builder().type("token_usage").maxTotalTokens(1000).build();
        TerminationConfig tokensOrTokens =
                TerminationConfig.builder()
                        .type("or")
                        .conditions(
                                List.of(
                                        tokens,
                                        TerminationConfig.builder()
                                                .type("token_usage")
                                                .maxPromptTokens(500)
                                                .build()))
                        .build();

        assertThat(TerminationCompiler.needsWorker(null)).isFalse();
        assertThat(TerminationCompiler.needsWorker(tokens)).isFalse();
        assertThat(TerminationCompiler.needsWorker(tokensOrTokens)).isFalse();
    }

    @Test
    void anyOtherConditionNeedsTheWorker() {
        TerminationConfig text =
                TerminationConfig.builder().type("text_mention").text("DONE").build();
        TerminationConfig tokens =
                TerminationConfig.builder().type("token_usage").maxTotalTokens(1000).build();

        assertThat(TerminationCompiler.needsWorker(text)).isTrue();
        assertThat(
                        TerminationCompiler.needsWorker(
                                TerminationConfig.builder()
                                        .type("or")
                                        .conditions(List.of(text, tokens))
                                        .build()))
                .isTrue();
        assertThat(
                        TerminationCompiler.needsWorker(
                                TerminationConfig.builder()
                                        .type("and")
                                        .conditions(List.of(tokens, tokens))
                                        .build()))
                .isTrue();
    }

    @Test
    void testAndComposite() {
        TerminationConfig config =
                TerminationConfig.builder()
                        .type("and")
                        .conditions(
                                List.of(
                                        TerminationConfig.builder()
                                                .type("text_mention")
                                                .text("DONE")
                                                .build(),
                                        TerminationConfig.builder()
                                                .type("max_message")
                                                .maxMessages(5)
                                                .build()))
                        .build();

        WorkflowTask task = TerminationCompiler.compileTermination(config, "agent", "agent_llm");
        assertThat(task.getType()).isEqualTo("SIMPLE");
        assertThat(task.getName()).isEqualTo("agent_termination");
    }

    @Test
    void testStopWhen() {
        WorkflowTask task = TerminationCompiler.compileStopWhen("my_stop", "agent", "agent_llm");

        assertThat(task.getType()).isEqualTo("SIMPLE");
        assertThat(task.getName()).isEqualTo("my_stop");
        assertThat(task.getTaskReferenceName()).isEqualTo("agent_stop_when");
        // Inputs bind to LLM result, loop iteration, and messages (stop_when needs conversation
        // history)
        assertThat((String) task.getInputParameters().get("result"))
                .contains("agent_llm.output.result");
        assertThat((String) task.getInputParameters().get("iteration"))
                .contains("agent_loop.output.iteration");
        assertThat((String) task.getInputParameters().get("messages"))
                .contains("agent_llm.input.messages");
    }

    @Test
    void testBuildTerminationScript_textMention() {
        // The script builder is still used for reference/documentation, validate it works
        TerminationConfig config =
                TerminationConfig.builder()
                        .type("text_mention")
                        .text("DONE")
                        .caseSensitive(false)
                        .build();

        String script = TerminationCompiler.buildTerminationScript(config);
        assertThat(script).contains("toLowerCase");
        assertThat(script).contains("DONE");
        assertThat(script).contains("should_continue");
    }

    @Test
    void testBuildTerminationScript_andComposite() {
        TerminationConfig config =
                TerminationConfig.builder()
                        .type("and")
                        .conditions(
                                List.of(
                                        TerminationConfig.builder()
                                                .type("text_mention")
                                                .text("DONE")
                                                .build(),
                                        TerminationConfig.builder()
                                                .type("max_message")
                                                .maxMessages(5)
                                                .build()))
                        .build();

        String script = TerminationCompiler.buildTerminationScript(config);
        assertThat(script).contains("should_continue");
        assertThat(script).contains("allTerminate");
    }
}
