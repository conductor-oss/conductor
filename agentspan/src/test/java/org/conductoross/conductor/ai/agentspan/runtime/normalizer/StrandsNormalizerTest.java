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
package org.conductoross.conductor.ai.agentspan.runtime.normalizer;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.agentspan.runtime.compiler.AgentCompiler;
import org.conductoross.conductor.common.metadata.agent.AgentConfig;
import org.conductoross.conductor.common.metadata.agent.ToolConfig;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;

import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.*;

class StrandsNormalizerTest {

    private final StrandsNormalizer normalizer = new StrandsNormalizer();
    private final AgentCompiler compiler = new AgentCompiler();

    @Test
    void frameworkIdIsStrands() {
        assertThat(normalizer.frameworkId()).isEqualTo("strands");
    }

    @Nested
    class Translate {

        @Test
        void mapsEveryFieldOfTheFixture() throws Exception {
            AgentConfig config = normalizer.normalize(fixture("translate-bedrock"));

            assertThat(config.getName()).isEqualTo("research_assistant");
            assertThat(config.getModel()).isEqualTo("bedrock/global.anthropic.claude-sonnet-4-6");
            assertThat(config.getInstructions()).isEqualTo("You are a research assistant.");
            assertThat(config.getTemperature()).isEqualTo(0.2);
            assertThat(config.getMaxTokens()).isEqualTo(4096);
            assertThat(config.getMetadata()).isNull();

            assertThat(config.getTools()).hasSize(1);
            ToolConfig tool = config.getTools().get(0);
            assertThat(tool.getName()).isEqualTo("lookup");
            assertThat(tool.getDescription()).isEqualTo("Look up a term.");
            assertThat(tool.getToolType()).isEqualTo("worker");
            assertThat(tool.getInputSchema()).containsEntry("required", List.of("term"));
        }

        @Test
        void minimalPayloadKeepsConductorDefaults() {
            AgentConfig config =
                    normalizer.normalize(
                            Map.of(
                                    "schema", "strands/v1",
                                    "mode", "translate",
                                    "name", "minimal",
                                    "agent",
                                            Map.of(
                                                    "model",
                                                    Map.of(
                                                            "provider",
                                                            "OpenAIModel",
                                                            "model_id",
                                                            "gpt-4o"))));

            assertThat(config.getModel()).isEqualTo("openai/gpt-4o");
            assertThat(config.getInstructions()).isNull();
            assertThat(config.getTemperature()).isNull();
            assertThat(config.getMaxTokens()).isNull();
            assertThat(config.getMaxTurns()).isEqualTo(100);
            assertThat(config.getTools()).isNull();
        }

        @Test
        void keepsEveryToolInOrder() throws Exception {
            Map<String, Object> raw = fixture("translate-bedrock");
            tools(raw)
                    .add(
                            Map.of(
                                    "name", "summarize",
                                    "description", "Summarize text.",
                                    "input_schema", Map.of("type", "object"),
                                    "_worker_ref", "summarize"));

            assertThat(normalizer.normalize(raw).getTools())
                    .extracting(ToolConfig::getName)
                    .containsExactly("lookup", "summarize");
        }

        // Not every row of the table: the cases where a looser lookup would go wrong.
        @ParameterizedTest
        @CsvSource({
            "GeminiModel,  google_gemini", // Python name
            "GoogleModel,  google_gemini", // TypeScript name
            "LiteLLMModel, litellm" // subclasses OpenAIModel, must not map to openai
        })
        void mapsProviderByExactClassName(String providerClass, String provider) throws Exception {
            Map<String, Object> raw = fixture("translate-bedrock");
            model(raw).put("provider", providerClass);

            assertThat(normalizer.normalize(raw).getModel())
                    .isEqualTo(provider + "/global.anthropic.claude-sonnet-4-6");
        }

        @ParameterizedTest
        @ValueSource(strings = {"OpenAIResponsesModel", "SageMakerAIModel"})
        void rejectsProviderThatCannotBeTranslated(String providerClass) throws Exception {
            Map<String, Object> raw = fixture("translate-bedrock");
            model(raw).put("provider", providerClass);

            assertThatIllegalArgumentException()
                    .isThrownBy(() -> normalizer.normalize(raw))
                    .withMessageContaining(providerClass);
        }

        @Test
        void rejectsModelWithoutModelId() throws Exception {
            Map<String, Object> raw = fixture("translate-bedrock");
            model(raw).remove("model_id");

            assertThatIllegalArgumentException()
                    .isThrownBy(() -> normalizer.normalize(raw))
                    .withMessageContaining("model_id=null");
        }

