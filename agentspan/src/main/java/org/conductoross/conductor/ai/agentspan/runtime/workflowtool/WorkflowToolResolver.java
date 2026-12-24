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
package org.conductoross.conductor.ai.agentspan.runtime.workflowtool;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.conductoross.conductor.ai.workflow.WorkflowToolDefinitions;
import org.conductoross.conductor.common.metadata.agent.AgentConfig;
import org.conductoross.conductor.common.metadata.agent.ToolConfig;
import org.conductoross.conductor.service.SchemaService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.core.exception.NotFoundException;
import com.netflix.conductor.service.MetadataService;

import tools.jackson.databind.ObjectMapper;

/**
 * Resolves an agent's {@code workflow} tools before the agent is compiled: reads each workflow
 * definition (the given version, else the latest), pins the version, fills the description and
 * input schema the SDK left empty, and adds the four companion tools once. A missing workflow or
 * version, or a companion tool name the agent already uses, rejects the agent before it runs.
 */
@Component
public class WorkflowToolResolver {

    public static final String WORKFLOW_TOOL_TYPE = "workflow";
    public static final String STATUS_TOOL_TYPE = "workflow_status";
    public static final String WAIT_TOOL_TYPE = "workflow_wait";
    public static final String CANCEL_TOOL_TYPE = "workflow_cancel";
    public static final String RETRY_TOOL_TYPE = "workflow_retry";

    public static final String WORKFLOW_NAME = "workflowName";
    public static final String VERSION = "version";

    private static final ObjectMapper MAPPER = new ObjectMapperProvider().getObjectMapper();

    private static final Map<String, Object> WORKFLOW_ID_PROPERTY =
            Map.ofEntries(
                    Map.entry("type", "string"),
                    Map.entry("description", "The workflowId that a workflow tool returned"));

    private static final Map<String, Object> WORKFLOW_ID_SCHEMA =
            Map.ofEntries(
                    Map.entry("type", "object"),
                    Map.entry("properties", Map.of("workflowId", WORKFLOW_ID_PROPERTY)),
                    Map.entry("required", List.of("workflowId")));

    private static final Map<String, Object> WAIT_SCHEMA =
            Map.ofEntries(
                    Map.entry("type", "object"),
                    Map.entry(
                            "properties",
                            Map.ofEntries(
                                    Map.entry("workflowId", WORKFLOW_ID_PROPERTY),
                                    Map.entry(
                                            "timeoutSeconds",
                                            Map.ofEntries(
                                                    Map.entry("type", "integer"),
                                                    Map.entry(
                                                            "description",
                                                            "How long to wait, in seconds (default %d)"
                                                                    .formatted(
                                                                            AgentWorkflowWaitTask
                                                                                    .DEFAULT_TIMEOUT_SECONDS)))))),
                    Map.entry("required", List.of("workflowId")));

    /** The companion tools, in the order the LLM sees them. */
    static final List<ToolConfig> COMPANION_TOOLS =
            List.of(
                    companion(
                            "get_workflow_status",
                            STATUS_TOOL_TYPE,
                            "Get the status of a workflow that a workflow tool started, and its"
                                    + " output when it has completed.",
                            WORKFLOW_ID_SCHEMA),
                    companion(
                            "wait_for_workflow",
                            WAIT_TOOL_TYPE,
                            "Wait until a workflow that a workflow tool started ends, or until the"
                                    + " timeout passes. Returns its status, and its output when it"
                                    + " has completed.",
                            WAIT_SCHEMA),
                    companion(
                            "cancel_workflow",
                            CANCEL_TOOL_TYPE,
                            "Stop a running workflow that a workflow tool started.",
                            WORKFLOW_ID_SCHEMA),
                    companion(
                            "retry_workflow",
                            RETRY_TOOL_TYPE,
                            "Run a workflow that a workflow tool started and that ended as one of "
                                    + AgentWorkflowRetryTask.RETRYABLE_NAMES
                                    + " again from the task that failed. Completed tasks are not"
                                    + " run again.",
                            WORKFLOW_ID_SCHEMA));

    private final MetadataService metadataService;
    private final WorkflowToolDefinitions definitions;

    @Autowired
    public WorkflowToolResolver(
            @Lazy MetadataService metadataService, @Lazy SchemaService schemaService) {
        this(metadataService, new WorkflowToolDefinitions(schemaService, MAPPER));
    }

