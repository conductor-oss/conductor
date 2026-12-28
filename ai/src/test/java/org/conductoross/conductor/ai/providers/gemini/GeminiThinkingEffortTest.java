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
package org.conductoross.conductor.ai.providers.gemini;

import org.conductoross.conductor.ai.model.ChatCompletion;
import org.conductoross.conductor.ai.providers.gemini.api.GeminiApi;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.config.ObjectMapperProvider;

import okhttp3.OkHttpClient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * reasoningEffort on Gemini: "none" turns thinking off where the model allows it, low/medium/high
 * map to thinkingLevel on Gemini 3, and every other case behaves as before.
 */
class GeminiThinkingEffortTest {

    @Test
    void flash25NoneSetsBudgetZero() {
        GeminiApi.ThinkingConfig c =
                GeminiChatModel.thinkingConfig("gemini-2.5-flash", null, null, "none");
        assertEquals(0, c.thinkingBudget());
        assertNull(c.thinkingLevel());
    }

    @Test
    void flash25NoneWinsOverThinkingTokenLimit() {
        GeminiApi.ThinkingConfig c =
                GeminiChatModel.thinkingConfig("gemini-2.5-flash", 4096, null, "none");
        assertEquals(0, c.thinkingBudget());
    }

    @Test
    void flash25NoneDropsIncludeThoughts() {
        GeminiApi.ThinkingConfig c =
                GeminiChatModel.thinkingConfig("gemini-2.5-flash", null, true, "none");
        assertEquals(0, c.thinkingBudget());
        assertNull(c.includeThoughts());
    }

    @Test
    void pro25NoneUsesMinimumBudget() {
        GeminiApi.ThinkingConfig c =
                GeminiChatModel.thinkingConfig("gemini-2.5-pro", null, null, "none");
        assertEquals(128, c.thinkingBudget());
        assertNull(c.thinkingLevel());
    }

    @Test
    void flash3NoneIsMinimalLevelWithoutBudget() {
        GeminiApi.ThinkingConfig c =
                GeminiChatModel.thinkingConfig("gemini-3-flash", 2048, null, "none");
        assertEquals("minimal", c.thinkingLevel());
        assertNull(c.thinkingBudget());
    }

    @Test
    void pro3NoneIsLowLevel() {
        GeminiApi.ThinkingConfig c =
                GeminiChatModel.thinkingConfig("gemini-3-pro", null, null, "none");
        assertEquals("low", c.thinkingLevel());
        assertNull(c.thinkingBudget());
    }

    @Test
    void pro3MediumIsHigh() {
        GeminiApi.ThinkingConfig c =
                GeminiChatModel.thinkingConfig("gemini-3-pro", null, null, "medium");
        assertEquals("high", c.thinkingLevel());
    }

    @Test
    void flash3HighIsHigh() {
        GeminiApi.ThinkingConfig c =
                GeminiChatModel.thinkingConfig("gemini-3-flash", null, null, "high");
        assertEquals("high", c.thinkingLevel());
        assertNull(c.thinkingBudget());
    }

    @Test
    void flash3XhighIsHighAndMediumIsMedium() {
        assertEquals(
                "high",
                GeminiChatModel.thinkingConfig("gemini-3-flash", null, null, "xhigh")
                        .thinkingLevel());
        assertEquals(
                "medium",
                GeminiChatModel.thinkingConfig("gemini-3-flash", null, null, "medium")
                        .thinkingLevel());
    }

    @Test
    void noneIsCaseInsensitive() {
        assertEquals(
                0,
                GeminiChatModel.thinkingConfig("Gemini-2.5-Flash", null, null, "NONE")
                        .thinkingBudget());
    }

    @Test
    void gemini20NoneSendsNothing() {
        assertNull(GeminiChatModel.thinkingConfig("gemini-2.0-flash", null, null, "none"));
    }

    @Test
    void blankEffortKeepsBudgetAsBefore() {
        GeminiApi.ThinkingConfig c =
                GeminiChatModel.thinkingConfig("gemini-2.5-flash", 2048, null, "");
        assertEquals(2048, c.thinkingBudget());
        assertNull(c.thinkingLevel());
        assertNull(GeminiChatModel.thinkingConfig("gemini-2.5-flash", null, null, null));
    }

    @Test
    void includeThoughtsKeptWithLevel() {
        GeminiApi.ThinkingConfig c =
                GeminiChatModel.thinkingConfig("gemini-3-flash", null, true, "high");
        assertEquals(Boolean.TRUE, c.includeThoughts());
    }

    @Test
    void thinkingLevelIsSerialisedAndNullFieldsAreOmitted() throws Exception {
        var mapper = new ObjectMapperProvider().getObjectMapper();
        String json =
                mapper.writeValueAsString(
                        GeminiChatModel.thinkingConfig("gemini-3-flash", null, null, "none"));
        assertTrue(json.contains("\"thinkingLevel\":\"minimal\""), json);
        assertFalse(json.contains("thinkingBudget"), json);
    }

    @Test
    void getChatOptionsCarriesReasoningEffort() {
        GeminiVertexConfiguration config = new GeminiVertexConfiguration();
        config.setProjectId("test-project");
        config.setLocation("us-central1");
        GeminiVertex vertex = new GeminiVertex(config, new OkHttpClient());
        ChatCompletion input = new ChatCompletion();
        input.setModel("gemini-2.5-flash");
        input.setReasoningEffort("none");
        GeminiChatOptions opts = (GeminiChatOptions) vertex.getChatOptions(input);
        assertEquals("none", opts.getReasoningEffort());
    }
}
