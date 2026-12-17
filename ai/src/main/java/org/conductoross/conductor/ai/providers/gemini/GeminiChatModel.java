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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.model.ToolSpec;
import org.conductoross.conductor.ai.providers.gemini.api.GeminiApi;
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
 * Spring AI {@link ChatModel} implementation backed by the OkHttp-based {@link GeminiApi} client.
 *
 * <p>Converts Spring AI {@link Prompt} messages to {@link GeminiApi.Content} objects, calls {@code
 * GeminiApi.generateContent()}, and converts the response back to Spring AI's {@link ChatResponse}.
 */
@Slf4j
public class GeminiChatModel implements ChatModel {

    private final GeminiApi api;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public GeminiChatModel(GeminiApi api) {
        this.api = api;
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        List<org.springframework.ai.chat.messages.Message> springMessages =
                prompt.getInstructions();
        ChatOptions options = prompt.getOptions();

        // Extract system messages
        StringBuilder systemBuilder = new StringBuilder();
        List<org.springframework.ai.chat.messages.Message> nonSystemMessages = new ArrayList<>();
        for (org.springframework.ai.chat.messages.Message msg : springMessages) {
            if (msg.getMessageType() == MessageType.SYSTEM) {
                String sysText = ((SystemMessage) msg).getText();
                if (!systemBuilder.isEmpty()) {
                    systemBuilder.append("\n");
                }
                systemBuilder.append(sysText);
            } else {
                nonSystemMessages.add(msg);
            }
        }

        // Convert messages to GeminiApi Content
        List<GeminiApi.Content> contents = new ArrayList<>();
        for (org.springframework.ai.chat.messages.Message msg : nonSystemMessages) {
            contents.addAll(convertMessage(msg));
        }

        GeminiChatOptions opts = options instanceof GeminiChatOptions gco ? gco : null;

        // Build system instruction content (if any)
        GeminiApi.Content systemInstruction = null;
        if (!systemBuilder.isEmpty()) {
            systemInstruction =
                    new GeminiApi.Content(
                            null, List.of(GeminiApi.Part.text(systemBuilder.toString())));
        }

        // Build tools
        List<GeminiApi.Tool> toolList = buildTools(opts);

        // Build GenerationConfig
        Double temperature = null;
        Double topP = null;
        Integer topK = null;
        Integer maxOutputTokens = null;
        List<String> stopSequences = null;
        Double frequencyPenalty = null;
        Double presencePenalty = null;
        GeminiApi.ThinkingConfig thinkingConfig = null;

        if (opts != null) {
            temperature = opts.getTemperature();
            topP = opts.getTopP();
            topK = opts.getTopK();
            maxOutputTokens = opts.getMaxTokens();
            stopSequences = opts.getStopSequences();
            frequencyPenalty = opts.getFrequencyPenalty();
            presencePenalty = opts.getPresencePenalty();

            // Thinking config: the budget/level choice depends on reasoningEffort and the model.
            thinkingConfig =
                    thinkingConfig(
                            opts.getModel(),
                            opts.getThinkingBudgetTokens(),
                            opts.getIncludeThoughts(),
                            opts.getReasoningEffort());
        } else if (options != null) {
            temperature = options.getTemperature();
            topP = options.getTopP();
            topK = options.getTopK();
            maxOutputTokens = options.getMaxTokens();
            stopSequences = options.getStopSequences();
            frequencyPenalty = options.getFrequencyPenalty();
            presencePenalty = options.getPresencePenalty();
        }

        GeminiApi.GenerationConfig config =
                new GeminiApi.GenerationConfig(
                        temperature,
                        topP,
                        topK,
                        maxOutputTokens,
                        stopSequences,
                        frequencyPenalty,
                        presencePenalty,
                        null, // responseMimeType
                        null, // responseModalities
                        thinkingConfig,
                        null // speechConfig
                        );

        String model =
                opts != null ? opts.getModel() : (options != null ? options.getModel() : null);
        if (model == null) {
            model = "gemini-2.5-flash";
        }

        GeminiApi.GenerateContentResponse result;
        try {
            result =
                    api.generateContent(
                            model,
                            contents,
                            systemInstruction,
                            toolList.isEmpty() ? null : toolList,
                            config);
        } catch (java.io.IOException e) {
            throw new RuntimeException("Gemini generateContent failed: " + e.getMessage(), e);
        }

        return toSpringChatResponse(result, model);
    }

