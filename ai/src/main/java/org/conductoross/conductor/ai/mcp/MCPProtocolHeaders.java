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

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import okhttp3.Request;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Protocol constants and HTTP headers shared by the MCP request forms in {@code MCPService}: the
 * stateless {@code 2026-07-28} form ({@link #meta} and {@link #apply}), used by calls that select
 * {@code mcpOptions.protocolVersion} and by the default path's fallback when {@code initialize} is
 * rejected; and the default path's handshake form, which uses the session and protocol-version
 * header names, {@link #ACCEPT}, and the {@code clientInfo} implementation name/version.
 *
 * <p>All protocol constants for this revision are kept here, so a change to the specification text
 * touches only this class and {@code MCPTasksCall}.
 */
public final class MCPProtocolHeaders {

    public static final String PROTOCOL_VERSION = MCPProtocolVersion.latest().value();
    public static final String TASKS_EXTENSION = "io.modelcontextprotocol/tasks";

    public static final String META_PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion";
    public static final String META_CLIENT_INFO = "io.modelcontextprotocol/clientInfo";
    public static final String META_CLIENT_CAPABILITIES =
            "io.modelcontextprotocol/clientCapabilities";

    public static final String HEADER_PROTOCOL_VERSION = "MCP-Protocol-Version";
    public static final String HEADER_METHOD = "Mcp-Method";
    public static final String HEADER_NAME = "Mcp-Name";
    public static final String HEADER_SESSION_ID = "Mcp-Session-Id";
    public static final String ACCEPT = "application/json, text/event-stream";

    /** Conductor's name in {@code clientInfo} and {@code serverInfo}. */
    public static final String IMPLEMENTATION_NAME = "conductor";

    private static final String SENTINEL_PREFIX = "=?base64?";

    /** The printable ASCII range ({@code 0x20} space to {@code 0x7E} tilde) of a plain value. */
    private static final char FIRST_VISIBLE_CHAR = 0x20;

    private static final char LAST_VISIBLE_CHAR = 0x7E;
    private static final String SENTINEL_SUFFIX = "?=";

    /**
     * Conductor's version in {@code clientInfo} and {@code serverInfo}: the {@code ai} jar's
     * manifest version, or {@code unknown} when it has none (for example in tests).
     */
    public static final String IMPLEMENTATION_VERSION = resolveImplementationVersion();

    private MCPProtocolHeaders() {}

    /**
     * Builds the {@code params._meta} object.
     *
     * @param declareTasks {@code true} for {@code tools/call}, {@code tasks/get} and {@code
     *     tasks/cancel}, which declare the Tasks extension; {@code false} for the schema-lookup
     *     {@code tools/list}, which declares no capability
     */
    public static ObjectNode meta(ObjectMapper objectMapper, boolean declareTasks) {
        ObjectNode meta = objectMapper.createObjectNode();
        meta.put(META_PROTOCOL_VERSION, PROTOCOL_VERSION);

        ObjectNode clientInfo = meta.putObject(META_CLIENT_INFO);
        clientInfo.put(MCPFields.Implementation.NAME, IMPLEMENTATION_NAME);
        clientInfo.put(MCPFields.Implementation.VERSION, IMPLEMENTATION_VERSION);

        ObjectNode capabilities = meta.putObject(META_CLIENT_CAPABILITIES);
        if (declareTasks) {
            capabilities.putObject(MCPFields.Session.EXTENSIONS).putObject(TASKS_EXTENSION);
        }
        return meta;
    }

    /**
     * Sets the protocol headers on a request. Call this after the user-supplied headers have been
     * added: {@link Request.Builder#header} replaces any existing value with the same name,
     * ignoring case, so the protocol headers take precedence and other user headers are kept.
     *
     * @param method the JSON-RPC method, sent as {@code Mcp-Method}
     * @param name the tool name or task ID, sent as {@code Mcp-Name}; {@code null} to omit it
     */
    public static void apply(Request.Builder builder, MCPMethod method, String name) {
        builder.header(HEADER_PROTOCOL_VERSION, PROTOCOL_VERSION);
        builder.header(HEADER_METHOD, encodeHeaderValue(method.value()));
        if (name != null) {
            builder.header(HEADER_NAME, encodeHeaderValue(name));
        }
        builder.header("Accept", ACCEPT);
    }

    /**
     * Returns the value to send in a header: unchanged when it is safe as a plain header value,
     * otherwise {@code =?base64?{Base64 of UTF-8}?=}. A value is encoded when it has a character
     * outside {@code 0x20-0x7E} other than tab, has leading or trailing whitespace, or matches the
     * sentinel pattern itself.
     */
    public static String encodeHeaderValue(String value) {
        if (!needsEncoding(value)) {
            return value;
        }
        return SENTINEL_PREFIX
                + Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8))
                + SENTINEL_SUFFIX;
    }

    /**
     * Returns a header value as sent: the decoded text of a {@code =?base64?...?=} value, or the
     * value unchanged when it is not one or its Base64 is invalid. The inverse of {@link
     * #encodeHeaderValue}.
     */
    public static String decodeHeaderValue(String value) {
        if (value == null
                || !value.startsWith(SENTINEL_PREFIX)
                || !value.endsWith(SENTINEL_SUFFIX)
                || value.length() < SENTINEL_PREFIX.length() + SENTINEL_SUFFIX.length()) {
            return value;
        }
        String encoded =
                value.substring(
                        SENTINEL_PREFIX.length(), value.length() - SENTINEL_SUFFIX.length());
        try {
            return new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return value;
        }
    }

    private static boolean needsEncoding(String value) {
        if (value.isEmpty()) {
            return false;
        }
        if (value.startsWith(SENTINEL_PREFIX) && value.endsWith(SENTINEL_SUFFIX)) {
            return true;
        }
        if (isWhitespace(value.charAt(0)) || isWhitespace(value.charAt(value.length() - 1))) {
            return true;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != '\t' && (c < FIRST_VISIBLE_CHAR || c > LAST_VISIBLE_CHAR)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isWhitespace(char c) {
        return c == ' ' || c == '\t';
    }

    private static String resolveImplementationVersion() {
        String version = MCPProtocolHeaders.class.getPackage().getImplementationVersion();
        return version == null || version.isBlank() ? "unknown" : version;
    }
}
