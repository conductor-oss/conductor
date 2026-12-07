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

import java.util.List;

import org.conductoross.conductor.ai.model.WebSource;
import org.conductoross.conductor.ai.providers.anthropic.api.AnthropicMessagesApi;
import org.conductoross.conductor.ai.providers.anthropic.api.AnthropicMessagesApi.MessagesRequest;
import org.conductoross.conductor.ai.providers.anthropic.api.AnthropicMessagesApi.MessagesResponse;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;

import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The pages Anthropic's web search returns and cites reach the response metadata. */
class AnthropicChatModelWebSearchTest {

    private static ChatResponse call(String responseJson) throws Exception {
        AnthropicMessagesApi api = mock(AnthropicMessagesApi.class);
        when(api.createMessage(any(MessagesRequest.class)))
                .thenReturn(new ObjectMapper().readValue(responseJson, MessagesResponse.class));
        AnthropicChatOptions options =
                AnthropicChatOptions.builder().model("claude-sonnet-4-5").maxTokens(1024).build();
        return new AnthropicChatModel(api).call(new Prompt("conductor", options));
    }

    @Test
    void searchResultsAndCitedTextBecomeWebSources() throws Exception {
        ChatResponse response =
                call(
                        """
                        {"id": "msg_1", "type": "message", "role": "assistant",
                         "model": "claude-sonnet-4-5", "stop_reason": "end_turn",
                         "content": [
                          {"type": "text", "text": "Let me search."},
                          {"type": "server_tool_use", "id": "srvtoolu_1", "name": "web_search",
                           "input": {"query": "conductor"}},
                          {"type": "web_search_tool_result", "tool_use_id": "srvtoolu_1",
                           "content": [
                            {"type": "web_search_result",
                             "url": "https://github.com/conductor-oss/conductor",
                             "title": "conductor-oss/conductor", "encrypted_content": "e1",
                             "page_age": "April 30, 2026"},
                            {"type": "web_search_result", "url": "https://docs.conductor-oss.org/",
                             "title": "Conductor Docs", "encrypted_content": "e2"}]},
                          {"type": "text", "text": "Conductor is an orchestration engine.",
                           "citations": [
                            {"type": "web_search_result_location",
                             "url": "https://docs.conductor-oss.org/", "title": "Conductor Docs",
                             "encrypted_index": "i1",
                             "cited_text": "Conductor is a workflow orchestration engine."}]}],
                         "usage": {"input_tokens": 10, "output_tokens": 20}}
                        """);

        assertEquals(
                "Let me search.\nConductor is an orchestration engine.",
                response.getResult().getOutput().getText());
        assertEquals(
                List.of(
                        new WebSource(
                                "conductor-oss/conductor",
                                "https://github.com/conductor-oss/conductor",
                                "April 30, 2026",
                                null),
                        new WebSource(
                                "Conductor Docs",
                                "https://docs.conductor-oss.org/",
                                null,
                                "Conductor is a workflow orchestration engine.")),
                response.getMetadata().get(WebSource.METADATA_KEY));
    }

    @Test
    void aSearchErrorGivesNoWebSources() throws Exception {
        ChatResponse response =
                call(
                        """
                        {"id": "msg_2", "type": "message", "role": "assistant",
                         "model": "claude-sonnet-4-5", "stop_reason": "end_turn",
                         "content": [
                          {"type": "web_search_tool_result", "tool_use_id": "srvtoolu_1",
                           "content": {"type": "web_search_tool_result_error",
                                       "error_code": "max_uses_exceeded"}},
                          {"type": "text", "text": "I could not search."}],
                         "usage": {"input_tokens": 10, "output_tokens": 5}}
                        """);

        assertEquals("I could not search.", response.getResult().getOutput().getText());
        assertNull(response.getMetadata().get(WebSource.METADATA_KEY));
    }
}
