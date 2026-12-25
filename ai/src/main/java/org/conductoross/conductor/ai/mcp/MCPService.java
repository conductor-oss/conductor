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

import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.conductoross.conductor.ai.http.ExternalDataLimits;
import org.conductoross.conductor.ai.http.RetryInterceptor;
import org.conductoross.conductor.config.AIIntegrationEnabledCondition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

import com.netflix.conductor.common.config.ObjectMapperProvider;

import io.modelcontextprotocol.spec.McpSchema;
import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Service for interacting with MCP (Model Context Protocol) servers.
 *
 * <p>Supports remote (HTTP/HTTPS) MCP servers.
 */
@Component
@Conditional(AIIntegrationEnabledCondition.class)
public class MCPService {

    private static final Logger log = LoggerFactory.getLogger(MCPService.class);
    private final ObjectMapper objectMapper = new ObjectMapperProvider().getObjectMapper();
    private final JsonTextParser jsonTextParser = new JsonTextParser(objectMapper);
    private final OkHttpClient httpClient;
    private final OkHttpClient taskGetClient;
    private final OkHttpClient taskCancelClient;
    private final OkHttpClient sessionDeleteClient;

    /** Upper bound on one {@code tasks/get} call, so a stalled server cannot hold a worker. */
    static final Duration TASK_GET_TIMEOUT = Duration.ofSeconds(30);

    /** Upper bound on one best-effort {@code tasks/cancel} call. */
    static final Duration TASK_CANCEL_TIMEOUT = Duration.ofSeconds(5);

    /** Upper bound on the best-effort session DELETE that ends a handshake session. */
    static final Duration SESSION_DELETE_TIMEOUT = Duration.ofSeconds(5);

    // Spring needs the marker: with a second constructor it cannot pick one on its own.
    @Autowired
    public MCPService(OkHttpClient conductorAiHttpClient) {
        this(conductorAiHttpClient, TASK_GET_TIMEOUT, TASK_CANCEL_TIMEOUT);
    }

    MCPService(
            OkHttpClient conductorAiHttpClient,
            Duration taskGetTimeout,
            Duration taskCancelTimeout) {
        this(conductorAiHttpClient, taskGetTimeout, taskCancelTimeout, SESSION_DELETE_TIMEOUT);
    }

    MCPService(
            OkHttpClient conductorAiHttpClient,
            Duration taskGetTimeout,
            Duration taskCancelTimeout,
            Duration sessionDeleteTimeout) {
        // Redirects are followed explicitly below so credentials can be withheld across origins.
        this.httpClient =
                conductorAiHttpClient
                        .newBuilder()
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .build();
        // tasks/get and tasks/cancel are short status requests: unlike tool calls, they get a hard
        // per-call bound instead of the shared client's long read timeout.
        this.taskGetClient = withoutRetries(httpClient).callTimeout(taskGetTimeout).build();
        this.taskCancelClient = withoutRetries(httpClient).callTimeout(taskCancelTimeout).build();
        // Session cleanup is best effort: it gets its own short bound and no retries, so a stalled
        // or failing DELETE can neither hold an operation open nor fail it.
        this.sessionDeleteClient =
                withoutRetries(httpClient).callTimeout(sessionDeleteTimeout).build();
    }

    /**
     * A builder from {@code client} without its {@link RetryInterceptor}. The polling logic in
     * {@code MCPTasksCall} owns retries for {@code tasks/get} (with its failure limit) and {@code
     * tasks/cancel} is best effort, so a second, hidden retry layer would only stretch their time
     * limits. {@code tools/call} keeps the interceptor, as the direct calls do.
     */
    private static OkHttpClient.Builder withoutRetries(OkHttpClient client) {
        OkHttpClient.Builder builder = client.newBuilder();
        builder.interceptors().removeIf(RetryInterceptor.class::isInstance);
        return builder;
    }

    /**
     * Lists all tools available from an MCP server.
     *
     * @param serverUrl MCP server URL (http:// or https://)
     * @param headers HTTP headers for the request
     * @return List of available tools
     */
    public List<McpSchema.Tool> listTools(String serverUrl, Map<String, String> headers) {
        return listToolsHttp(serverUrl, headers);
    }

    /**
     * Calls a tool on an MCP server.
     *
     * @param serverUrl MCP server URL (http:// or https://)
     * @param toolName Name of the tool to call
     * @param arguments Tool arguments
     * @param headers HTTP headers for the request
     * @return Tool call result as Map (preserves parsed JSON fields)
     */
    public Map<String, Object> callTool(
            String serverUrl,
            String toolName,
            Map<String, Object> arguments,
            Map<String, String> headers) {
        return callToolHttp(serverUrl, toolName, arguments, headers);
    }

    /** Upper bound on the {@code tools/list} pages read to find one tool. */
    static final int MAX_TOOLS_LIST_PAGES = 100;

    /**
     * The JSON-RPC id of every request. Each request is a single HTTP exchange that carries its own
     * response, so a fixed id is enough.
     */
    private static final int REQUEST_ID = 1;

    private static final String JSON_CONTENT_TYPE = "application/json";

    /** The content type of a response streamed as server-sent events. */
    private static final String SSE_CONTENT_TYPE = "text/event-stream";

    /**
     * Finds a tool's definition with {@code tools/list} in the MCP {@code 2026-07-28} form,
     * following {@code nextCursor} until the tool is found or the list ends. Used only for calls
     * that select {@code mcpOptions.protocolVersion}; {@link #listTools} is unchanged.
     *
     * <p>The definition is returned as raw JSON, so that schema extensions such as {@code
     * x-mcp-header} are kept.
     *
     * @return the tool definition, or empty if no page lists the tool
     * @throws MCPRequestException on an HTTP or JSON-RPC error
     */
    public Optional<JsonNode> listToolsPaged(
            String serverUrl, String toolName, Map<String, String> headers) {
        Set<String> seenCursors = new HashSet<>();
        String cursor = null;
        int pages = 0;
        do {
            if (++pages > MAX_TOOLS_LIST_PAGES) {
                throw new RuntimeException(
                        "MCP server "
                                + serverUrl
                                + " returned more than "
                                + MAX_TOOLS_LIST_PAGES
                                + " tools/list pages without listing tool '"
                                + toolName
                                + "'");
            }
            ObjectNode params = objectMapper.createObjectNode();
            if (cursor != null) {
                params.put(MCPFields.Tool.CURSOR, cursor);
            }
            JsonNode result =
                    sendProtocolRequest(
                            serverUrl,
                            MCPMethod.TOOLS_LIST,
                            null,
                            params,
                            headers,
                            Map.of(),
                            httpClient);
            ExternalDataLimits.validateStructure(objectMapper.convertValue(result, Object.class));

            JsonNode tools = result.get(MCPFields.Tool.TOOLS);
            if (tools == null || !tools.isArray()) {
                throw new RuntimeException(
                        "Invalid tools/list response from "
                                + serverUrl
                                + ": 'tools' field is missing or not an array");
            }
            for (JsonNode tool : tools) {
                if (toolName.equals(tool.path(MCPFields.Tool.NAME).asString(null))) {
                    return Optional.of(tool);
                }
            }

            JsonNode next = result.get(MCPFields.Tool.NEXT_CURSOR);
            cursor =
                    next != null && next.isString() && !next.asString().isEmpty()
                            ? next.asString()
                            : null;
            if (cursor != null && !seenCursors.add(cursor)) {
                throw new RuntimeException(
                        "MCP server " + serverUrl + " repeated tools/list cursor '" + cursor + "'");
            }
        } while (cursor != null);
        return Optional.empty();
    }

