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
import org.conductoross.conductor.ai.providers.anthropic.AnthropicConfiguration;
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
 * Wire test: what the Anthropic provider puts in the POST /v1/messages body for {@code
 * reasoningEffort: "none"}. A loopback HTTP server answers with a canned reply and records the
 * body; the call goes through the same entry point the LLM_CHAT_COMPLETE worker uses.
 */
class AnthropicThinkingOffWireTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String REPLY =
            "{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\","
                    + "\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],"
                    + "\"model\":\"m\",\"stop_reason\":\"end_turn\","
                    + "\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}";

    private HttpServer server;
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<String> paths = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    paths.add(exchange.getRequestURI().getPath());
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
    }

    /** Runs one chat completion against the loopback server and returns the captured body. */
    private JsonNode send(String model, String effort, int thinkingTokenLimit) {
        AnthropicConfiguration config =
                new AnthropicConfiguration(
                        "test-key",
                        "http://127.0.0.1:" + server.getAddress().getPort(),
                        null,
                        null,
                        null,
                        new OkHttpClient());
        AIModelProvider provider = new AIModelProvider(List.of(config), new StandardEnvironment());
        LLMs llms = new LLMs(List.of(), null, provider, new OkHttpClient());

        ChatCompletion completion = new ChatCompletion();
        completion.setLlmProvider("anthropic");
        completion.setModel(model);
        ChatMessage message = new ChatMessage();
        message.setRole(ChatMessage.Role.user);
        message.setMessage("hi");
        completion.setMessages(new ArrayList<>(List.of(message)));
        completion.setReasoningEffort(effort);
        completion.setThinkingTokenLimit(thinkingTokenLimit);

        Task task = new Task();
        task.setTaskId("wire-test-task");
        task.setWorkflowInstanceId("wire-test-workflow");
        llms.chatComplete(task, completion);

        assertEquals(1, bodies.size(), "requests captured by the loopback server");
        assertEquals("/v1/messages", paths.get(0), "request path");
        return MAPPER.readTree(bodies.get(0));
    }

    private static String seen(JsonNode node) {
        return node.isMissingNode() ? "<absent>" : node.toString();
    }

    private static void assertThinkingType(JsonNode body, String expected) {
        JsonNode type = body.path("thinking").path("type");
        assertTrue(
                !type.isMissingNode() && expected.equals(type.asString()),
                "thinking.type expected " + expected + " but was " + seen(type));
    }

    private static void assertAbsent(JsonNode body, String field, JsonNode node) {
        assertTrue(node.isMissingNode(), field + " expected <absent> but was " + seen(node));
    }

    @Test
    void none_sonnet5_sendsThinkingDisabled() {
        JsonNode body = send("claude-sonnet-5", "none", 0);
        assertThinkingType(body, "disabled");
        assertAbsent(body, "thinking.budget_tokens", body.path("thinking").path("budget_tokens"));
        assertAbsent(body, "output_config.effort", body.path("output_config").path("effort"));
    }

    @Test
    void none_sonnet55_sendsThinkingBetweenTools() {
        JsonNode body = send("claude-sonnet-5-5", "none", 0);
        assertThinkingType(body, "between_tools");
        assertAbsent(body, "output_config.effort", body.path("output_config").path("effort"));
    }

    @Test
    void none_haiku55_sendsThinkingDisabled() {
        JsonNode body = send("claude-haiku-5-5", "none", 0);
        assertThinkingType(body, "disabled");
    }

    @Test
    void none_opus55_sendsLowEffortAndNoThinking() {
        JsonNode body = send("claude-opus-5-5", "none", 0);
        assertAbsent(body, "thinking", body.path("thinking"));
        JsonNode effort = body.path("output_config").path("effort");
        assertTrue(
                !effort.isMissingNode() && "low".equals(effort.asString()),
                "output_config.effort expected low but was " + seen(effort));
    }

    @Test
    void none_withThinkingTokenLimit_sonnet5_sendsThinkingDisabled() {
        JsonNode body = send("claude-sonnet-5", "none", 4000);
        assertThinkingType(body, "disabled");
        assertAbsent(body, "thinking.budget_tokens", body.path("thinking").path("budget_tokens"));
    }

    @Test
    void baseline_haiku45_none_sendsNoThinking() {
        JsonNode body = send("claude-haiku-4-5", "none", 0);
        assertAbsent(body, "thinking", body.path("thinking"));
    }

    @Test
    void baseline_sonnet46_thinkingTokenLimit_sendsEnabledBudget() {
        JsonNode body = send("claude-sonnet-4-6", null, 4000);
        assertThinkingType(body, "enabled");
        JsonNode budget = body.path("thinking").path("budget_tokens");
        assertTrue(
                !budget.isMissingNode() && budget.asInt() == 4000,
                "thinking.budget_tokens expected 4000 but was " + seen(budget));
    }
}
