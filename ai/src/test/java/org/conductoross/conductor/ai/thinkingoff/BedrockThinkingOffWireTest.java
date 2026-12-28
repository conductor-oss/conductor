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
package org.conductoross.conductor.ai.thinkingoff;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.conductoross.conductor.ai.AIModelProvider;
import org.conductoross.conductor.ai.LLMs;
import org.conductoross.conductor.ai.model.ChatCompletion;
import org.conductoross.conductor.ai.model.ChatMessage;
import org.conductoross.conductor.ai.providers.bedrock.BedrockConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.StandardEnvironment;

import com.netflix.conductor.common.metadata.tasks.Task;

import com.sun.net.httpserver.HttpServer;
import okhttp3.OkHttpClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Wire test: what the Bedrock provider puts in the Converse request body for {@code
 * reasoningEffort: "none"}. The AWS SDK is redirected to a loopback HTTP server with the {@code
 * aws.endpointUrlBedrockRuntime} system property, which answers with a canned Converse reply and
 * records the body.
 */
class BedrockThinkingOffWireTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String[] ENDPOINT_PROPERTIES = {
        "aws.endpointUrlBedrockRuntime", "aws.endpointUrl"
    };

    private static final String REPLY =
            "{\"output\":{\"message\":{\"role\":\"assistant\",\"content\":[{\"text\":\"ok\"}]}},"
                    + "\"stopReason\":\"end_turn\","
                    + "\"usage\":{\"inputTokens\":1,\"outputTokens\":1,\"totalTokens\":2},"
                    + "\"metrics\":{\"latencyMs\":1}}";

    private HttpServer server;
    private final List<String> bodies = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    bodies.add(
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    StandardCharsets.UTF_8));
                    byte[] reply = REPLY.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, reply.length);
                    exchange.getResponseBody().write(reply);
                    exchange.close();
                });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
        for (String property : ENDPOINT_PROPERTIES) {
            System.clearProperty(property);
        }
    }

    /** Runs one chat completion against the loopback server and returns the captured body. */
    private JsonNode send(String model, String effort) {
        // The SDK reads the endpoint when the client is built, so set it before the call.
        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        for (String property : ENDPOINT_PROPERTIES) {
            System.setProperty(property, endpoint);
        }
        BedrockConfiguration config =
                new BedrockConfiguration(null, "test", "test", null, "us-east-1");
        AIModelProvider provider = new AIModelProvider(List.of(config), new StandardEnvironment());
        LLMs llms = new LLMs(List.of(), null, provider, new OkHttpClient());

        ChatCompletion completion = new ChatCompletion();
        completion.setLlmProvider("bedrock");
        completion.setModel(model);
        ChatMessage message = new ChatMessage();
        message.setRole(ChatMessage.Role.user);
        message.setMessage("hi");
        completion.setMessages(new ArrayList<>(List.of(message)));
        completion.setReasoningEffort(effort);

        Task task = new Task();
        task.setTaskId("wire-test-task");
        task.setWorkflowInstanceId("wire-test-workflow");
        llms.chatComplete(task, completion);

        assertEquals(1, bodies.size(), "Converse requests captured by the loopback server");
        return MAPPER.readTree(bodies.get(0));
    }

    private static String seen(JsonNode node) {
        return node.isMissingNode() ? "<absent>" : node.toString();
    }

    private static JsonNode thinkingType(JsonNode body) {
        return body.path("additionalModelRequestFields").path("thinking").path("type");
    }

    private static void assertThinkingType(JsonNode body, String expected) {
        JsonNode type = thinkingType(body);
        assertTrue(
                !type.isMissingNode() && expected.equals(type.asString()),
                "additionalModelRequestFields.thinking.type expected "
                        + expected
                        + " but was "
                        + seen(type));
    }

    @Test
    void none_sonnet55_sendsThinkingBetweenTools() {
        assertThinkingType(send("us.anthropic.claude-sonnet-5-5-v1:0", "none"), "between_tools");
    }

    @Test
    void none_haiku55_sendsThinkingDisabled() {
        assertThinkingType(send("anthropic.claude-haiku-5-5-v1:0", "none"), "disabled");
    }

    @Test
    void baseline_sonnet46_none_sendsNoThinking() {
        JsonNode body = send("anthropic.claude-sonnet-4-6-v1:0", "none");
        JsonNode thinking = body.path("additionalModelRequestFields").path("thinking");
        assertTrue(
                thinking.isMissingNode(),
                "additionalModelRequestFields.thinking expected <absent> but was "
                        + seen(thinking));
    }
}
