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

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.conductoross.conductor.ai.model.ChatCompletion;
import org.conductoross.conductor.ai.model.ChatMessage;
import org.conductoross.conductor.ai.model.LLMResponse;
import org.conductoross.conductor.ai.model.WebSearchRequest;
import org.conductoross.conductor.ai.model.WebSource;

import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.sdk.workflow.executor.task.NonRetryableException;

import okhttp3.HttpUrl;

import static org.apache.commons.lang3.StringUtils.isBlank;

/**
 * Searches the web with a model that has a built-in search tool. The results are the pages the
 * provider's search returned or cited, read from its structured response, not from the answer text.
 * The search is one LLM call of its own, so any agent can use it, whatever its own model.
 */
public final class WebSearch {

    /** Providers whose chat API has a built-in web search tool. */
    public static final Set<String> SUPPORTED_PROVIDERS = Set.of("openai", "anthropic");

    static final int MAX_RESULTS = 10;
    static final int MAX_SNIPPET_CHARS = 300;
    static final int MAX_ANSWER_CHARS = 4000;

    private WebSearch() {}

    public static boolean supports(String provider) {
        return provider != null && SUPPORTED_PROVIDERS.contains(provider.toLowerCase(Locale.ROOT));
    }

    public static Map<String, Object> search(LLMs llm, Task task, WebSearchRequest input) {
        if (!supports(input.getLlmProvider())) {
            throw new NonRetryableException(
                    "Web search needs a model from a provider with built-in search "
                            + SUPPORTED_PROVIDERS
                            + "; got '"
                            + input.getLlmProvider()
                            + "'");
        }
        if (isBlank(input.getQuery())) {
            throw new NonRetryableException("No query given to search the web");
        }
        int limit = Math.max(1, Math.min(input.getMaxResults(), MAX_RESULTS));
        LLMResponse response = llm.chatComplete(task, searchChat(input));

        String text = response.getResult() == null ? "" : response.getResult().toString();
        List<Map<String, Object>> results = results(response.getWebSources(), limit);
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("query", input.getQuery());
        output.put("results", results);
        output.put("text", cut(text, MAX_ANSWER_CHARS));
        // The search content is input to this call, so its tokens count toward the agent's limit.
        output.put(LLMResponse.PROMPT_TOKENS, response.getPromptTokens());
        output.put(LLMResponse.COMPLETION_TOKENS, response.getCompletionTokens());
        output.put(LLMResponse.TOKEN_USED, response.getTokenUsed());
        if (results.isEmpty()) {
            output.put("error", "the search returned no pages");
        }
        return output;
    }

    /** One chat call with the provider's built-in search on. */
    private static ChatCompletion searchChat(WebSearchRequest input) {
        ChatCompletion chat = new ChatCompletion();
        chat.setLlmProvider(input.getLlmProvider());
        chat.setIntegrationName(input.getIntegrationName());
        chat.setIntegrationNames(input.getIntegrationNames());
        chat.setModel(input.getModel());
        chat.setMaxTokens(input.getMaxTokens());
        chat.setWebSearch(true);
        chat.setInstructions(instructions());
        chat.setMessages(
                new ArrayList<>(List.of(new ChatMessage(ChatMessage.Role.user, input.getQuery()))));
        return chat;
    }

    static String instructions() {
        return "Today is "
                + LocalDate.now()
                + ". Search the web for the user's query and answer it in a few sentences. Cite"
                + " the pages you use.";
    }

    /**
     * The pages the search returned or cited, deduplicated by URL and capped at the limit. The
     * result format the LLM and the client see stays the same; it only gains fields.
     */
    static List<Map<String, Object>> results(List<WebSource> sources, int limit) {
        if (sources == null) {
            return List.of();
        }
        return sources.stream()
                .filter(source -> !isBlank(source.url()))
                .collect(
                        Collectors.toMap(
                                source -> withoutSearchTag(source.url()),
                                Function.identity(),
                                (first, later) -> first,
                                LinkedHashMap::new))
                .entrySet()
                .stream()
                .limit(limit)
                .map(entry -> result(entry.getValue(), entry.getKey()))
                .toList();
    }

    private static Map<String, Object> result(WebSource source, String url) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("title", source.title() == null ? "" : source.title());
        result.put("url", url);
        result.put("published", source.published());
        result.put(
                "snippet",
                source.snippet() == null ? "" : cut(source.snippet(), MAX_SNIPPET_CHARS));
        return result;
    }

    /** The URL without the utm_source=openai tag that OpenAI adds to search results. */
    static String withoutSearchTag(String url) {
        HttpUrl parsed = HttpUrl.parse(url);
        if (parsed == null || !"openai".equals(parsed.queryParameter("utm_source"))) {
            return url;
        }
        return parsed.newBuilder().removeAllQueryParameters("utm_source").build().toString();
    }

    /** At most max characters of the text, without splitting a surrogate pair. */
    static String cut(String text, int max) {
        if (text.length() <= max) {
            return text;
        }
        int end = Character.isHighSurrogate(text.charAt(max - 1)) ? max - 1 : max;
        return text.substring(0, end);
    }
}
