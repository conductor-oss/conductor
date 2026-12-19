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

import java.util.List;

import org.conductoross.conductor.ai.providers.openai.api.OpenAIChatCompletionsApi;
import org.conductoross.conductor.ai.providers.openai.api.OpenAIChatCompletionsApi.ChatCompletionRequest;
import org.conductoross.conductor.ai.providers.openai.api.OpenAIChatCompletionsApi.ChatCompletionResult;
import org.conductoross.conductor.ai.providers.openai.api.OpenAIChatCompletionsApi.Choice;
import org.conductoross.conductor.ai.providers.openai.api.OpenAIChatCompletionsApi.FunctionCall;
import org.conductoross.conductor.ai.providers.openai.api.OpenAIChatCompletionsApi.MessageItem;
import org.conductoross.conductor.ai.providers.openai.api.OpenAIChatCompletionsApi.ToolCallItem;
import org.conductoross.conductor.ai.providers.openai.api.OpenAIResponsesApi;
import org.conductoross.conductor.ai.providers.openai.api.OpenAIResponsesApi.OutputItem;
import org.conductoross.conductor.ai.providers.openai.api.OpenAIResponsesApi.ResponseRequest;
import org.conductoross.conductor.ai.providers.openai.api.OpenAIResponsesApi.ResponseResult;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A tool call cut off at the output limit must keep the output limit finish reason. */
class OpenAIOutputLimitTest {

    private static ChatCompletionResult chatCompletion(String finishReason) {
        ToolCallItem call =
                new ToolCallItem(
                        "call_1",
                        "function",
                        new FunctionCall("write_file", "{\"path\":\"report.md\""));
        return new ChatCompletionResult(
                "cmpl_1",
                "chat.completion",
                "grok-4",
                List.of(new Choice(0, MessageItem.assistant("", List.of(call)), finishReason)),
                new OpenAIChatCompletionsApi.Usage(10, 256, 266));
    }

    private static ChatResponse callChatCompletions(String finishReason) throws Exception {
        OpenAIChatCompletionsApi api = mock(OpenAIChatCompletionsApi.class);
        when(api.createChatCompletion(any(ChatCompletionRequest.class)))
                .thenReturn(chatCompletion(finishReason));
        return new OpenAICompatChatModel(api)
                .call(
                        new Prompt(
                                "Write the report.",
                                ChatOptions.builder().model("grok-4").build()));
    }

    private static ChatResponse callResponses(String status) throws Exception {
        OpenAIResponsesApi api = mock(OpenAIResponsesApi.class);
        OutputItem call =
                new OutputItem(
                        "function_call",
                        "fc_1",
                        null,
                        null,
                        status,
                        "call_1",
                        "write_file",
                        "{\"path\":\"report.md\"",
                        null);
        ResponseResult result =
                new ResponseResult(
                        "resp_1",
                        "response",
                        "gpt-5",
                        status,
                        List.of(call),
                        null,
                        null,
                        null,
                        null,
                        null,
                        null);
        when(api.createResponse(any(ResponseRequest.class))).thenReturn(result);
        return new OpenAIResponsesChatModel(api)
                .call(
                        new Prompt(
                                "Write the report.",
                                OpenAIResponsesChatOptions.builder().model("gpt-5").build()));
    }

    @Test
    void chatCompletionsToolCallCutOffAtTheOutputLimitKeepsMaxTokens() throws Exception {
        assertEquals(
                "MAX_TOKENS",
                callChatCompletions("length").getResult().getMetadata().getFinishReason());
    }

    @Test
    void chatCompletionsFinishedToolCallReportsToolCalls() throws Exception {
        assertEquals(
                "TOOL_CALLS",
                callChatCompletions("tool_calls").getResult().getMetadata().getFinishReason());
    }

    @Test
    void chatCompletionsToolCallWithStopReportsToolCalls() throws Exception {
        // Some OpenAI-compatible providers return "stop" with tool calls.
        assertEquals(
                "TOOL_CALLS",
                callChatCompletions("stop").getResult().getMetadata().getFinishReason());
    }

    @Test
    void responsesToolCallCutOffAtTheOutputLimitKeepsMaxTokens() throws Exception {
        assertEquals(
                "MAX_TOKENS",
                callResponses("incomplete").getResult().getMetadata().getFinishReason());
    }

    @Test
    void responsesFinishedToolCallReportsToolCalls() throws Exception {
        assertEquals(
                "TOOL_CALLS",
                callResponses("completed").getResult().getMetadata().getFinishReason());
    }
}
