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

import java.util.LinkedHashMap;
import java.util.Map;

import org.conductoross.conductor.ai.providers.anthropic.AnthropicChatModel;
import org.conductoross.conductor.ai.providers.anthropic.AnthropicChatModel.ThinkingOff;

import software.amazon.awssdk.core.SdkRequest;
import software.amazon.awssdk.core.document.Document;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseRequest;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamRequest;

/**
 * Turns thinking off on Claude models served by Bedrock when the task asked for {@code
 * reasoningEffort: "none"}.
 *
 * <p>Why an interceptor: Spring AI's {@code BedrockChatOptions.requestParameters} is a {@code
 * Map<String,String>}, which becomes the Converse request's {@code additionalModelRequestFields}.
 * It cannot carry the nested {@code thinking} object Claude needs. So {@link
 * Bedrock#getChatOptions} only marks the request with {@link Bedrock#REASONING_EFFORT_PARAM}, and
 * this interceptor, which sees the final {@link ConverseRequest} / {@link ConverseStreamRequest}
 * before it is marshalled, replaces the marker with what {@link AnthropicChatModel#thinkingOff}
 * says the model needs:
 *
 * <ul>
 *   <li>the marker key is always removed (Bedrock would reject an unknown field);
 *   <li>for "none": {@code thinking: {type: ...}} when the model has an off switch, and {@code
 *       output_config: {effort: "low"}} when it has none;
 *   <li>when no field remains, {@code additionalModelRequestFields} is left out entirely.
 * </ul>
 *
 * Requests without the marker are returned unchanged.
 */
public class BedrockThinkingOffInterceptor implements ExecutionInterceptor {

    public BedrockThinkingOffInterceptor() {}

    @Override
    public SdkRequest modifyRequest(
            Context.ModifyRequest context, ExecutionAttributes executionAttributes) {
        SdkRequest request = context.request();
        if (request instanceof ConverseRequest converse) {
            Document fields = rewrite(converse.modelId(), converse.additionalModelRequestFields());
            if (fields == converse.additionalModelRequestFields()) {
                return request;
            }
            return converse.toBuilder().additionalModelRequestFields(fields).build();
        }
        if (request instanceof ConverseStreamRequest stream) {
            Document fields = rewrite(stream.modelId(), stream.additionalModelRequestFields());
            if (fields == stream.additionalModelRequestFields()) {
                return request;
            }
            return stream.toBuilder().additionalModelRequestFields(fields).build();
        }
        return request;
    }

    /**
     * The additional fields to send: the same instance when there is no marker (nothing to do),
     * otherwise a new document without the marker and with the thinking-off fields, or null when
     * nothing is left.
     */
    static Document rewrite(String modelId, Document fields) {
        if (fields == null || !fields.isMap()) {
            return fields;
        }
        Map<String, Document> in = fields.asMap();
        if (!in.containsKey(Bedrock.REASONING_EFFORT_PARAM)) {
            return fields;
        }
        Map<String, Document> out = new LinkedHashMap<>(in);
        Document marker = out.remove(Bedrock.REASONING_EFFORT_PARAM);
        boolean none =
                marker != null
                        && marker.isString()
                        && AnthropicChatModel.EFFORT_NONE.equalsIgnoreCase(marker.asString());
        String model = Bedrock.anthropicModelName(modelId);
        if (none && model != null) {
            ThinkingOff off = AnthropicChatModel.thinkingOff(model);
            if (off.thinking() != null) {
                out.put(
                        "thinking",
                        Document.fromMap(
                                Map.of("type", Document.fromString(off.thinking().type()))));
            }
            if (off.effort() != null) {
                out.put(
                        "output_config",
                        Document.fromMap(Map.of("effort", Document.fromString(off.effort()))));
            }
        }
        return out.isEmpty() ? null : Document.fromMap(out);
    }
}