        @Test
        void rejectsPayloadWithoutAgent() throws Exception {
            Map<String, Object> raw = fixture("translate-bedrock");
            raw.remove("agent");

            assertThatIllegalArgumentException()
                    .isThrownBy(() -> normalizer.normalize(raw))
                    .withMessageContaining("cannot be translated");
        }

        @Test
        void rejectsAgentUsedAsToolInsteadOfDroppingIt() throws Exception {
            Map<String, Object> raw = fixture("translate-bedrock");
            tools(raw)
                    .add(
                            Map.of(
                                    "name",
                                    "researcher",
                                    "agent",
                                    fixture("translate-bedrock").get("agent")));

            assertThatIllegalArgumentException()
                    .isThrownBy(() -> normalizer.normalize(raw))
                    .withMessageContaining("researcher");
        }

        @Test
        void compilesToAnLlmLoopOnTheServerWithTheToolOffered() throws Exception {
            WorkflowDef def = compiler.compile(normalizer.normalize(fixture("translate-bedrock")));

            assertThat(def.getName()).isEqualTo("research_assistant");
            WorkflowTask llm = llmTask(def);
            assertThat(llm.getInputParameters())
                    .containsEntry("llmProvider", "bedrock")
                    .containsEntry("model", "global.anthropic.claude-sonnet-4-6")
                    .containsEntry("temperature", 0.2)
                    .containsEntry("maxTokens", 4096);
            assertThat(toolNames(llm)).containsExactly("lookup");
        }
    }

    @Nested
    class Passthrough {

        @Test
        void buildsOneWorkerNamedByTheSdk() throws Exception {
            AgentConfig config = normalizer.normalize(fixture("passthrough"));

            assertThat(config.getName()).isEqualTo("research_assistant");
            assertThat(config.getModel()).isNull();
            assertThat(config.getMetadata()).containsEntry("_framework_passthrough", true);
            assertThat(config.getTools())
                    .extracting(ToolConfig::getName)
                    .containsExactly("research_worker");
        }

        @Test
        void workerDefaultsToAgentName() throws Exception {
            Map<String, Object> raw = fixture("passthrough");
            raw.remove("_worker_name");

            assertThat(normalizer.normalize(raw).getTools())
                    .extracting(ToolConfig::getName)
                    .containsExactly("research_assistant");
        }

        @Test
        void compilesToAWorkerTaskThatReceivesThePromptAndAnyHumanAnswer() throws Exception {
            WorkflowDef def = compiler.compile(normalizer.normalize(fixture("passthrough")));

            assertThat(def.getTasks()).hasSize(1);
            WorkflowTask loop = def.getTasks().get(0);
            assertThat(loop.getType()).isEqualTo("DO_WHILE");
            assertThat(loop.getLoopOver()).hasSize(2);
            WorkflowTask task = loop.getLoopOver().get(0);
            assertThat(task.getType()).isEqualTo("SIMPLE");
            assertThat(task.getName()).isEqualTo("research_worker");
            assertThat(task.getTaskReferenceName()).isEqualTo("_fw_task");
            assertThat(task.getInputParameters())
                    .containsEntry("prompt", "${workflow.input.prompt}")
                    .containsEntry("session_id", "${workflow.input.session_id}")
                    .containsEntry("supports_interrupts", true)
                    .containsEntry("snapshot", "${_fw_task.output.snapshot}")
                    .containsEntry("interrupts", "${_fw_task.output.interrupts}")
                    .containsEntry("human_response", "${_fw_human.output}");
        }

        @Test
        void waitsInAHumanTaskOnlyWhenTheAgentIsInterrupted() throws Exception {
            WorkflowDef def = compiler.compile(normalizer.normalize(fixture("passthrough")));

            WorkflowTask gate = def.getTasks().get(0).getLoopOver().get(1);
            assertThat(gate.getType()).isEqualTo("SWITCH");
            assertThat(gate.getDefaultCase()).isEmpty();
            assertThat(gate.getDecisionCases()).containsOnlyKeys("interrupted");
            assertThat(gate.getDecisionCases().get("interrupted"))
                    .singleElement()
                    .satisfies(
                            human -> {
                                assertThat(human.getType()).isEqualTo("HUMAN");
                                assertThat(human.getInputParameters())
                                        .containsKeys(
                                                "tool_name",
                                                "parameters",
                                                "tool_calls",
                                                "response_schema");
                            });
        }
    }

