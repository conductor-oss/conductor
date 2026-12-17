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
package org.conductoross.conductor.ai.providers.bedrock;

import java.util.Map;

import org.conductoross.conductor.ai.model.ChatCompletion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.bedrock.converse.BedrockChatOptions;
import org.springframework.ai.bedrock.converse.api.ConverseApiUtils;

import software.amazon.awssdk.core.SdkRequest;
import software.amazon.awssdk.core.document.Document;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseRequest;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * reasoningEffort "none" on Claude models served by Bedrock: {@link Bedrock#getChatOptions} marks
 * the request and {@link BedrockThinkingOffInterceptor} turns the marker into the thinking fields
 * each model needs. The Converse request is built from the options the way Spring AI's
 * BedrockProxyChatModel does (requestParameters converted with ConverseApiUtils into
 * additionalModelRequestFields), then passed through the real interceptor.
 */
class BedrockThinkingOffTest {

    private final Bedrock bedrock = new Bedrock(new BedrockConfiguration());
    private final BedrockThinkingOffInterceptor interceptor = new BedrockThinkingOffInterceptor();

    private BedrockChatOptions options(String model, String effort) {
        ChatCompletion input = new ChatCompletion();
        input.setModel(model);
        input.setReasoningEffort(effort);
        return (BedrockChatOptions) bedrock.getChatOptions(input);
    }

    /** The Converse request Spring AI would build from the options. */
    private static ConverseRequest converseRequest(BedrockChatOptions options) {
        Map<String, String> params = options.getRequestParameters();
        Document fields =
                params == null || params.isEmpty()
                        ? null
                        : ConverseApiUtils.convertObjectToDocument(params);
        return ConverseRequest.builder()
                .modelId(options.getModel())
                .additionalModelRequestFields(fields)
                .build();
    }

    private SdkRequest intercept(SdkRequest request) {
        Context.ModifyRequest context = () -> request;
        return interceptor.modifyRequest(context, new ExecutionAttributes());
    }

    /** The additional model request fields sent for {@code model} with effort "none". */
    private Document sentFieldsForNone(String model) {
        BedrockChatOptions options = options(model, "none");
        assertEquals("none", options.getRequestParameters().get(Bedrock.REASONING_EFFORT_PARAM));
        ConverseRequest sent = (ConverseRequest) intercept(converseRequest(options));
        assertEquals(model, sent.modelId());
        return sent.additionalModelRequestFields();
    }

    @Test
    void sonnet55NoneSendsBetweenToolsWithoutMarker() {
        Document fields = sentFieldsForNone("us.anthropic.claude-sonnet-5-5-v1:0");
        Map<String, Document> map = fields.asMap();
        assertEquals("between_tools", map.get("thinking").asMap().get("type").asString());
        assertFalse(map.containsKey(Bedrock.REASONING_EFFORT_PARAM));
        assertFalse(map.containsKey("output_config"));
        assertEquals(1, map.size());
    }

    @Test
    void haiku55NoneSendsDisabled() {
        Document fields = sentFieldsForNone("anthropic.claude-haiku-5-5-v1:0");
        Map<String, Document> map = fields.asMap();
        assertEquals("disabled", map.get("thinking").asMap().get("type").asString());
        assertFalse(map.containsKey(Bedrock.REASONING_EFFORT_PARAM));
        assertEquals(1, map.size());
    }

    @Test
    void opus55NoneSendsLowEffortAndNoThinking() {
        Document fields = sentFieldsForNone("global.anthropic.claude-opus-5-5-v1:0");
        Map<String, Document> map = fields.asMap();
        assertFalse(map.containsKey("thinking"));
        assertEquals("low", map.get("output_config").asMap().get("effort").asString());
        assertFalse(map.containsKey(Bedrock.REASONING_EFFORT_PARAM));
        assertEquals(1, map.size());
    }

    @Test
    void sonnet46NoneSendsNoAdditionalFields() {
        assertNull(sentFieldsForNone("anthropic.claude-sonnet-4-6-v1:0"));
    }

    @Test
    void nonAnthropicModelGetsNoRequestParameters() {
        BedrockChatOptions options = options("amazon.nova-pro-v1:0", "none");
        assertTrue(
                options.getRequestParameters() == null || options.getRequestParameters().isEmpty());
        ConverseRequest request = converseRequest(options);
        assertSame(request, intercept(request));
        assertNull(request.additionalModelRequestFields());
    }

    @Test
    void otherEffortOnClaudeGetsNoRequestParameters() {
        for (String effort : new String[] {"high", "low", "", null}) {
            BedrockChatOptions options = options("us.anthropic.claude-sonnet-5-5-v1:0", effort);
            assertTrue(
                    options.getRequestParameters() == null
                            || options.getRequestParameters().isEmpty(),
                    "effort " + effort);
        }
    }

    @Test
    void noneIsCaseInsensitive() {
        BedrockChatOptions options = options("anthropic.claude-haiku-5-5-v1:0", "NONE");
        assertEquals("none", options.getRequestParameters().get(Bedrock.REASONING_EFFORT_PARAM));
    }

    @Test
    void streamRequestIsRewrittenToo() {
        ConverseStreamRequest request =
                ConverseStreamRequest.builder()
                        .modelId("us.anthropic.claude-sonnet-5-5-v1:0")
                        .additionalModelRequestFields(
                                ConverseApiUtils.convertObjectToDocument(
                                        Map.of(Bedrock.REASONING_EFFORT_PARAM, "none")))
                        .build();
        ConverseStreamRequest sent = (ConverseStreamRequest) intercept(request);
        Map<String, Document> map = sent.additionalModelRequestFields().asMap();
        assertEquals("between_tools", map.get("thinking").asMap().get("type").asString());
        assertFalse(map.containsKey(Bedrock.REASONING_EFFORT_PARAM));
    }

    @Test
    void otherAdditionalFieldsAreKeptAndUnmarkedRequestsUntouched() {
        Document unmarked = ConverseApiUtils.convertObjectToDocument(Map.of("top_k", "5"));
        ConverseRequest plain =
                ConverseRequest.builder()
                        .modelId("anthropic.claude-haiku-5-5-v1:0")
                        .additionalModelRequestFields(unmarked)
                        .build();
        assertSame(plain, intercept(plain));

        ConverseRequest marked =
                ConverseRequest.builder()
                        .modelId("anthropic.claude-haiku-5-5-v1:0")
                        .additionalModelRequestFields(
                                ConverseApiUtils.convertObjectToDocument(
                                        Map.of(
                                                "top_k",
                                                "5",
                                                Bedrock.REASONING_EFFORT_PARAM,
                                                "none")))
                        .build();
        Map<String, Document> map =
                ((ConverseRequest) intercept(marked)).additionalModelRequestFields().asMap();
        assertEquals("5", map.get("top_k").asString());
        assertEquals("disabled", map.get("thinking").asMap().get("type").asString());
        assertFalse(map.containsKey(Bedrock.REASONING_EFFORT_PARAM));
    }

    @ParameterizedTest
    @CsvSource(
            nullValues = "NULL",
            value = {
                "us.anthropic.claude-sonnet-5-5-v1:0, claude-sonnet-5-5",
                "anthropic.claude-haiku-5-5-v1:0, claude-haiku-5-5",
                "global.anthropic.claude-opus-5-5-v1:0, claude-opus-5-5",
                "apac.anthropic.claude-sonnet-4-6-v1, claude-sonnet-4-6",
                "anthropic.claude-3-5-sonnet-20240620-v1:0, claude-3-5-sonnet-20240620",
                "anthropic.claude-sonnet-5-20260101-v1:0:200k, claude-sonnet-5-20260101",
                "arn:aws:bedrock:us-east-1:123456789012:inference-profile/eu.anthropic.claude-opus-5-v1:0, claude-opus-5",
                "amazon.nova-pro-v1:0, NULL",
                "meta.llama3-70b-instruct-v1:0, NULL",
                "NULL, NULL"
            })
    void anthropicModelName(String modelId, String expected) {
        assertEquals(expected, Bedrock.anthropicModelName(modelId));
    }
}
