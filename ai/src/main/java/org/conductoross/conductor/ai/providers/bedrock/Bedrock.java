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
package org.conductoross.conductor.ai.providers.bedrock;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import org.conductoross.conductor.ai.AIModel;
import org.conductoross.conductor.ai.model.ChatCompletion;
import org.conductoross.conductor.ai.model.EmbeddingGenRequest;
import org.conductoross.conductor.ai.providers.anthropic.AnthropicChatModel;
import org.springframework.ai.bedrock.converse.BedrockChatOptions;
import org.springframework.ai.bedrock.converse.BedrockProxyChatModel;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.image.ImageModel;

import com.netflix.conductor.common.config.ObjectMapperProvider;

import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeAsyncClient;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelRequest;
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelResponse;
import tools.jackson.databind.ObjectMapper;

@Slf4j
public class Bedrock implements AIModel {
    private static final ObjectMapper om = new ObjectMapperProvider().getObjectMapper();

    public static final String NAME = "bedrock";

    /**
     * Marker that {@link #getChatOptions} puts in {@code requestParameters} (which become the
     * Converse request's {@code additionalModelRequestFields}) when a Claude model is asked for
     * {@code reasoningEffort: "none"}. {@link BedrockThinkingOffInterceptor} removes it and adds
     * the nested thinking fields that a {@code Map<String,String>} cannot carry.
     */
    public static final String REASONING_EFFORT_PARAM = "conductor_reasoning_effort";

    /**
     * Trailing Bedrock version suffix of a model id: {@code -v1}, {@code -v1:0}, {@code
     * -v1:0:200k}.
     */
    private static final Pattern VERSION_SUFFIX = Pattern.compile("-v\\d+(:[0-9a-z]+)*$");

    private static final String ANTHROPIC_PREFIX = "anthropic.";
    private final BedrockConfiguration config;

    public Bedrock(BedrockConfiguration config) {
        this.config = config;
    }

    @Override
    public String getModelProvider() {
        return NAME;
    }

    @SneakyThrows
    @Override
    public List<Float> generateEmbeddings(EmbeddingGenRequest embeddingGenRequest) {
        String modelId = embeddingGenRequest.getModel();
        if (!modelId.startsWith("cohere.")) {
            throw new RuntimeException("Unsupported model " + modelId);
        }
        var client =
                BedrockRuntimeClient.builder()
                        .credentialsProvider(config.getAwsCredentialsProvider())
                        .region(Region.of(config.getRegion()))
                        .build();
        Map<String, Object> requestMap =
                getEmbeddingRequest(embeddingGenRequest.getModel(), embeddingGenRequest.getText());
        byte[] body = om.writeValueAsBytes(requestMap);
        InvokeModelRequest request =
                InvokeModelRequest.builder()
                        .modelId(modelId)
                        .body(SdkBytes.fromByteArray(body))
                        .build();
        InvokeModelResponse response = client.invokeModel(request);
        byte[] byteArray = response.body().asByteArray();
        Map<String, Map<String, Object>> ressMap = om.readValue(byteArray, Map.class);
        List<List<Float>> floats = (List<List<Float>>) ressMap.get("embeddings").get("float");
        return floats.get(0);
    }

    @Override
    public ChatModel getChatModel() {
        var clientBuilder =
                BedrockRuntimeClient.builder()
                        .credentialsProvider(config.getAwsCredentialsProvider())
                        .region(Region.of(config.getRegion()));

        ClientOverrideConfiguration.Builder overrideBuilder =
                ClientOverrideConfiguration.builder().apiCallTimeout(config.getTimeout());

        // Add bearer token interceptor if configured
        if (config.isBearerTokenConfigured()) {
            overrideBuilder.addExecutionInterceptor(
                    new BearerTokenInterceptor(config.getBearerToken()));
        }

        // Turns thinking off on Claude models for reasoningEffort "none" (see the interceptor).
        overrideBuilder.addExecutionInterceptor(new BedrockThinkingOffInterceptor());

        ClientOverrideConfiguration overrideConfiguration = overrideBuilder.build();
        clientBuilder.overrideConfiguration(overrideConfiguration);

        var client = clientBuilder.build();
        // Spring AI streams through the async client. It would build a default one without the
        // interceptors, so build it here with the same credentials, region and configuration.
        var asyncClient =
                BedrockRuntimeAsyncClient.builder()
                        .credentialsProvider(config.getAwsCredentialsProvider())
                        .region(Region.of(config.getRegion()))
                        .overrideConfiguration(overrideConfiguration)
                        .build();
        return BedrockProxyChatModel.builder()
                .credentialsProvider(config.getAwsCredentialsProvider())
                .bedrockRuntimeClient(client)
                .bedrockRuntimeAsyncClient(asyncClient)
                .build();
    }