    private List<GeminiApi.Tool> buildTools(GeminiChatOptions opts) {
        List<GeminiApi.Tool> tools = new ArrayList<>();
        if (opts == null) {
            return tools;
        }

        // Google Search
        if (opts.isGoogleSearchRetrieval()) {
            tools.add(GeminiApi.Tool.withGoogleSearch());
        }

        // Code execution
        if (opts.isCodeExecution()) {
            tools.add(GeminiApi.Tool.withCodeExecution());
        }

        // Function tools
        if (opts.getTools() != null && !opts.getTools().isEmpty()) {
            List<GeminiApi.FunctionDeclaration> declarations = new ArrayList<>();
            for (ToolSpec toolSpec : opts.getTools()) {
                Object schema =
                        (toolSpec.getInputSchema() != null && !toolSpec.getInputSchema().isEmpty())
                                ? toolSpec.getInputSchema()
                                : null;
                declarations.add(
                        new GeminiApi.FunctionDeclaration(
                                toolSpec.getName(),
                                toolSpec.getDescription() != null ? toolSpec.getDescription() : "",
                                schema));
            }
            tools.add(GeminiApi.Tool.withFunctionDeclarations(declarations));
        }

        return tools;
    }

    @SuppressWarnings("unchecked")
    private List<GeminiApi.Content> convertMessage(
            org.springframework.ai.chat.messages.Message msg) {
        List<GeminiApi.Content> contents = new ArrayList<>();

        switch (msg.getMessageType()) {
            case USER -> {
                UserMessage userMsg = (UserMessage) msg;
                List<org.springframework.ai.content.Media> media = userMsg.getMedia();
                if (media != null && !media.isEmpty()) {
                    // Multi-modal: text + inline image parts. Without this the
                    // image is silently dropped and the model never sees it.
                    List<GeminiApi.Part> parts = new ArrayList<>();
                    if (userMsg.getText() != null && !userMsg.getText().isBlank()) {
                        parts.add(GeminiApi.Part.text(userMsg.getText()));
                    }
                    for (org.springframework.ai.content.Media m : media) {
                        String mimeType =
                                m.getMimeType() != null
                                        ? m.getMimeType().toString()
                                        : "application/octet-stream";
                        // Conductor downloads media URLs to bytes upstream; encode
                        // to the base64 payload Gemini's inlineData expects.
                        String base64 =
                                m.getData() instanceof byte[] bytes
                                        ? java.util.Base64.getEncoder().encodeToString(bytes)
                                        : m.getData().toString();
                        parts.add(GeminiApi.Part.inlineData(mimeType, base64));
                    }
                    contents.add(new GeminiApi.Content("user", parts));
                } else {
                    contents.add(
                            new GeminiApi.Content(
                                    "user", List.of(GeminiApi.Part.text(userMsg.getText()))));
                }
            }

            case ASSISTANT -> {
                AssistantMessage assistantMsg = (AssistantMessage) msg;
                List<GeminiApi.Part> parts = new ArrayList<>();
                if (assistantMsg.getText() != null && !assistantMsg.getText().isBlank()) {
                    parts.add(GeminiApi.Part.text(assistantMsg.getText()));
                }
                if (assistantMsg.hasToolCalls()) {
                    for (AssistantMessage.ToolCall tc : assistantMsg.getToolCalls()) {
                        Map<String, Object> args;
                        try {
                            args = objectMapper.readValue(tc.arguments(), Map.class);
                        } catch (Exception e) {
                            args = Map.of();
                        }
                        parts.add(GeminiApi.Part.functionCall(tc.name(), args));
                    }
                }
                if (!parts.isEmpty()) {
                    contents.add(new GeminiApi.Content("model", parts));
                }
            }

            case TOOL -> {
                ToolResponseMessage toolMsg = (ToolResponseMessage) msg;
                List<GeminiApi.Part> parts = new ArrayList<>();
                for (ToolResponseMessage.ToolResponse tr : toolMsg.getResponses()) {
                    Map<String, Object> responseMap;
                    try {
                        responseMap = objectMapper.readValue(tr.responseData(), Map.class);
                    } catch (Exception e) {
                        responseMap = Map.of("result", tr.responseData());
                    }
                    parts.add(GeminiApi.Part.functionResponse(tr.name(), responseMap));
                }
                contents.add(new GeminiApi.Content("user", parts));
            }

            default -> log.warn("Unsupported message type: {}", msg.getMessageType());
        }

        return contents;
    }

