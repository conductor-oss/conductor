/*
 * Copyright 2025 Conductor Authors.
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

import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

import org.apache.commons.lang3.StringUtils;
import org.conductoross.conductor.ai.document.DataUri;
import org.conductoross.conductor.ai.document.DocumentLoader;
import org.conductoross.conductor.ai.http.AIHttpClients;
import org.conductoross.conductor.ai.model.AudioGenRequest;
import org.conductoross.conductor.ai.model.ChatCompletion;
import org.conductoross.conductor.ai.model.ChatMessage;
import org.conductoross.conductor.ai.model.EmbeddingGenRequest;
import org.conductoross.conductor.ai.model.ImageGenRequest;
import org.conductoross.conductor.ai.model.LLMResponse;
import org.conductoross.conductor.ai.model.ToolCall;
import org.conductoross.conductor.ai.model.ToolSpec;
import org.conductoross.conductor.ai.model.VideoGenRequest;
import org.conductoross.conductor.ai.model.WebSource;
import org.conductoross.conductor.ai.recording.LLMCallRecorder;
import org.conductoross.conductor.common.utils.StringTemplate;
import org.conductoross.conductor.core.exception.SchemaValidationException;
import org.conductoross.conductor.model.file.FileIdToFileHandleIdConverter;
import org.conductoross.conductor.service.SchemaService;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.ai.image.ImageGeneration;
import org.springframework.ai.image.ImageMessage;
import org.springframework.ai.image.ImageModel;
import org.springframework.ai.image.ImageOptions;
import org.springframework.ai.image.ImagePrompt;
import org.springframework.ai.image.ImageResponse;
import org.springframework.util.MimeType;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.SchemaDef;
import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.sdk.workflow.executor.task.NonRetryableException;

import com.google.common.annotations.VisibleForTesting;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import static com.netflix.conductor.common.metadata.tasks.TaskType.TASK_TYPE_SIMPLE;

import static org.conductoross.conductor.ai.MimeExtensionResolver.getExtension;
import static org.conductoross.conductor.ai.MimeExtensionResolver.getMimeTypeFromUrl;

@Slf4j
public class LLMHelper {
    private static final TypeReference<Map<String, Object>> MAP_OF_STRING_TO_OBJ =
            new TypeReference<>() {};
    private static final TypeReference<List<WebSource>> WEB_SOURCES = new TypeReference<>() {};
    private static final Map<String, String> finishReasonMap =
            Map.of("end_turn", "STOP", "tool_use", "TOOL_CALLS", "refusal", "CONTENT_FILTER");
    private final ObjectMapper objectMapper = new ObjectMapperProvider().getObjectMapper();

    private final SchemaService schemaService;
    private final List<DocumentLoader> documentLoaders;
    private final OkHttpClient httpClient;
    private final LLMCallRecorder recorder;

    public LLMHelper(SchemaService schemaService, List<DocumentLoader> documentLoaders) {
        this(schemaService, documentLoaders, AIHttpClients.defaultClient());
    }

    public LLMHelper(
            SchemaService schemaService,
            List<DocumentLoader> documentLoaders,
            OkHttpClient httpClient) {
        this(schemaService, documentLoaders, httpClient, null);
    }

    public LLMHelper(
            SchemaService schemaService,
            List<DocumentLoader> documentLoaders,
            OkHttpClient httpClient,
            LLMCallRecorder recorder) {
        this.schemaService = schemaService;
        this.documentLoaders = documentLoaders;
        this.httpClient = httpClient;
        this.recorder = recorder;
    }

    public LLMResponse chatComplete(
            Task task,
            AIModel llm,
            ChatCompletion chatCompletion,
            String payloadStoreLocation,
            Consumer<TokenUsageLog> tokenUsageLogger) {

        ChatModel chatModel = llm.getChatModel(chatCompletion);
        if (recorder != null) {
            chatModel = recorder.wrap(llm, chatCompletion, chatModel);
        }
        ChatOptions chatOptions = llm.getChatOptions(chatCompletion);
        LLMResponse response = chatComplete(chatModel, chatOptions, chatCompletion);

        String prompt =
                replacePromptVariables(
                        chatCompletion.getInstructions(), chatCompletion.getPromptVariables());
        chatCompletion.setPrompt(prompt);
        extractResponse(response, chatCompletion);
        storeMedia(payloadStoreLocation, response.getMedia());

        TokenUsageLog usage =
                TokenUsageLog.builder()
                        .taskId(task.getTaskId())
                        .api(chatCompletion.getModel())
                        .integrationName(chatCompletion.getLlmProvider())
                        .completionTokens(response.getCompletionTokens())
                        .promptTokens(response.getPromptTokens())
                        .totalTokens(response.getTokenUsed())
                        .build();

        tokenUsageLogger.accept(usage);
        return response;
    }

    public LLMResponse generateImage(
            Task task,
            AIModel llm,
            ImageGenRequest imageGenRequest,
            String payloadStoreLocation,
            Consumer<TokenUsageLog> tokenUsageLogger) {

        String prompt =
                replacePromptVariables(
                        imageGenRequest.getPrompt(), imageGenRequest.getPromptVariables());
        imageGenRequest.setPrompt(prompt);
        ImageOptions options = llm.getImageOptions(imageGenRequest);
        ImageModel model = llm.getImageModel();
        LLMResponse response = generateImage(model, options, imageGenRequest);
        storeMedia(payloadStoreLocation, response.getMedia());

        TokenUsageLog usage =
                TokenUsageLog.builder()
                        .taskId(task.getTaskId())
                        .api(imageGenRequest.getModel())
                        .integrationName(imageGenRequest.getLlmProvider())
                        .completionTokens(response.getCompletionTokens())
                        .promptTokens(response.getPromptTokens())
                        .totalTokens(response.getTokenUsed())
                        .build();
        tokenUsageLogger.accept(usage);
        return response;
    }

    public List<Float> generateEmbeddings(
            Task task,
            AIModel llm,
            EmbeddingGenRequest embeddingGenRequest,
            Consumer<TokenUsageLog> tokenUsageLogger) {
        return llm.generateEmbeddings(embeddingGenRequest);
    }

    public LLMResponse generateAudio(
            Task task,
            AIModel llm,
            AudioGenRequest request,
            String payloadStoreLocation,
            Consumer<TokenUsageLog> tokenUsageLogger) {
        LLMResponse response = llm.generateAudio(request);
        storeMedia(payloadStoreLocation, response.getMedia());
        TokenUsageLog usage =
                TokenUsageLog.builder()
                        .taskId(task.getTaskId())
                        .api(request.getModel())
                        .integrationName(request.getLlmProvider())
                        .completionTokens(response.getCompletionTokens())
                        .promptTokens(response.getPromptTokens())
                        .totalTokens(response.getTokenUsed())
                        .build();
        tokenUsageLogger.accept(usage);
        return response;
    }

    public LLMResponse generateVideo(
            Task task,
            AIModel llm,
            VideoGenRequest videoGenRequest,
            String payloadStoreLocation,
            Consumer<TokenUsageLog> tokenUsageLogger) {

        videoGenRequest.setInputImage(handleAsDataUri(videoGenRequest.getInputImage()));
        return llm.generateVideo(videoGenRequest);
    }

    public LLMResponse checkVideoStatus(
            Task task, AIModel llm, VideoGenRequest videoGenRequest, String payloadStoreLocation) {

        LLMResponse response = llm.checkVideoStatus(videoGenRequest);

        // If completed, download and store media
        if ("COMPLETED".equals(response.getFinishReason())) {
            storeMedia(payloadStoreLocation, response.getMedia());
        }

        return response;
    }

    // Helper methods

    private String replacePromptVariables(String prompt, Map<String, Object> paramReplacement) {
        if (StringUtils.isBlank(prompt)) {
            return prompt;
        }
        if (paramReplacement != null) {
            prompt = StringTemplate.fString(prompt, paramReplacement);
        }
        return prompt;
    }

    @SneakyThrows
    @SuppressWarnings({"raw", "unchecked"})
    private void extractResponse(LLMResponse llmResponse, ChatCompletion input) {
        if (llmResponse.getResult() == null || llmResponse.getResult().toString().isEmpty()) {
            // empty response
            log.debug("empty response: finishReason: {}", llmResponse.getFinishReason());
            return;
        }
        Object result = llmResponse.getResult();
        switch (result) {
            case null -> llmResponse.setResult(Map.of());
            case String ignored ->
                    llmResponse.setResult(
                            tryToConvertToJSON(llmResponse.getResult().toString(), input));
            case List<?> resultList -> {
                List<String> errors = new ArrayList<>();
                List<Object> output = new ArrayList<>();
                boolean hasJsonOutput = false;
                for (Object o : resultList) {
                    String responseText = o.toString();
                    var responseObj = tryToConvertToJSON(responseText, input);
                    hasJsonOutput = true;
                    // tryToConvertToJSON already validated JSON content; this catches non-JSON.
                    if (input.getOutputSchema() != null && !(responseObj instanceof Map)) {
                        errors.add(
                                "Output does not confirm to the schema.  errors: %s"
                                        .formatted(
                                                "not a JSON response: %s".formatted(responseObj)));
                    }
                    output.add(responseObj);
                }
                llmResponse.setResult(output);
                if (input.isJsonOutput() && !hasJsonOutput && !llmResponse.hasToolCalls()) {
                    Map<String, Object> outputErrors = Map.of("error", errors, "response", output);
                    throw new RuntimeException(objectMapper.writeValueAsString(outputErrors));
                }
            }
            default -> llmResponse.setResult(result.toString());
        }
    }

    @SneakyThrows
    private Object tryToConvertToJSON(String responseText, ChatCompletion chatCompletion) {
        try {
            responseText = responseText.trim();
            if (chatCompletion.isJsonOutput()) {
                responseText = jsonInFence(responseText);
            } else if (responseText.startsWith("```json")) {
                responseText = responseText.substring("```json".length());
                responseText =
                        responseText.substring(0, responseText.length() - "```".length() - 1);
            }
            Map<String, Object> map = objectMapper.readValue(responseText, MAP_OF_STRING_TO_OBJ);
            if (chatCompletion.getOutputSchema() != null) {
                String error = validateJsonSchema(chatCompletion.getOutputSchema(), map);
                if (error != null) {
                    throw new RuntimeException(
                            String.format(
                                    "Output does not confirm to the schema.  errors: %s", error));
                }
            }
            // llmResponse.setResult(map);
            return map;

        } catch (JacksonException e) {
            if (chatCompletion.isJsonOutput()) {
                log.error(
                        "error converting to json, response: {}, error: {}",
                        responseText,
                        e.getMessage(),
                        e);
                Map<String, Object> outputErrors =
                        Map.of("error", e.getMessage(), "response", responseText);
                throw new RuntimeException(objectMapper.writeValueAsString(outputErrors));
            }
            return responseText;
        }
    }

    /**
     * The JSON of a reply that puts it in a code fence ("```json", "```"): the text between the
     * fences, without a language tag and without any text before the opening fence or after the
     * closing fence. Some models write a sentence before the fence or a note after it. A reply that
     * starts as JSON, or has no fence, comes back unchanged: a fence inside one of its strings is
     * content.
     */
    static String jsonInFence(String text) {
        if (text.startsWith("{") || text.startsWith("[")) {
            return text;
        }
        int open = text.indexOf("```");
        if (open < 0) {
            return text;
        }
        int start = open + 3;
        while (start < text.length() && Character.isLetter(text.charAt(start))) {
            start++; // the language tag, for example "json"
        }
        int close = text.indexOf("```", start);
        return (close < 0 ? text.substring(start) : text.substring(start, close)).trim();
    }

    /** Validates data against schema; returns the error message or null on success. */
    private String validateJsonSchema(final SchemaDef schema, Map<String, Object> data) {
        if (schemaService == null) {
            return null;
        }
        try {
            schemaService.validate(schema, data);
            return null;
        } catch (SchemaValidationException e) {
            return e.getMessage();
        }
    }

    @SneakyThrows
    private LLMResponse chatComplete(
            ChatModel chatModel, ChatOptions chatOptions, ChatCompletion input) {
        if (StringUtils.isNotBlank(input.getInstructions())) {
            input.getMessages()
                    .addFirst(new ChatMessage(ChatMessage.Role.system, input.getInstructions()));
        }

        List<Message> messages =
                new ArrayList<>(input.getMessages().stream().map(this::constructMessage).toList());

        ensureLastMessageIsFromUser(messages);
        ensureJsonInstruction(messages, input.isJsonOutput());

        Prompt prompt = new Prompt(messages, chatOptions);
        // Options are already resolved by the provider. ChatClient's Spring AI 2 option merge
        // discards custom option builders, including the model and provider-specific settings.
        ChatResponse chatResponse = chatModel.call(prompt);
        if (chatResponse == null) {
            throw new RuntimeException("No response generated");
        }
        if (chatResponse.getResults().isEmpty()) {
            String result = objectMapper.writeValueAsString(chatResponse);
            return LLMResponse.builder()
                    .result(result)
                    .completionTokens(chatResponse.getMetadata().getUsage().getCompletionTokens())
                    .promptTokens(chatResponse.getMetadata().getUsage().getPromptTokens())
                    .tokenUsed(chatResponse.getMetadata().getUsage().getTotalTokens())
                    .build();
        }

        List<ToolCall> tools = null;
        String finishReason = null;
        List<String> responses = new ArrayList<>();
        List<org.conductoross.conductor.ai.model.Media> media = new ArrayList<>();
        for (Generation result : chatResponse.getResults()) {
            if (result.getOutput().hasToolCalls()) {
                List<AssistantMessage.ToolCall> toolCalls = result.getOutput().getToolCalls();
                tools = new ArrayList<>();
                for (AssistantMessage.ToolCall toolCall : toolCalls) {
                    String name = toolCall.name();
                    String id = toolCall.id();
                    if (id == null || id.isBlank()) {
                        id = UUID.randomUUID().toString();
                    }
                    String argsAsString = toolCall.arguments();
                    Map<String, Object> args = new HashMap<>();
                    try {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> parsedArgs =
                                objectMapper.readValue(argsAsString, Map.class);
                        // Recursively parse any nested JSON strings
                        args = parseNestedJsonStrings(parsedArgs);
                    } catch (JacksonException ignored) {
                        log.warn(ignored.getMessage(), ignored);
                    }
                    // Enforce fail-closed tool allowlist and argument schema validation (Issue
                    // #1718)
                    Optional<ToolSpec> matched =
                            input.getTools() != null
                                    ? input.getTools().stream()
                                            .filter(
                                                    toolSpec ->
                                                            Objects.equals(
                                                                    name, toolSpec.getName()))
                                            .findFirst()
                                    : Optional.empty();

                    if (matched.isEmpty()) {
                        throw new IllegalArgumentException(
                                String.format(
                                        "Tool '%s' is not in the list of allowed tools", name));
                    }

                    ToolSpec toolSpec = matched.get();
                    if (toolSpec.getInputSchema() != null) {
                        SchemaDef schemaDef = new SchemaDef();
                        schemaDef.setName(name);
                        schemaDef.setVersion(1);
                        schemaDef.setType(SchemaDef.Type.JSON);
                        schemaDef.setData(toolSpec.getInputSchema());
                        String schemaError = validateJsonSchema(schemaDef, args);
                        if (schemaError != null) {
                            throw new IllegalArgumentException(
                                    String.format(
                                            "Tool '%s' input parameters do not conform to schema: %s",
                                            name, schemaError));
                        }
                    }

                    // Inject internal framework metadata only after schema validation to preserve
                    // schemas with additionalProperties: false
                    args.put("method", name);

                    String type =
                            toolSpec.getType() != null ? toolSpec.getType() : TASK_TYPE_SIMPLE;
                    tools.add(
                            ToolCall.builder()
                                    .taskReferenceName(id)
                                    .name(name)
                                    .inputParameters(args)
                                    .integrationNames(getIntegrationNames(name, input.getTools()))
                                    .type(type)
                                    .build());
                }
                finishReason = result.getMetadata().getFinishReason();
            } else {
                responses.add(result.getOutput().getText());
                List<org.springframework.ai.content.Media> outputMedia =
                        result.getOutput().getMedia();
                if (outputMedia != null) {
                    outputMedia.forEach(
                            m ->
                                    media.add(
                                            org.conductoross.conductor.ai.model.Media.builder()
                                                    .data(m.getDataAsByteArray())
                                                    .mimeType(m.getMimeType().toString())
                                                    .build()));
                }
                // storeMedia(outputLocation, result.getOutput().getMedia());
                if (finishReason == null) {
                    finishReason = result.getMetadata().getFinishReason();
                }
            }
        }
        Object result = responses;
        if (responses.size() == 1) {
            result = responses.getFirst();
        }
        finishReason = finishReasonMap.getOrDefault(finishReason, finishReason).toUpperCase();

        // Extract response_id if present (set by OpenAI Responses API for chaining)
        String responseId = null;
        Object respIdObj = chatResponse.getMetadata().get("response_id");
        if (respIdObj instanceof String rid) {
            responseId = rid;
        }

        // Reasoning summary + reasoning token count. Surfaced by the OpenAI
        // Responses API, Anthropic extended thinking, and Gemini thought
        // summaries — the chat-model adapters normalize all three onto these
        // two metadata keys before we read them here.
        String reasoning = null;
        Object reasoningObj = chatResponse.getMetadata().get("reasoning");
        if (reasoningObj instanceof String r && !r.isBlank()) {
            reasoning = r;
        }
        Integer reasoningTokens = null;
        Object rtObj = chatResponse.getMetadata().get("reasoning_tokens");
        // ``Number`` rather than ``Integer`` so a Long survives the Jackson
        // round-trip ChatResponseMetadata may go through. Token counts won't
        // overflow int — convert and move on.
        if (rtObj instanceof Number rt) {
            reasoningTokens = rt.intValue();
        }

        // A list of WebSource, or of maps after a JSON round-trip.
        List<WebSource> webSources = null;
        Object sourcesObj = chatResponse.getMetadata().get(WebSource.METADATA_KEY);
        if (sourcesObj instanceof List<?> list) {
            webSources = objectMapper.convertValue(list, WEB_SOURCES);
        }

        return LLMResponse.builder()
                .result(result)
                .media(media)
                .toolCalls(tools)
                .finishReason(finishReason)
                .responseId(responseId)
                .reasoning(reasoning)
                .reasoningTokens(reasoningTokens)
                .webSources(webSources)
                .completionTokens(chatResponse.getMetadata().getUsage().getCompletionTokens())
                .promptTokens(chatResponse.getMetadata().getUsage().getPromptTokens())
                .tokenUsed(chatResponse.getMetadata().getUsage().getTotalTokens())
                .build();
    }

    private LLMResponse generateImage(
            ImageModel imageModel, ImageOptions options, ImageGenRequest request) {
        ImageMessage imageMessage = new ImageMessage(request.getPrompt(), request.getWeight());
        ImagePrompt prompt = new ImagePrompt(List.of(imageMessage), options);
        ImageResponse response = imageModel.call(prompt);
        LLMResponse mediaGenResponse = new LLMResponse();
        List<org.conductoross.conductor.ai.model.Media> mediaList = new ArrayList<>();
        for (ImageGeneration result : response.getResults()) {
            var image = result.getOutput();
            String url = image.getUrl();
            String base64 = image.getB64Json();

            // Determine the mime type from the output format
            String mimeType =
                    "image/"
                            + (request.getOutputFormat() != null
                                    ? request.getOutputFormat()
                                    : "png");

            if (base64 != null) {
                // Base64 data provided - decode and store
                mediaList.add(
                        org.conductoross.conductor.ai.model.Media.builder()
                                .data(Base64.getDecoder().decode(base64))
                                .mimeType(mimeType)
                                .build());
            } else if (url != null) {
                // URL provided - download the image bytes so we can store locally
                // This ensures the image is persisted even after the provider's URL expires
                byte[] imageBytes = downloadImageFromUrl(url);
                if (imageBytes != null) {
                    // Detect mime type from URL extension if possible
                    String detectedMimeType = getMimeTypeFromUrl(url, mimeType);
                    mediaList.add(
                            org.conductoross.conductor.ai.model.Media.builder()
                                    .data(imageBytes)
                                    .mimeType(detectedMimeType)
                                    .build());
                } else {
                    // Fallback: if download fails, keep the URL (will expire but better than
                    // nothing)
                    log.warn("Failed to download image from URL, keeping external URL: {}", url);
                    mediaList.add(
                            org.conductoross.conductor.ai.model.Media.builder()
                                    .location(url)
                                    .mimeType(mimeType)
                                    .build());
                }
            }
        }

        mediaGenResponse.setMedia(mediaList);

        return mediaGenResponse;
    }

    /**
     * Downloads image bytes from a URL. Used to persist images locally instead of relying on
     * provider-hosted URLs that may expire.
     *
     * @param url The image URL to download from
     * @return The image bytes, or null if download failed
     */
    private byte[] downloadImageFromUrl(String url) {
        try {
            Request request = new Request.Builder().url(url).get().build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    log.error(
                            "Failed to download image from URL {}: HTTP {}", url, response.code());
                    return null;
                }
                ResponseBody body = response.body();
                if (body == null) {
                    log.error("Empty response body when downloading image from URL: {}", url);
                    return null;
                }
                byte[] bytes = body.bytes();
                log.debug("Downloaded {} bytes from image URL: {}", bytes.length, url);
                return bytes;
            }
        } catch (Exception e) {
            log.error("Exception downloading image from URL {}: {}", url, e.getMessage());
            return null;
        }
    }

    private Message constructMessage(ChatMessage chatMessage) {
        Message message = constructMessageContent(chatMessage);
        if (chatMessage.isLoopHistory()) {
            message.getMetadata().put(ChatMessage.LOOP_HISTORY, true);
        }
        return message;
    }

    @SneakyThrows
    private Message constructMessageContent(ChatMessage chatMessage) {
        return switch (chatMessage.getRole()) {
            case user -> getMessage(chatMessage);
            case assistant -> new AssistantMessage(chatMessage.getMessage());
            case system -> new SystemMessage(chatMessage.getMessage());
            case tool_call ->
                    AssistantMessage.builder()
                            .content("{}")
                            .toolCalls(
                                    chatMessage.getToolCalls().stream()
                                            .map(
                                                    tc -> {
                                                        var name =
                                                                extractMethodFromInputParameters(
                                                                        tc.getInputParameters());
                                                        return new AssistantMessage.ToolCall(
                                                                tc.getTaskReferenceName(),
                                                                "function",
                                                                name == null ? tc.getName() : name,
                                                                toJSON(tc.getInputParameters()));
                                                    })
                                            .toList())
                            .build();
            case tool -> {
                List<ToolCall> toolCalls = chatMessage.getToolCalls();
                if (toolCalls == null) {
                    log.warn("chat message role: {}, but toolCalls is null", chatMessage.getRole());
                    toolCalls = new ArrayList<>();
                }
                try {
                    List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>();
                    if (toolCalls.isEmpty()) {
                        log.info("toolCalls is empty for {}", chatMessage);
                    }
                    for (ToolCall toolCall : toolCalls) {
                        Map<String, Object> inputJson = toolCall.getInputParameters();
                        var name = extractMethodFromInputParameters(inputJson);
                        String outputJSON = objectMapper.writeValueAsString(toolCall.getOutput());

                        log.trace("outputJSON for {} is {}", toolCall.getName(), outputJSON);
                        log.info("tool: {}", toolCall);
                        log.info("tool.getTaskReferenceName: {}", toolCall.getTaskReferenceName());
                        responses.add(
                                new ToolResponseMessage.ToolResponse(
                                        toolCall.getTaskReferenceName(),
                                        name == null ? toolCall.getName() : name,
                                        outputJSON));
                    }
                    log.trace("responses: {}", responses);
                    yield ToolResponseMessage.builder().responses(responses).build();
                } catch (Exception e) {
                    log.error("error: {}", e.getMessage(), e);
                    yield new SystemMessage(chatMessage.getMessage());
                }
            }
        };
    }

    private String toJSON(Object input) {
        try {
            if (input == null) {
                return "{}";
            }
            return objectMapper.writeValueAsString(input);
        } catch (JacksonException jpe) {
            return String.valueOf(input);
        }
    }

    /**
     * Extracts the "method" value from a map structure where the outer key is dynamic. The map
     * structure is expected to be: { "dynamicKey": { "method": "methodName", ... } }
     *
     * @param inputParameters The map containing the nested structure
     * @return The method value as a String, or null if not found
     */
    @SuppressWarnings("unchecked")
    @VisibleForTesting
    String extractMethodFromInputParameters(Map<String, Object> inputParameters) {
        if (inputParameters == null || inputParameters.isEmpty()) {
            return null;
        }

        // Iterate through all entries to find the nested map with "method" key
        for (Map.Entry<String, Object> entry : inputParameters.entrySet()) {
            Object value = entry.getValue();
            if (value instanceof Map) {
                Map<String, Object> nestedMap = (Map<String, Object>) value;
                if (nestedMap.containsKey("method")) {
                    Object methodValue = nestedMap.get("method");
                    return methodValue != null ? methodValue.toString() : null;
                }
            }
        }

        return null;
    }

    private Message getMessage(ChatMessage msg) {
        List<String> rawMedia = msg.getMedia();
        List<Media> media =
                (rawMedia == null ? List.<String>of() : rawMedia)
                        .stream()
                                .map(m -> getMedia(msg.getMimeType(), m))
                                .filter(Objects::nonNull)
                                .toList();
        return UserMessage.builder().text(msg.getMessage()).media(media).build();
    }

    private Media getMedia(String mimeType, String content) {
        // content can be a URL or base64 encoded data
        URI uri = AIModel.getURI(content);
        if (uri == null) {
            return Media.builder().data(content).mimeType(MimeType.valueOf(mimeType)).build();
        }
        LoadedFile file = load(content, mimeType);
        if (file == null && FileIdToFileHandleIdConverter.isFileHandleId(content)) {
            throw fileStorageNotEnabled(content);
        }
        if (file == null) {
            return null;
        }
        return Media.builder()
                .data(file.data())
                .mimeType(MimeType.valueOf(file.mimeType()))
                .build();
    }

    /**
     * Provider adapters read data URIs, URLs and base64, not file handles. So a handle is read here
     * and passed on as a data URI; any other value is returned unchanged.
     */
    private String handleAsDataUri(String location) {
        if (!FileIdToFileHandleIdConverter.isFileHandleId(location)) {
            return location;
        }
        LoadedFile file = load(location, null);
        if (file == null) {
            throw fileStorageNotEnabled(location);
        }
        return DataUri.of(file.mimeType(), file.data());
    }

    private static NonRetryableException fileStorageNotEnabled(String handle) {
        return new NonRetryableException("Cannot read " + handle + ": file storage is not enabled");
    }

    /** A file read through a document loader, with its content type. */
    private record LoadedFile(byte[] data, String mimeType) {}

    /**
     * Reads a location through the first loader that supports it, or returns null when no loader
     * supports it or it has no data. A given {@code mimeType} wins; otherwise the stored content
     * type, then a guess from the file extension.
     */
    private LoadedFile load(String location, String mimeType) {
        DocumentLoader loader =
                documentLoaders.stream()
                        .filter(documentLoader -> documentLoader.supports(location))
                        .findFirst()
                        .orElse(null);
        if (loader == null) {
            return null;
        }
        DocumentLoader.DownloadedDocument document = loader.downloadWithContentType(location);
        if (document == null) {
            return null;
        }
        return new LoadedFile(
                document.data(), mimeType != null ? mimeType : mimeTypeOf(location, document));
    }

    /**
     * The stored content type when the loader has one, else a guess from the file extension, else a
     * guess from the bytes. A file handle has no extension, and its stored type is optional.
     */
    private static String mimeTypeOf(String location, DocumentLoader.DownloadedDocument document) {
        String stored = document.contentType();
        if (stored != null && !stored.isBlank()) {
            return stored;
        }
        String fromExtension = MimeExtensionResolver.getMimeTypeFromUrl(location, null);
        return fromExtension != null
                ? fromExtension
                : MimeExtensionResolver.getMimeTypeFromContent(document.data());
    }

    @VisibleForTesting
    void storeMedia(String location, List<org.conductoross.conductor.ai.model.Media> media) {

        if (media == null || media.isEmpty()) {
            return;
        }

        DocumentLoader documentLoader =
                documentLoaders.stream()
                        .filter(loader -> loader.supports(location))
                        .findFirst()
                        .orElse(null);
        if (documentLoader == null) {
            log.debug("no document loaders found, media will not be stored");
            return;
        }
        var withData = media.stream().filter(m1 -> m1.getData() != null).toList();
        for (int i = 0; i < withData.size(); i++) {
            var m = withData.get(i);
            // Each media item gets its own path, from its index in the response, so items
            // do not overwrite each other (e.g., video + thumbnail). The path is the same
            // when the same task runs again, so the stored file is reused.
            String ext = getExtension(m.getMimeType());
            String itemLocation = location + "_" + i + ext;
            String uploadLocation =
                    documentLoader.upload(Map.of(), m.getMimeType(), m.getData(), itemLocation);
            m.setLocation(uploadLocation);
            m.setData(null);
        }
    }

    /**
     * Stores media from an InputStream, streaming directly to the DocumentLoader without buffering
     * the full content in memory. Intended for large media files such as video.
     *
     * @param location Base storage location (e.g., file:///path/to/storage)
     * @param mimeType MIME type of the media (e.g., "video/mp4")
     * @param stream InputStream containing the media data
     * @return The storage location where the media was written, or null if no loader was found
     */
    public String storeMediaStream(String location, String mimeType, java.io.InputStream stream) {
        Optional<DocumentLoader> docLoader =
                documentLoaders.stream()
                        .filter(documentLoader -> documentLoader.supports(location))
                        .findFirst();
        if (docLoader.isPresent()) {
            String ext = getExtension(mimeType);
            return docLoader.get().upload(Map.of(), mimeType, stream, location + ext);
        }
        return null;
    }

    private Map<String, String> getIntegrationNames(String toolCallName, List<ToolSpec> toolSpecs) {
        Optional<ToolSpec> matched =
                toolSpecs.stream()
                        .filter(toolSpec -> toolSpec.getName().equals(toolCallName))
                        .findFirst();
        return matched.map(ToolSpec::getIntegrationNames).orElse(Collections.emptyMap());
    }

    /**
     * Recursively parses JSON strings within a Map structure. This handles cases where the LLM
     * generates nested JSON strings like "{\"value\":\"page\"}".
     *
     * @param input The input Map that may contain JSON strings
     * @return A new Map with JSON strings parsed into their object representations
     */
    @SuppressWarnings("unchecked")
    @VisibleForTesting
    Map<String, Object> parseNestedJsonStrings(Map<String, Object> input) {
        if (input == null) {
            return null;
        }

        Map<String, Object> result = new HashMap<>();

        for (Map.Entry<String, Object> entry : input.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();

            if (value instanceof String) {
                String stringValue = (String) value;
                if (isJsonString(stringValue)) {
                    try {
                        // Parse the JSON string into an object
                        Object parsedValue = objectMapper.readValue(stringValue, Object.class);
                        // Recursively parse any nested JSON strings in the parsed object
                        if (parsedValue instanceof Map) {
                            parsedValue = parseNestedJsonStrings((Map<String, Object>) parsedValue);
                        } else if (parsedValue instanceof List) {
                            parsedValue = parseNestedJsonStringsInList((List<Object>) parsedValue);
                        }
                        result.put(key, parsedValue);
                    } catch (Exception e) {
                        // If parsing fails, keep the original string value
                        log.debug(
                                "Failed to parse JSON string for key {}: {}", key, e.getMessage());
                        result.put(key, value);
                    }
                } else {
                    result.put(key, value);
                }
            } else if (value instanceof Map) {
                // Recursively parse nested Maps
                result.put(key, parseNestedJsonStrings((Map<String, Object>) value));
            } else if (value instanceof List) {
                // Recursively parse nested Lists
                result.put(key, parseNestedJsonStringsInList((List<Object>) value));
            } else {
                result.put(key, value);
            }
        }

        return result;
    }

    /** Recursively parses JSON strings within a List structure. */
    @SuppressWarnings("unchecked")
    private List<Object> parseNestedJsonStringsInList(List<Object> input) {
        if (input == null) {
            return null;
        }

        List<Object> result = new ArrayList<>();

        for (Object item : input) {
            if (item instanceof String) {
                String stringValue = (String) item;
                if (isJsonString(stringValue)) {
                    try {
                        Object parsedValue = objectMapper.readValue(stringValue, Object.class);
                        if (parsedValue instanceof Map) {
                            parsedValue = parseNestedJsonStrings((Map<String, Object>) parsedValue);
                        } else if (parsedValue instanceof List) {
                            parsedValue = parseNestedJsonStringsInList((List<Object>) parsedValue);
                        }
                        result.add(parsedValue);
                    } catch (Exception e) {
                        log.debug("Failed to parse JSON string in list: {}", e.getMessage());
                        result.add(item);
                    }
                } else {
                    result.add(item);
                }
            } else if (item instanceof Map) {
                result.add(parseNestedJsonStrings((Map<String, Object>) item));
            } else if (item instanceof List) {
                result.add(parseNestedJsonStringsInList((List<Object>) item));
            } else {
                result.add(item);
            }
        }

        return result;
    }

    /** The user message that asks a JSON-output call for JSON. */
    public static final String JSON_INSTRUCTION =
            "Formatting instruction: return the response as json.";

    /**
     * Makes sure that a JSON-output call has a user message that mentions JSON. OpenAI's JSON mode
     * rejects a request without the word "json" in its messages (HTTP 400).
     *
     * <p>The agent history mapper adds {@link #JSON_INSTRUCTION} when it schedules the task, so on
     * a first attempt this check finds it and does nothing. A retried task gets its input again
     * from the workflow definition, without the mapper, and loses the message. This check adds it
     * back, so a retry does not fail on every attempt.
     */
    static void ensureJsonInstruction(List<Message> messages, boolean jsonOutput) {
        if (!jsonOutput) return;
        boolean userMentionsJson =
                messages.stream()
                        .filter(UserMessage.class::isInstance)
                        .map(Message::getText)
                        .filter(Objects::nonNull)
                        .anyMatch(text -> text.toLowerCase(Locale.ROOT).contains("json"));
        if (!userMentionsJson) {
            messages.add(UserMessage.builder().text(JSON_INSTRUCTION).build());
        }
    }

    /**
     * Ensures the conversation ends with a user message. Some providers (e.g. Anthropic/Claude)
     * reject requests where the last message has an assistant or tool_call role ("assistant message
     * prefill"). This typically happens when the prior iteration ended with finishReason=MAX_TOKENS
     * and the DO_WHILE loop continues with the partial assistant response as the last message in
     * the history. Appending a user continuation prompt is safe for all providers — OpenAI and
     * others simply treat it as the next user turn.
     *
     * <p>Tool results are a complete last turn: every provider expects the model's next step after
     * them, and Anthropic sends them in a user turn. So nothing is appended after them. A
     * continuation prompt there reads as a new user request.
     *
     * @param messages The mutable list of messages to check and potentially modify
     */
    public static void ensureLastMessageIsFromUser(List<Message> messages) {
        if (messages.isEmpty()) return;
        Message last = messages.getLast();
        if (last instanceof UserMessage || last instanceof ToolResponseMessage) return;

        if (last instanceof AssistantMessage assistantMsg) {
            // Replace trailing assistant message with a user message that includes
            // the partial text as context + continuation instruction.
            // This avoids the "assistant message prefill" error from Claude.
            String partialText = assistantMsg.getText();
            messages.removeLast();
            String continuation =
                    partialText != null && !partialText.isBlank()
                            ? "You were saying:\n\n"
                                    + partialText
                                    + "\n\nPlease continue where you left off."
                            : "Please continue where you left off.";
            messages.add(
                    UserMessage.builder()
                            .text(continuation)
                            .metadata(assistantMsg.getMetadata())
                            .build());
        } else {
            // For any other non-user message type (tool_call, system, etc.)
            messages.add(
                    UserMessage.builder()
                            .text("Please continue where you left off.")
                            .metadata(last.getMetadata())
                            .build());
        }
    }

    /** Checks if a string looks like JSON */
    @VisibleForTesting
    boolean isJsonString(String value) {
        if (value == null || value.trim().isEmpty()) {
            return false;
        }
        String trimmed = value.trim();
        return (trimmed.startsWith("{") && trimmed.endsWith("}"))
                || (trimmed.startsWith("[") && trimmed.endsWith("]"));
    }
}
