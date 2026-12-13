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
package org.conductoross.conductor.ai.mcp;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.config.ObjectMapperProvider;

import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Exercises the legacy MCP HTTP lifecycle against a server that rejects uninitialized requests. */
class MCPServiceInitializationTest {

    private static final ObjectMapper MAPPER = new ObjectMapperProvider().getObjectMapper();
    private static final String PROTOCOL_VERSION = "2025-06-18";
    private static final String SESSION_ID = "session-1";

    private MockWebServer server;
    private MCPService service;
    private AtomicBoolean initialized;
    private boolean handshakeSupported = true;
    private boolean modernSupported;
    private boolean bareSupported;
    private boolean includeSessionId = true;
    private String negotiatedVersion = PROTOCOL_VERSION;
    private int initializeStatus;
    private boolean initializeRpcInternalError;
    private boolean initializeMalformed;
    private boolean toolsCallMethodNotFound;

    @BeforeEach
    void setUp() throws IOException {
        initialized = new AtomicBoolean();
        server = new MockWebServer();
        server.setDispatcher(
                new Dispatcher() {
                    @Override
                    public MockResponse dispatch(RecordedRequest request) {
                        String method = method(request);
                        if (MCPMethod.INITIALIZE.value().equals(method)) {
                            if (initializeStatus != 0) {
                                return new MockResponse()
                                        .setResponseCode(initializeStatus)
                                        .setBody("initialize rejected");
                            }
                            if (initializeMalformed) {
                                return new MockResponse()
                                        .setHeader("Content-Type", "application/json")
                                        .setBody("this is not json");
                            }
                            if (initializeRpcInternalError) {
                                return json(
                                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{"
                                                + "\"code\":-32603,\"message\":\"Internal error\"}}");
                            }
                            if (!handshakeSupported) {
                                return new MockResponse()
                                        .setResponseCode(404)
                                        .setBody("initialize is not supported");
                            }
                            initialized.set(true);
                            MockResponse response =
                                    json(
                                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{"
                                                    + "\"protocolVersion\":\""
                                                    + negotiatedVersion
                                                    + "\",\"capabilities\":{},\"serverInfo\":{"
                                                    + "\"name\":\"strict\",\"version\":\"1\"}}}");
                            if (includeSessionId) {
                                response.addHeader("Mcp-Session-Id", SESSION_ID);
                            }
                            return response;
                        }
                        if ("notifications/initialized".equals(method)) {
                            if (!isInitializedRequest(request)) {
                                return new MockResponse().setResponseCode(400);
                            }
                            return new MockResponse().setResponseCode(202);
                        }
                        boolean initializedRequest =
                                initialized.get() && isInitializedRequest(request);
                        boolean modernRequest = modernSupported && isModernRequest(request);
                        boolean bareRequest = bareSupported && isBareRequest(request);
                        if (!initializedRequest && !modernRequest && !bareRequest) {
                            return new MockResponse().setResponseCode(400);
                        }
                        if (MCPMethod.TOOLS_LIST.value().equals(method)) {
                            return json(
                                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{"
                                            + "\"tools\":[{\"name\":\"echo\","
                                            + "\"inputSchema\":{\"type\":\"object\"}}]}}");
                        }
                        if (MCPMethod.TOOLS_CALL.value().equals(method)) {
                            if (toolsCallMethodNotFound) {
                                return json(
                                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{"
                                                + "\"code\":-32601,\"message\":\"Method not found\"}}");
                            }
                            return json(
                                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{"
                                            + "\"content\":[{\"type\":\"text\",\"text\":\"ok\"}]}}");
                        }
                        return new MockResponse().setResponseCode(404);
                    }
                });
        server.start();
        service = new MCPService(new OkHttpClient());
    }

    @AfterEach
    void tearDown() throws IOException {
        server.shutdown();
    }

    @Test
    void listToolsInitializesAndUsesTheNegotiatedSession() throws Exception {
        assertEquals(
                1,
                service.listTools(
                                server.url("/mcp").toString(),
                                Map.of("Authorization", "Bearer test-token"))
                        .size());

        RecordedRequest initialize = server.takeRequest();
        assertEquals("initialize", method(initialize));
        assertEquals("2025-11-25", body(initialize).at("/params/protocolVersion").asString());
        assertTrue(body(initialize).at("/params/capabilities").isObject());
        assertEquals("conductor", body(initialize).at("/params/clientInfo/name").asString());
        assertEquals("Bearer test-token", initialize.getHeader("Authorization"));
        RecordedRequest notification = server.takeRequest();
        assertEquals("notifications/initialized", method(notification));
        assertTrue(body(notification).at("/id").isMissingNode());
        assertEquals("Bearer test-token", notification.getHeader("Authorization"));
        assertSessionHeaders(notification);
        RecordedRequest list = server.takeRequest();
        assertEquals("tools/list", method(list));
        assertEquals("Bearer test-token", list.getHeader("Authorization"));
        assertSessionHeaders(list);
        assertTrue(body(list).at("/params/_meta").isMissingNode());
    }

    @Test
    void callToolInitializesAndUsesTheNegotiatedSession() throws Exception {
        assertTrue(
                service.callTool(server.url("/mcp").toString(), "echo", Map.of(), Map.of())
                        .get("content")
                        .toString()
                        .contains("ok"));

        RecordedRequest initialize = server.takeRequest();
        assertEquals("initialize", method(initialize));
        RecordedRequest notification = server.takeRequest();
        assertEquals("notifications/initialized", method(notification));
        assertSessionHeaders(notification);
        RecordedRequest call = server.takeRequest();
        assertEquals("tools/call", method(call));
        assertSessionHeaders(call);
    }

    @Test
    void supportsAStatelessServerWhenInitializeIsNotImplemented() throws Exception {
        handshakeSupported = false;
        modernSupported = true;

        assertEquals(1, service.listTools(server.url("/mcp").toString(), Map.of()).size());

        assertEquals("initialize", method(server.takeRequest()));
        RecordedRequest list = server.takeRequest();
        assertEquals("tools/list", method(list));
        assertEquals("2026-07-28", list.getHeader("MCP-Protocol-Version"));
    }

    @Test
    void retainsCompatibilityWithBareJsonRpcServers() throws Exception {
        handshakeSupported = false;
        bareSupported = true;

        assertTrue(
                service.callTool(server.url("/mcp").toString(), "echo", Map.of(), Map.of())
                        .get("content")
                        .toString()
                        .contains("ok"));

        assertEquals("initialize", method(server.takeRequest()));
        assertEquals("tools/call", method(server.takeRequest()));
        RecordedRequest bare = server.takeRequest();
        assertEquals("tools/call", method(bare));
        assertEquals(null, bare.getHeader("MCP-Protocol-Version"));
        assertTrue(body(bare).at("/params/_meta").isMissingNode());
    }

    @Test
    void handlesLegacyServersThatDoNotIssueASessionIdOrVersionHeader() throws Exception {
        negotiatedVersion = "2025-03-26";
        includeSessionId = false;

        assertEquals(1, service.listTools(server.url("/mcp").toString(), Map.of()).size());

        server.takeRequest();
        RecordedRequest notification = server.takeRequest();
        assertEquals("notifications/initialized", method(notification));
        assertEquals(null, notification.getHeader("MCP-Protocol-Version"));
        assertEquals(null, notification.getHeader("Mcp-Session-Id"));
        RecordedRequest list = server.takeRequest();
        assertEquals("tools/list", method(list));
        assertEquals(null, list.getHeader("MCP-Protocol-Version"));
        assertEquals(null, list.getHeader("Mcp-Session-Id"));
    }

    @Test
    void usesTheStatelessFormWhenInitializeNegotiatesAStatelessVersion() throws Exception {
        negotiatedVersion = "2026-07-28";
        modernSupported = true;

        assertEquals(1, service.listTools(server.url("/mcp").toString(), Map.of()).size());

        assertEquals("initialize", method(server.takeRequest()));
        RecordedRequest list = server.takeRequest();
        assertEquals("tools/list", method(list));
        assertEquals("2026-07-28", list.getHeader("MCP-Protocol-Version"));
        assertEquals(2, server.getRequestCount());
    }

    @Test
    void doesNotFallBackWhenInitializeIsRejectedForAuthentication() {
        initializeStatus = 401;

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () -> service.listTools(server.url("/mcp").toString(), Map.of()));
        assertTrue(error.getMessage().contains("HTTP 401"), error.getMessage());
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void doesNotFallBackWhenInitializeFailsOnTheServer() {
        initializeStatus = 500;

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () -> service.listTools(server.url("/mcp").toString(), Map.of()));
        assertTrue(error.getMessage().contains("HTTP 500"), error.getMessage());
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void doesNotFallBackWhenInitializeReturnsAnInternalJsonRpcError() {
        initializeRpcInternalError = true;

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () ->
                                service.callTool(
                                        server.url("/mcp").toString(), "echo", Map.of(), Map.of()));
        assertTrue(error.getMessage().contains("-32603"), error.getMessage());
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void doesNotFallBackWhenTheInitializeResponseIsMalformed() {
        initializeMalformed = true;

        assertThrows(
                RuntimeException.class,
                () -> service.listTools(server.url("/mcp").toString(), Map.of()));
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void doesNotRetryAToolCallAfterAnInitializedCallHasFailed() throws Exception {
        toolsCallMethodNotFound = true;

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () ->
                                service.callTool(
                                        server.url("/mcp").toString(), "echo", Map.of(), Map.of()));
        assertTrue(error.getMessage().contains("-32601"), error.getMessage());
        // initialize, initialized notification, and exactly one tools/call: the failed call is
        // not sent again in another form, because it may already have run.
        assertEquals(3, server.getRequestCount());
        server.takeRequest();
        server.takeRequest();
        assertEquals("tools/call", method(server.takeRequest()));
    }

    @Test
    void sendsNoSessionIdWhenTheServerAssignsNoneButKeepsTheVersionHeader() throws Exception {
        includeSessionId = false;

        assertEquals(1, service.listTools(server.url("/mcp").toString(), Map.of()).size());

        server.takeRequest();
        RecordedRequest notification = server.takeRequest();
        assertEquals(PROTOCOL_VERSION, notification.getHeader("MCP-Protocol-Version"));
        assertEquals(null, notification.getHeader("Mcp-Session-Id"));
        RecordedRequest list = server.takeRequest();
        assertEquals(PROTOCOL_VERSION, list.getHeader("MCP-Protocol-Version"));
        assertEquals(null, list.getHeader("Mcp-Session-Id"));
    }

    @Test
    void reinitializesOnceWhenTheServerTerminatesTheSession() throws Exception {
        MockWebServer strict = new MockWebServer();
        strict.start();
        try {
            strict.enqueue(initializeResponse("session-1"));
            strict.enqueue(new MockResponse().setResponseCode(202));
            strict.enqueue(new MockResponse().setResponseCode(404).setBody("session terminated"));
            enqueueInitializedOperation(strict, "session-2");

            assertEquals(1, service.listTools(strict.url("/mcp").toString(), Map.of()).size());

            strict.takeRequest();
            strict.takeRequest();
            strict.takeRequest();
            RecordedRequest initialize = strict.takeRequest();
            assertEquals("initialize", method(initialize));
            assertEquals(null, initialize.getHeader("Mcp-Session-Id"));
            RecordedRequest notification = strict.takeRequest();
            assertEquals("session-2", notification.getHeader("Mcp-Session-Id"));
            RecordedRequest list = strict.takeRequest();
            assertEquals("tools/list", method(list));
            assertEquals("session-2", list.getHeader("Mcp-Session-Id"));
            assertEquals(PROTOCOL_VERSION, list.getHeader("MCP-Protocol-Version"));
            assertEquals(6, strict.getRequestCount());
        } finally {
            strict.shutdown();
        }
    }

    @Test
    void keepsSessionsSeparateBetweenServers() throws Exception {
        MockWebServer first = new MockWebServer();
        MockWebServer second = new MockWebServer();
        first.start();
        second.start();
        try {
            enqueueInitializedOperation(first, "session-first");
            enqueueInitializedOperation(second, "session-second");
            enqueueInitializedOperation(first, "session-first-again");

            assertEquals(1, service.listTools(first.url("/mcp").toString(), Map.of()).size());
            assertEquals(1, service.listTools(second.url("/mcp").toString(), Map.of()).size());
            assertEquals(1, service.listTools(first.url("/mcp").toString(), Map.of()).size());

            assertOperationSession(first, "session-first");
            assertOperationSession(first, "session-first-again");
            assertOperationSession(second, "session-second");
        } finally {
            first.shutdown();
            second.shutdown();
        }
    }

    @Test
    void concurrentOperationsEachInitializeTheirOwnSession() throws Exception {
        int operations = 8;
        ExecutorService executor = Executors.newFixedThreadPool(operations);
        try {
            List<Callable<Integer>> tasks = new ArrayList<>();
            for (int i = 0; i < operations; i++) {
                tasks.add(() -> service.listTools(server.url("/mcp").toString(), Map.of()).size());
            }
            List<Future<Integer>> futures = new ArrayList<>();
            for (Callable<Integer> task : tasks) {
                futures.add(executor.submit(task));
            }
            for (Future<Integer> future : futures) {
                assertEquals(1, future.get(30, TimeUnit.SECONDS).intValue());
            }
        } finally {
            executor.shutdownNow();
        }

        int initializes = 0;
        int notifications = 0;
        int lists = 0;
        for (int i = 0; i < operations * 3; i++) {
            RecordedRequest request = server.takeRequest(10, TimeUnit.SECONDS);
            assertNotNull(request);
            String method = method(request);
            if ("initialize".equals(method)) {
                initializes++;
                assertEquals(null, request.getHeader("Mcp-Session-Id"));
            } else if ("notifications/initialized".equals(method)) {
                notifications++;
                assertSessionHeaders(request);
            } else if ("tools/list".equals(method)) {
                lists++;
                assertSessionHeaders(request);
            } else {
                throw new AssertionError("unexpected request method: " + method);
            }
        }
        assertEquals(operations, initializes);
        assertEquals(operations, notifications);
        assertEquals(operations, lists);
    }

    private static MockResponse initializeResponse(String sessionId) {
        return json("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{"
                        + "\"protocolVersion\":\"2025-06-18\","
                        + "\"capabilities\":{},\"serverInfo\":{"
                        + "\"name\":\"strict\",\"version\":\"1\"}}}")
                .addHeader("Mcp-Session-Id", sessionId);
    }

    private static void enqueueInitializedOperation(MockWebServer server, String sessionId) {
        server.enqueue(initializeResponse(sessionId));
        server.enqueue(new MockResponse().setResponseCode(202));
        server.enqueue(
                json(
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{"
                                + "\"tools\":[{\"name\":\"echo\","
                                + "\"inputSchema\":{\"type\":\"object\"}}]}}"));
    }

    private static void assertOperationSession(MockWebServer server, String sessionId)
            throws Exception {
        RecordedRequest initialize = server.takeRequest();
        assertEquals("initialize", method(initialize));
        assertEquals(null, initialize.getHeader("Mcp-Session-Id"));
        RecordedRequest notification = server.takeRequest();
        assertEquals("notifications/initialized", method(notification));
        assertEquals(sessionId, notification.getHeader("Mcp-Session-Id"));
        RecordedRequest list = server.takeRequest();
        assertEquals("tools/list", method(list));
        assertEquals(sessionId, list.getHeader("Mcp-Session-Id"));
        assertEquals(PROTOCOL_VERSION, list.getHeader("MCP-Protocol-Version"));
    }

    private void assertSessionHeaders(RecordedRequest request) {
        assertEquals(PROTOCOL_VERSION, request.getHeader("MCP-Protocol-Version"));
        assertEquals(SESSION_ID, request.getHeader("Mcp-Session-Id"));
    }

    private boolean isInitializedRequest(RecordedRequest request) {
        return ("2025-03-26".equals(negotiatedVersion)
                        || negotiatedVersion.equals(request.getHeader("MCP-Protocol-Version")))
                && (!includeSessionId || SESSION_ID.equals(request.getHeader("Mcp-Session-Id")));
    }

    private boolean isModernRequest(RecordedRequest request) {
        return "2026-07-28".equals(request.getHeader("MCP-Protocol-Version"))
                && !body(request).at("/params/_meta").isMissingNode();
    }

    private boolean isBareRequest(RecordedRequest request) {
        return request.getHeader("MCP-Protocol-Version") == null
                && body(request).at("/params/_meta").isMissingNode();
    }

    private static String method(RecordedRequest request) {
        return body(request).path("method").asString();
    }

    private static JsonNode body(RecordedRequest request) {
        return MAPPER.readTree(request.getBody().clone().readUtf8());
    }

    private static MockResponse json(String body) {
        return new MockResponse().setHeader("Content-Type", "application/json").setBody(body);
    }
}
