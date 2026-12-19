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

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.conductoross.conductor.ai.model.WebSource;
import org.conductoross.conductor.ai.providers.anthropic.api.AnthropicMessagesApi;
import org.conductoross.conductor.ai.providers.anthropic.api.AnthropicMessagesApi.Citation;
import org.conductoross.conductor.ai.providers.anthropic.api.AnthropicMessagesApi.ContentBlock;
import org.conductoross.conductor.ai.providers.anthropic.api.AnthropicMessagesApi.Message;
import org.conductoross.conductor.ai.providers.anthropic.api.AnthropicMessagesApi.MessagesRequest;
import org.conductoross.conductor.ai.providers.anthropic.api.AnthropicMessagesApi.MessagesResponse;
import org.conductoross.conductor.ai.providers.anthropic.api.AnthropicMessagesApi.OutputConfig;
import org.conductoross.conductor.ai.providers.anthropic.api.AnthropicMessagesApi.ResponseContentBlock;
import org.conductoross.conductor.ai.providers.anthropic.api.AnthropicMessagesApi.ResponseUsage;
import org.conductoross.conductor.ai.providers.anthropic.api.AnthropicMessagesApi.Thinking;
import org.conductoross.conductor.ai.providers.anthropic.api.AnthropicMessagesApi.WebSearchResult;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

/**
 * Spring AI {@link ChatModel} implementation backed by the Anthropic Messages API via OkHttp.
 *
 * <p>Converts Spring AI {@link Prompt} messages to Anthropic Messages API format, calls the API,
 * and converts the response back to Spring AI's {@link ChatResponse}.
 */
@Slf4j
public class AnthropicChatModel implements ChatModel {

    /** The text LLMHelper gives a tool-call turn; it is not model output. */
    private static final String TOOL_CALL_PLACEHOLDER_TEXT = "{}";

    private static final int DEFAULT_MAX_TOKENS = 8192;
    private static final int MIN_ANSWER_TOKENS = 8192;

    private final AnthropicMessagesApi messagesApi;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public AnthropicChatModel(AnthropicMessagesApi messagesApi) {
        this.messagesApi = messagesApi;
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        try {
            MessagesRequest request = buildRequest(prompt);
            MessagesResponse result = messagesApi.createMessage(request);
            return toSpringChatResponse(result, prompt.getOptions());
        } catch (IOException e) {
            throw new RuntimeException("Anthropic Messages API call failed: " + e.getMessage(), e);
        }
    }

