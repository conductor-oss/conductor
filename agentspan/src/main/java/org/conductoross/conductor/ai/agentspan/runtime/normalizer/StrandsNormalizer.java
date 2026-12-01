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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import org.conductoross.conductor.common.metadata.agent.AgentConfig;
import org.conductoross.conductor.common.metadata.agent.ToolConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Normalizes a Strands Agents ({@code strands-agents} / {@code @strands-agents/sdk}) payload into
 * the canonical {@link AgentConfig}.
 *
 * <p>Unlike the other normalizers, which infer the mode from whichever keys are present, the SDK
 * sends one versioned shape ({@code schema: "strands/v1"}) that states the mode explicitly. This
 * normalizer never re-decides the mode and never fills in a default model: a payload it cannot
 * honour is rejected with an {@link IllegalArgumentException}, which the agent API returns as HTTP
 * 400.
 *
 * <ul>
 *   <li><b>translate</b> — the agent becomes a native Conductor agent: the LLM loop runs on the
 *       server, and each Strands {@code @tool} becomes a worker task polled by the SDK.
 *   <li><b>passthrough</b> — the whole Strands agent runs inside a single worker task.
 * </ul>
 *
 * <p>Stored payloads are re-normalized on every run by name, so changes to {@code strands/v1} must
 * be additive.
 */
@Component
public class StrandsNormalizer implements AgentConfigNormalizer {

    static final String SCHEMA = "strands/v1";

    private static final Logger log = LoggerFactory.getLogger(StrandsNormalizer.class);

    /**
     * Strands model class name to Conductor provider id. Matched on the exact class name, never on
     * a superclass: {@code LiteLLMModel} and {@code SageMakerAIModel} both subclass {@code
     * OpenAIModel} but must not be routed to {@code openai}.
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

    private final String bedrockRegion;

    public StrandsNormalizer(
            @Value("${conductor.ai.bedrock.region:us-east-1}") String bedrockRegion) {
        this.bedrockRegion = bedrockRegion;
    }

    @Override
    public String frameworkId() {
        return "strands";
    }

    @Override
    public AgentConfig normalize(Map<String, Object> raw) {
        Object schema = raw.get("schema");
        if (!SCHEMA.equals(schema)) {
            throw new IllegalArgumentException(
                    "Unsupported Strands payload schema '"
                            + schema
                            + "'; expected '"
                            + SCHEMA
                            + "'");
        }
        String name = requireString(raw, "name");
        String mode = requireString(raw, "mode");
        log.info("Normalizing Strands agent '{}' (mode={})", name, mode);

        AgentConfig config =
                switch (mode) {
                    case "translate" -> translate(name, requireMap(raw, "agent"));
                    case "passthrough" -> passthrough(name, requireString(raw, "worker"));
                    default ->
                            throw new IllegalArgumentException(
                                    "Unknown Strands mode '"
                                            + mode
                                            + "'; expected 'translate' or 'passthrough'");
                };

        // Credential names must live on the AgentConfig: the server rewrites every worker's
        // TaskDef on each start from AgentConfig.credentials.
        List<String> credentials = stringList(raw, "credentials");
        if (!credentials.isEmpty()) {
            config.setCredentials(credentials);
        }
        return config;
    }

    private AgentConfig translate(String name, Map<String, Object> agent) {
        Map<String, Object> model = requireMap(agent, "model");
        String providerClass = requireString(model, "provider");
        String provider = PROVIDERS.get(providerClass);
        if (provider == null) {
            throw new IllegalArgumentException(
                    "Strands model provider '"
                            + providerClass
                            + "' cannot be translated. Supported: "
                            + new TreeSet<>(PROVIDERS.keySet()));
        }
        String modelId = requireString(model, "model_id");

        // The server has one Bedrock region. Reject a mismatch at deploy time instead of failing
        // on the first model call.
        if ("bedrock".equals(provider)) {
            Object region = model.get("region");
            if (region != null && !bedrockRegion.equals(region)) {
                throw new IllegalArgumentException(
                        "Strands BedrockModel region '"
                                + region
                                + "' does not match the server's Bedrock region '"
                                + bedrockRegion
                                + "'");
            }
        }

        AgentConfig config = new AgentConfig();
        config.setName(name);
        config.setModel(provider + "/" + modelId);
        config.setInstructions(optionalString(agent, "system_prompt"));

        Number temperature = optionalNumber(model, "temperature");
        if (temperature != null) {
            config.setTemperature(temperature.doubleValue());
        }
        Number maxTokens = optionalNumber(model, "max_tokens");
        if (maxTokens != null) {
            config.setMaxTokens(maxTokens.intValue());
        }
        Number maxTurns = optionalNumber(agent, "max_turns");
        if (maxTurns != null) {
            if (maxTurns.intValue() < 1) {
                throw new IllegalArgumentException("Strands max_turns must be at least 1");
            }
            config.setMaxTurns(maxTurns.intValue());
        }

        List<ToolConfig> tools = new ArrayList<>();
        for (Map<String, Object> tool : mapList(agent, "tools")) {
            tools.add(
                    ToolConfig.builder()
                            .name(requireString(tool, "_worker_ref"))
                            .description(optionalString(tool, "description"))
                            .inputSchema(requireMap(tool, "input_schema"))
                            .toolType("worker")
                            .build());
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

    // ── Typed field access: every malformed field is a 400 that names the field ──

    private static String requireString(Map<String, Object> map, String key) {
        Object v = map.get(key);
        if (!(v instanceof String s) || s.isBlank()) {
            throw new IllegalArgumentException(
                    "Strands payload field '" + key + "' must be a non-empty string");
        }
        return s;
    }

    private static String optionalString(Map<String, Object> map, String key) {
        Object v = map.get(key);
        if (v == null) {
            return null;
        }
        if (!(v instanceof String s)) {
            throw new IllegalArgumentException(
                    "Strands payload field '" + key + "' must be a string");
        }
        return s;
    }

    private static Number optionalNumber(Map<String, Object> map, String key) {
        Object v = map.get(key);
        if (v == null) {
            return null;
        }
        if (!(v instanceof Number n)) {
            throw new IllegalArgumentException(
                    "Strands payload field '" + key + "' must be a number");
        }
        return n;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> requireMap(Map<String, Object> map, String key) {
        Object v = map.get(key);
        if (!(v instanceof Map)) {
            throw new IllegalArgumentException(
                    "Strands payload field '" + key + "' must be an object");
        }
        return (Map<String, Object>) v;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> mapList(Map<String, Object> map, String key) {
        Object v = map.get(key);
        if (v == null) {
            return List.of();
        }
        if (!(v instanceof List<?> list) || !list.stream().allMatch(e -> e instanceof Map)) {
            throw new IllegalArgumentException(
                    "Strands payload field '" + key + "' must be a list of objects");
        }
        return (List<Map<String, Object>>) list;
    }

    private static List<String> stringList(Map<String, Object> map, String key) {
        Object v = map.get(key);
        if (v == null) {
            return List.of();
        }
        if (!(v instanceof List<?> list) || !list.stream().allMatch(e -> e instanceof String)) {
            throw new IllegalArgumentException(
                    "Strands payload field '" + key + "' must be a list of strings");
        }
        return list.stream().map(String.class::cast).toList();
    }
}
