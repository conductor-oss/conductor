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

import java.util.*;

import org.conductoross.conductor.common.metadata.agent.AgentConfig;
import org.conductoross.conductor.common.metadata.agent.ToolConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Normalizes a Strands Agents payload ({@code schema: "strands/v1"}) into the canonical {@link
 * AgentConfig}. The SDK states the mode, so this normalizer never infers it:
 *
 * <ul>
 *   <li><b>translate</b> — the LLM loop runs on the server and each Strands tool is a worker task.
 *   <li><b>passthrough</b> — the whole Strands agent runs inside a worker task. An agent that stops
 *       on a Strands interrupt waits in a {@code HUMAN} task and then resumes.
 * </ul>
 */
@Component
public class StrandsNormalizer implements AgentConfigNormalizer {

    private static final Logger log = LoggerFactory.getLogger(StrandsNormalizer.class);

    /**
     * Strands model class to Conductor provider. Matched on the exact class name: {@code
     * LiteLLMModel} and {@code SageMakerAIModel} subclass {@code OpenAIModel} but are not OpenAI.
     */
    private static final Map<String, String> PROVIDERS =
            Map.of(
                    "BedrockModel", "bedrock",
                    "AnthropicModel", "anthropic",
                    "OpenAIModel", "openai",
                    "GeminiModel", "google_gemini", // Python
                    "GoogleModel", "google_gemini", // TypeScript
                    "LiteLLMModel", "litellm",
                    "OllamaModel", "ollama",
                    "MistralModel", "mistral");

    @Override
    public String frameworkId() {
        return "strands";
    }

    @Override
    public AgentConfig normalize(Map<String, Object> raw) {
        if (!"strands/v1".equals(raw.get("schema"))) {
            throw new IllegalArgumentException(
                    "Unsupported Strands payload schema: " + raw.get("schema"));
        }
        String name = getString(raw, "name", "strands_agent");
        Object mode = raw.get("mode");
        log.info("Normalizing Strands agent '{}' (mode={})", name, mode);

        if ("translate".equals(mode)) {
            return translate(name, getMap(raw, "agent"));
        }
        if ("passthrough".equals(mode)) {
            return passthrough(name, getString(raw, "_worker_name", name));
        }
        throw new IllegalArgumentException(
                "Strands payload mode must be 'translate' or 'passthrough', got: " + mode);
    }

    @SuppressWarnings("unchecked")
    private AgentConfig translate(String name, Map<String, Object> agent) {
        Map<String, Object> model = getMap(agent, "model");
        String providerClass = getString(model, "provider", null);
        // Map.of rejects a null key, so guard it: a missing provider must be a 400, not an NPE.
        String provider = providerClass == null ? null : PROVIDERS.get(providerClass);
        String modelId = getString(model, "model_id", null);
        if (provider == null || modelId == null) {
            throw new IllegalArgumentException(
                    "Strands model cannot be translated: provider="
                            + providerClass
                            + ", model_id="
                            + modelId);
        }

        AgentConfig config = new AgentConfig();
        config.setName(name);
        config.setModel(provider + "/" + modelId);
        config.setInstructions(agent.get("system_prompt"));
        if (model.get("temperature") instanceof Number t) {
            config.setTemperature(t.doubleValue());
        }
        if (model.get("max_tokens") instanceof Number n) {
            config.setMaxTokens(n.intValue());
        }

        // strands/v1 translates function tools only. Anything else (an agent used as a tool, an MCP
        // tool) is rejected rather than skipped: a skipped tool silently disappears from the model.
        List<ToolConfig> tools = new ArrayList<>();
        if (agent.get("tools") instanceof List<?> rawTools) {
            for (Object o : rawTools) {
                if (!(o instanceof Map<?, ?> t && t.get("_worker_ref") instanceof String ref)) {
                    throw new IllegalArgumentException(
                            "Strands tool cannot be translated (only function tools with a"
                                    + " _worker_ref are supported): "
                                    + (o instanceof Map<?, ?> m ? m.get("name") : o));
                }
                tools.add(
                        ToolConfig.builder()
                                .name(ref)
                                .description(getString((Map<String, Object>) t, "description", ""))
                                .inputSchema((Map<String, Object>) t.get("input_schema"))
                                .toolType("worker")
                                .build());
            }
        }
        if (!tools.isEmpty()) {
            config.setTools(tools);
        }
        return config;
    }

    private AgentConfig passthrough(String name, String worker) {
        AgentConfig config = new AgentConfig();
        config.setName(name);

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("_framework_passthrough", true);
        metadata.put("_framework_interrupts", true);
        config.setMetadata(metadata);

        config.setTools(
                List.of(
                        ToolConfig.builder()
                                .name(worker)
                                .description("Strands Agents passthrough worker")
                                .toolType("worker")
                                .build()));
        return config;
    }

    private String getString(Map<String, Object> map, String key, String defaultValue) {
        Object v = map.get(key);
        return v instanceof String s && !s.isBlank() ? s : defaultValue;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> getMap(Map<String, Object> map, String key) {
        Object v = map.get(key);
        return v instanceof Map ? (Map<String, Object>) v : Map.of();
    }
}