    private MessagesRequest buildRequest(Prompt prompt) {
        List<org.springframework.ai.chat.messages.Message> springMessages =
                prompt.getInstructions();
        ChatOptions options = prompt.getOptions();

        // Extract system messages
        String system = null;
        List<org.springframework.ai.chat.messages.Message> nonSystemMessages = new ArrayList<>();
        for (org.springframework.ai.chat.messages.Message msg : springMessages) {
            if (msg.getMessageType() == MessageType.SYSTEM) {
                String sysText = ((SystemMessage) msg).getText();
                system = system == null ? sysText : system + "\n" + sysText;
            } else {
                nonSystemMessages.add(msg);
            }
        }

        // Convert messages to Anthropic format
        List<Message> messages = new ArrayList<>();
        for (org.springframework.ai.chat.messages.Message msg : nonSystemMessages) {
            messages.addAll(convertMessage(msg));
        }

        // Extract options — Spring AI's ChatClient may merge AnthropicChatOptions with
        // ToolCallingChatOptions (the model's default), producing a non-Anthropic type.
        // We handle both cases and always guarantee max_tokens (required by Anthropic API).
        AnthropicChatOptions opts = options instanceof AnthropicChatOptions aco ? aco : null;

        MessagesRequest.Builder builder =
                MessagesRequest.builder().messages(messages).system(system);

        if (opts != null) {
            Integer maxTokens = opts.getMaxTokens();
            int effectiveMaxTokens =
                    maxTokens != null && maxTokens > 0 ? maxTokens : DEFAULT_MAX_TOKENS;
            builder.model(opts.getModel())
                    .maxTokens(effectiveMaxTokens)
                    .temperature(opts.getTemperature())
                    .topP(opts.getTopP())
                    .topK(opts.getTopK())
                    .stopSequences(opts.getStopSequences())
                    .tools(opts.getTools());

            // Thinking + effort. Opus 4.7+, Fable 5, and Mythos reject the legacy
            // ``thinking.type.enabled`` shape with HTTP 400 and require
            // ``thinking.type.adaptive`` + ``output_config.effort`` instead. Opus 4.6 / Sonnet 4.6
            // accept both (enabled deprecated); 4.5-and-earlier and Haiku accept only enabled.
            // See requiresAdaptiveThinking for the full matrix.
            boolean adaptiveOnly = requiresAdaptiveThinking(opts.getModel());
            Integer budget = opts.getThinkingBudgetTokens();
            boolean wantsThinking = budget != null && budget > 0;
            String effort = opts.getReasoningEffort();

            if (EFFORT_NONE.equalsIgnoreCase(effort)) {
                // reasoningEffort "none" asks for no thinking. Recent models think by default when
                // the thinking field is omitted, and each line has its own off switch (see
                // thinkingOff). An off switch replaces any thinking budget, and
                // output_config.effort
                // is left out: between_tools and disabled reject the xhigh and max levels.
                ThinkingOff off = thinkingOff(opts.getModel());
                effort = off.effort();
                if (off.thinking() != null) {
                    builder.thinking(off.thinking());
                }
            } else if (adaptiveOnly) {
                if (wantsThinking) {
                    builder.thinking(Thinking.adaptive());
                    if (effort == null || effort.isBlank()) {
                        effort = budgetToEffort(budget);
                    }
                }
            } else if (wantsThinking) {
                builder.thinking(Thinking.enabled(budget));
                // Legacy thinking and the visible answer share max_tokens. Reserve answer room
                // even when the request already satisfies budget_tokens < max_tokens.
                if (effectiveMaxTokens - budget < MIN_ANSWER_TOKENS) {
                    int adjustedMaxTokens = Math.addExact(budget, MIN_ANSWER_TOKENS);
                    log.warn(
                            "Raising Anthropic max_tokens from {} to {} for thinking budget {}",
                            effectiveMaxTokens,
                            adjustedMaxTokens,
                            budget);
                    builder.maxTokens(adjustedMaxTokens);
                }
            }

            if (effort != null && !effort.isBlank()) {
                builder.outputConfig(new OutputConfig(effort));
            }

            // Check if code_execution tool is present — requires beta header
            if (opts.getTools() != null) {
                boolean hasCodeExec =
                        opts.getTools().stream()
                                .anyMatch(t -> "code_execution_20250825".equals(t.type()));
                if (hasCodeExec) {
                    builder.betaFeatures(List.of("code-execution-2025-08-25"));
                }
            }
        } else if (options != null) {
            Integer maxTokens = options.getMaxTokens();
            builder.model(options.getModel())
                    .maxTokens(maxTokens != null && maxTokens > 0 ? maxTokens : DEFAULT_MAX_TOKENS)
                    .temperature(options.getTemperature())
                    .topP(options.getTopP())
                    .topK(options.getTopK())
                    .stopSequences(options.getStopSequences());
        } else {
            builder.maxTokens(DEFAULT_MAX_TOKENS);
        }

        return builder.build();
    }

