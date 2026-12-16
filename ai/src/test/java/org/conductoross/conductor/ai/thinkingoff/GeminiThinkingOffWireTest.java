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

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.conductoross.conductor.ai.AIModel;
import org.conductoross.conductor.ai.AIModelProvider;
import org.conductoross.conductor.ai.LLMs;
import org.conductoross.conductor.ai.ModelConfiguration;
import org.conductoross.conductor.ai.model.ChatCompletion;
import org.conductoross.conductor.ai.model.ChatMessage;
import org.conductoross.conductor.ai.providers.gemini.GeminiVertexConfiguration;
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
 * Wire proof for Gemini (API-key mode, {@code generationConfig.thinkingConfig}): drives {@code
 * LLMs.chatComplete} against a loopback server and asserts the JSON the provider sent. {@code
 * none_*} cases fail at base commit 1f0dfa96d; {@code baseline_*} cases pass on both.
 */
public class GeminiThinkingOffWireTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String REPLY =
            "{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"hello\"}]},\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":1,\"candidatesTokenCount\":1}}";

    @Test
    void none_gemini25flash_sendsThinkingBudgetZero() throws Exception {
        try (Fake fake = new Fake(REPLY)) {
            GeminiVertexConfiguration cfg = new GeminiVertexConfiguration();
            cfg.setBaseURL(fake.url());
            cfg.setApiKey("test-key");
            cfg.setHttpClient(new OkHttpClient());
            run(cfg, chat("vertex_ai", "gemini-2.5-flash", "none", 0));
            JsonNode body = fake.requestBody();
            JsonNode cfgNode = body.path("generationConfig").path("thinkingConfig");
            assertField(
                    "generationConfig.thinkingConfig.thinkingBudget",
                    "0",
                    cfgNode.path("thinkingBudget"));
        }
    }

    @Test
    void none_gemini25pro_sendsThinkingBudget128() throws Exception {
        try (Fake fake = new Fake(REPLY)) {
            GeminiVertexConfiguration cfg = new GeminiVertexConfiguration();
            cfg.setBaseURL(fake.url());
            cfg.setApiKey("test-key");
            cfg.setHttpClient(new OkHttpClient());
            run(cfg, chat("vertex_ai", "gemini-2.5-pro", "none", 0));
            JsonNode body = fake.requestBody();
            JsonNode cfgNode = body.path("generationConfig").path("thinkingConfig");
            assertField(
                    "generationConfig.thinkingConfig.thinkingBudget",
                    "128",
                    cfgNode.path("thinkingBudget"));
        }
    }

    @Test
    void none_gemini3flash_sendsThinkingLevelMinimal() throws Exception {
        try (Fake fake = new Fake(REPLY)) {
            GeminiVertexConfiguration cfg = new GeminiVertexConfiguration();
            cfg.setBaseURL(fake.url());
            cfg.setApiKey("test-key");
            cfg.setHttpClient(new OkHttpClient());
            run(cfg, chat("vertex_ai", "gemini-3-flash", "none", 0));
            JsonNode body = fake.requestBody();
            JsonNode cfgNode = body.path("generationConfig").path("thinkingConfig");
            assertField(
                    "generationConfig.thinkingConfig.thinkingLevel",
                    "minimal",
                    cfgNode.path("thinkingLevel"));
        }
    }

    @Test
    void none_gemini3pro_sendsThinkingLevelLow() throws Exception {
        try (Fake fake = new Fake(REPLY)) {
            GeminiVertexConfiguration cfg = new GeminiVertexConfiguration();
            cfg.setBaseURL(fake.url());
            cfg.setApiKey("test-key");
            cfg.setHttpClient(new OkHttpClient());
            run(cfg, chat("vertex_ai", "gemini-3-pro", "none", 0));
            JsonNode body = fake.requestBody();
            JsonNode cfgNode = body.path("generationConfig").path("thinkingConfig");
            assertField(
                    "generationConfig.thinkingConfig.thinkingLevel",
                    "low",
                    cfgNode.path("thinkingLevel"));
        }
    }

    @Test
    void baseline_gemini25flash_thinkingTokenLimit_sendsBudget() throws Exception {
        try (Fake fake = new Fake(REPLY)) {
            GeminiVertexConfiguration cfg = new GeminiVertexConfiguration();
            cfg.setBaseURL(fake.url());
            cfg.setApiKey("test-key");
            cfg.setHttpClient(new OkHttpClient());
            run(cfg, chat("vertex_ai", "gemini-2.5-flash", null, 1024));
            JsonNode body = fake.requestBody();
            JsonNode cfgNode = body.path("generationConfig").path("thinkingConfig");
            assertField(
                    "generationConfig.thinkingConfig.thinkingBudget",
                    "1024",
                    cfgNode.path("thinkingBudget"));
        }
    }

    /**
     * Loopback HTTP server that answers every request with a canned body and records the bodies.
     */
    private static final class Fake implements AutoCloseable {
        final HttpServer server;
        final List<String> bodies = new CopyOnWriteArrayList<>();
        final List<String> paths = new CopyOnWriteArrayList<>();

        Fake(String reply) throws Exception {
            server =
                    HttpServer.create(
                            new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext(
                    "/",
                    exchange -> {
                        bodies.add(
                                new String(
                                        exchange.getRequestBody().readAllBytes(),
                                        StandardCharsets.UTF_8));
                        paths.add(exchange.getRequestURI().getPath());
                        byte[] out = reply.getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().add("Content-Type", "application/json");
                        exchange.sendResponseHeaders(200, out.length);
                        try (OutputStream os = exchange.getResponseBody()) {
                            os.write(out);
                        }
                    });
            server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        /** The single chat request the provider sent, parsed. */
        JsonNode requestBody() throws Exception {
            assertEquals(1, bodies.size(), "number of provider requests, paths seen: " + paths);
            return MAPPER.readTree(bodies.get(0));
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    private static ChatCompletion chat(String provider, String model, String effort, int limit) {
        ChatCompletion cc = new ChatCompletion();
        cc.setLlmProvider(provider);
        cc.setModel(model);
        cc.setMessages(new ArrayList<>(List.of(new ChatMessage(ChatMessage.Role.user, "hi"))));
        cc.setReasoningEffort(effort);
        cc.setThinkingTokenLimit(limit);
        return cc;
    }

    private static void run(ModelConfiguration<? extends AIModel> config, ChatCompletion cc) {
        AIModelProvider provider = new AIModelProvider(List.of(config), new StandardEnvironment());
        LLMs llms = new LLMs(List.of(), null, provider, new OkHttpClient());
        Task task = new Task();
        task.setTaskId("thinking-off-wire-test");
        llms.chatComplete(task, cc);
    }

    /** Describes a field for an assertion message: its value, or {@code <absent>}. */
    private static String seen(JsonNode node) {
        return node == null || node.isMissingNode() || node.isNull() ? "<absent>" : node.toString();
    }

    private static void assertField(String field, String expected, JsonNode actual) {
        assertEquals(
                expected,
                actual == null || actual.isMissingNode() || actual.isNull()
                        ? "<absent>"
                        : actual.asString(),
                field + " expected " + expected + " but was " + seen(actual));
    }

    private static void assertAbsent(String field, JsonNode actual) {
        assertTrue(
                actual == null || actual.isMissingNode() || actual.isNull(),
                field + " expected <absent> but was " + seen(actual));
    }
}