    /**
     * A Strands agent can be the child of another agent through an {@code agent_tool}. The parent
     * may be a native agent or any framework. {@code AgentService.registerAgentToolWorkflows}
     * normalizes that child map through the registry using its {@code _framework} key, then
     * compiles it as its own workflow. These tests drive the same public entry point.
     */
    @Nested
    class AsChildOfAnotherAgent {

        private final NormalizerRegistry registry = new NormalizerRegistry(List.of(normalizer));

        private Map<String, Object> childMap(String fixtureName) throws Exception {
            Map<String, Object> child = fixture(fixtureName);
            child.put("_framework", "strands");
            child.put("name", "strands_child");
            return child;
        }

        @Test
        void translatedChildCompilesToItsOwnLlmWorkflow() throws Exception {
            Map<String, Object> child = childMap("translate-bedrock");

            WorkflowDef def =
                    compiler.compile(registry.normalize((String) child.get("_framework"), child));

            assertThat(def.getName()).isEqualTo("strands_child");
            assertThat(llmTask(def).getInputParameters()).containsEntry("llmProvider", "bedrock");
            assertThat(toolNames(llmTask(def))).containsExactly("lookup");
        }

        @Test
        void passthroughChildCompilesToItsOwnWorkerWorkflow() throws Exception {
            Map<String, Object> child = childMap("passthrough");

            WorkflowDef def =
                    compiler.compile(registry.normalize((String) child.get("_framework"), child));

            assertThat(def.getName()).isEqualTo("strands_child");
            assertThat(def.collectSimpleTaskNames()).containsExactly("research_worker");
        }
    }

    @Nested
    class Envelope {

        @ParameterizedTest
        @NullSource
        @ValueSource(strings = {"strands/v2", "", "langgraph"})
        void rejectsAnyOtherSchema(String schema) throws Exception {
            Map<String, Object> raw = fixture("passthrough");
            raw.put("schema", schema);

            assertThatIllegalArgumentException()
                    .isThrownBy(() -> normalizer.normalize(raw))
                    .withMessageContaining("schema");
        }

        @ParameterizedTest
        @NullSource
        @ValueSource(strings = {"auto", "TRANSLATE", ""})
        void rejectsAnyOtherMode(String mode) throws Exception {
            Map<String, Object> raw = fixture("passthrough");
            raw.put("mode", mode);

            assertThatIllegalArgumentException()
                    .isThrownBy(() -> normalizer.normalize(raw))
                    // The full phrase: "mode" alone also matches a "model" error
                    .withMessageContaining("mode must be 'translate' or 'passthrough'");
        }

        @Test
        void defaultsNameLikeTheOtherNormalizers() throws Exception {
            Map<String, Object> raw = fixture("passthrough");
            raw.remove("name");
            raw.remove("_worker_name");

            AgentConfig config = normalizer.normalize(raw);

            assertThat(config.getName()).isEqualTo("strands_agent");
            assertThat(config.getTools())
                    .extracting(ToolConfig::getName)
                    .containsExactly("strands_agent");
        }
    }

    // ── helpers ──────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private Map<String, Object> fixture(String name) throws Exception {
        try (InputStream is = getClass().getResourceAsStream("/strands/" + name + ".json")) {
            return new ObjectMapper().readValue(is, Map.class);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> model(Map<String, Object> raw) {
        return (Map<String, Object>) ((Map<String, Object>) raw.get("agent")).get("model");
    }

    @SuppressWarnings("unchecked")
    private static List<Object> tools(Map<String, Object> raw) {
        return (List<Object>) ((Map<String, Object>) raw.get("agent")).get("tools");
    }

    private static WorkflowTask llmTask(WorkflowDef def) {
        List<WorkflowTask> all = new ArrayList<>();
        collect(def.getTasks(), all);
        return all.stream()
                .filter(t -> "LLM_CHAT_COMPLETE".equals(t.getType()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no LLM_CHAT_COMPLETE task"));
    }

    private static void collect(List<WorkflowTask> tasks, List<WorkflowTask> out) {
        if (tasks == null) {
            return;
        }
        for (WorkflowTask t : tasks) {
            out.add(t);
            collect(t.getLoopOver(), out);
            collect(t.getDefaultCase(), out);
            if (t.getDecisionCases() != null) {
                t.getDecisionCases().values().forEach(branch -> collect(branch, out));
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Object> toolNames(WorkflowTask llm) {
        return ((List<Map<String, Object>>) llm.getInputParameters().get("tools"))
                .stream().map(t -> t.get("name")).toList();
    }
}
