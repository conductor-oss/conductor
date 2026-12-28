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

import org.conductoross.conductor.ai.model.WebSource;
import org.conductoross.conductor.ai.providers.openai.api.OpenAIResponsesApi;
import org.conductoross.conductor.ai.providers.openai.api.OpenAIResponsesApi.ResponseRequest;
import org.conductoross.conductor.ai.providers.openai.api.OpenAIResponsesApi.ResponseResult;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;

import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The pages OpenAI's web search cites reach the response metadata. */
class OpenAIResponsesChatModelWebSearchTest {

    @Test
    void urlCitationsBecomeWebSources() throws Exception {
        String responseJson =
                """
                {"id": "resp_1", "object": "response", "model": "gpt-4.1", "status": "completed",
                 "output": [
                  {"type": "web_search_call", "id": "ws_1", "status": "completed"},
                  {"type": "message", "id": "msg_1", "role": "assistant", "status": "completed",
                   "content": [
                    {"type": "output_text",
                     "text": "Conductor is an orchestration engine ([github.com](https://github.com/conductor-oss/conductor?utm_source=openai)).",
                     "annotations": [
                      {"type": "url_citation", "start_index": 37, "end_index": 120,
                       "url": "https://github.com/conductor-oss/conductor?utm_source=openai",
                       "title": "conductor-oss/conductor"},
                      {"type": "url_citation", "start_index": 37, "end_index": 120,
                       "url": "https://github.com/conductor-oss/conductor?utm_source=openai",
                       "title": "conductor-oss/conductor"}]}]}],
                 "usage": {"input_tokens": 10, "output_tokens": 20, "total_tokens": 30}}
                """;
        OpenAIResponsesApi api = mock(OpenAIResponsesApi.class);
        when(api.createResponse(any(ResponseRequest.class)))
                .thenReturn(new ObjectMapper().readValue(responseJson, ResponseResult.class));

        ChatResponse response =
                new OpenAIResponsesChatModel(api)
                        .call(
                                new Prompt(
                                        "conductor",
                                        OpenAIResponsesChatOptions.builder()
                                                .model("gpt-4.1")
                                                .build()));

        assertEquals(
                List.of(
                        new WebSource(
                                "conductor-oss/conductor",
                                "https://github.com/conductor-oss/conductor?utm_source=openai",
                                null,
                                null)),
                response.getMetadata().get(WebSource.METADATA_KEY));
    }
}
