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

import java.util.List;
import java.util.Map;

import org.conductoross.conductor.service.SchemaService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.SchemaDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkflowToolDefinitionsTest {

    private final ObjectMapper mapper = new ObjectMapperProvider().getObjectMapper();
    private SchemaService schemaService;
    private WorkflowToolDefinitions definitions;

    @BeforeEach
    void setUp() {
        schemaService = mock(SchemaService.class);
        definitions = new WorkflowToolDefinitions(schemaService, mapper);
    }

    private static WorkflowDef def(String name) {
        WorkflowDef def = new WorkflowDef();
        def.setName(name);
        def.setVersion(1);
        return def;
    }

    private static SchemaDef schema(String name, int version, Map<String, Object> data) {
        SchemaDef schema = new SchemaDef();
        schema.setName(name);
        schema.setVersion(version);
        schema.setType(SchemaDef.Type.JSON);
        schema.setData(data);
        return schema;
    }

    private static SchemaDef reference(String name, int version) {
        SchemaDef ref = new SchemaDef();
        ref.setName(name);
        ref.setVersion(version);
        ref.setType(SchemaDef.Type.JSON);
        return ref;
    }

    private JsonNode json(String text) {
        return mapper.readTree(text);
    }

    @Test
    void inlineInputSchemaIsUsedAsItIs() {
        WorkflowDef def = def("refund");
        def.setInputSchema(
                schema(
                        "inline",
                        1,
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of("orderId", Map.of("type", "string")))));

        assertThat(definitions.inputSchema(def))
                .isEqualTo(
                        json(
                                "{\"type\":\"object\",\"properties\":{\"orderId\":{\"type\":\"string\"}}}"));
    }

    @Test
    void registeredSchemaWithoutVersionReadsTheLatest() {
        when(schemaService.getSchemaByNameWithLatestVersion("refund_in"))
                .thenReturn(
                        schema(
                                "refund_in",
                                3,
                                Map.of("properties", Map.of("amount", Map.of("type", "number")))));
        WorkflowDef def = def("refund");
        def.setInputSchema(reference("refund_in", 0));

        // The type is added when the schema leaves it out.
        assertThat(definitions.inputSchema(def))
                .isEqualTo(
                        json(
                                "{\"properties\":{\"amount\":{\"type\":\"number\"}},\"type\":\"object\"}"));
    }

    @Test
    void registeredSchemaWithVersionReadsThatVersion() {
        when(schemaService.getSchemaByNameAndVersion("refund_out", 2))
                .thenReturn(schema("refund_out", 2, Map.of("type", "object")));
        WorkflowDef def = def("refund");
        def.setOutputSchema(reference("refund_out", 2));

        assertThat(definitions.outputSchema(def)).isEqualTo(json("{\"type\":\"object\"}"));
        verify(schemaService).getSchemaByNameAndVersion("refund_out", 2);
    }

    @Test
    void nonObjectSchemaFallsBackToInputParameters() {
        WorkflowDef def = def("refund");
        def.setInputSchema(schema("inline", 1, Map.of("type", "array")));
        def.setInputParameters(List.of("orderId", "reason"));

        assertThat(definitions.inputSchema(def))
                .isEqualTo(
                        json(
                                "{\"type\":\"object\",\"properties\":{\"orderId\":{},\"reason\":{}}}"));
        assertThat(definitions.outputSchema(def)).isNull();
    }

    @Test
    void noSchemaAndNoParametersGivesAnEmptyObjectSchema() {
        WorkflowDef def = def("refund");

        assertThat(definitions.inputSchema(def)).isEqualTo(json("{\"type\":\"object\"}"));
        assertThat(definitions.outputSchema(def)).isNull();
    }

    @Test
    void blankDescriptionGivesTheDefault() {
        WorkflowDef def = def("refund");
        def.setDescription("  ");
        assertThat(WorkflowToolDefinitions.description(def)).isEqualTo("Conductor tool 'refund'");

        def.setDescription("Refunds an order");
        assertThat(WorkflowToolDefinitions.description(def)).isEqualTo("Refunds an order");
    }

    @Test
    void cachingLookupReadsEachSchemaOnce() {
        when(schemaService.getSchemaByNameWithLatestVersion("shared"))
                .thenReturn(schema("shared", 1, Map.of("type", "object")));
        WorkflowToolDefinitions.SchemaLookup lookup = definitions.cachingLookup();
        WorkflowDef first = def("a");
        first.setInputSchema(reference("shared", 0));
        WorkflowDef second = def("b");
        second.setInputSchema(reference("shared", 0));

        definitions.inputSchema(first, lookup);
        definitions.inputSchema(second, lookup);

        verify(schemaService, times(1)).getSchemaByNameWithLatestVersion("shared");
    }
}