    WorkflowToolResolver(MetadataService metadataService, WorkflowToolDefinitions definitions) {
        this.metadataService = metadataService;
        this.definitions = definitions;
    }

    /** Resolves the workflow tools of one agent; sub-agents are resolved by their own call. */
    public void resolve(AgentConfig agent) {
        List<ToolConfig> workflowTools =
                agent.getTools() == null
                        ? List.of()
                        : agent.getTools().stream()
                                .filter(t -> WORKFLOW_TOOL_TYPE.equals(t.getToolType()))
                                .toList();
        if (workflowTools.isEmpty()) {
            return;
        }
        workflowTools.forEach(this::resolveTool);
        addCompanionTools(agent);
    }

    private void resolveTool(ToolConfig tool) {
        Map<String, Object> config =
                tool.getConfig() == null
                        ? new LinkedHashMap<>()
                        : new LinkedHashMap<>(tool.getConfig());
        Object name = config.get(WORKFLOW_NAME);
        if (!(name instanceof String workflowName) || workflowName.isBlank()) {
            throw new IllegalArgumentException(
                    "Workflow tool '" + tool.getName() + "' has no workflowName");
        }
        Integer version =
                config.get(VERSION) instanceof Number number && number.intValue() > 0
                        ? number.intValue()
                        : null;
        WorkflowDef def;
        try {
            def = metadataService.getWorkflowDef(workflowName, version);
        } catch (NotFoundException e) {
            def = null;
        }
        if (def == null) {
            throw new IllegalArgumentException(
                    "Workflow tool '"
                            + (tool.getName() == null ? workflowName : tool.getName())
                            + "': workflow '"
                            + workflowName
                            + "'"
                            + (version == null ? "" : " version " + version)
                            + " is not registered");
        }
        config.put(VERSION, def.getVersion());
        tool.setConfig(config);
        if (tool.getName() == null || tool.getName().isBlank()) {
            tool.setName(workflowName);
        }
        if (tool.getDescription() == null || tool.getDescription().isBlank()) {
            tool.setDescription(WorkflowToolDefinitions.description(def));
        }
        if (tool.getInputSchema() == null || tool.getInputSchema().isEmpty()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> schema =
                    MAPPER.convertValue(definitions.inputSchema(def), Map.class);
            tool.setInputSchema(schema);
        }
    }

    /**
     * Adds the companion tools once. A tool already of the companion type (a config resolved
     * before) is kept; any other tool with a companion name rejects the agent.
     */
    private static void addCompanionTools(AgentConfig agent) {
        Map<String, ToolConfig> byName =
                agent.getTools().stream()
                        .filter(t -> t.getName() != null)
                        .collect(Collectors.toMap(ToolConfig::getName, t -> t, (a, b) -> a));
        COMPANION_TOOLS.forEach(
                companion -> rejectNameClash(agent, companion, byName.get(companion.getName())));
        agent.setTools(
                Stream.concat(
                                agent.getTools().stream(),
                                COMPANION_TOOLS.stream()
                                        .filter(c -> !byName.containsKey(c.getName()))
                                        .map(WorkflowToolResolver::copy))
                        .collect(Collectors.toCollection(ArrayList::new)));
    }

    /** A tool with a companion name must be that companion (a config resolved before). */
    private static void rejectNameClash(
            AgentConfig agent, ToolConfig companion, ToolConfig existing) {
        if (existing != null && !companion.getToolType().equals(existing.getToolType())) {
            throw new IllegalArgumentException(
                    "Agent '"
                            + agent.getName()
                            + "' has a workflow tool, so the tool name '"
                            + companion.getName()
                            + "' is reserved; rename its own tool '"
                            + companion.getName()
                            + "'");
        }
    }

    private static ToolConfig companion(
            String name, String type, String description, Map<String, Object> schema) {
        return ToolConfig.builder()
                .name(name)
                .toolType(type)
                .description(description)
                .inputSchema(schema)
                .build();
    }

    private static ToolConfig copy(ToolConfig tool) {
        return ToolConfig.builder()
                .name(tool.getName())
                .toolType(tool.getToolType())
                .description(tool.getDescription())
                .inputSchema(new LinkedHashMap<>(tool.getInputSchema()))
                .build();
    }
}
