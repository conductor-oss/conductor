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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.workflow.WorkflowToolDefinitions;
import org.conductoross.conductor.common.metadata.agent.AgentConfig;
import org.conductoross.conductor.common.metadata.agent.ToolConfig;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.core.exception.NotFoundException;
import com.netflix.conductor.service.MetadataService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WorkflowToolResolverTest {

    private final MetadataService metadataService = mock(MetadataService.class);
    private final WorkflowToolResolver resolver =
            new WorkflowToolResolver(
                    metadataService,
                    new WorkflowToolDefinitions(
                            (name, version) -> null, new ObjectMapperProvider().getObjectMapper()));

    private static WorkflowDef def(int version, String description, List<String> parameters) {
        WorkflowDef def = new WorkflowDef();
        def.setName("start_server");
        def.setVersion(version);
        def.setDescription(description);
        def.setInputParameters(parameters);
        return def;
    }

    private static ToolConfig workflowTool(Integer version) {
        Map<String, Object> config = new HashMap<>();
        config.put("workflowName", "start_server");
        if (version != null) {
            config.put("version", version);
        }
        return ToolConfig.builder().toolType("workflow").config(config).build();
    }

    private static AgentConfig agent(ToolConfig... tools) {
        AgentConfig agent = new AgentConfig();
        agent.setName("sre");
        agent.setTools(new ArrayList<>(List.of(tools)));
        return agent;
    }

    private static ToolConfig tool(AgentConfig agent, String name) {
        return agent.getTools().stream()
                .filter(t -> name.equals(t.getName()))
                .findFirst()
                .orElseThrow();
    }

    @Test
    void foundWorkflowFillsTheToolFromItsDefinition() {
        when(metadataService.getWorkflowDef("start_server", 2))
                .thenReturn(def(2, "Start a server", List.of("region")));
        AgentConfig agent = agent(workflowTool(2));

        resolver.resolve(agent);

        ToolConfig tool = tool(agent, "start_server");
        assertThat(tool.getDescription()).isEqualTo("Start a server");
        assertThat(tool.getInputSchema())
                .isEqualTo(Map.of("type", "object", "properties", Map.of("region", Map.of())));
        assertThat(tool.getConfig()).containsEntry("version", 2);
    }

    @Test
    void noVersionPinsTheLatest() {
        when(metadataService.getWorkflowDef("start_server", null))
                .thenReturn(def(2, "Start a server", null));
        AgentConfig agent = agent(workflowTool(null));

        resolver.resolve(agent);

        assertThat(tool(agent, "start_server").getConfig()).containsEntry("version", 2);
    }

    @Test
    void overridesFromTheSdkAreKept() {
        when(metadataService.getWorkflowDef("start_server", null))
                .thenReturn(def(2, "Start a server", List.of("region")));
        ToolConfig tool = workflowTool(null);
        tool.setName("provision");
        tool.setDescription("Start a server; takes about 5 minutes");
        AgentConfig agent = agent(tool);

        resolver.resolve(agent);

        ToolConfig resolved = tool(agent, "provision");
        assertThat(resolved.getDescription()).isEqualTo("Start a server; takes about 5 minutes");
        // The input schema still comes from the workflow definition.
        assertThat(resolved.getInputSchema())
                .isEqualTo(Map.of("type", "object", "properties", Map.of("region", Map.of())));
    }

    @Test
    void companionToolsAreAddedOnce() {
        when(metadataService.getWorkflowDef("start_server", null))
                .thenReturn(def(2, "Start a server", null));
        // The second resolve reads the pinned version.
        when(metadataService.getWorkflowDef("start_server", 2))
                .thenReturn(def(2, "Start a server", null));
        AgentConfig agent = agent(workflowTool(null));

        resolver.resolve(agent);
        resolver.resolve(agent);

        assertThat(agent.getTools())
                .extracting(ToolConfig::getName)
                .containsExactly(
                        "start_server",
                        "get_workflow_status",
                        "wait_for_workflow",
                        "cancel_workflow",
                        "retry_workflow");
    }

    @Test
    void agentWithoutWorkflowToolsIsNotChanged() {
        AgentConfig agent = agent(ToolConfig.builder().name("lookup").build());

        resolver.resolve(agent);

        assertThat(agent.getTools()).extracting(ToolConfig::getName).containsExactly("lookup");
    }

    @Test
    void missingWorkflowRejectsTheAgent() {
        when(metadataService.getWorkflowDef("start_server", 7))
                .thenThrow(new NotFoundException("No such workflow"));
        AgentConfig agent = agent(workflowTool(7));

        assertThatThrownBy(() -> resolver.resolve(agent))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("start_server")
                .hasMessageContaining("version 7");
    }

    @Test
    void ownToolWithACompanionNameRejectsTheAgent() {
        when(metadataService.getWorkflowDef("start_server", null))
                .thenReturn(def(2, "Start a server", null));
        AgentConfig agent =
                agent(workflowTool(null), ToolConfig.builder().name("wait_for_workflow").build());

        assertThatThrownBy(() -> resolver.resolve(agent))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("wait_for_workflow");
    }

    @Test
    void companionDescriptionsNameTheDefaultsTheTasksUse() {
        String waitSchema = WorkflowToolResolver.COMPANION_TOOLS.get(1).getInputSchema().toString();
        String retryDescription = WorkflowToolResolver.COMPANION_TOOLS.get(3).getDescription();

        assertThat(waitSchema)
                .contains("(default " + AgentWorkflowWaitTask.DEFAULT_TIMEOUT_SECONDS + ")");
        assertThat(retryDescription).contains(AgentWorkflowRetryTask.RETRYABLE_NAMES);
        assertThat(AgentWorkflowRetryTask.RETRYABLE_NAMES)
                .isEqualTo("FAILED, TIMED_OUT, TERMINATED");
    }
}
