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
package org.conductoross.conductor.ai.model;

import java.util.HashMap;
import java.util.Map;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;

/**
 * Request model for calling a tool on an MCP server.
 *
 * <p>Tool arguments are taken only from {@code arguments}. Other top-level input keys that this
 * class does not declare are ignored and are not sent to the MCP server.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode(callSuper = false)
public class MCPToolCallRequest extends LLMWorkerInput {

    /**
     * MCP server URL.
     *
     * <p>Examples: - HTTP/SSE: "http://localhost:3000/sse" - HTTPS: "https://api.example.com/mcp"
     */
    private String mcpServer;

    /** Name of the tool to call on the MCP server. */
    private String method;

    /** HTTP headers for remote MCP servers (optional). Only applicable for HTTP/HTTPS transport. */
    private Map<String, String> headers;

    private Map<String, Object> arguments = new HashMap<>();

    /**
     * Optional MCP client options, for example {@code {"protocolVersion": "2026-07-28"}}. Without
     * it, or without {@code protocolVersion}, the call uses the default request. Kept as raw JSON
     * so that {@link org.conductoross.conductor.ai.mcp.MCPOptions} can reject wrong types and
     * unknown keys with clear messages. Read only from the top-level task input; a key with the
     * same name inside {@code arguments} is an ordinary tool argument.
     */
    private Object mcpOptions;
}
