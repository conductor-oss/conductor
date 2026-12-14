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
package org.conductoross.conductor.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.conductoross.conductor.ai.model.ChatCompletion;
import org.conductoross.conductor.ai.model.ChatMessage;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import com.netflix.conductor.common.metadata.tasks.Task;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * LLM-layer defects found while running the JavaScript SDK guardrail suite (suite 17) against a
 * local server. Each test asserts the correct behavior. On {@code main} both tests fail; with #2049
 * both pass.
 */
class LLMDefectsTest {

    /**
     * #2007: a tool result is a valid last message for every provider. A "Please continue where you
     * left off." prompt after it reads as a new user request, and models then call the tool again
     * with that text.
     */
    @Test
    void nothingIsAppendedAfterAToolResult() {
        List<Message> messages = new ArrayList<>();
        messages.add(new UserMessage("Fetch the order"));
        messages.add(
                ToolResponseMessage.builder()
                        .responses(
                                List.of(
                                        new ToolResponseMessage.ToolResponse(
                                                "call_1", "fetch", "ORDER-42")))
                        .build());

        LLMHelper.ensureLastMessageIsFromUser(messages);

        assertThat(messages).hasSize(2);
        assertThat(messages.getLast()).isInstanceOf(ToolResponseMessage.class);
    }

    /**
     * #2024: a JSON-output call whose messages do not ask for JSON, as the input of a retried task
     * is (it comes from the workflow definition, without the message that the history mapper
     * added). The request to the provider must still ask for JSON: OpenAI's JSON mode rejects a
     * request without the word "json" (HTTP 400).
     */
    @Test
    void jsonOutputCallWithoutJsonInItsMessagesStillAsksForJson() {
        LLMHelperChatCompleteTest.StagedChatModel model =
                new LLMHelperChatCompleteTest.StagedChatModel();
        model.stage(
                new ChatResponse(
                        List.of(
                                new Generation(
                                        new AssistantMessage("{\"passed\": true}"),
                                        ChatGenerationMetadata.builder()
                                                .finishReason("stop")
                                                .build())),
                        ChatResponseMetadata.builder().usage(new DefaultUsage(1, 1, 2)).build()));
        ChatCompletion call = new ChatCompletion();
        call.setLlmProvider("fake");
        call.setModel("fake-1");
        call.setJsonOutput(true);
        call.getMessages()
                .add(
                        new ChatMessage(
                                ChatMessage.Role.system,
                                "Decide if the content follows the policy."));
        call.getMessages().add(new ChatMessage(ChatMessage.Role.user, "Content: hello"));
        Task task = new Task();
        task.setTaskId("t-json-1");

        new LLMHelper(null, new ArrayList<>())
                .chatComplete(
                        task,
                        new LLMHelperChatCompleteTest.FakeAIModel(model),
                        call,
                        null,
                        x -> {});

        List<Message> sent = model.lastPrompt.getInstructions();
        assertThat(sent)
                .as("the request must ask for JSON")
                .anyMatch(
                        m ->
                                m.getText() != null
                                        && m.getText().toLowerCase(Locale.ROOT).contains("json"));
    }
}
