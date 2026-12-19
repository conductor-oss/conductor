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
package org.conductoross.conductor.ai.workflow;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.conductoross.conductor.service.SchemaService;

import com.netflix.conductor.common.metadata.SchemaDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * What a workflow looks like as a tool: its description and its input and output schemas. The MCP
 * server and agent workflow tools both use these rules, so one workflow looks the same to an MCP
 * client and to an agent's LLM.
 */
public class WorkflowToolDefinitions {

    private final SchemaLookup registry;
    private final ObjectMapper mapper;

    /** Reads registered schemas from the schema registry. */
    public WorkflowToolDefinitions(SchemaService schemaService, ObjectMapper mapper) {
        this(
                (name, version) ->
                        version > 0
                                ? schemaService.getSchemaByNameAndVersion(name, version)
                                : schemaService.getSchemaByNameWithLatestVersion(name),
                mapper);
    }

    /** Reads registered schemas through the given lookup. */
    public WorkflowToolDefinitions(SchemaLookup registry, ObjectMapper mapper) {
        this.registry = registry;
        this.mapper = mapper;
    }

    /** The workflow's description when it is not blank; else a default that names the workflow. */
    public static String description(WorkflowDef def) {
        return def.getDescription() != null && !def.getDescription().isBlank()
                ? def.getDescription()
                : defaultDescription(def.getName());
    }

    /**
     * The description of a workflow whose definition has none. It does not say that the tool is a
     * workflow: MCP clients and the LLM see tools only.
     */
    private static String defaultDescription(String name) {
        return "Conductor tool '" + name + "'";
    }

    /** The input schema, reading registered schemas one at a time. */
    public JsonNode inputSchema(WorkflowDef def) {
        return inputSchema(def, this::registeredSchema);
    }

    /** The output schema, reading registered schemas one at a time; null when there is none. */
    public JsonNode outputSchema(WorkflowDef def) {
        return outputSchema(def, this::registeredSchema);
    }

    /**
     * The JSON schema in {@code inputSchema} (inline, or the registered schema it names); else an
     * object with one property per {@code inputParameters} entry; else {@code {"type":"object"}}.
     */
    public JsonNode inputSchema(WorkflowDef def, SchemaLookup schemas) {
        JsonNode registered = objectSchema(def.getInputSchema(), schemas);
        if (registered != null) {
            return registered;
        }
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");
        List<String> parameters = def.getInputParameters();
        if (parameters != null && !parameters.isEmpty()) {
            ObjectNode properties = schema.putObject("properties");
            parameters.forEach(properties::putObject);
        }
        return schema;
    }

    /** The output schema as an object schema; null when there is none. */
    public JsonNode outputSchema(WorkflowDef def, SchemaLookup schemas) {
        return objectSchema(def.getOutputSchema(), schemas);
    }

    /** A lookup that reads each registered schema once, for listing many workflows. */
    public SchemaLookup cachingLookup() {
        Map<String, Optional<SchemaDef>> found = new HashMap<>();
        return (name, version) ->
                found.computeIfAbsent(
                                name + ":" + version,
                                key -> Optional.ofNullable(registeredSchema(name, version)))
                        .orElse(null);
    }

    /**
     * A workflow's {@code inputSchema} or {@code outputSchema} as an object schema: an inline
     * schema (one with {@code data}) as it is, else the registered schema it names, as in {@code
     * SchemaService}. Null when it is absent, not JSON, or not an object schema. The engine
     * validates the input against the input schema and, when the workflow completes, the output
     * against the output schema (both only with {@code enforceSchema}).
     */
    private JsonNode objectSchema(SchemaDef ref, SchemaLookup schemas) {
        if (ref == null) {
            return null;
        }
        SchemaDef schemaDef;
        if (ref.getData() != null) {
            schemaDef = ref;
        } else if (ref.getExternalRef() != null) {
            // The engine refuses external references, so there is no schema to list.
            return null;
        } else if (ref.getName() == null || ref.getName().isBlank()) {
            return null;
        } else {
            schemaDef = schemas.find(ref.getName(), ref.getVersion());
        }
        if (schemaDef == null
                || schemaDef.getType() != SchemaDef.Type.JSON
                || schemaDef.getData() == null) {
            return null;
        }
        JsonNode schema = mapper.valueToTree(schemaDef.getData());
        if (!(schema instanceof ObjectNode object)) {
            return null;
        }
        // A tool's input or output schema is an object schema. Add the type when the schema
        // leaves it out; a schema of any other type is not usable.
        JsonNode type = object.get("type");
        if (type == null) {
            object.put("type", "object");
            return object;
        }
        return type.isString() && "object".equals(type.asString()) ? object : null;
    }

    /** One schema from the registry: that version, or the latest when the version is 0 or less. */
    public SchemaDef registeredSchema(String name, int version) {
        return registry.find(name, version);
    }

    /** A registered schema by name: that version, or the latest when the version is 0 or less. */
    @FunctionalInterface
    public interface SchemaLookup {
        SchemaDef find(String name, int version);
    }
}
