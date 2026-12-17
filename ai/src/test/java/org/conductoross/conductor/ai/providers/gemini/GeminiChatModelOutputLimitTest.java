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

import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.providers.gemini.api.GeminiApi;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A function call cut off at the output limit must keep MAX_TOKENS. */
class GeminiChatModelOutputLimitTest {

    private static ChatResponse responseWith(String finishReason) {
        GeminiApi.Candidate candidate =
                new GeminiApi.Candidate(
                        new GeminiApi.Content(
                                "model",
                                List.of(
                                        GeminiApi.Part.functionCall(
                                                "write_file", Map.of("path", "report.md")))),
                        finishReason);
        GeminiApi.GenerateContentResponse response =
                new GeminiApi.GenerateContentResponse(
                        List.of(candidate), new GeminiApi.UsageMetadata(8, 256, null), "resp_1");
        return new GeminiChatModel(null).toSpringChatResponse(response, "gemini-2.5-pro");
    }

    @Test
    void functionCallCutOffAtTheOutputLimitKeepsMaxTokens() {
        assertEquals(
                "MAX_TOKENS",
                responseWith("MAX_TOKENS").getResult().getMetadata().getFinishReason());
    }

    @Test
    void finishedFunctionCallReportsToolCalls() {
        assertEquals(
                "TOOL_CALLS", responseWith("STOP").getResult().getMetadata().getFinishReason());
    }
}
