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
package org.conductoross.conductor.ai.agentspan.runtime.compiler;

import java.util.List;
import java.util.Map;

import org.conductoross.conductor.common.metadata.agent.AgentConfig;
import org.conductoross.conductor.common.metadata.agent.ToolConfig;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;

import static org.assertj.core.api.Assertions.*;

class WebToolsCompilerTest {

    private static ToolConfig webSearch(Map<String, Object> config) {
        return ToolConfig.builder()
                .name("web_search")
                .toolType("web_search")
                .config(config)
                .build();
    }

    private static AgentConfig agent(String model, ToolConfig tool) {
        return AgentConfig.builder()
                .name("searcher")
                .model(model)
                .tools(new java.util.ArrayList<>(List.of(tool)))
                .build();
    }

    @Test
    void theSearchRunsOnTheAgentsOwnModelByDefault() {
        ToolConfig tool = webSearch(null);
        AgentCompiler.resolveWebTools(agent("anthropic/claude-opus-5-5", tool));

        assertThat(tool.getConfig())
                .containsEntry("llmProvider", "anthropic")
                .containsEntry("model", "claude-opus-5-5");
        assertThat(tool.getDescription()).isNotBlank();
        assertThat(tool.getInputSchema()).containsEntry("required", List.of("query"));
    }

    @Test
    void theToolCanSearchWithAnotherModel() {
        ToolConfig tool = webSearch(Map.of("model", "openai/gpt-6-luna"));
        AgentCompiler.resolveWebTools(agent("anthropic/claude-opus-5-5", tool));

        assertThat(tool.getConfig())
                .containsEntry("llmProvider", "openai")
                .containsEntry("model", "gpt-6-luna");
    }

    @Test
    void anAgentOnAProviderWithoutSearchMustNameASearchModel() {
        AgentConfig config = agent("mistral/mistral-large", webSearch(null));

        assertThatThrownBy(() -> new AgentCompiler().compile(config))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("web_search")
                .hasMessageContaining("mistral");
    }

    @Test
    void anAgentOnAProviderWithoutSearchCanSearchWithAnotherModel() {
        ToolConfig tool = webSearch(Map.of("model", "openai/gpt-6-luna"));
        AgentCompiler.resolveWebTools(agent("mistral/mistral-large", tool));

        assertThat(tool.getConfig()).containsEntry("llmProvider", "openai");
    }

    @Test
    void anUnknownConfigKeyFailsTheDeploy() {
        AgentConfig config =
                agent(
                        "openai/gpt-6-luna",
                        webSearch(Map.of("model", "openai/gpt-6-luna", "provider", "tavily")));

        assertThatThrownBy(() -> new AgentCompiler().compile(config))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown config keys [provider]");
    }

    @Test
    void anAlreadyResolvedConfigIsAccepted() {
        ToolConfig tool = webSearch(Map.of("llmProvider", "openai", "model", "gpt-6-luna"));
        AgentCompiler.resolveWebTools(agent("anthropic/claude-opus-5-5", tool));

        assertThat(tool.getConfig())
                .containsEntry("llmProvider", "openai")
                .containsEntry("model", "gpt-6-luna");
    }

    @Test
    void aClientSentProviderWithoutSearchFailsTheDeploy() {
        AgentConfig config =
                agent(
                        "openai/gpt-6-luna",
                        webSearch(Map.of("llmProvider", "mistral", "model", "mistral-large")));

        assertThatThrownBy(() -> new AgentCompiler().compile(config))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("provider 'mistral' has no built-in web search");
    }

    @Test
    void aProviderWithoutAModelFailsTheDeploy() {
        AgentConfig config = agent("openai/gpt-6-luna", webSearch(Map.of("llmProvider", "openai")));

        assertThatThrownBy(() -> new AgentCompiler().compile(config))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("names provider 'openai' but no model to search with");
    }

    @Test
    void subAgentToolsAreResolvedWithTheSubAgentsModel() {
        ToolConfig tool = webSearch(null);
        AgentConfig lead =
                AgentConfig.builder()
                        .name("lead")
                        .model("openai/gpt-6-luna")
                        .agents(List.of(agent("anthropic/claude-opus-5-5", tool)))
                        .build();

        AgentCompiler.resolveWebTools(lead);

        assertThat(tool.getConfig()).containsEntry("llmProvider", "anthropic");
    }

    @Test
    void theToolCompilesToAWebSearchTaskWithTheSearchModelAsDefaults() throws Exception {
        WorkflowDef wf = new AgentCompiler().compile(agent("openai/gpt-6-luna", webSearch(null)));
        String json = new ObjectMapperProvider().getObjectMapper().writeValueAsString(wf);

        assertThat(json).contains("WEB_SEARCH").contains("gpt-6-luna");
    }

    @Test
    void webFetchNeedsNoModelAndCompilesToAWebFetchTask() throws Exception {
        ToolConfig fetch = ToolConfig.builder().name("web_fetch").toolType("web_fetch").build();
        WorkflowDef wf = new AgentCompiler().compile(agent("mistral/mistral-large", fetch));
        String json = new ObjectMapperProvider().getObjectMapper().writeValueAsString(wf);

        assertThat(json).contains("WEB_FETCH");
        assertThat(fetch.getDescription()).isNotBlank();
        assertThat(fetch.getInputSchema()).containsEntry("required", List.of("url"));
    }
}