    /**
     * Sends a {@code tools/call} in the MCP {@code 2026-07-28} form, for a call that selects {@code
     * mcpOptions.protocolVersion}, with the Tasks extension declared. {@link #callTool} is
     * unchanged.
     *
     * @param paramHeaders the {@code Mcp-Param-*} headers for the tool's {@code x-mcp-header}
     *     parameters
     * @return an immediate result, or the remote task that the server created
     * @throws MCPRequestException on a non-2xx status or a JSON-RPC {@code error}
     * @throws TransportException when the request could not be sent or the response not read
     */
    public ToolCallOutcome callToolTasks(
            String serverUrl,
            String toolName,
            Map<String, Object> arguments,
            Map<String, String> headers,
            Map<String, String> paramHeaders) {
        ObjectNode params = objectMapper.createObjectNode();
        params.put(MCPFields.Tool.NAME, toolName);
        params.set(MCPFields.Tool.ARGUMENTS, objectMapper.valueToTree(arguments));
        JsonNode result =
                sendProtocolRequest(
                        serverUrl,
                        MCPMethod.TOOLS_CALL,
                        toolName,
                        params,
                        headers,
                        paramHeaders,
                        httpClient);
        if (MCPResultType.TASK.matches(resultType(result))) {
            ExternalDataLimits.validateStructure(objectMapper.convertValue(result, Object.class));
            return new ToolCallOutcome(
                    null, parseTask(result, null, MCPMethod.TOOLS_CALL, serverUrl, false));
        }
        return new ToolCallOutcome(toResultMap(result), null);
    }

    /**
     * Gets the status of a remote task with {@code tasks/get}. For a {@code completed} task, the
     * embedded tool result is returned as raw JSON; the caller maps it with {@link #mapTaskResult},
     * so that a result that cannot be mapped is not a failure of the request itself.
     *
     * @throws MCPRequestException on a non-2xx status or a JSON-RPC {@code error}
     * @throws TransportException when the request could not be sent or the response not read
     */
    public MCPTask getTask(String serverUrl, String taskId, Map<String, String> headers) {
        ObjectNode params = objectMapper.createObjectNode();
        params.put(MCPFields.Task.TASK_ID, taskId);
        JsonNode result =
                sendProtocolRequest(
                        serverUrl,
                        MCPMethod.TASKS_GET,
                        taskId,
                        params,
                        headers,
                        Map.of(),
                        taskGetClient);
        validateTaskStructure(result);
        return parseTask(result, taskId, MCPMethod.TASKS_GET, serverUrl, true);
    }

    /**
     * Asks the server to cancel a remote task with {@code tasks/cancel}. The server acknowledges
     * with an empty result; cancellation itself is cooperative.
     *
     * @throws MCPRequestException on a non-2xx status or a JSON-RPC {@code error}
     * @throws TransportException when the request could not be sent or the response not read
     */
    public void cancelTask(String serverUrl, String taskId, Map<String, String> headers) {
        ObjectNode params = objectMapper.createObjectNode();
        params.put(MCPFields.Task.TASK_ID, taskId);
        sendProtocolRequest(
                serverUrl,
                MCPMethod.TASKS_CANCEL,
                taskId,
                params,
                headers,
                Map.of(),
                taskCancelClient);
    }

    /**
     * The outcome of a {@code tools/call} in the {@code 2026-07-28} form: exactly one of {@code
     * result} (an immediate {@code CallToolResult}, mapped as on the synchronous path) and {@code
     * task} (a {@code CreateTaskResult}) is set.
     */
    public record ToolCallOutcome(Map<String, Object> result, MCPTask task) {
        public boolean isTask() {
            return task != null;
        }
    }

    /**
     * A remote task as reported by {@code CreateTaskResult} or {@code tasks/get}.
     *
     * @param pollIntervalMs the server's suggested poll interval, or {@code null} if it gave none
     * @param ttlMs how long the server keeps the task, from its creation, or {@code null} if it
     *     gave none
     * @param result for a {@code completed} {@code tasks/get} response, the raw tool result;
     *     otherwise {@code null}. It is mapped with {@link #mapTaskResult} by the caller, so that a
     *     result that cannot be mapped is not a failure of the {@code tasks/get} request itself
     * @param error for a {@code failed} task, the JSON-RPC {@code error} object; otherwise {@code
     *     null}
     */
    public record MCPTask(
            String taskId,
            String status,
            String statusMessage,
            Long pollIntervalMs,
            Long ttlMs,
            JsonNode result,
            JsonNode error) {}

    /**
     * A request in the MCP {@code 2026-07-28} form that failed with an I/O error while it was sent
     * or its response was read (for example, a refused connection or a timeout). The cause is the
     * original failure. Deterministic failures, such as the payload size limit or a refused
     * redirect, are not transport failures and keep their own exception.
     */
    public static class TransportException extends RuntimeException {
        TransportException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** The {@code resultType} of a result; an absent value means {@code complete}. */
    private static String resultType(JsonNode result) {
        JsonNode type = result.get(MCPResultType.FIELD);
        return type == null || type.isNull() ? MCPResultType.COMPLETE.value() : type.asString();
    }

    /**
     * Applies the {@code resultType} rules: an absent value or {@code complete} is a final result,
     * {@code task} is accepted only where a {@code CreateTaskResult} may be returned, and any other
     * value, including {@code input_required}, is invalid.
     */
    private static void checkResultType(JsonNode result, MCPMethod method, String serverUrl) {
        JsonNode typeNode = result.get(MCPResultType.FIELD);
        if (typeNode != null && !typeNode.isNull() && !typeNode.isString()) {
            throw new MCPCallException(
                    "MCP server "
                            + serverUrl
                            + " returned a non-text resultType to "
                            + method
                            + ": "
                            + typeNode);
        }
        String type = resultType(result);
        MCPResultType mcpResultType = MCPResultType.of(type);
        if (mcpResultType == MCPResultType.COMPLETE
                || (acceptsTaskResult(method) && mcpResultType == MCPResultType.TASK)) {
            return;
        }
        if (mcpResultType == MCPResultType.INPUT_REQUIRED) {
            throw new MCPCallException(
                    "MCP server "
                            + serverUrl
                            + " returned resultType 'input_required' to "
                            + method
                            + ": server input requests are not supported");
        }
        throw new MCPCallException(
                "MCP server "
                        + serverUrl
                        + " returned unsupported resultType '"
                        + type
                        + "' to "
                        + method);
    }

    /**
     * Maps the {@code result} of a completed task as the synchronous path maps a {@code
     * CallToolResult}. The node is modified in place: a {@code parsed} field is added to each text
     * content item that holds JSON.
     *
     * @throws RuntimeException if the result cannot be mapped, for example a non-string {@code
     *     text} content item
     */
    public Map<String, Object> mapTaskResult(JsonNode result) {
        return toResultMap(result);
    }

    /** Maps a {@code CallToolResult} as the synchronous path does: adds {@code parsed} fields. */
    private Map<String, Object> toResultMap(JsonNode result) {
        processResultJson(result);
        @SuppressWarnings("unchecked")
        Map<String, Object> map = objectMapper.convertValue(result, Map.class);
        ExternalDataLimits.validateStructure(map);
        return map;
    }