    /** Execution interceptor to add bearer token authorization header. */
    private static class BearerTokenInterceptor implements ExecutionInterceptor {
        private final String bearerToken;

        BearerTokenInterceptor(String bearerToken) {
            this.bearerToken = bearerToken;
        }

        @Override
        public SdkHttpRequest modifyHttpRequest(
                Context.ModifyHttpRequest context, ExecutionAttributes executionAttributes) {
            return context.httpRequest().toBuilder()
                    .putHeader("Authorization", "Bearer " + bearerToken)
                    .build();
        }
    }

    @Override
    public ChatOptions getChatOptions(ChatCompletion input) {
        String model = input.getModel();
        log.info("\n\nusing bedrock model: {}", model);
        // reasoningEffort "none" on a Claude model: mark the request so that
        // BedrockThinkingOffInterceptor can add the nested thinking fields. Every other effort
        // value, and every non-Anthropic model, sends nothing extra (as before).
        var builder = BedrockChatOptions.builder();
        if (AnthropicChatModel.EFFORT_NONE.equalsIgnoreCase(input.getReasoningEffort())
                && anthropicModelName(model) != null) {
            builder.requestParameters(
                    Map.of(REASONING_EFFORT_PARAM, AnthropicChatModel.EFFORT_NONE));
        }
        return builder.model(model)
                .maxTokens(input.getMaxTokens())
                .topP(input.getTopP())
                .temperature(input.getTemperature())
                .toolCallbacks(getToolCallback(input))
                .stopSequences(input.getStopWords())
                .frequencyPenalty(input.getFrequencyPenalty())
                .topK(input.getTopK())
                .presencePenalty(input.getPresencePenalty())
                .build();
    }

    /**
     * The Anthropic model name inside a Bedrock model id, in the form {@link
     * AnthropicChatModel#thinkingOff} recognises: any region or inference-profile prefix up to and
     * including {@code anthropic.} is dropped (also inside an inference-profile ARN), as is the
     * trailing version suffix. {@code us.anthropic.claude-sonnet-5-5-v1:0} gives {@code
     * claude-sonnet-5-5}. Null for a model id that is not Anthropic.
     */
    static String anthropicModelName(String modelId) {
        if (modelId == null) {
            return null;
        }
        String id = modelId.trim().toLowerCase(Locale.ROOT);
        int at = id.lastIndexOf(ANTHROPIC_PREFIX);
        if (at < 0) {
            return null;
        }
        String name =
                VERSION_SUFFIX
                        .matcher(id.substring(at + ANTHROPIC_PREFIX.length()))
                        .replaceFirst("");
        return name.isEmpty() ? null : name;
    }

    @Override
    public ImageModel getImageModel() {
        throw new UnsupportedOperationException("Image generation not supported by the model yet");
    }

    private Map<String, Object> getEmbeddingRequest(String modelId, String text) {
        return Map.of(
                "input_type", "search_document",
                "embedding_types", List.of("float"),
                "texts", List.of(text));
    }

    @SneakyThrows
    private List<Float> extractEmbeddings(String modelId, InvokeModelResponse response) {
        if (!modelId.startsWith("cohere.")) {
            throw new RuntimeException("Unsupported model " + modelId);
        }
        byte[] byteArray = response.body().asByteArray();
        Map<String, Map<String, Object>> ressMap = om.readValue(byteArray, Map.class);
        List<List<Float>> floats = (List<List<Float>>) ressMap.get("embeddings").get("float");
        return floats.get(0);
    }
}