    ChatResponse toSpringChatResponse(GeminiApi.GenerateContentResponse result, String model) {
        List<Generation> generations = new ArrayList<>();
        List<AssistantMessage.ToolCall> toolCalls = new ArrayList<>();
        StringBuilder textBuilder = new StringBuilder();
        StringBuilder reasoningBuilder = new StringBuilder();

        // Extract finish reason
        String finishReason = "STOP";
        String geminiFinishReason = result.finishReason();
        if (geminiFinishReason != null) {
            finishReason = geminiFinishReason;
        }

        // Extract text from response. result.text() returns concatenated text from
        // non-thought parts only — it filters out parts whose thought flag is true.
        // We separately iterate the candidates to surface thought summaries as reasoning metadata.
        String text = result.text();
        if (text != null && !text.isEmpty()) {
            textBuilder.append(text);
        }

        // Collect thought summary text from thought parts
        List<GeminiApi.Candidate> candidates = result.candidates();
        if (candidates != null) {
            for (GeminiApi.Candidate candidate : candidates) {
                GeminiApi.Content content = candidate.content();
                if (content == null || content.parts() == null) continue;
                for (GeminiApi.Part part : content.parts()) {
                    if (Boolean.TRUE.equals(part.thought())) {
                        String thoughtText = part.text();
                        if (thoughtText != null && !thoughtText.isBlank()) {
                            if (!reasoningBuilder.isEmpty()) {
                                reasoningBuilder.append("\n\n");
                            }
                            reasoningBuilder.append(thoughtText);
                        }
                    }
                }
            }
        }

        // Extract function calls
        List<GeminiApi.FunctionCallPart> functionCalls = result.functionCalls();
        if (functionCalls != null && !functionCalls.isEmpty()) {
            for (GeminiApi.FunctionCallPart fc : functionCalls) {
                String name = fc.name();
                String id = fc.name(); // FunctionCallPart has no separate id field
                String argsJson;
                try {
                    argsJson =
                            objectMapper.writeValueAsString(
                                    fc.args() != null ? fc.args() : Map.of());
                } catch (Exception e) {
                    argsJson = "{}";
                }
                toolCalls.add(new AssistantMessage.ToolCall(id, "function", name, argsJson));
            }
            // Tool calls turn a normal stop into TOOL_CALLS. Any other reason stays, so a
            // response cut off at the output limit keeps MAX_TOKENS.
            if ("STOP".equals(finishReason)) {
                finishReason = "TOOL_CALLS";
            }
        }

        // Build AssistantMessage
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

        // Usage metadata
        int inputTok = 0;
        int outputTok = 0;
        Integer thoughtsTok = null;
        GeminiApi.UsageMetadata usageMeta = result.usageMetadata();
        if (usageMeta != null) {
            inputTok = usageMeta.promptTokenCount() != null ? usageMeta.promptTokenCount() : 0;
            outputTok =
                    usageMeta.candidatesTokenCount() != null ? usageMeta.candidatesTokenCount() : 0;
            thoughtsTok = usageMeta.thoughtsTokenCount();
            // candidatesTokenCount excludes thinking tokens, which Gemini bills as output
            // (totalTokenCount = prompt + candidates + thoughts), so count them as completion.
            if (thoughtsTok != null) {
                outputTok += thoughtsTok;
            }
        }
        DefaultUsage springUsage = new DefaultUsage(inputTok, outputTok, inputTok + outputTok);

        String responseId = result.responseId();
        ChatResponseMetadata.Builder metaBuilder =
                ChatResponseMetadata.builder().model(model).usage(springUsage);
        if (responseId != null) {
            metaBuilder.id(responseId);
        }
        if (!reasoningBuilder.isEmpty()) {
            metaBuilder.keyValue("reasoning", reasoningBuilder.toString());
        }
        if (thoughtsTok != null) {
            metaBuilder.keyValue("reasoning_tokens", thoughtsTok);
        }

        return new ChatResponse(generations, metaBuilder.build());
    }

