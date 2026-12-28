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
package org.conductoross.conductor.ai.providers;

/**
 * Model selection for the live provider integration tests.
 *
 * <p>Each real-call test reads its model id from an environment variable with a pinned fallback, so
 * a model retirement is an org-variable flip in {@code .github/workflows/llm-media-integration.yml}
 * rather than a code change. The env-var names ({@code OPENAI_MODEL}, {@code ANTHROPIC_MODEL}, ...)
 * match the convention already used by the AgentSpan live-e2e job in {@code ci.yml}.
 */
public final class TestModels {

    private TestModels() {}

    /**
     * Returns the value of environment variable {@code name}, or {@code fallback} when it is unset
     * or blank. An org variable left unconfigured resolves to an empty string in the workflow, so
     * blank is treated the same as absent and the pinned default applies.
     */
    public static String envOrDefault(String name, String fallback) {
        String value = System.getenv(name);
        return (value == null || value.isBlank()) ? fallback : value;
    }
}