    /**
     * Checks the nesting depth of a {@code tasks/get} result. The embedded tool {@code result} is
     * checked on its own, from its own root, so that it gets the same depth limit as a tool result
     * returned at once.
     */
    private void validateTaskStructure(JsonNode result) {
        JsonNode toolResult = result.get(MCPFields.Task.RESULT);
        if (toolResult == null || !(result instanceof ObjectNode object)) {
            ExternalDataLimits.validateStructure(objectMapper.convertValue(result, Object.class));
            return;
        }
        ObjectNode fields = object.deepCopy();
        fields.remove(MCPFields.Task.RESULT);
        ExternalDataLimits.validateStructure(objectMapper.convertValue(fields, Object.class));
        ExternalDataLimits.validateStructure(objectMapper.convertValue(toolResult, Object.class));
    }

    /**
     * Reads a remote task from a {@code CreateTaskResult} or a {@code tasks/get} result.
     *
     * @param requestedTaskId the task ID that was asked for, used when the response has none; or
     *     {@code null} for a {@code CreateTaskResult}, which must name its task
     * @param readResult whether {@code result} may be read: {@code false} for a {@code
     *     CreateTaskResult}, which the Tasks extension defines without {@code result} for every
     *     status
     * @throws MCPCallException if the response has no usable {@code taskId} or {@code status}
     */
    private MCPTask parseTask(
            JsonNode node,
            String requestedTaskId,
            MCPMethod method,
            String url,
            boolean readResult) {
        JsonNode idNode = node.get(MCPFields.Task.TASK_ID);
        String taskId =
                idNode != null && idNode.isString() && !idNode.asString().isBlank()
                        ? idNode.asString()
                        : requestedTaskId;
        if (taskId == null) {
            throw new MCPCallException(
                    "Invalid " + method + " response from " + url + ": missing 'taskId'");
        }
        JsonNode statusNode = node.get(MCPFields.Task.STATUS);
        if (statusNode == null || !statusNode.isString()) {
            throw new MCPCallException(
                    "Invalid " + method + " response from " + url + ": missing 'status'");
        }
        JsonNode messageNode = node.get(MCPFields.Task.STATUS_MESSAGE);
        Long pollIntervalMs = wholeMillis(node.get(MCPFields.Task.POLL_INTERVAL_MS));
        Long ttlMs = wholeMillis(node.get(MCPFields.Task.TTL_MS));
        // The Tasks extension defines result only on a completed tasks/get response
        // (CompletedTask in the DetailedTask union); CreateTaskResult has none, even when its
        // seed status is completed. Anywhere else it is an extra field and is ignored, so a
        // stray result can never fail a call.
        JsonNode resultNode =
                readResult && MCPTaskStatus.COMPLETED.matches(statusNode.asString())
                        ? node.get(MCPFields.Task.RESULT)
                        : null;
        JsonNode result = resultNode != null && resultNode.isObject() ? resultNode : null;
        JsonNode errorNode = node.get(MCPFields.Task.ERROR);
        return new MCPTask(
                taskId,
                statusNode.asString(),
                messageNode != null && messageNode.isString() ? messageNode.asString() : null,
                pollIntervalMs,
                ttlMs,
                result,
                errorNode != null && errorNode.isObject() ? errorNode : null);
    }

    /**
     * Reads a duration in milliseconds that the server gives as a hint ({@code pollIntervalMs},
     * {@code ttlMs}). A value that is not a whole number that fits a long (1e30, 1500.5, a larger
     * integer) is ignored, as an absent one is. 5000.0 is used as 5000.
     */
    private static Long wholeMillis(JsonNode node) {
        return node != null && node.isNumber() && node.canConvertToLong() ? node.asLong() : null;
    }

    /**
     * Starts a JSON-RPC POST to an MCP server: the request envelope as the body, and {@code
     * Content-Type: application/json}. Shared by both request forms; the caller adds the other
     * headers.
     *
     * @param params the request {@code params}, or {@code null} to send none
     */
    private Request.Builder jsonRpcPost(String serverUrl, MCPMethod method, ObjectNode params) {
        ObjectNode request = objectMapper.createObjectNode();
        request.put(MCPFields.JsonRpc.JSONRPC, MCPJsonRpc.VERSION);
        request.put(MCPFields.JsonRpc.METHOD, method.value());
        request.put(MCPFields.JsonRpc.ID, REQUEST_ID);
        if (params != null) {
            request.set(MCPFields.JsonRpc.PARAMS, params);
        }
        return new Request.Builder()
                .url(serverUrl)
                .post(
                        RequestBody.create(
                                objectMapper.writeValueAsString(request),
                                MediaType.get(JSON_CONTENT_TYPE)))
                .header("Content-Type", JSON_CONTENT_TYPE);
    }

    /**
     * Whether a request declares the Tasks extension in {@code _meta}: every request except the
     * schema-lookup {@code tools/list}, which declares no capability. An exhaustive switch, so that
     * a new method needs a decision here.
     */
    private static boolean declaresTasks(MCPMethod method) {
        return switch (method) {
            case TOOLS_LIST -> false;
            case TOOLS_CALL, TASKS_GET, TASKS_CANCEL -> true;
            case SERVER_DISCOVER, TASKS_UPDATE, INITIALIZE, PING, UNKNOWN ->
                    throw notSentByTheClient(method);
        };
    }

    /**
     * Whether a response may be a {@code CreateTaskResult} ({@code resultType: "task"}): only for
     * {@code tools/call}. An exhaustive switch, so that a new method needs a decision here.
     */
    private static boolean acceptsTaskResult(MCPMethod method) {
        return switch (method) {
            case TOOLS_CALL -> true;
            case TOOLS_LIST, TASKS_GET, TASKS_CANCEL -> false;
            case SERVER_DISCOVER, TASKS_UPDATE, INITIALIZE, PING, UNKNOWN ->
                    throw notSentByTheClient(method);
        };
    }

    private static IllegalArgumentException notSentByTheClient(MCPMethod method) {
        return new IllegalArgumentException(
                "The MCP client does not send " + method.name() + " (" + method + ")");
    }

    /**
     * Sends one JSON-RPC request in the MCP {@code 2026-07-28} form and returns its {@code result}.
     * User headers are added first, then the protocol headers and {@code paramHeaders}, which
     * replace user headers with the same name.
     *
     * @param mcpName the {@code Mcp-Name} header value, or {@code null} to omit it
     * @param paramHeaders the {@code Mcp-Param-*} headers built from the tool's schema; empty for
     *     every method except {@code tools/call}
     * @throws MCPRequestException on a non-2xx status or a JSON-RPC {@code error}
     * @throws TransportException when the request could not be sent or the response not read
     */
    private JsonNode sendProtocolRequest(
            String serverUrl,
            MCPMethod method,
            String mcpName,
            ObjectNode params,
            Map<String, String> userHeaders,
            Map<String, String> paramHeaders,
            OkHttpClient client) {
        return sendProtocolRequest(
                serverUrl,
                method,
                mcpName,
                params,
                userHeaders,
                paramHeaders,
                client,
                declaresTasks(method));
    }

