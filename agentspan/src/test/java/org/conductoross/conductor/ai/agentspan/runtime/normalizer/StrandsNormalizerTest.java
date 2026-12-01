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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.agentspan.runtime.compiler.AgentCompiler;
import org.conductoross.conductor.common.metadata.agent.AgentConfig;
import org.conductoross.conductor.common.metadata.agent.ToolConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.netflix.conductor.common.metadata.workflow.WorkflowDef;

import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.*;

class StrandsNormalizerTest {

    private final StrandsNormalizer normalizer = new StrandsNormalizer("us-east-1");
    private final ObjectMapper mapper = new ObjectMapper();

    @SuppressWarnings("unchecked")
    private Map<String, Object> fixture(String name) throws Exception {
        try (InputStream is = getClass().getResourceAsStream("/strands/" + name + ".json")) {
            return mapper.readValue(is, Map.class);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> model(Map<String, Object> raw) {
        return (Map<String, Object>) ((Map<String, Object>) raw.get("agent")).get("model");
    }

    @Test
    void frameworkIdIsStrands() {
        assertThat(normalizer.frameworkId()).isEqualTo("strands");
    }

    @Test
    void registryRoutesStrandsPayloads() throws Exception {
        NormalizerRegistry registry = new NormalizerRegistry(List.of(normalizer));

        assertThat(registry.supports("strands")).isTrue();
        assertThat(registry.normalize("strands", fixture("translate-bedrock")).getModel())
                .isEqualTo("bedrock/global.anthropic.claude-sonnet-4-6");
    }

    // ── translate ────────────────────────────────────────────────────

    @Test
    void translateBuildsNativeAgent() throws Exception {
        AgentConfig config = normalizer.normalize(fixture("translate-bedrock"));

        assertThat(config.getName()).isEqualTo("research_assistant");
        assertThat(config.getModel()).isEqualTo("bedrock/global.anthropic.claude-sonnet-4-6");
        assertThat(config.getInstructions()).isEqualTo("You are a research assistant.");
        assertThat(config.getTemperature()).isEqualTo(0.2);
        assertThat(config.getMaxTokens()).isEqualTo(4096);
        assertThat(config.getMaxTurns()).isEqualTo(20);
        assertThat(config.getCredentials()).containsExactly("SEARCH_API_KEY");
        assertThat(config.getMetadata()).isNull();

        assertThat(config.getTools()).hasSize(1);
        ToolConfig tool = config.getTools().get(0);
        assertThat(tool.getName()).isEqualTo("lookup");
        assertThat(tool.getDescription()).isEqualTo("Look up a term.");
        assertThat(tool.getToolType()).isEqualTo("worker");
        assertThat(tool.getInputSchema()).containsEntry("required", List.of("term"));
    }

    @Test
    void translatedAgentCompiles() throws Exception {
        WorkflowDef def =
                new AgentCompiler().compile(normalizer.normalize(fixture("translate-bedrock")));

        assertThat(def.getName()).isEqualTo("research_assistant");
        assertThat(def.getTasks()).isNotEmpty();
    }

    @Test
    void translateKeepsDefaultsWhenOptionalFieldsAreAbsent() {
        Map<String, Object> raw =
                Map.of(
                        "schema", "strands/v1",
                        "mode", "translate",
                        "name", "minimal",
                        "agent",
                                Map.of(
                                        "model",
                                        Map.of("provider", "OpenAIModel", "model_id", "gpt-4o")));

        AgentConfig config = normalizer.normalize(raw);

        assertThat(config.getModel()).isEqualTo("openai/gpt-4o");
        assertThat(config.getInstructions()).isNull();
        assertThat(config.getMaxTurns()).isEqualTo(100);
        assertThat(config.getTools()).isNull();
        assertThat(config.getCredentials()).isNull();
    }

    @ParameterizedTest
    @CsvSource({
        "BedrockModel,   bedrock",
        "AnthropicModel, anthropic",
        "OpenAIModel,    openai",
        "GeminiModel,    google_gemini",
        "GoogleModel,    google_gemini",
        "LiteLLMModel,   litellm",
        "OllamaModel,    ollama",
        "MistralModel,   mistral"
    })
    void mapsEveryProviderByExactClassName(String providerClass, String provider) throws Exception {
        Map<String, Object> raw = fixture("translate-bedrock");
        model(raw).put("provider", providerClass);

        assertThat(normalizer.normalize(raw).getModel())
                .isEqualTo(provider + "/global.anthropic.claude-sonnet-4-6");
    }

    @ParameterizedTest
    @CsvSource({"OpenAIResponsesModel", "SageMakerAIModel", "LlamaCppModel", "VercelModel"})
    void rejectsProvidersThatCannotBeTranslated(String providerClass) throws Exception {
        Map<String, Object> raw = fixture("translate-bedrock");
        model(raw).put("provider", providerClass);

        assertThatIllegalArgumentException()
                .isThrownBy(() -> normalizer.normalize(raw))
                .withMessageContaining(providerClass)
                .withMessageContaining("cannot be translated");
    }

    @Test
    void rejectsBedrockRegionThatDiffersFromTheServer() throws Exception {
        Map<String, Object> raw = fixture("translate-bedrock");
        model(raw).put("region", "eu-west-1");

        assertThatIllegalArgumentException()
                .isThrownBy(() -> normalizer.normalize(raw))
                .withMessageContaining("eu-west-1")
                .withMessageContaining("us-east-1");
    }

    @Test
    void acceptsBedrockWithoutRegion() throws Exception {
        Map<String, Object> raw = fixture("translate-bedrock");
        model(raw).remove("region");

        assertThat(normalizer.normalize(raw).getModel()).startsWith("bedrock/");
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejectsToolWithoutWorkerRef() throws Exception {
        Map<String, Object> raw = fixture("translate-bedrock");
        List<Map<String, Object>> tools =
                (List<Map<String, Object>>) ((Map<String, Object>) raw.get("agent")).get("tools");
        tools.get(0).remove("_worker_ref");

        assertThatIllegalArgumentException()
                .isThrownBy(() -> normalizer.normalize(raw))
                .withMessageContaining("'_worker_ref'");
    }

    @Test
    void rejectsNonPositiveMaxTurns() throws Exception {
        Map<String, Object> raw = fixture("translate-bedrock");
        @SuppressWarnings("unchecked")
        Map<String, Object> agent = (Map<String, Object>) raw.get("agent");
        agent.put("max_turns", 0);

        assertThatIllegalArgumentException()
                .isThrownBy(() -> normalizer.normalize(raw))
                .withMessageContaining("max_turns");
    }

    @Test
    void rejectsTranslateWithoutAgent() throws Exception {
        Map<String, Object> raw = fixture("translate-bedrock");
        raw.put("agent", null);

        assertThatIllegalArgumentException()
                .isThrownBy(() -> normalizer.normalize(raw))
                .withMessageContaining("'agent'");
    }

    // ── passthrough ──────────────────────────────────────────────────

    @Test
    void passthroughBuildsSingleWorker() throws Exception {
        AgentConfig config = normalizer.normalize(fixture("passthrough"));

        assertThat(config.getName()).isEqualTo("research_assistant");
        assertThat(config.getModel()).isNull();
        assertThat(config.getMetadata()).containsEntry("_framework_passthrough", true);
        assertThat(config.getTools())
                .extracting(ToolConfig::getName)
                .containsExactly("research_assistant");
        assertThat(config.getTools().get(0).getToolType()).isEqualTo("worker");
        assertThat(config.getCredentials())
                .containsExactly("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY");
    }

    @Test
    void passthroughAgentCompilesToOneWorkerTask() throws Exception {
        WorkflowDef def = new AgentCompiler().compile(normalizer.normalize(fixture("passthrough")));

        assertThat(def.getTasks()).hasSize(1);
        assertThat(def.getTasks().get(0).getName()).isEqualTo("research_assistant");
        assertThat(def.getTasks().get(0).getTaskReferenceName()).isEqualTo("_fw_task");
    }

    @Test
    void rejectsPassthroughWithoutWorker() throws Exception {
        Map<String, Object> raw = fixture("passthrough");
        raw.put("worker", null);

        assertThatIllegalArgumentException()
                .isThrownBy(() -> normalizer.normalize(raw))
                .withMessageContaining("'worker'");
    }

    // ── envelope ─────────────────────────────────────────────────────

    @Test
    void rejectsUnknownSchema() throws Exception {
        Map<String, Object> raw = fixture("passthrough");
        raw.put("schema", "strands/v2");

        assertThatIllegalArgumentException()
                .isThrownBy(() -> normalizer.normalize(raw))
                .withMessageContaining("strands/v2");
    }

    @Test
    void rejectsMissingOrUnknownMode() throws Exception {
        Map<String, Object> missing = fixture("passthrough");
        missing.remove("mode");
        Map<String, Object> unknown = new HashMap<>(fixture("passthrough"));
        unknown.put("mode", "auto");

        assertThatIllegalArgumentException()
                .isThrownBy(() -> normalizer.normalize(missing))
                .withMessageContaining("'mode'");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> normalizer.normalize(unknown))
                .withMessageContaining("'auto'");
    }

    @Test
    void rejectsMissingName() throws Exception {
        Map<String, Object> raw = fixture("passthrough");
        raw.remove("name");

        assertThatIllegalArgumentException()
                .isThrownBy(() -> normalizer.normalize(raw))
                .withMessageContaining("'name'");
    }

    @Test
    void rejectsMalformedCredentials() throws Exception {
        Map<String, Object> raw = fixture("passthrough");
        raw.put("credentials", List.of("OK", 42));

        assertThatIllegalArgumentException()
                .isThrownBy(() -> normalizer.normalize(raw))
                .withMessageContaining("'credentials'");
    }
}
