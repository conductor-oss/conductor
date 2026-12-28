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
package org.conductoross.conductor.ai.mcp.server;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.conductoross.conductor.ai.mcp.MCPCallException;
import org.conductoross.conductor.ai.mcp.MCPHeaderParams;
import org.conductoross.conductor.ai.workflow.WorkflowToolDefinitions;
import org.conductoross.conductor.ai.workflow.WorkflowToolDefinitions.SchemaLookup;
import org.conductoross.conductor.service.SchemaService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.netflix.conductor.common.metadata.workflow.StartWorkflowRequest;
import com.netflix.conductor.common.metadata.workflow.WorkflowClassifier;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.core.exception.NotFoundException;
import com.netflix.conductor.service.MetadataService;
import com.netflix.conductor.service.WorkflowService;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Opted-in workflows as MCP tools: the latest version of each workflow that is in {@code
 * exposedWorkflows}, or has metadata {@code mcp.enabled}, or every workflow when {@code exposeAll}
 * is set. Definitions are read on every call, as the A2A server does.
 */
public class WorkflowToolSource implements MCPToolSource {

    private static final Logger log = LoggerFactory.getLogger(WorkflowToolSource.class);

    static final String METADATA_ENABLED = "mcp.enabled";

    /** Tool name and problem of each invalid annotation already warned about. */
    private final Set<String> warnedAnnotations = ConcurrentHashMap.newKeySet();

    private final MetadataService metadataService;
    private final WorkflowService workflowService;
    private final MCPServerProperties properties;
    private final ObjectMapper mapper;
    private final WorkflowToolDefinitions definitions;

    public WorkflowToolSource(
            MetadataService metadataService,
            WorkflowService workflowService,
            SchemaService schemaService,
            MCPServerProperties properties,
            ObjectMapper mapper) {
        this.metadataService = metadataService;
        this.workflowService = workflowService;
        this.properties = properties;
        this.mapper = mapper;
        this.definitions = new WorkflowToolDefinitions(schemaService, mapper);
    }

    /** The exposed workflows; registered schemas are read once for the whole listing. */
    @Override
    public List<MCPTool> listTools() {
        SchemaLookup schemas = definitions.cachingLookup();
        return metadataService.getWorkflowDefsLatestVersions().stream()
                .filter(this::isExposed)
                .map(def -> toTool(def, schemas))
                .filter(this::hasValidHeaderAnnotations)
                .toList();
    }

    /** An opted-in workflow, also when its schema has become unusable for new calls. */
    @Override
    public boolean exposes(String name) {
        WorkflowDef def = latest(name);
        return def != null && isExposed(def);
    }

    @Override
    public Optional<MCPTool> findTool(String name) {
        return Optional.ofNullable(latest(name))
                .filter(this::isExposed)
                .map(def -> toTool(def, definitions::registeredSchema))
                .filter(this::hasValidHeaderAnnotations);
    }

    /** The latest definition's metadata. */
    @Override
    public Map<String, Object> metadata(String name) {
        WorkflowDef def = latest(name);
        return def == null ? null : def.getMetadata();
    }

    /** Starts the latest version with the arguments as the workflow input. */
    @Override
    public String start(String name, ObjectNode arguments) {
        StartWorkflowRequest request = new StartWorkflowRequest();
        request.setName(name);
        @SuppressWarnings("unchecked")
        Map<String, Object> input = mapper.convertValue(arguments, Map.class);
        request.setInput(input);
        return workflowService.startWorkflow(request);
    }

    /**
     * An opted-in workflow. An agent definition is never selected here, whatever the opt-in: the
     * agent source exposes agents (started with a prompt), and an agent's definition carries
     * compiler-written text that names the kind.
     */
    boolean isExposed(WorkflowDef def) {
        if (WorkflowClassifier.AGENT.equalsIgnoreCase(WorkflowClassifier.classifierOf(def))) {
            return false;
        }
        if (properties.isExposeAll() || properties.getExposedWorkflows().contains(def.getName())) {
            return true;
        }
        Object flag = def.getMetadata() == null ? null : def.getMetadata().get(METADATA_ENABLED);
        return flag instanceof Boolean b
                ? b
                : flag != null && Boolean.parseBoolean(flag.toString());
    }

    private WorkflowDef latest(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        try {
            return metadataService.getWorkflowDef(name, null);
        } catch (NotFoundException e) {
            // Unknown workflow. Any other error (a store outage) propagates, so a client polling a
            // running task gets a server error to retry, not "Unknown task".
            return null;
        }
    }

    /**
     * A tool whose input schema has an invalid {@code x-mcp-header} annotation (for example on a
     * {@code number} property, or a header name used twice) cannot be called correctly: conforming
     * clients drop it, and its calls could not be checked. It is left out, with a warning.
     */
    boolean hasValidHeaderAnnotations(MCPTool tool) {
        try {
            MCPHeaderParams.headersFor(tool.name(), tool.inputSchema(), Map.of());
            return true;
        } catch (MCPCallException e) {
            // Checked on every lookup; warn once per tool and problem, not on every poll.
            if (warnedAnnotations.add(tool.name() + "\n" + e.getMessage())) {
                log.warn("MCP server: tool {} is not listed: {}", tool.name(), e.getMessage());
            } else {
                log.debug("MCP server: tool {} is not listed: {}", tool.name(), e.getMessage());
            }
            return false;
        }
    }

    /** The (tool, problem) pairs already warned about; for tests. */
    Set<String> warnedAnnotations() {
        return Set.copyOf(warnedAnnotations);
    }

    private MCPTool toTool(WorkflowDef def, SchemaLookup schemas) {
        return new MCPTool(
                def.getName(),
                WorkflowToolDefinitions.description(def),
                definitions.inputSchema(def, schemas),
                definitions.outputSchema(def, schemas),
                MCPTool.Kind.WORKFLOW);
    }
}