    private JsonNode sendProtocolRequest(
            String serverUrl,
            MCPMethod method,
            String mcpName,
            ObjectNode params,
            Map<String, String> userHeaders,
            Map<String, String> paramHeaders,
            OkHttpClient client,
            boolean declareTasks) {
        ResponsePayload response;
        try {
            params.set(MCPFields.Session.META, MCPProtocolHeaders.meta(objectMapper, declareTasks));
            Request.Builder requestBuilder = jsonRpcPost(serverUrl, method, params);
            addHeaders(requestBuilder, withoutProtocolHeaders(withoutReservedHeaders(userHeaders)));
            MCPProtocolHeaders.apply(requestBuilder, method, mcpName);
            paramHeaders.forEach(requestBuilder::header);

            response = execute(requestBuilder.build(), client);
        } catch (RuntimeException e) {
            // Deterministic failures (invalid request, payload limit, refused or broken redirect)
            // keep their own type and message; they are not transport failures and must not be
            // retried as if they were.
            throw e;
        } catch (Exception e) {
            // I/O failures from OkHttp: refused connection, timeout, dropped connection.
            throw new TransportException(
                    "MCP " + method + " to " + serverUrl + " failed: " + e.getMessage(), e);
        }

        if (!MCPRequestException.isSuccessStatus(response.statusCode)) {
            throw recorded(
                    MCPRequestException.fromHttpError(
                            method, response.statusCode, response.body, objectMapper));
        }

        JsonNode responseJson =
                response.contentType != null && response.contentType.contains(SSE_CONTENT_TYPE)
                        ? parseSseResponse(response.body)
                        : objectMapper.readTree(response.body);
        if (responseJson.hasNonNull(MCPFields.JsonRpc.ERROR)) {
            throw recorded(
                    MCPRequestException.fromRpcError(
                            method,
                            response.statusCode,
                            responseJson.get(MCPFields.JsonRpc.ERROR)));
        }
        if (!responseJson.has(MCPFields.JsonRpc.RESULT)) {
            throw new RuntimeException(
                    "Invalid JSON-RPC response to MCP "
                            + method
                            + " from "
                            + serverUrl
                            + ": missing 'result' field");
        }
        JsonNode result = responseJson.get(MCPFields.JsonRpc.RESULT);
        if (!result.isObject()) {
            throw new RuntimeException(
                    "Invalid JSON-RPC response to MCP "
                            + method
                            + " from "
                            + serverUrl
                            + ": 'result' is not an object");
        }
        checkResultType(result, method, serverUrl);
        return result;
    }

    private static MCPRequestException recorded(MCPRequestException error) {
        MCPClientMetrics.rpcError(error);
        return error;
    }

    /**
     * Lists tools from an HTTP/HTTPS MCP server. The {@code initialize} handshake is tried first.
     * Only a failure of that handshake itself may fall back to the stateless form (and then to the
     * bare request): once initialization has succeeded, an error from {@code tools/list} is
     * reported as it is, never retried in another form, because the server may already have acted
     * on it.
     */
    private List<McpSchema.Tool> listToolsHttp(String serverUrl, Map<String, String> headers) {
        // The reference lets sendAfterHandshake publish a re-initialized session, so that the
        // DELETE in finally always targets the session the operation last used.
        AtomicReference<HandshakeResult> session = new AtomicReference<>();
        try {
            session.set(performHandshake(serverUrl, headers));
        } catch (InitializationUnsupportedException e) {
            return listToolsModernOrBare(serverUrl, headers);
        } catch (MCPRequestException e) {
            if (isFatalInitializationFailure(e)) {
                throw listFailure(serverUrl, e);
            }
            return listToolsModernOrBare(serverUrl, headers);
        } catch (TransportException e) {
            throw listFailure(serverUrl, e);
        } catch (RuntimeException e) {
            // An answer the client cannot read says nothing about the kind of server either, so
            // the next request form is tried before the failure is reported.
            return listToolsModernOrBare(serverUrl, headers);
        }
        try {
            return listToolsInitialized(serverUrl, headers, session);
        } catch (MCPRequestException e) {
            throw listFailure(serverUrl, e);
        } catch (TransportException e) {
            throw listFailure(serverUrl, e);
        } catch (RuntimeException e) {
            throw listFailure(serverUrl, e);
        } finally {
            deleteSession(serverUrl, headers, session.get());
        }
    }

    /** Lists tools in the stateless form, or with a bare request if that form is rejected. */
    private List<McpSchema.Tool> listToolsModernOrBare(
            String serverUrl, Map<String, String> headers) {
        try {
            return listToolsModern(serverUrl, headers);
        } catch (MCPRequestException modernError) {
            if (!modernError.isOlderServerRejection()) {
                throw listFailure(serverUrl, modernError);
            }
            // Some pre-Streamable-HTTP servers accept only the original bare JSON-RPC request.
            return listToolsDirectHttp(serverUrl, headers);
        } catch (TransportException e) {
            throw listFailure(serverUrl, e);
        } catch (RuntimeException e) {
            throw listFailure(serverUrl, e);
        }
    }

    /**
     * The failure a direct {@code tools/list} produced for an HTTP or JSON-RPC error, kept so a
     * task fails with the same reason whatever form the request took.
     */
    private static RuntimeException listFailure(String serverUrl, MCPRequestException error) {
        String detail = error.synchronousDetail();
        if (MCPRequestException.isSuccessStatus(error.getHttpStatus())) {
            detail = "JSON-RPC error: " + detail;
        }
        return new RuntimeException(
                "Failed to list MCP tools from " + serverUrl + ": " + detail,
                new RuntimeException(detail));
    }

    private static RuntimeException listFailure(String serverUrl, TransportException error) {
        Throwable cause = error.getCause();
        String detail = cause != null ? cause.getMessage() : error.getMessage();
        return new RuntimeException(
                "Failed to list MCP tools from " + serverUrl + ": " + detail, cause);
    }

    /**
     * Wraps any other failure of a handshake {@code tools/list} as the direct request did, so the
     * reason a task fails with does not depend on the form the request took.
     */
    private static RuntimeException listFailure(String serverUrl, RuntimeException error) {
        return new RuntimeException(
                "Failed to list MCP tools from " + serverUrl + ": " + error.getMessage(), error);
    }

    /** Lists tools with one operation-scoped MCP session from the handshake. */
    private List<McpSchema.Tool> listToolsInitialized(
            String serverUrl,
            Map<String, String> headers,
            AtomicReference<HandshakeResult> session) {
        JsonNode result =
                sendAfterHandshake(serverUrl, MCPMethod.TOOLS_LIST, null, headers, session);
        return toTools(result);
    }

    /** The tools of a {@code tools/list} result, checked against the external-data limits. */
    private List<McpSchema.Tool> toTools(JsonNode result) {
        JsonNode toolsNode = result.get(MCPFields.Tool.TOOLS);
        if (toolsNode == null || !toolsNode.isArray()) {
            throw new RuntimeException(
                    "Invalid response: 'tools' field is missing or not an array");
        }
        ExternalDataLimits.validateStructure(objectMapper.convertValue(result, Object.class));
        return objectMapper.convertValue(
                toolsNode,
                objectMapper
                        .getTypeFactory()
                        .constructCollectionType(List.class, McpSchema.Tool.class));
    }

    /** Lists every page in the stateless MCP protocol form. */
    private List<McpSchema.Tool> listToolsModern(String serverUrl, Map<String, String> headers) {
        List<McpSchema.Tool> tools = new ArrayList<>();
        Set<String> seenCursors = new HashSet<>();
        String cursor = null;
        int pages = 0;
        do {
            if (++pages > MAX_TOOLS_LIST_PAGES) {
                throw new RuntimeException(
                        "MCP server "
                                + serverUrl
                                + " returned more than "
                                + MAX_TOOLS_LIST_PAGES
                                + " tools/list pages");
            }
            ObjectNode params = objectMapper.createObjectNode();
            if (cursor != null) {
                params.put(MCPFields.Tool.CURSOR, cursor);
            }
            JsonNode result =
                    sendProtocolRequest(
                            serverUrl,
                            MCPMethod.TOOLS_LIST,
                            null,
                            params,
                            headers,
                            Map.of(),
                            httpClient,
                            false);
            tools.addAll(toTools(result));
            JsonNode next = result.get(MCPFields.Tool.NEXT_CURSOR);
            cursor =
                    next != null && next.isString() && !next.asString().isEmpty()
                            ? next.asString()
                            : null;
            if (cursor != null && !seenCursors.add(cursor)) {
                throw new RuntimeException(
                        "MCP server " + serverUrl + " repeated tools/list cursor '" + cursor + "'");
            }
        } while (cursor != null);
        return tools;
    }

