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

import org.conductoross.conductor.ai.model.ChatCompletion;
import org.conductoross.conductor.ai.providers.azureopenai.AzureOpenAI;
import org.conductoross.conductor.ai.providers.azureopenai.AzureOpenAIConfiguration;
import org.junit.jupiter.api.Test;

import okhttp3.OkHttpClient;

import static org.junit.jupiter.api.Assertions.*;

class OpenAIReasoningEffortTest {

    @Test
    void gpt51None() {
        assertEquals("none", OpenAIReasoningEffort.resolve("gpt-5.1", "none"));
    }

    @Test
    void gpt52MiniNone() {
        assertEquals("none", OpenAIReasoningEffort.resolve("gpt-5.2-mini", "none"));
    }

    @Test
    void gpt5NoneMinimal() {
        assertEquals("minimal", OpenAIReasoningEffort.resolve("gpt-5", "none"));
    }

    @Test
    void gpt5MiniNoneMinimal() {
        assertEquals("minimal", OpenAIReasoningEffort.resolve("gpt-5-mini", "none"));
    }

    @Test
    void o3NoneLow() {
        assertEquals("low", OpenAIReasoningEffort.resolve("o3", "none"));
    }

    @Test
    void o4MiniNoneLow() {
        assertEquals("low", OpenAIReasoningEffort.resolve("o4-mini", "none"));
    }

    @Test
    void gpt4oNoneNull() {
        assertNull(OpenAIReasoningEffort.resolve("gpt-4o", "none"));
    }

    @Test
    void gpt41NoneNull() {
        assertNull(OpenAIReasoningEffort.resolve("gpt-4.1", "none"));
    }

    @Test
    void gpt5HighUnchanged() {
        assertEquals("high", OpenAIReasoningEffort.resolve("gpt-5", "high"));
    }

    @Test
    void upperCaseNone() {
        assertEquals("none", OpenAIReasoningEffort.resolve("gpt-5.1", "NONE"));
    }

    @Test
    void nullModelNoneNull() {
        assertNull(OpenAIReasoningEffort.resolve(null, "none"));
    }

    @Test
    void gpt6None() {
        assertEquals("none", OpenAIReasoningEffort.resolve("gpt-6", "none"));
    }

    @Test
    void gpt5DatedNoneMinimal() {
        assertEquals("minimal", OpenAIReasoningEffort.resolve("gpt-5-2025-08-07", "none"));
    }

    @Test
    void gpt5NanoNoneMinimal() {
        assertEquals("minimal", OpenAIReasoningEffort.resolve("gpt-5-nano", "none"));
    }

    @Test
    void openAiChatOptionsUseResolvedEffort() {
        OpenAIConfiguration config = new OpenAIConfiguration();
        config.setApiKey("test-key");
        OpenAI openAI = new OpenAI(config, new OkHttpClient());

        assertEquals("none", effort(openAI, "gpt-5.1", "none"));
        assertEquals("minimal", effort(openAI, "gpt-5-mini", "none"));
        assertNull(effort(openAI, "gpt-4o", "none"));
        assertEquals("high", effort(openAI, "gpt-5", "high"));
    }

    @Test
    void azureChatOptionsUseResolvedEffort() {
        AzureOpenAIConfiguration config = new AzureOpenAIConfiguration();
        config.setApiKey("test-key");
        config.setBaseURL("https://myresource.openai.azure.com");
        config.setDeploymentName("gpt-5.1");
        AzureOpenAI azure = new AzureOpenAI(config, new OkHttpClient());

        ChatCompletion input = new ChatCompletion();
        input.setModel("gpt-5.1");
        input.setReasoningEffort("none");
        OpenAIResponsesChatOptions options =
                (OpenAIResponsesChatOptions) azure.getChatOptions(input);
        assertEquals("none", options.getReasoningEffort());
    }

    private static String effort(OpenAI openAI, String model, String effort) {
        ChatCompletion input = new ChatCompletion();
        input.setModel(model);
        input.setReasoningEffort(effort);
        return ((OpenAIResponsesChatOptions) openAI.getChatOptions(input)).getReasoningEffort();
    }
}