    @Override
    public ChatOptions getDefaultOptions() {
        return ToolCallingChatOptions.builder().build();
    }

    /**
     * Resolves the {@code thinkingConfig} sent to Gemini from the thinking budget, the thought
     * summary flag and {@code reasoningEffort}. Returns null when nothing is to be sent.
     *
     * <p>Model families (matched on the lower-cased model name):
     *
     * <ul>
     *   <li>Gemini 3 Flash: effort is sent as {@code thinkingLevel}; "none" is "minimal" (the
     *       lowest level).
     *   <li>Gemini 3 (Pro and others): thinking cannot be turned off, so "none" is "low"; medium
     *       and above is "high" because these models only have low and high.
     *   <li>Gemini 3 rejects {@code thinkingBudget} together with {@code thinkingLevel}, so the
     *       budget is dropped whenever a level is sent.
     *   <li>Gemini 2.5 Pro: thinking cannot be turned off and the smallest budget it accepts is
     *       128, so "none" sends 128.
     *   <li>Gemini 2.5 (Flash, Flash-Lite): "none" sends a budget of 0, which turns thinking off.
     *   <li>Everything else (1.5, 2.0, ...) has no thinking control: behaviour is as before.
     * </ul>
     *
     * "none" always wins over a configured budget. {@code includeThoughts} is kept when requested
     * except with a zero budget, where no thoughts exist.
     */
    static GeminiApi.ThinkingConfig thinkingConfig(
            String model, Integer budget, Boolean includeThoughts, String effort) {
        String m = model == null ? "" : model.toLowerCase(java.util.Locale.ROOT);
        String e = effort == null ? "" : effort.trim().toLowerCase(java.util.Locale.ROOT);
        boolean thoughts = includeThoughts != null && includeThoughts;
        boolean hasBudget = budget != null && budget > 0;
        Boolean thoughtsFlag = thoughts ? Boolean.TRUE : null;

        if (m.contains("gemini-3")) {
            boolean flash = m.contains("flash");
            String level = null;
            switch (e) {
                case "none" -> level = flash ? "minimal" : "low";
                case "low" -> level = "low";
                case "medium" -> level = flash ? "medium" : "high";
                case "high", "xhigh", "max" -> level = "high";
                default -> {}
            }
            if (level != null) {
                return new GeminiApi.ThinkingConfig(null, thoughtsFlag, level);
            }
        } else if (e.equals("none")) {
            if (m.contains("gemini-2.5-pro")) {
                return new GeminiApi.ThinkingConfig(128, thoughtsFlag, null);
            }
            if (m.contains("gemini-2.5")) {
                return new GeminiApi.ThinkingConfig(0, null, null);
            }
        }

        // No effort mapping applies: budget and thought summaries as requested.
        if (hasBudget || thoughts) {
            return new GeminiApi.ThinkingConfig(hasBudget ? budget : null, thoughtsFlag, null);
        }
        return null;
    }
}