    /**
     * Lists tools using direct JSON-RPC HTTP call (fallback for servers that don't support SDK).
     */
    private List<McpSchema.Tool> listToolsDirectHttp(
            String serverUrl, Map<String, String> headers) {
        try {
            log.debug("Making direct JSON-RPC call to list tools from: {}", serverUrl);

            Request.Builder requestBuilder =
                    jsonRpcPost(serverUrl, MCPMethod.TOOLS_LIST, null)
                            .header("Accept", MCPProtocolHeaders.ACCEPT);

            // Add custom headers
            addHeaders(requestBuilder, headers);

            ResponsePayload response = execute(requestBuilder.build());
            // Check response status
            if (!MCPRequestException.isSuccessStatus(response.statusCode)) {
                throw new RuntimeException(
                        String.format(
                                "HTTP %d error from MCP server: %s",
                                response.statusCode, response.body));
            }

            // Get response body and content type
            String responseBody = response.body;
            String contentType = response.contentType;

            // Parse response based on content type
            JsonNode responseJson;
            if (contentType != null && contentType.contains(SSE_CONTENT_TYPE)) {
                // Parse SSE format
                responseJson = parseSseResponse(responseBody);
            } else {
                // Parse as JSON directly
                responseJson = objectMapper.readTree(responseBody);
            }

            if (responseJson.has(MCPFields.JsonRpc.ERROR)) {
                throw new RuntimeException(
                        "JSON-RPC error: " + responseJson.get(MCPFields.JsonRpc.ERROR).toString());
            }

            if (!responseJson.has(MCPFields.JsonRpc.RESULT)) {
                throw new RuntimeException("Invalid JSON-RPC response: missing 'result' field");
            }

            JsonNode result = responseJson.get(MCPFields.JsonRpc.RESULT);
            JsonNode toolsNode = result.get(MCPFields.Tool.TOOLS);

            if (toolsNode == null || !toolsNode.isArray()) {
                throw new RuntimeException(
                        "Invalid response: 'tools' field is missing or not an array");
            }
            ExternalDataLimits.validateStructure(objectMapper.convertValue(result, Object.class));

            // Convert to McpSchema.Tool list
            // Use Jackson to deserialize tools directly (same pattern as stdio implementation)
            List<McpSchema.Tool> tools =
                    objectMapper.convertValue(
                            toolsNode,
                            objectMapper
                                    .getTypeFactory()
                                    .constructCollectionType(List.class, McpSchema.Tool.class));

            log.debug(
                    "Successfully listed {} tools via direct JSON-RPC from {}",
                    tools.size(),
                    serverUrl);
            return tools;

        } catch (Exception e) {
            log.error(
                    "Failed to list tools via direct JSON-RPC from {}: {}",
                    serverUrl,
                    e.getMessage());
            throw new RuntimeException(
                    "Failed to list MCP tools from " + serverUrl + ": " + e.getMessage(), e);
        }
    }

    /**
     * Calls a tool on an HTTP/HTTPS MCP server. As for {@link #listToolsHttp}, only a failure of
     * the handshake itself may fall back: a {@code tools/call} error after a successful
     * initialization is never retried in another form, because the tool may already have run.
     */
    private Map<String, Object> callToolHttp(
            String serverUrl,
            String toolName,
            Map<String, Object> arguments,
            Map<String, String> headers) {

        AtomicReference<HandshakeResult> session = new AtomicReference<>();
        try {
            session.set(performHandshake(serverUrl, headers));
        } catch (InitializationUnsupportedException e) {
            return callToolModernOrBare(serverUrl, toolName, arguments, headers);
        } catch (MCPRequestException e) {
            if (isFatalInitializationFailure(e)) {
                throw callFailure(serverUrl, toolName, e);
            }
            return callToolModernOrBare(serverUrl, toolName, arguments, headers);
        } catch (TransportException e) {
            throw callFailure(serverUrl, toolName, e);
        } catch (RuntimeException e) {
            return callToolModernOrBare(serverUrl, toolName, arguments, headers);
        }
        try {
            return callToolInitialized(serverUrl, toolName, arguments, headers, session);
        } catch (MCPRequestException e) {
            throw callFailure(serverUrl, toolName, e);
        } catch (TransportException e) {
            throw callFailure(serverUrl, toolName, e);
        } catch (RuntimeException e) {
            throw callFailure(serverUrl, toolName, e);
        } finally {
            deleteSession(serverUrl, headers, session.get());
        }
    }

    /**
     * The failure a direct {@code tools/call} produced for an HTTP or JSON-RPC error, kept so a
     * task fails with the same reason whatever form the request took.
     */
    private static RuntimeException callFailure(
            String serverUrl, String toolName, MCPRequestException error) {
        String detail = error.synchronousDetail();
        return new RuntimeException(
                "Failed to call MCP tool '" + toolName + "' on " + serverUrl + ": " + detail,
                new RuntimeException(detail));
    }

    private static RuntimeException callFailure(
            String serverUrl, String toolName, TransportException error) {
        Throwable cause = error.getCause();
        String detail = cause != null ? cause.getMessage() : error.getMessage();
        return new RuntimeException(
                "Failed to call MCP tool '" + toolName + "' on " + serverUrl + ": " + detail,
                cause);
    }

    /**
     * Wraps any other failure of a handshake {@code tools/call} as the direct request did, so the
     * reason a task fails with does not depend on the form the request took.
     */
    private static RuntimeException callFailure(
            String serverUrl, String toolName, RuntimeException error) {
        return new RuntimeException(
                "Failed to call MCP tool '"
                        + toolName
                        + "' on "
                        + serverUrl
                        + ": "
                        + error.getMessage(),
                error);
    }

    /**
     * Calls a tool in the stateless form, or with a bare request if that form is rejected before
     * the tool is invoked.
     */
    private Map<String, Object> callToolModernOrBare(
            String serverUrl,
            String toolName,
            Map<String, Object> arguments,
            Map<String, String> headers) {
        try {
            return callToolModern(serverUrl, toolName, arguments, headers);
        } catch (MCPRequestException modernError) {
            if (!modernError.isOlderServerRejection()) {
                throw callFailure(serverUrl, toolName, modernError);
            }
            // Do not retry tool calls after arbitrary failures. This fallback is limited to
            // HTTP statuses that reject the request form before the tool is invoked.
            return callToolDirectHttp(serverUrl, toolName, arguments, headers);
        } catch (TransportException e) {
            throw callFailure(serverUrl, toolName, e);
        } catch (RuntimeException e) {
            throw callFailure(serverUrl, toolName, e);
        }
    }

