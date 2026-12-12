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

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.model.ChatCompletion;
import org.conductoross.conductor.ai.model.LLMResponse;
import org.conductoross.conductor.ai.model.WebSearchRequest;
import org.conductoross.conductor.ai.model.WebSource;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.sdk.workflow.executor.task.NonRetryableException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WebSearchTest {

    private static WebSearchRequest request(String provider, String query) {
        WebSearchRequest input = new WebSearchRequest();
        input.setLlmProvider(provider);
        input.setModel("some-model");
        input.setQuery(query);
        return input;
    }

    private static LLMs answering(String text, List<WebSource> sources) {
        LLMs llm = mock(LLMs.class);
        LLMResponse response = new LLMResponse();
        response.setResult(text);
        response.setWebSources(sources);
        when(llm.chatComplete(any(), any())).thenReturn(response);
        return llm;
    }

    @Test
    void reportsTheTokensOfItsChatCall() {
        LLMs llm = mock(LLMs.class);
        LLMResponse response = new LLMResponse();
        response.setResult("Neoclouds rent GPUs.");
        response.setPromptTokens(3000);
        response.setCompletionTokens(150);
        response.setTokenUsed(3150);
        when(llm.chatComplete(any(), any())).thenReturn(response);

        Map<String, Object> out =
                WebSearch.search(llm, new Task(), request("openai", "neocloud companies"));

        assertEquals(3000, out.get(LLMResponse.PROMPT_TOKENS));
        assertEquals(150, out.get(LLMResponse.COMPLETION_TOKENS));
        assertEquals(3150, out.get(LLMResponse.TOKEN_USED));
    }

    @Test
    void searchesWithTheProvidersBuiltInSearchAndReturnsItsSources() {
        LLMs llm =
                answering(
                        "Neoclouds rent GPUs. [a.example]",
                        List.of(
                                new WebSource(
                                        "A",
                                        "https://a.example/x?utm_source=openai",
                                        "April 30, 2026",
                                        "about a")));

        Map<String, Object> out =
                WebSearch.search(llm, new Task(), request("anthropic", "neocloud companies"));

        ArgumentCaptor<ChatCompletion> chat = ArgumentCaptor.forClass(ChatCompletion.class);
        verify(llm).chatComplete(any(), chat.capture());
        assertTrue(chat.getValue().isWebSearch());
        assertEquals("anthropic", chat.getValue().getLlmProvider());
        assertEquals("some-model", chat.getValue().getModel());
        assertEquals("neocloud companies", chat.getValue().getMessages().get(0).getMessage());
        assertEquals("neocloud companies", out.get("query"));
        assertEquals(
                List.of(
                        Map.of(
                                "title", "A",
                                "url", "https://a.example/x",
                                "published", "April 30, 2026",
                                "snippet", "about a")),
                out.get("results"));
        assertEquals("Neoclouds rent GPUs. [a.example]", out.get("text"));
        assertNull(out.get("error"));
    }

    @Test
    void aProviderWithoutBuiltInSearchIsRejected() {
        LLMs llm = mock(LLMs.class);
        assertThrows(
                NonRetryableException.class,
                () -> WebSearch.search(llm, new Task(), request("mistral", "q")));
        verifyNoInteractions(llm);
    }

    @Test
    void aBlankQueryIsRejected() {
        LLMs llm = mock(LLMs.class);
        assertThrows(
                NonRetryableException.class,
                () -> WebSearch.search(llm, new Task(), request("openai", " ")));
        verifyNoInteractions(llm);
    }

    @Test
    void aSearchWithoutSourcesIsAnError() {
        LLMs llm = answering("I could not find anything.", null);

        Map<String, Object> out = WebSearch.search(llm, new Task(), request("openai", "q"));

        assertEquals(List.of(), out.get("results"));
        assertEquals("I could not find anything.", out.get("text"));
        assertTrue(out.get("error").toString().contains("no pages"));
    }

    @Test
    void sourcesAreDeduplicatedByUrlAndCappedAtTheLimit() {
        List<Map<String, Object>> results =
                WebSearch.results(
                        List.of(
                                new WebSource("A", "https://a.example/", null, null),
                                new WebSource(
                                        "A again",
                                        "https://a.example/?utm_source=openai",
                                        null,
                                        null),
                                new WebSource("blank", "", null, null),
                                new WebSource("B", "https://b.example/", null, null),
                                new WebSource("C", "https://c.example/", null, null)),
                        2);

        assertEquals(
                List.of("https://a.example/", "https://b.example/"),
                results.stream().map(r -> r.get("url")).toList());
        assertEquals("A", results.get(0).get("title"));
    }

    @Test
    void missingFieldsAreEmptyAndLongSnippetsAreCut() {
        Map<String, Object> bare =
                WebSearch.results(List.of(new WebSource(null, "https://a.example/", null, null)), 5)
                        .get(0);
        Map<String, Object> expected = new HashMap<>();
        expected.put("title", "");
        expected.put("url", "https://a.example/");
        expected.put("published", null);
        expected.put("snippet", "");
        assertEquals(expected, bare);

        String snippet =
                (String)
                        WebSearch.results(
                                        List.of(
                                                new WebSource(
                                                        "A",
                                                        "https://a.example/",
                                                        null,
                                                        "x".repeat(1000))),
                                        5)
                                .get(0)
                                .get("snippet");
        assertEquals(WebSearch.MAX_SNIPPET_CHARS, snippet.length());
    }

    @Test
    void theOpenAiSearchTagIsRemovedWhereverItIs() {
        assertEquals(
                "https://a.example/x?page=2",
                WebSearch.withoutSearchTag("https://a.example/x?utm_source=openai&page=2"));
        assertEquals(
                "https://a.example/x?page=2",
                WebSearch.withoutSearchTag("https://a.example/x?page=2&utm_source=openai"));
        assertEquals(
                "https://a.example/x?utm_source=news",
                WebSearch.withoutSearchTag("https://a.example/x?utm_source=news"));
    }

    @Test
    void cuttingTextKeepsSurrogatePairsWhole() {
        // "𠮷" (U+20BB7) is one character stored as two UTF-16 units.
        String text = "ab𠮷cd";
        assertEquals("ab", WebSearch.cut(text, 3));
        assertEquals("ab𠮷", WebSearch.cut(text, 4));
        assertEquals("東京", WebSearch.cut("東京タワー", 2));
    }
}
