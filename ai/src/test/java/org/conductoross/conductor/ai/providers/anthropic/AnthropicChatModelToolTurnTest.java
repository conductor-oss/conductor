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
package org.conductoross.conductor.ai.providers.anthropic;

import java.util.ArrayList;
import java.util.List;

import org.conductoross.conductor.ai.providers.anthropic.api.AnthropicMessagesApi;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;

import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A tool-call turn from the conversation history carries the placeholder text "{}" (see {@code
 * LLMHelper}). Claude Opus 5.5 refuses a request whose assistant turns say "{}" before each
 * tool_use, so the Anthropic request must carry the tool_use block alone.
 */
class AnthropicChatModelToolTurnTest {

    private static final String RESPONSE =
            """
            {"id":"msg_1","type":"message","role":"assistant",
             "content":[{"type":"text","text":"done"}],
             "model":"claude-opus-5-5","stop_reason":"end_turn",
             "usage":{"input_tokens":10,"output_tokens":5}}
            """;

    @Test
    void placeholderTextIsNotSentWithToolUse() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(
                    new MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody(RESPONSE));
            server.start();
            String baseUrl = server.url("/").toString().replaceAll("/$", "");
            AnthropicChatModel chatModel =
                    new AnthropicChatModel(
                            new AnthropicMessagesApi(new OkHttpClient(), "test-key", baseUrl));

            AssistantMessage toolTurn =
                    AssistantMessage.builder()
                            .content("{}")
                            .toolCalls(
                                    List.of(
                                            new AssistantMessage.ToolCall(
                                                    "toolu_1_0",
                                                    "function",
                                                    "lookup",
                                                    "{\"key\":\"alpha\"}")))
                            .build();
            ToolResponseMessage toolResult =
                    ToolResponseMessage.builder()
                            .responses(
                                    List.of(
                                            new ToolResponseMessage.ToolResponse(
                                                    "toolu_1_0", "lookup", "code-17")))
                            .build();

            chatModel.call(
                    new Prompt(
                            List.of(new UserMessage("Get the codes."), toolTurn, toolResult),
                            AnthropicChatOptions.builder()
                                    .model("claude-opus-5-5")
                                    .maxTokens(256)
                                    .build()));

            RecordedRequest request = server.takeRequest();
            JsonNode assistant =
                    new ObjectMapper()
                            .readTree(request.getBody().readUtf8())
                            .get("messages")
                            .get(1);
            assertEquals("assistant", assistant.get("role").asString());
            List<String> blockTypes = new ArrayList<>();
            assistant.get("content").forEach(block -> blockTypes.add(block.get("type").asString()));
            assertEquals(List.of("tool_use"), blockTypes);
        }
    }

    @Test
    void toolUseCutOffAtTheOutputLimitKeepsMaxTokens() throws Exception {
        var response = callWithToolUse("max_tokens");

        assertEquals("MAX_TOKENS", response.getResult().getMetadata().getFinishReason());
        assertTrue(response.getResult().getOutput().hasToolCalls());
    }

    @Test
    void toolUseWithEndTurnReportsToolCalls() throws Exception {
        var response = callWithToolUse("end_turn");

        assertEquals("TOOL_CALLS", response.getResult().getMetadata().getFinishReason());
        assertTrue(response.getResult().getOutput().hasToolCalls());
    }

    private static ChatResponse callWithToolUse(String stopReason) throws Exception {
        String body =
                """
                {"id":"msg_2","type":"message","role":"assistant",
                 "content":[{"type":"tool_use","id":"toolu_2","name":"write_file",
                             "input":{"path":"report.md"}}],
                 "model":"claude-opus-5-5","stop_reason":"%s",
                 "usage":{"input_tokens":10,"output_tokens":256}}
                """
                        .formatted(stopReason);
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(
                    new MockResponse().setHeader("Content-Type", "application/json").setBody(body));
            server.start();
            String baseUrl = server.url("/").toString().replaceAll("/$", "");
            AnthropicChatModel chatModel =
                    new AnthropicChatModel(
                            new AnthropicMessagesApi(new OkHttpClient(), "test-key", baseUrl));

            return chatModel.call(
                    new Prompt(
                            List.of(new UserMessage("Write the report.")),
                            AnthropicChatOptions.builder()
                                    .model("claude-opus-5-5")
                                    .maxTokens(256)
                                    .build()));
        }
    }
}