    private Map<String, Object> callToolInitialized(
            String serverUrl,
            String toolName,
            Map<String, Object> arguments,
            Map<String, String> headers,
            AtomicReference<HandshakeResult> session) {
        ObjectNode params = objectMapper.createObjectNode();
        params.put(MCPFields.Tool.NAME, toolName);
        params.set(MCPFields.Tool.ARGUMENTS, objectMapper.valueToTree(arguments));
        JsonNode result =
                sendAfterHandshake(serverUrl, MCPMethod.TOOLS_CALL, params, headers, session);
        processResultJson(result);
        @SuppressWarnings("unchecked")
        Map<String, Object> mapped = objectMapper.convertValue(result, Map.class);
        ExternalDataLimits.validateStructure(mapped);
        return mapped;
    }

    private Map<String, Object> callToolModern(
            String serverUrl,
            String toolName,
            Map<String, Object> arguments,
            Map<String, String> headers) {
        ObjectNode params = objectMapper.createObjectNode();
        params.put(MCPFields.Tool.NAME, toolName);
        params.set(MCPFields.Tool.ARGUMENTS, objectMapper.valueToTree(arguments));
        JsonNode result =
                sendProtocolRequest(
                        serverUrl,
                        MCPMethod.TOOLS_CALL,
                        toolName,
                        params,
                        headers,
                        Map.of(),
                        httpClient,
                        false);
        processResultJson(result);
        @SuppressWarnings("unchecked")
        Map<String, Object> mapped = objectMapper.convertValue(result, Map.class);
        ExternalDataLimits.validateStructure(mapped);
        return mapped;
    }

    /**
     * Performs the {@code initialize} handshake and returns the negotiated session. Whatever
     * protocol version the server answers is accepted: a value this client does not name is kept as
     * sent, and the {@code MCP-Protocol-Version} header decision is made from its date, not from a
     * list. Only a stateless version ({@code 2026-07-28}) moves the caller to the stateless form,
     * because that version has no handshake and a different request shape.
     */
    private HandshakeResult performHandshake(String serverUrl, Map<String, String> headers) {
        ObjectNode params = objectMapper.createObjectNode();
        params.put(
                MCPFields.Session.PROTOCOL_VERSION,
                MCPProtocolVersion.latestWithHandshake().value());
        params.putObject(MCPFields.Session.CAPABILITIES);
        ObjectNode clientInfo = params.putObject("clientInfo");
        clientInfo.put(MCPFields.Implementation.NAME, MCPProtocolHeaders.IMPLEMENTATION_NAME);
        clientInfo.put(MCPFields.Implementation.VERSION, MCPProtocolHeaders.IMPLEMENTATION_VERSION);

        ResponsePayload response =
                executeRpc(serverUrl, MCPMethod.INITIALIZE, params, headers, null, null);
        JsonNode result = parseRpcResult(response, MCPMethod.INITIALIZE, serverUrl);
        JsonNode versionNode = result.get(MCPFields.Session.PROTOCOL_VERSION);
        String versionValue =
                versionNode != null && versionNode.isString() ? versionNode.asString() : null;
        if (versionValue != null && MCPProtocolVersion.stateless(versionValue).isPresent()) {
            // The server answered `initialize` with a stateless version this client also speaks,
            // in its other form. No tool request has been sent yet, so the caller uses that form.
            throw new InitializationUnsupportedException(
                    "MCP server "
                            + serverUrl
                            + " negotiated the stateless protocolVersion '"
                            + versionValue
                            + "'");
        }

        String sessionId =
                response.sessionId == null || response.sessionId.isBlank()
                        ? null
                        : response.sessionId;
        HandshakeResult session = new HandshakeResult(versionValue, sessionId);
        ResponsePayload notification =
                executeRpc(
                        serverUrl,
                        MCPMethod.UNKNOWN,
                        null,
                        headers,
                        session,
                        "notifications/initialized");
        if (!MCPRequestException.isSuccessStatus(notification.statusCode)) {
            throw MCPRequestException.fromHttpError(
                    MCPMethod.INITIALIZE, notification.statusCode, notification.body, objectMapper);
        }
        return session;
    }

    /**
     * Sends one request of an initialized session. If the server answers 404 to a request that
     * carried a session ID, it has terminated that session and has not processed the request, so a
     * new session is initialized once and the request is sent again on it. Every other error is
     * reported as it is; the request is sent at most twice, and a re-initialized session is
     * published so the caller's cleanup targets it.
     */
    private JsonNode sendAfterHandshake(
            String serverUrl,
            MCPMethod method,
            ObjectNode params,
            Map<String, String> headers,
            AtomicReference<HandshakeResult> session) {
        HandshakeResult current = session.get();
        for (int attempt = 0; ; attempt++) {
            try {
                return parseRpcResult(
                        executeRpc(serverUrl, method, params, headers, current, null),
                        method,
                        serverUrl);
            } catch (MCPRequestException e) {
                if (attempt > 0 || current.sessionId() == null || e.getHttpStatus() != 404) {
                    throw e;
                }
                current = performHandshake(serverUrl, headers);
                session.set(current);
            }
        }
    }

    /**
     * Sends the best-effort session DELETE the specification asks for when a client no longer needs
     * a session. It runs after the operation, whatever its outcome, and can never change that
     * outcome: every failure, including a timeout, is logged and swallowed. Nothing is sent when
     * the server issued no session ID.
     */
    private void deleteSession(
            String serverUrl, Map<String, String> headers, HandshakeResult session) {
        if (session == null || session.sessionId() == null) {
            return;
        }
        try {
            Request.Builder builder =
                    new Request.Builder()
                            .url(serverUrl)
                            .method("DELETE", null)
                            .header("Accept", MCPProtocolHeaders.ACCEPT);
            addHeaders(builder, withoutProtocolHeaders(headers));
            builder.header("Mcp-Session-Id", session.sessionId());
            String versionHeader = versionHeaderValue(session.protocolVersion());
            if (versionHeader != null) {
                builder.header(MCPProtocolHeaders.HEADER_PROTOCOL_VERSION, versionHeader);
            }
            execute(builder.build(), sessionDeleteClient);
        } catch (Exception e) {
            log.debug(
                    "Best-effort MCP session cleanup failed for {}: {}", serverUrl, e.getMessage());
        }
    }

    private ResponsePayload executeRpc(
            String serverUrl,
            MCPMethod method,
            ObjectNode params,
            Map<String, String> headers,
            HandshakeResult session,
            String notificationMethod) {
        ObjectNode request = objectMapper.createObjectNode();
        request.put(MCPFields.JsonRpc.JSONRPC, MCPJsonRpc.VERSION);
        if (notificationMethod == null) {
            request.put(MCPFields.JsonRpc.ID, REQUEST_ID);
            request.put(MCPFields.JsonRpc.METHOD, method.value());
        } else {
            request.put(MCPFields.JsonRpc.METHOD, notificationMethod);
        }
        if (params != null) {
            request.set(MCPFields.JsonRpc.PARAMS, params);
        }
        Request.Builder builder =
                new Request.Builder()
                        .url(serverUrl)
                        .post(
                                RequestBody.create(
                                        objectMapper.writeValueAsString(request),
                                        MediaType.get(JSON_CONTENT_TYPE)))
                        .header("Content-Type", JSON_CONTENT_TYPE)
                        .header("Accept", MCPProtocolHeaders.ACCEPT);
        addHeaders(builder, withoutProtocolHeaders(headers));
        if (session != null) {
            String versionHeader = versionHeaderValue(session.protocolVersion());
            if (versionHeader != null) {
                builder.header(MCPProtocolHeaders.HEADER_PROTOCOL_VERSION, versionHeader);
            }
            if (session.sessionId() != null) {
                builder.header("Mcp-Session-Id", session.sessionId());
            }
        }
        try {
            return execute(builder.build());
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new TransportException(
                    "MCP "
                            + (notificationMethod == null ? method.value() : notificationMethod)
                            + " to "
                            + serverUrl
                            + " failed: "
                            + e.getMessage(),
                    e);
        }
    }

