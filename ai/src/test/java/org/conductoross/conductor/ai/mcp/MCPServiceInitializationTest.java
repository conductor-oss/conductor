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
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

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

/**
 * Exercises the MCP HTTP lifecycle against servers of the three kinds the client must tell apart:
 * handshake-capable, stateless-only and servers that reject {@code initialize} outright. Also
 * covers the best-effort session DELETE that follows a handshake session.
 */
class MCPServiceInitializationTest {

    private static final ObjectMapper MAPPER = new ObjectMapperProvider().getObjectMapper();
    private static final String PROTOCOL_VERSION = "2025-06-18";
    private static final String SESSION_ID = "session-1";

    private MockWebServer server;
    private MCPService service;
    private AtomicBoolean initialized;
    private boolean handshakeSupported = true;
    private boolean statelessSupported;
    private boolean bareSupported;
    private boolean includeSessionId = true;
    private boolean omitProtocolVersion;
    private boolean distinctSessionIds;
    private boolean failToolsList;
    private String negotiatedVersion = PROTOCOL_VERSION;
    private int initializeHttpStatus;
    private Integer initializeRpcCode;
    private String initializeRpcMessage = "rejected";
    private boolean initializeMalformed;
    private boolean toolsCallMethodNotFound;
    private int deleteStatus;
    private long deleteDelayMillis;
    private final List<RecordedRequest> deleteRequests = new CopyOnWriteArrayList<>();
    private final Set<String> issuedSessions = ConcurrentHashMap.newKeySet();
    private final AtomicInteger sessionSequence = new AtomicInteger();

