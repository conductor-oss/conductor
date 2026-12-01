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
package org.conductoross.conductor.ai.agentspan.runtime.service.assistants;

import java.util.Map;

import com.netflix.conductor.common.config.ObjectMapperProvider;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Maps optional rawConfig pass-through fields onto the create-run request body.
 *
 * <p>Supported rawConfig keys (all optional; absent, null or blank values are left out):
 *
 * <ul>
 *   <li>{@code instructions} → {@code instructions}
 *   <li>{@code model} → {@code model}
 *   <li>{@code maxPromptTokens} / {@code max_prompt_tokens} → {@code max_prompt_tokens}
 *   <li>{@code maxCompletionTokens} / {@code max_completion_tokens} → {@code max_completion_tokens}
 *   <li>{@code temperature} (0.0–2.0) → {@code temperature}
 *   <li>{@code responseFormat} → {@code response_format}
 * </ul>
 *
 * Invalid values throw {@link IllegalArgumentException} naming the rawConfig key.
 */
public final class RunOptions {

    private static final ObjectMapper MAPPER = new ObjectMapperProvider().getObjectMapper();

    private RunOptions() {}

    public static void apply(Map<String, Object> rawConfig, ObjectNode runBody) {
        if (rawConfig == null || runBody == null) {
            return;
        }
        putString(rawConfig, "instructions", "instructions", runBody);
        putString(rawConfig, "model", "model", runBody);
        putPositiveInt(
                rawConfig, "maxPromptTokens", "max_prompt_tokens", "max_prompt_tokens", runBody);
        putPositiveInt(
                rawConfig,
                "maxCompletionTokens",
                "max_completion_tokens",
                "max_completion_tokens",
                runBody);
        putTemperature(rawConfig, runBody);
        putResponseFormat(rawConfig, runBody);
    }

    private static boolean isAbsent(Object v) {
        return v == null || (v instanceof String s && s.trim().isEmpty());
    }

    private static void putString(
            Map<String, Object> cfg, String key, String field, ObjectNode body) {
        Object v = cfg.get(key);
        if (isAbsent(v)) {
            return;
        }
        body.put(field, v.toString());
    }

    private static void putPositiveInt(
            Map<String, Object> cfg, String camel, String snake, String field, ObjectNode body) {
        // Presence, not value, determines precedence: a blank camelCase key wins over snake_case.
        String key = cfg.containsKey(camel) ? camel : snake;
        Object v = cfg.get(key);
        if (isAbsent(v)) {
            return;
        }
        body.put(field, toPositiveInt(key, v));
    }

    private static int toPositiveInt(String key, Object v) {
        long n;
        if (v instanceof Number num) {
            double d = num.doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d) || d != Math.rint(d)) {
                throw new IllegalArgumentException(key + " must be a positive integer, got: " + v);
            }
            n = (long) d;
        } else {
            try {
                n = Long.parseLong(v.toString().trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(key + " must be a positive integer, got: " + v);
            }
        }
        if (n <= 0 || n > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(key + " must be a positive integer, got: " + v);
        }
        return (int) n;
    }

    private static void putTemperature(Map<String, Object> cfg, ObjectNode body) {
        Object v = cfg.get("temperature");
        if (isAbsent(v)) {
            return;
        }
        double d;
        if (v instanceof Number num) {
            d = num.doubleValue();
        } else {
            try {
                d = Double.parseDouble(v.toString().trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(
                        "temperature must be a number between 0.0 and 2.0, got: " + v);
            }
        }
        if (Double.isNaN(d) || d < 0.0 || d > 2.0) {
            throw new IllegalArgumentException(
                    "temperature must be a number between 0.0 and 2.0, got: " + v);
        }
        body.put("temperature", d);
    }

    private static void putResponseFormat(Map<String, Object> cfg, ObjectNode body) {
        Object v = cfg.get("responseFormat");
        if (isAbsent(v)) {
            return;
        }
        if (v instanceof Map<?, ?>) {
            body.set("response_format", MAPPER.valueToTree(v));
        } else if (v instanceof String s) {
            String trimmed = s.trim();
            if (trimmed.startsWith("{")) {
                JsonNode node;
                try {
                    node = MAPPER.readTree(trimmed);
                } catch (JacksonException e) {
                    throw new IllegalArgumentException(
                            "responseFormat is not valid JSON: " + e.getMessage());
                }
                if (node == null || !node.isObject()) {
                    throw new IllegalArgumentException("responseFormat must be a JSON object");
                }
                body.set("response_format", node);
            } else {
                body.put("response_format", trimmed);
            }
        } else {
            throw new IllegalArgumentException(
                    "responseFormat must be an object or a string, got: "
                            + v.getClass().getSimpleName());
        }
    }
}