    private JsonNode parseRpcResult(ResponsePayload response, MCPMethod method, String serverUrl) {
        if (!MCPRequestException.isSuccessStatus(response.statusCode)) {
            throw MCPRequestException.fromHttpError(
                    method, response.statusCode, response.body, objectMapper);
        }
        JsonNode rpc =
                response.contentType != null && response.contentType.contains(SSE_CONTENT_TYPE)
                        ? parseSseResponse(response.body)
                        : objectMapper.readTree(response.body);
        if (rpc == null || !rpc.isObject()) {
            throw new RuntimeException(
                    "Invalid JSON-RPC response to MCP "
                            + method
                            + " from "
                            + serverUrl
                            + ": response is not a JSON object");
        }
        if (rpc.hasNonNull(MCPFields.JsonRpc.ERROR)) {
            throw MCPRequestException.fromRpcError(
                    method, response.statusCode, rpc.get(MCPFields.JsonRpc.ERROR));
        }
        JsonNode result = rpc.get(MCPFields.JsonRpc.RESULT);
        if (result == null || !result.isObject()) {
            throw new RuntimeException(
                    "Invalid JSON-RPC response to MCP "
                            + method
                            + " from "
                            + serverUrl
                            + ": missing or invalid 'result' field");
        }
        ExternalDataLimits.validateStructure(objectMapper.convertValue(result, Object.class));
        return result;
    }

    /**
     * The MCP version date from which the specification requires the {@code MCP-Protocol-Version}
     * header on requests after {@code initialize}: {@code 2025-06-18}. Versions are dates, so the
     * negotiated value is compared as one rather than looked up in a list; a newer date, including
     * one this client does not name, gets the header.
     */
    private static final LocalDate VERSION_HEADER_SINCE = LocalDate.of(2025, 6, 18);

    /** Strict {@code yyyy-MM-dd} parsing; anything else is not a readable protocol date. */
    private static final DateTimeFormatter PROTOCOL_DATE =
            DateTimeFormatter.ISO_LOCAL_DATE.withResolverStyle(ResolverStyle.STRICT);

    /**
     * The {@code MCP-Protocol-Version} header value for a negotiated version, or {@code null} to
     * send no header: for {@code 2025-06-18} and later, the negotiated value itself; for an earlier
     * version, a missing one or one that is not a readable date, no header — no protocol semantics
     * are invented for a value that cannot be parsed.
     */
    private static String versionHeaderValue(String negotiatedVersion) {
        if (negotiatedVersion == null) {
            return null;
        }
        try {
            return !LocalDate.parse(negotiatedVersion, PROTOCOL_DATE).isBefore(VERSION_HEADER_SINCE)
                    ? negotiatedVersion
                    : null;
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /**
     * Whether an {@code initialize} failure says nothing about the kind of server, so that no other
     * request form can help: rejected credentials ({@code 401}, {@code 403}) or a server error
     * ({@code 5xx}). Every other outcome — request rejections, JSON-RPC errors at any status, and
     * answers the client cannot read — means "try the next form". Callers apply this only to
     * failures of the initialize phase itself, before any tool request is sent.
     */
    private static boolean isFatalInitializationFailure(MCPRequestException error) {
        int status = error.getHttpStatus();
        return status == HttpURLConnection.HTTP_UNAUTHORIZED
                || status == HttpURLConnection.HTTP_FORBIDDEN
                || (status >= HttpURLConnection.HTTP_INTERNAL_ERROR && status < 600);
    }

    /** Removes caller-supplied values for headers owned by the protocol implementation. */
    private static Map<String, String> withoutProtocolHeaders(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return headers;
        }
        Map<String, String> kept = new LinkedHashMap<>();
        headers.forEach(
                (name, value) -> {
                    if (name == null
                            || (!name.equalsIgnoreCase(MCPProtocolHeaders.HEADER_PROTOCOL_VERSION)
                                    && !name.equalsIgnoreCase("Mcp-Session-Id"))) {
                        kept.put(name, value);
                    }
                });
        return kept;
    }

    /**
     * The outcome of a successful {@code initialize}: the protocol version the server negotiated,
     * kept as sent (it may be a value this client does not name, or absent), and the session ID it
     * issued, or {@code null} when it issued none.
     */
    private record HandshakeResult(String protocolVersion, String sessionId) {}

    /**
     * The server answered {@code initialize} with a stateless protocol version. Internal signal for
     * the caller to use the stateless form instead; thrown before any tool request is sent.
     */
    private static final class InitializationUnsupportedException extends RuntimeException {
        InitializationUnsupportedException(String message) {
            super(message);
        }
    }

    /**
     * Calls a tool using direct JSON-RPC HTTP call (fallback for servers that don't support SDK).
     */
    private Map<String, Object> callToolDirectHttp(
            String serverUrl,
            String toolName,
            Map<String, Object> arguments,
            Map<String, String> headers) {
        try {
            log.debug("Making direct JSON-RPC call to tool '{}' on: {}", toolName, serverUrl);

            ObjectNode params = objectMapper.createObjectNode();
            params.put(MCPFields.Tool.NAME, toolName);
            params.set(MCPFields.Tool.ARGUMENTS, objectMapper.valueToTree(arguments));

            Request.Builder requestBuilder =
                    jsonRpcPost(serverUrl, MCPMethod.TOOLS_CALL, params)
                            .header("Accept", MCPProtocolHeaders.ACCEPT);

            // Add custom headers
            addHeaders(requestBuilder, headers);

            ResponsePayload response = execute(requestBuilder.build());
            // Check response status
            if (!MCPRequestException.isSuccessStatus(response.statusCode)) {
                throw new RuntimeException(
                        String.format(
                                "HTTP %d error from MCP server: %s",
                                response.statusCode, response.body));
            }

            // Get response body and content type
            String responseBody = response.body;
            String contentType = response.contentType;

            // Parse response based on content type
            JsonNode responseJson;
            if (contentType != null && contentType.contains(SSE_CONTENT_TYPE)) {
                // Parse SSE format
                responseJson = parseSseResponse(responseBody);
            } else {
                // Parse as JSON directly
                responseJson = objectMapper.readTree(responseBody);
            }

            if (responseJson.has(MCPFields.JsonRpc.ERROR)) {
                throw new RuntimeException(responseJson.get(MCPFields.JsonRpc.ERROR).toString());
            }

            if (!responseJson.has(MCPFields.JsonRpc.RESULT)) {
                throw new RuntimeException("Invalid JSON-RPC response: missing 'result' field");
            }

            JsonNode resultNode = responseJson.get(MCPFields.JsonRpc.RESULT);

            // Process the result JSON to parse text content as JSON where applicable
            processResultJson(resultNode);

            // Return as Map to preserve parsed field
            Map<String, Object> result = objectMapper.convertValue(resultNode, Map.class);
            ExternalDataLimits.validateStructure(result);

            log.debug(
                    "Successfully called tool '{}' via direct JSON-RPC on {}", toolName, serverUrl);
            return result;

        } catch (Exception e) {
            log.error(
                    "Failed to call tool '{}' via direct JSON-RPC on {}: {}",
                    toolName,
                    serverUrl,
                    e.getMessage());
            throw new RuntimeException(
                    "Failed to call MCP tool '"
                            + toolName
                            + "' on "
                            + serverUrl
                            + ": "
                            + e.getMessage(),
                    e);
        }
    }

    /**
     * Processes a CallToolResult JSON node to parse JSON strings in text content.
     *
     * <p>Modifies the JSON response before deserialization to convert JSON strings to objects.
     */
    private void processResultJson(JsonNode resultNode) {
        if (resultNode == null || !resultNode.has(MCPFields.ToolResult.CONTENT)) {
            return;
        }

        JsonNode contentArray = resultNode.get(MCPFields.ToolResult.CONTENT);
        if (!contentArray.isArray()) {
            return;
        }

        for (JsonNode contentItem : contentArray) {
            if (contentItem.isObject()
                    && "text".equals(contentItem.path(MCPFields.ToolResult.TYPE).asString())
                    && contentItem.has(MCPFields.ToolResult.TEXT)) {

                String textValue = contentItem.get(MCPFields.ToolResult.TEXT).asString();
                Object parsed = jsonTextParser.parseTextOrJsonAsObject(textValue);
                // If it parsed as JSON object/array, add a 'parsed' field
                try {
                    JsonNode parsedNode = objectMapper.valueToTree(parsed);
                    ((ObjectNode) contentItem).set("parsed", parsedNode);
                } catch (Exception e) {
                    log.warn("Failed to add parsed JSON field: {}", e.getMessage(), e);
                }
            }
        }
    }

    /**
     * Parses an SSE (Server-Sent Events) response to extract JSON data.
     *
     * <p>SSE format:
     *
     * <pre>
     * event: message
     * data: {"jsonrpc": "2.0", ...}
     * </pre>
     *
     * @param sseBody the raw SSE response body
     * @return parsed JSON node from the data field
     */
    private JsonNode parseSseResponse(String sseBody) {
        log.debug("Parsing SSE response: {}", sseBody);

        // Find all "data:" lines and concatenate their content
        StringBuilder jsonData = new StringBuilder();
        String[] lines = sseBody.split("\n");

        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("data:")) {
                String data = trimmed.substring(5).trim();
                // Skip empty data or "[DONE]" markers
                if (!data.isEmpty() && !data.equals("[DONE]")) {
                    jsonData.append(data);
                }
            }
        }

