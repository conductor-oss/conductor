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

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.common.metadata.agent.TerminationConfig;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.core.events.ScriptEvaluator;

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
    void aTokenLimitGetsTheAgentsTokenUsageSoFar() {
        TerminationConfig config =
                TerminationConfig.builder().type("token_usage").maxTotalTokens(1000).build();

        WorkflowTask task = TerminationCompiler.compileTermination(config, "agent", "agent_llm");

        assertThat(task.getInputParameters())
                .containsEntry("token_usage", "${agent_token_usage.output.result}");
    }

    @Test
    void aTokenLimitInsideACompositeAlsoGetsTheTokenUsage() {
        TerminationConfig config =
                TerminationConfig.builder()
                        .type("or")
                        .conditions(
                                List.of(
                                        TerminationConfig.builder()
                                                .type("text_mention")
                                                .text("DONE")
                                                .build(),
                                        TerminationConfig.builder()
                                                .type("token_usage")
                                                .maxTotalTokens(1000)
                                                .build()))
                        .build();

        assertThat(TerminationCompiler.usesTokenUsage(config)).isTrue();
        assertThat(
                        TerminationCompiler.compileTermination(config, "agent", "agent_llm")
                                .getInputParameters())
                .containsKey("token_usage");
    }

    @Test
    void otherTerminationsGetNoTokenUsage() {
        TerminationConfig config =
                TerminationConfig.builder().type("max_message").maxMessages(10).build();

        assertThat(TerminationCompiler.usesTokenUsage(config)).isFalse();
        assertThat(
                        TerminationCompiler.compileTermination(config, "agent", "agent_llm")
                                .getInputParameters())
                .doesNotContainKey("token_usage");
    }

    @Test
    void theTokenUsageTaskReadsItsOwnPreviousTotalAndTheLlmUsage() {
        WorkflowTask task = TerminationCompiler.compileTokenUsage("my_agent", "my_agent_llm");

        assertThat(task.getType()).isEqualTo("INLINE");
        assertThat(task.getTaskReferenceName()).isEqualTo("my_agent_token_usage");
        assertThat(task.getInputParameters())
                .containsEntry("evaluatorType", "graaljs")
                .containsEntry("previous", "${my_agent_token_usage.output.result}")
                .containsEntry("promptTokens", "${my_agent_llm.output.promptTokens}")
                .containsEntry("completionTokens", "${my_agent_llm.output.completionTokens}")
                .containsEntry("tokenUsed", "${my_agent_llm.output.tokenUsed}");
    }

    @Test
    void theFirstTurnCountsOnlyItsOwnUsage() {
        Map<String, Object> input = new HashMap<>();
        input.put("previous", null);
        input.put("promptTokens", 100);
        input.put("completionTokens", 20);
        input.put("tokenUsed", 125);

        assertThat(tokenUsage(input))
                .containsEntry("prompt_tokens", 100)
                .containsEntry("completion_tokens", 20)
                .containsEntry("total_tokens", 125);
    }

    @Test
    void aLaterTurnAddsItsUsageToTheTotalSoFar() {
        Map<String, Object> input = new HashMap<>();
        input.put(
                "previous",
                Map.of("prompt_tokens", 100, "completion_tokens", 20, "total_tokens", 125));
        input.put("promptTokens", 300);
        input.put("completionTokens", 40);
        input.put("tokenUsed", 340);

        assertThat(tokenUsage(input))
                .containsEntry("prompt_tokens", 400)
                .containsEntry("completion_tokens", 60)
                .containsEntry("total_tokens", 465);
    }

    @Test
    void withoutATotalFromTheProviderPromptAndCompletionAreAdded() {
        Map<String, Object> input = new HashMap<>();
        input.put("promptTokens", 300);
        input.put("completionTokens", 40);
        input.put("tokenUsed", 0);

        assertThat(tokenUsage(input)).containsEntry("total_tokens", 340);
    }

    @Test
    void aTurnWithoutUsageAddsNothing() {
        Map<String, Object> input = new HashMap<>();
        input.put(
                "previous",
                Map.of("prompt_tokens", 100, "completion_tokens", 20, "total_tokens", 125));

        assertThat(tokenUsage(input))
                .containsEntry("prompt_tokens", 100)
                .containsEntry("completion_tokens", 20)
                .containsEntry("total_tokens", 125);
    }

    /** Runs the token usage script the way the INLINE task does. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> tokenUsage(Map<String, Object> input) {
        Map<String, Object> result =
                (Map<String, Object>)
                        ScriptEvaluator.eval(TerminationCompiler.tokenUsageScript(), input);
        // Numbers come back as Integer or Double, depending on the value.
        Map<String, Object> asInts = new HashMap<>();
        result.forEach((k, v) -> asInts.put(k, ((Number) v).intValue()));
        return asInts;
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