    @SuppressWarnings("unchecked")
    private List<Message> convertMessage(org.springframework.ai.chat.messages.Message msg) {
        List<Message> messages = new ArrayList<>();

        switch (msg.getMessageType()) {
            case USER -> {
                UserMessage userMsg = (UserMessage) msg;
                List<org.springframework.ai.content.Media> media = userMsg.getMedia();
                if (media != null && !media.isEmpty()) {
                    // Multi-modal: text + image content blocks. Without this the
                    // image is silently dropped and the model never sees it.
                    List<ContentBlock> blocks = new ArrayList<>();
                    if (userMsg.getText() != null && !userMsg.getText().isBlank()) {
                        blocks.add(ContentBlock.text(userMsg.getText()));
                    }
                    for (org.springframework.ai.content.Media m : media) {
                        String mediaType =
                                m.getMimeType() != null
                                        ? m.getMimeType().toString()
                                        : "application/octet-stream";
                        // Conductor downloads media URLs to bytes upstream; encode
                        // to the base64 payload Anthropic's image source expects.
                        String base64 =
                                m.getData() instanceof byte[] bytes
                                        ? java.util.Base64.getEncoder().encodeToString(bytes)
                                        : m.getData().toString();
                        blocks.add(ContentBlock.image(mediaType, base64));
                    }
                    messages.add(Message.user(blocks));
                } else {
                    messages.add(Message.user(userMsg.getText()));
                }
            }

            case ASSISTANT -> {
                AssistantMessage assistantMsg = (AssistantMessage) msg;
                if (assistantMsg.hasToolCalls()) {
                    // Convert tool calls to content blocks
                    List<ContentBlock> blocks = new ArrayList<>();
                    // A placeholder text block makes Claude Opus 5.5 refuse the request.
                    String text = assistantMsg.getText();
                    if (text != null
                            && !text.isBlank()
                            && !TOOL_CALL_PLACEHOLDER_TEXT.equals(text.trim())) {
                        blocks.add(ContentBlock.text(text));
                    }
                    for (AssistantMessage.ToolCall tc : assistantMsg.getToolCalls()) {
                        Object input;
                        try {
                            input = objectMapper.readValue(tc.arguments(), Map.class);
                        } catch (Exception e) {
                            input = Map.of();
                        }
                        blocks.add(ContentBlock.toolUse(tc.id(), tc.name(), input));
                    }
                    messages.add(Message.assistant(blocks));
                } else {
                    String text = assistantMsg.getText();
                    if (text != null && !text.isBlank()) {
                        messages.add(Message.assistant(text));
                    }
                }
            }

            case TOOL -> {
                ToolResponseMessage toolMsg = (ToolResponseMessage) msg;
                List<ContentBlock> blocks = new ArrayList<>();
                for (ToolResponseMessage.ToolResponse tr : toolMsg.getResponses()) {
                    blocks.add(ContentBlock.toolResult(tr.id(), tr.responseData()));
                }
                messages.add(new Message("user", blocks));
            }

            default -> log.warn("Unsupported message type: {}", msg.getMessageType());
        }

        return messages;
    }