    @BeforeEach
    void setUp() throws IOException {
        initialized = new AtomicBoolean();
        server = new MockWebServer();
        server.setDispatcher(
                new Dispatcher() {
                    @Override
                    public MockResponse dispatch(RecordedRequest request) {
                        if ("DELETE".equals(request.getMethod())) {
                            deleteRequests.add(request);
                            if (deleteDelayMillis > 0) {
                                try {
                                    Thread.sleep(deleteDelayMillis);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                            return new MockResponse()
                                    .setResponseCode(deleteStatus == 0 ? 200 : deleteStatus);
                        }
                        String method = method(request);
                        if (MCPMethod.INITIALIZE.value().equals(method)) {
                            if (initializeHttpStatus != 0 || initializeRpcCode != null) {
                                int status = initializeHttpStatus != 0 ? initializeHttpStatus : 200;
                                String body =
                                        initializeRpcCode != null
                                                ? rpcError(initializeRpcCode, initializeRpcMessage)
                                                : "initialize rejected";
                                return new MockResponse()
                                        .setResponseCode(status)
                                        .setHeader("Content-Type", "application/json")
                                        .setBody(body);
                            }
                            if (initializeMalformed) {
                                return new MockResponse()
                                        .setHeader("Content-Type", "application/json")
                                        .setBody("this is not json");
                            }
                            if (!handshakeSupported) {
                                return new MockResponse()
                                        .setResponseCode(404)
                                        .setBody("initialize is not supported");
                            }
                            initialized.set(true);
                            String result =
                                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{"
                                            + (omitProtocolVersion
                                                    ? ""
                                                    : "\"protocolVersion\":\""
                                                            + negotiatedVersion
                                                            + "\",")
                                            + "\"capabilities\":{},\"serverInfo\":{"
                                            + "\"name\":\"strict\",\"version\":\"1\"}}}";
                            MockResponse response = json(result);
                            if (includeSessionId) {
                                String sessionId =
                                        distinctSessionIds
                                                ? "session-" + sessionSequence.incrementAndGet()
                                                : SESSION_ID;
                                issuedSessions.add(sessionId);
                                response.addHeader("Mcp-Session-Id", sessionId);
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
                        boolean statelessRequest =
                                statelessSupported && isStatelessRequest(request);
                        boolean bareRequest = bareSupported && isBareRequest(request);
                        if (!initializedRequest && !statelessRequest && !bareRequest) {
                            return new MockResponse().setResponseCode(400);
                        }
                        if (MCPMethod.TOOLS_LIST.value().equals(method)) {
                            if (failToolsList) {
                                return new MockResponse().setResponseCode(500);
                            }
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
        assertSessionDeleted(SESSION_ID);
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
        assertSessionDeleted(SESSION_ID);
    }

    @Test
    void supportsAStatelessServerWhenInitializeIsNotImplemented() throws Exception {
        handshakeSupported = false;
        statelessSupported = true;

        assertEquals(1, service.listTools(server.url("/mcp").toString(), Map.of()).size());

        assertEquals("initialize", method(server.takeRequest()));
        RecordedRequest list = server.takeRequest();
        assertEquals("tools/list", method(list));
        assertEquals("2026-07-28", list.getHeader("MCP-Protocol-Version"));
        assertTrue(deleteRequests.isEmpty());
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
        assertTrue(deleteRequests.isEmpty());
    }

    @Test
    void handlesServersThatDoNotIssueASessionIdOrVersionHeader() throws Exception {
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
        assertTrue(deleteRequests.isEmpty());
    }

    @Test
    void acceptsAnOlderNegotiatedVersionWithoutAVersionHeader() throws Exception {
        negotiatedVersion = "2024-11-05";

        assertEquals(1, service.listTools(server.url("/mcp").toString(), Map.of()).size());

        server.takeRequest();
        RecordedRequest notification = server.takeRequest();
        assertEquals(null, notification.getHeader("MCP-Protocol-Version"));
        RecordedRequest list = server.takeRequest();
        assertEquals("tools/list", method(list));
        assertEquals(null, list.getHeader("MCP-Protocol-Version"));
        assertEquals(SESSION_ID, list.getHeader("Mcp-Session-Id"));
    }

    @Test
    void acceptsAFutureNegotiatedVersionWithTheVersionHeader() throws Exception {
        negotiatedVersion = "2027-01-01";

        assertEquals(1, service.listTools(server.url("/mcp").toString(), Map.of()).size());

        server.takeRequest();
        server.takeRequest();
        RecordedRequest list = server.takeRequest();
        assertEquals("tools/list", method(list));
        assertEquals("2027-01-01", list.getHeader("MCP-Protocol-Version"));
        assertEquals(SESSION_ID, list.getHeader("Mcp-Session-Id"));
    }

    @Test
    void proceedsWithoutAVersionHeaderWhenTheNegotiatedVersionIsMissing() throws Exception {
        omitProtocolVersion = true;

        assertEquals(1, service.listTools(server.url("/mcp").toString(), Map.of()).size());

        server.takeRequest();
        RecordedRequest notification = server.takeRequest();
        assertEquals("notifications/initialized", method(notification));
        assertEquals(null, notification.getHeader("MCP-Protocol-Version"));
        RecordedRequest list = server.takeRequest();
        assertEquals("tools/list", method(list));
        assertEquals(null, list.getHeader("MCP-Protocol-Version"));
        assertEquals(SESSION_ID, list.getHeader("Mcp-Session-Id"));
    }

    @Test
    void proceedsWithoutAVersionHeaderWhenTheNegotiatedVersionIsNotADate() throws Exception {
        negotiatedVersion = "not-a-version";

        assertEquals(1, service.listTools(server.url("/mcp").toString(), Map.of()).size());

        server.takeRequest();
        server.takeRequest();
        RecordedRequest list = server.takeRequest();
        assertEquals("tools/list", method(list));
        assertEquals(null, list.getHeader("MCP-Protocol-Version"));
    }

    @Test
    void usesTheStatelessFormWhenInitializeNegotiatesAStatelessVersion() throws Exception {
        negotiatedVersion = "2026-07-28";
        statelessSupported = true;

        assertEquals(1, service.listTools(server.url("/mcp").toString(), Map.of()).size());

        assertEquals("initialize", method(server.takeRequest()));
        RecordedRequest list = server.takeRequest();
        assertEquals("tools/list", method(list));
        assertEquals("2026-07-28", list.getHeader("MCP-Protocol-Version"));
        assertEquals(2, server.getRequestCount());
        assertTrue(deleteRequests.isEmpty());
    }

    /**
     * Every rejection of {@code initialize} that is not credentials or a server error means "try
     * the next form": the kind of server is unknown, so no JSON-RPC code or HTTP status list can
     * decide it.
     */
    static Stream<Arguments> nonFatalInitializeRejections() {
        return Stream.of(
                Arguments.of(400, -32600),
                Arguments.of(400, -32000),
                Arguments.of(400, -32020),
                Arguments.of(200, -32600),
                Arguments.of(200, -32602));
    }

    @ParameterizedTest
    @MethodSource("nonFatalInitializeRejections")
    void fallsBackToTheStatelessFormForAnyNonFatalInitializeRejection(int httpStatus, int rpcCode)
            throws Exception {
        initializeHttpStatus = httpStatus;
        initializeRpcCode = rpcCode;
        statelessSupported = true;

        assertEquals(1, service.listTools(server.url("/mcp").toString(), Map.of()).size());

        assertEquals("initialize", method(server.takeRequest()));
        RecordedRequest list = server.takeRequest();
        assertEquals("tools/list", method(list));
        assertEquals("2026-07-28", list.getHeader("MCP-Protocol-Version"));
        assertTrue(deleteRequests.isEmpty());
    }

    @Test
    void reportsTheFailureWhenEveryRequestFormIsRejected() {
        handshakeSupported = false;

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () -> service.listTools(server.url("/mcp").toString(), Map.of()));
        assertTrue(error.getMessage().contains("Failed to list MCP tools"), error.getMessage());
        assertEquals(3, server.getRequestCount());
        assertTrue(deleteRequests.isEmpty());
    }

    @Test
    void reportsTheFailureWhenEveryRequestFormIsRejectedForACall() {
        handshakeSupported = false;

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () ->
                                service.callTool(
                                        server.url("/mcp").toString(), "echo", Map.of(), Map.of()));
        assertTrue(error.getMessage().contains("Failed to call MCP tool"), error.getMessage());
        assertEquals(3, server.getRequestCount());
        assertTrue(deleteRequests.isEmpty());
    }

    @Test
    void doesNotFallBackWhenInitializeIsRejectedForAuthentication() {
        initializeHttpStatus = 401;

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () -> service.listTools(server.url("/mcp").toString(), Map.of()));
        assertTrue(error.getMessage().contains("HTTP 401"), error.getMessage());
        assertEquals(1, server.getRequestCount());
        assertTrue(deleteRequests.isEmpty());
    }

    @Test
    void doesNotFallBackWhenInitializeIsRejectedForAuthorization() {
        initializeHttpStatus = 403;

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () ->
                                service.callTool(
                                        server.url("/mcp").toString(), "echo", Map.of(), Map.of()));
        assertTrue(error.getMessage().contains("HTTP 403"), error.getMessage());
        assertEquals(1, server.getRequestCount());
        assertTrue(deleteRequests.isEmpty());
    }

    @Test
    void doesNotFallBackWhenInitializeFailsOnTheServer() {
        initializeHttpStatus = 503;

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () -> service.listTools(server.url("/mcp").toString(), Map.of()));
        assertTrue(error.getMessage().contains("HTTP 503"), error.getMessage());
        assertEquals(1, server.getRequestCount());
        assertTrue(deleteRequests.isEmpty());
    }

    @Test
    void doesNotFallBackWhenTheServerCannotBeReached() throws Exception {
        MockWebServer unreachable = new MockWebServer();
        unreachable.start();
        String url = unreachable.url("/mcp").toString();
        unreachable.shutdown();

        RuntimeException error =
                assertThrows(RuntimeException.class, () -> service.listTools(url, Map.of()));
        assertTrue(error.getMessage().contains("Failed to list MCP tools"), error.getMessage());
    }

    @Test
    void fallsBackWhenTheInitializeResponseIsMalformed() throws Exception {
        initializeMalformed = true;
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
        assertTrue(deleteRequests.isEmpty());
    }

    @Test
    void fallsBackWhenInitializeAnswersAnInternalJsonRpcError() throws Exception {
        initializeRpcCode = -32603;
        initializeRpcMessage = "Internal error";
        bareSupported = true;

        assertTrue(
                service.callTool(server.url("/mcp").toString(), "echo", Map.of(), Map.of())
                        .get("content")
                        .toString()
                        .contains("ok"));

        assertEquals("initialize", method(server.takeRequest()));
        assertEquals("tools/call", method(server.takeRequest()));
        assertEquals("tools/call", method(server.takeRequest()));
        assertTrue(deleteRequests.isEmpty());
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
        // initialize, initialized notification, exactly one tools/call, then the session DELETE:
        // the failed call is not sent again in another form, because it may already have run.
        assertEquals(4, server.getRequestCount());
        server.takeRequest();
        server.takeRequest();
        assertEquals("tools/call", method(server.takeRequest()));
        assertSessionDeleted(SESSION_ID);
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
        assertTrue(deleteRequests.isEmpty());
    }

    @Test
    void deletesTheSessionAfterAFailedToolsList() {
        failToolsList = true;

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () -> service.listTools(server.url("/mcp").toString(), Map.of()));
        assertTrue(error.getMessage().contains("Failed to list MCP tools"), error.getMessage());
        assertSessionDeleted(SESSION_ID);
    }

    @Test
    void aFailingSessionDeleteDoesNotChangeTheOperationResult() throws Exception {
        deleteStatus = 500;

        assertEquals(1, service.listTools(server.url("/mcp").toString(), Map.of()).size());
        assertSessionDeleted(SESSION_ID);
    }

    @Test
    void aSlowSessionDeleteDoesNotHoldTheOperationOpen() throws Exception {
        deleteDelayMillis = 2_000;
        MCPService bounded =
                new MCPService(
                        new OkHttpClient(),
                        Duration.ofSeconds(30),
                        Duration.ofSeconds(30),
                        Duration.ofMillis(200));

        long start = System.nanoTime();
        assertEquals(1, bounded.listTools(server.url("/mcp").toString(), Map.of()).size());
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

        assertTrue(elapsedMillis < 2_000, "operation took " + elapsedMillis + " ms");
        assertSessionDeleted(SESSION_ID);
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
            RecordedRequest delete = strict.takeRequest();
            assertEquals("DELETE", delete.getMethod());
            assertEquals("session-2", delete.getHeader("Mcp-Session-Id"));
            assertEquals(PROTOCOL_VERSION, delete.getHeader("MCP-Protocol-Version"));
            assertEquals(7, strict.getRequestCount());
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
            assertSessionDeletedOn(first, "session-first");
            assertOperationSession(second, "session-second");
            assertSessionDeletedOn(second, "session-second");
            assertOperationSession(first, "session-first-again");
            assertSessionDeletedOn(first, "session-first-again");
        } finally {
            first.shutdown();
            second.shutdown();
        }
    }

    @Test
    void concurrentOperationsEachInitializeTheirOwnSession() throws Exception {
        distinctSessionIds = true;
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
        Set<String> deletedSessions = ConcurrentHashMap.newKeySet();
        for (int i = 0; i < operations * 4; i++) {
            RecordedRequest request = server.takeRequest(10, TimeUnit.SECONDS);
            assertNotNull(request);
            if ("DELETE".equals(request.getMethod())) {
                String sessionId = request.getHeader("Mcp-Session-Id");
                assertNotNull(sessionId);
                assertTrue(issuedSessions.contains(sessionId));
                assertEquals(PROTOCOL_VERSION, request.getHeader("MCP-Protocol-Version"));
                deletedSessions.add(sessionId);
                continue;
            }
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
        // Each operation deleted exactly its own session: no session is shared or leaked.
        assertEquals(operations, deletedSessions.size());
    }

    private void assertSessionDeleted(String sessionId) {
        assertEquals(1, deleteRequests.size());
        RecordedRequest delete = deleteRequests.get(0);
        assertEquals("DELETE", delete.getMethod());
        assertEquals(sessionId, delete.getHeader("Mcp-Session-Id"));
        assertEquals(PROTOCOL_VERSION, delete.getHeader("MCP-Protocol-Version"));
    }

    private static void assertSessionDeletedOn(MockWebServer server, String sessionId)
            throws Exception {
        RecordedRequest delete = server.takeRequest();
        assertEquals("DELETE", delete.getMethod());
        assertEquals(sessionId, delete.getHeader("Mcp-Session-Id"));
        assertEquals(PROTOCOL_VERSION, delete.getHeader("MCP-Protocol-Version"));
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
        server.enqueue(new MockResponse().setResponseCode(200));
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

    /**
     * The {@code MCP-Protocol-Version} header the client should send after {@code initialize}: the
     * negotiated value when it is a date on or after {@code 2025-06-18}, none otherwise. Mirrors
     * the rule the service applies; the tests choose the negotiated value.
     */
    private String expectedVersionHeader() {
        if (omitProtocolVersion || negotiatedVersion == null) {
            return null;
        }
        try {
            boolean sends =
                    !LocalDate.parse(
                                    negotiatedVersion,
                                    DateTimeFormatter.ISO_LOCAL_DATE.withResolverStyle(
                                            ResolverStyle.STRICT))
                            .isBefore(LocalDate.of(2025, 6, 18));
            return sends ? negotiatedVersion : null;
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private void assertSessionHeaders(RecordedRequest request) {
        assertEquals(expectedVersionHeader(), request.getHeader("MCP-Protocol-Version"));
        String sessionId = request.getHeader("Mcp-Session-Id");
        if (distinctSessionIds) {
            assertNotNull(sessionId);
            assertTrue(issuedSessions.contains(sessionId));
        } else {
            assertEquals(SESSION_ID, sessionId);
        }
    }

    private boolean isInitializedRequest(RecordedRequest request) {
        String sessionId = request.getHeader("Mcp-Session-Id");
        boolean sessionOk =
                distinctSessionIds
                        ? sessionId != null && issuedSessions.contains(sessionId)
                        : !includeSessionId || SESSION_ID.equals(sessionId);
        if (!sessionOk) {
            return false;
        }
        String expected = expectedVersionHeader();
        return expected == null
                ? request.getHeader("MCP-Protocol-Version") == null
                : expected.equals(request.getHeader("MCP-Protocol-Version"));
    }

    private boolean isStatelessRequest(RecordedRequest request) {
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

    private static String rpcError(int code, String message) {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":"
                + code
                + ",\"message\":\""
                + message
                + "\"}}";
    }

    private static MockResponse json(String body) {
        return new MockResponse().setHeader("Content-Type", "application/json").setBody(body);
    }
}
