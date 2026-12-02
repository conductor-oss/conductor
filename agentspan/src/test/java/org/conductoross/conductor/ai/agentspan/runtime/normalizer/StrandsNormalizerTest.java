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
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.agentspan.runtime.compiler.AgentCompiler;
import org.conductoross.conductor.common.metadata.agent.AgentConfig;
import org.conductoross.conductor.common.metadata.agent.ToolConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.netflix.conductor.common.metadata.workflow.WorkflowDef;

import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.*;

class StrandsNormalizerTest {

    private final StrandsNormalizer normalizer = new StrandsNormalizer();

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

    @Test
    void frameworkIdIsStrands() {
        assertThat(normalizer.frameworkId()).isEqualTo("strands");
    }

    @Test
    void translateBuildsNativeAgent() throws Exception {
        AgentConfig config = normalizer.normalize(fixture("translate-bedrock"));

        assertThat(config.getName()).isEqualTo("research_assistant");
        assertThat(config.getModel()).isEqualTo("bedrock/global.anthropic.claude-sonnet-4-6");
        assertThat(config.getInstructions()).isEqualTo("You are a research assistant.");
        assertThat(config.getTemperature()).isEqualTo(0.2);
        assertThat(config.getMaxTokens()).isEqualTo(4096);
        assertThat(config.getMaxTurns()).isEqualTo(20);
        assertThat(config.getMetadata()).isNull();

        ToolConfig tool = config.getTools().get(0);
        assertThat(config.getTools()).hasSize(1);
        assertThat(tool.getName()).isEqualTo("lookup");
        assertThat(tool.getToolType()).isEqualTo("worker");
        assertThat(tool.getInputSchema()).containsEntry("required", List.of("term"));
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
    void passthroughBuildsSingleWorker() throws Exception {
        AgentConfig config = normalizer.normalize(fixture("passthrough"));

        assertThat(config.getName()).isEqualTo("research_assistant");
        assertThat(config.getModel()).isNull();
        assertThat(config.getMetadata()).containsEntry("_framework_passthrough", true);
        assertThat(config.getTools())
                .extracting(ToolConfig::getName)
                .containsExactly("research_assistant");
    }

    @Test
    void rejectsPassthroughWithoutWorker() throws Exception {
        Map<String, Object> raw = fixture("passthrough");
        raw.remove("worker");

        assertThatIllegalArgumentException()
                .isThrownBy(() -> normalizer.normalize(raw))
                .withMessageContaining("'worker'");
    }

    @Test
    void rejectsUnknownSchemaAndMode() throws Exception {
        Map<String, Object> badSchema = fixture("passthrough");
        badSchema.put("schema", "strands/v2");
        Map<String, Object> badMode = fixture("passthrough");
        badMode.put("mode", "auto");

        assertThatIllegalArgumentException()
                .isThrownBy(() -> normalizer.normalize(badSchema))
                .withMessageContaining("strands/v2");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> normalizer.normalize(badMode))
                .withMessageContaining("auto");
    }

    @Test
    void bothModesCompile() throws Exception {
        AgentCompiler compiler = new AgentCompiler();

        WorkflowDef translated =
                compiler.compile(normalizer.normalize(fixture("translate-bedrock")));
        WorkflowDef passthrough = compiler.compile(normalizer.normalize(fixture("passthrough")));

        assertThat(translated.getName()).isEqualTo("research_assistant");
        assertThat(translated.getTasks()).isNotEmpty();
        assertThat(passthrough.getTasks())
                .singleElement()
                .satisfies(t -> assertThat(t.getTaskReferenceName()).isEqualTo("_fw_task"));
    }
}