    private ChatResponse toSpringChatResponse(MessagesResponse result, ChatOptions options) {
        List<Generation> generations = new ArrayList<>();
        List<AssistantMessage.ToolCall> toolCalls = new ArrayList<>();
        StringBuilder textBuilder = new StringBuilder();
        StringBuilder reasoningBuilder = new StringBuilder();
        Map<String, WebSource> sources = new LinkedHashMap<>();
        String finishReason = mapStopReason(result.stopReason());
        boolean surfaceReasoning =
                options instanceof AnthropicChatOptions aco
                        && aco.getReasoningSummary() != null
                        && !aco.getReasoningSummary().isBlank();

        if (result.content() != null) {
            for (ResponseContentBlock block : result.content()) {
                switch (block.type()) {
                    case "text" -> {
                        if (block.text() != null) {
                            if (!textBuilder.isEmpty()) {
                                textBuilder.append("\n");
                            }
                            textBuilder.append(block.text());
                        }
                        addCitedText(block.citations(), sources);
                    }
                    case "web_search_tool_result" -> addSearchResults(block.content(), sources);
                    case "tool_use" -> {
                        String argsJson;
                        try {
                            argsJson = objectMapper.writeValueAsString(block.input());
                        } catch (Exception e) {
                            argsJson = "{}";
                        }
                        toolCalls.add(
                                new AssistantMessage.ToolCall(
                                        block.id(), "function", block.name(), argsJson));
                        // Tool calls turn a normal stop into TOOL_CALLS. Any other reason
                        // stays, so a response cut off at the output limit keeps MAX_TOKENS.
                        if ("STOP".equals(finishReason)) {
                            finishReason = "TOOL_CALLS";
                        }
                    }
                    case "thinking" -> {
                        // Anthropic thinking blocks carry the model's chain-of-thought
                        // when extended thinking is enabled (via thinking_budget_tokens).
                        // We surface them on ChatResponseMetadata["reasoning"] only when
                        // the caller opted in via reasoningSummary, matching the gate
                        // we use for OpenAI and Gemini.
                        if (surfaceReasoning
                                && block.thinking() != null
                                && !block.thinking().isBlank()) {
                            if (!reasoningBuilder.isEmpty()) {
                                reasoningBuilder.append("\n\n");
                            }
                            reasoningBuilder.append(block.thinking());
                        }
                    }
                    default -> {
                        // code_execution_tool_result, etc.
                        // Server-side tool results — the text output is already in text blocks
                        log.debug("Ignoring content block type: {}", block.type());
                    }
                }
            }
        }

        // Build a single Generation with text + any tool calls
        AssistantMessage assistantMessage;
        if (!toolCalls.isEmpty()) {
            assistantMessage =
                    AssistantMessage.builder()
                            .content(textBuilder.toString())
                            .toolCalls(toolCalls)
                            .build();
        } else {
            assistantMessage = new AssistantMessage(textBuilder.toString());
        }

        ChatGenerationMetadata genMeta =
                ChatGenerationMetadata.builder().finishReason(finishReason).build();
        generations.add(new Generation(assistantMessage, genMeta));

        // Build usage metadata
        ResponseUsage usage = result.usage();
        int inputTok = usage != null && usage.inputTokens() != null ? usage.inputTokens() : 0;
        int outputTok = usage != null && usage.outputTokens() != null ? usage.outputTokens() : 0;
        DefaultUsage springUsage = new DefaultUsage(inputTok, outputTok, inputTok + outputTok);

        ChatResponseMetadata.Builder metaBuilder =
                ChatResponseMetadata.builder()
                        .id(result.id())
                        .model(result.model())
                        .usage(springUsage);

        // Anthropic does not break out a separate reasoning_tokens counter — extended
        // thinking is billed under output_tokens — so we only surface the text blob.
        if (!reasoningBuilder.isEmpty()) {
            metaBuilder.keyValue("reasoning", reasoningBuilder.toString());
        }
        if (!sources.isEmpty()) {
            metaBuilder.keyValue(WebSource.METADATA_KEY, List.copyOf(sources.values()));
        }

        return new ChatResponse(generations, metaBuilder.build());
    }

    /** Adds the pages a web_search_tool_result block lists; an error result lists none. */
    private void addSearchResults(Object content, Map<String, WebSource> sources) {
        if (content instanceof List<?> items) {
            items.stream()
                    .map(item -> objectMapper.convertValue(item, WebSearchResult.class))
                    .filter(page -> "web_search_result".equals(page.type()) && page.url() != null)
                    .forEach(
                            page ->
                                    sources.putIfAbsent(
                                            page.url(),
                                            new WebSource(
                                                    page.title(),
                                                    page.url(),
                                                    page.pageAge(),
                                                    null)));
        }
    }

    /** Gives each page the text block cites the cited text as its snippet. */
    private static void addCitedText(List<Citation> citations, Map<String, WebSource> sources) {
        if (citations == null) {
            return;
        }
        citations.stream()
                .filter(c -> "web_search_result_location".equals(c.type()) && c.url() != null)
                .forEach(
                        c ->
                                sources.merge(
                                        c.url(),
                                        new WebSource(c.title(), c.url(), null, c.citedText()),
                                        (page, cited) ->
                                                page.snippet() != null
                                                        ? page
                                                        : page.withSnippet(cited.snippet())));
    }