        if (jsonData.length() == 0) {
            throw new RuntimeException("No data found in SSE response: " + sseBody);
        }

        try {
            return objectMapper.readTree(jsonData.toString());
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse SSE data as JSON: " + jsonData, e);
        }
    }

    /** Executes one MCP request and follows redirects while protecting sensitive headers. */
    private ResponsePayload execute(Request initialRequest) throws Exception {
        return execute(initialRequest, httpClient);
    }

    /**
     * Executes one MCP request with {@code client}, following redirects. When the client has a
     * {@code callTimeout} (the bounded {@code tasks/get}, {@code tasks/cancel} and session DELETE
     * clients), that limit applies to the whole request, across redirects, not to each redirect.
     * The shared client has none, so the direct path is unchanged.
     */
    private ResponsePayload execute(Request initialRequest, OkHttpClient client) throws Exception {
        long budgetMillis = client.callTimeoutMillis();
        long deadlineNanos =
                budgetMillis > 0
                        ? System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMillis)
                        : 0;
        Request request = initialRequest;
        for (int redirects = 0; redirects <= 5; redirects++) {
            Call call = client.newCall(request);
            if (budgetMillis > 0) {
                long remainingMillis =
                        TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                if (remainingMillis <= 0) {
                    throw new InterruptedIOException(
                            "MCP request exceeded its time limit of "
                                    + budgetMillis
                                    + " ms across redirects");
                }
                call.timeout().timeout(remainingMillis, TimeUnit.MILLISECONDS);
            }
            try (Response response = call.execute()) {
                if (!response.isRedirect()) {
                    return new ResponsePayload(
                            response.code(),
                            response.header("Content-Type", JSON_CONTENT_TYPE),
                            readBoundedBody(response.body()),
                            response.header("Mcp-Session-Id"));
                }
                String location = response.header("Location");
                if (location == null || request.url().resolve(location) == null) {
                    throw new RuntimeException(
                            "MCP server returned a redirect without a valid Location");
                }
                String target = request.url().resolve(location).toString();
                if (hasSensitiveHeaders(request)
                        && !isSameOrigin(request.url().toString(), target)) {
                    throw new RuntimeException(
                            "Refusing to forward credentials across an MCP redirect");
                }
                request = request.newBuilder().url(target).build();
            }
        }
        throw new RuntimeException("MCP server exceeded the redirect limit");
    }

    /**
     * Removes user headers that Conductor owns on a request in the {@code 2026-07-28} form: {@code
     * Mcp-Name} and every {@code Mcp-Param-*} (ignoring case). Conductor sets them from the request
     * itself, and a stale user value would be sent where the protocol requires the header to be
     * absent. Other protocol headers are replaced, not removed, because Conductor always sets them.
     */
    private static Map<String, String> withoutReservedHeaders(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return headers;
        }
        Map<String, String> kept = new LinkedHashMap<>();
        headers.forEach(
                (name, value) -> {
                    String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
                    if (!lower.equals(MCPProtocolHeaders.HEADER_NAME.toLowerCase(Locale.ROOT))
                            && !lower.startsWith(
                                    MCPHeaderParams.HEADER_PREFIX.toLowerCase(Locale.ROOT))) {
                        kept.put(name, value);
                    }
                });
        return kept;
    }

    private void addHeaders(Request.Builder builder, Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return;
        }
        headers.forEach(
                (name, value) -> {
                    if (name == null
                            || value == null
                            || name.indexOf('\r') >= 0
                            || name.indexOf('\n') >= 0
                            || value.indexOf('\r') >= 0
                            || value.indexOf('\n') >= 0) {
                        throw new IllegalArgumentException(
                                "MCP headers must not contain CR or LF characters");
                    }
                    builder.header(name, value);
                });
    }

    private boolean hasSensitiveHeaders(Request request) {
        return request.header("Authorization") != null
                || request.header("Cookie") != null
                || request.header("Proxy-Authorization") != null
                || request.header("Mcp-Session-Id") != null;
    }

    private boolean isSameOrigin(String firstUrl, String secondUrl) {
        okhttp3.HttpUrl first = okhttp3.HttpUrl.parse(firstUrl);
        okhttp3.HttpUrl second = okhttp3.HttpUrl.parse(secondUrl);
        return first != null
                && second != null
                && first.scheme().equalsIgnoreCase(second.scheme())
                && first.host().equalsIgnoreCase(second.host())
                && first.port() == second.port();
    }

    private String readBoundedBody(ResponseBody body) throws Exception {
        if (body == null) {
            return "";
        }
        if (body.contentLength() > ExternalDataLimits.MAX_PAYLOAD_BYTES) {
            throw new RuntimeException("MCP response exceeds the 10 MiB payload limit");
        }
        try (body) {
            okio.Buffer buffer = new okio.Buffer();
            long total = 0;
            long read;
            while ((read = body.source().read(buffer, 8192)) != -1) {
                total += read;
                if (total > ExternalDataLimits.MAX_PAYLOAD_BYTES) {
                    buffer.clear();
                    throw new RuntimeException("MCP response exceeds the 10 MiB payload limit");
                }
            }
            return buffer.readUtf8();
        }
    }

    private record ResponsePayload(
            int statusCode, String contentType, String body, String sessionId) {}

    /** Transport type enum. */
    private enum TransportType {
        STREAMABLE_HTTP,
        SSE
    }
}
