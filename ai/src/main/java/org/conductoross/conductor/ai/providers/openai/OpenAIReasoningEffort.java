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
package org.conductoross.conductor.ai.providers.openai;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Maps the provider-neutral {@code reasoningEffort} value onto what an OpenAI (or Azure OpenAI)
 * model accepts.
 *
 * <p>Design: {@code "none"} means "answer without thinking, or with as little as the model allows".
 * OpenAI models differ in the lowest level they accept, and sending an unsupported level is an HTTP
 * 400, so "none" is translated per model line:
 *
 * <ul>
 *   <li>gpt-5.1 and later (gpt-5.N with N &gt;= 1, gpt-6+): the real value {@code "none"}.
 *   <li>the original gpt-5 line (gpt-5, -mini, -nano, dated snapshots): {@code "minimal"}, the
 *       lowest level it accepts.
 *   <li>o1 / o3 / o4 reasoning models: {@code "low"}, the lowest level they accept.
 *   <li>anything else (gpt-4o, gpt-4.1, unknown Azure deployment names): {@code null}, so no {@code
 *       reasoning.effort} is sent and the request cannot be rejected.
 * </ul>
 *
 * Every other effort value is returned unchanged.
 */
public final class OpenAIReasoningEffort {

    // gpt-<major>[.<minor>] anywhere in the name (Azure deployments may add prefixes).
    private static final Pattern GPT = Pattern.compile("gpt-(\\d+)(?:\\.(\\d+))?");
    // o1, o3, o4 as a whole token at the start of the name, e.g. o3, o4-mini.
    private static final Pattern O_SERIES = Pattern.compile("^o[134](?:$|[-._].*)");

    private OpenAIReasoningEffort() {}

    public static String resolve(String model, String effort) {
        if (effort == null || !"none".equalsIgnoreCase(effort.trim())) {
            return effort;
        }
        if (model == null) {
            return null;
        }
        String name = model.toLowerCase(Locale.ROOT);

        Matcher gpt = GPT.matcher(name);
        if (gpt.find()) {
            int major = Integer.parseInt(gpt.group(1));
            int minor = gpt.group(2) == null ? 0 : Integer.parseInt(gpt.group(2));
            if (major > 5 || (major == 5 && minor >= 1)) {
                return "none";
            }
            if (major == 5) {
                return "minimal";
            }
            return null;
        }
        if (O_SERIES.matcher(name).matches()) {
            return "low";
        }
        return null;
    }
}