    /**
     * Model lines that use adaptive thinking ({@code thinking.type:"adaptive"} + {@code
     * output_config.effort}) rather than the legacy {@code thinking.type:"enabled"} + {@code
     * budget_tokens} shape. Matched as a substring on the line name -- no version digits -- so new
     * releases on these lines work without a code change. Per the adaptive-thinking docs (checked
     * 2026-06): the Opus line is adaptive from 4.6 onward (4.7+ reject enabled outright), and Fable
     * / Mythos are adaptive-only. Sonnet and Haiku still use enabled, so they are absent.
     * (Trade-off: legacy Opus 4.5-and-earlier -- 4.1/4.0 already retiring -- also match here and
     * would 400 on a thinking request; acceptable as those are deprecated.)
     */
    private static final List<String> ADAPTIVE_LINES = List.of("opus", "fable", "mythos");

    /** True if {@code model} uses adaptive thinking rather than the legacy enabled shape. */
    static boolean requiresAdaptiveThinking(String model) {
        if (model == null) return false;
        String m = model.toLowerCase();
        return ADAPTIVE_LINES.stream().anyMatch(m::contains);
    }

    /** The reasoningEffort value that asks for no thinking. */
    public static final String EFFORT_NONE = "none";

    /** What a request without thinking sends: the thinking field (null: none) and the effort. */
    public record ThinkingOff(Thinking thinking, String effort) {}

    private static final Pattern SONNET_5_5 = Pattern.compile("sonnet-5-5");
    private static final Pattern DISABLE_LINES =
            Pattern.compile("sonnet-5(-\\d{8})?$|haiku-5|opus-5(-\\d{8})?$");

    /**
     * How to turn thinking off on {@code model} (reasoningEffort "none"). Omitting the thinking
     * field no longer means "no thinking": Sonnet 5, Sonnet 5.5, Haiku 5.x, Opus 5 and later run
     * adaptive thinking by default. Per the Anthropic model docs (checked 2026-12):
     *
     * <ul>
     *   <li>Sonnet 5.5 rejects {@code disabled}; its off switch is {@code between_tools} (the model
     *       does not think before responding).
     *   <li>Sonnet 5, Haiku 5.x and Opus 5 accept {@code disabled}.
     *   <li>Opus 5.5, Fable and Mythos cannot turn thinking off: the lowest effort is the closest.
     *   <li>Earlier models (the 4.x and 3.x lines) do not think unless asked: nothing is sent.
     * </ul>
     */
    public static ThinkingOff thinkingOff(String model) {
        String m = model == null ? "" : model.toLowerCase();
        if (SONNET_5_5.matcher(m).find()) {
            return new ThinkingOff(Thinking.betweenTools(), null);
        }
        if (DISABLE_LINES.matcher(m).find()) {
            return new ThinkingOff(Thinking.disabled(), null);
        }
        if (requiresAdaptiveThinking(m) && !m.contains("-4-")) {
            return new ThinkingOff(null, "low");
        }
        return new ThinkingOff(null, null);
    }

    /**
     * Map a legacy ``thinkingTokenLimit`` budget onto an adaptive ``effort`` tier. Used only when a
     * caller specified a budget for a model that no longer accepts ``budget_tokens`` (Opus 4.7) and
     * didn't independently set ``reasoningEffort``. Thresholds roughly track Anthropic's published
     * guidance: bigger budgets → more thorough thinking.
     */
    static String budgetToEffort(int budget) {
        if (budget < 4_000) return "low";
        if (budget < 16_000) return "medium";
        if (budget < 32_000) return "high";
        return "xhigh";
    }

    private String mapStopReason(String stopReason) {
        if (stopReason == null) return "STOP";
        return switch (stopReason) {
            case "end_turn" -> "STOP";
            case "tool_use" -> "TOOL_CALLS";
            case "max_tokens" -> "MAX_TOKENS";
            case "stop_sequence" -> "STOP_SEQUENCE";
            default -> stopReason.toUpperCase();
        };
    }

    @Override
    public ChatOptions getDefaultOptions() {
        return ToolCallingChatOptions.builder().build();
    }
}
