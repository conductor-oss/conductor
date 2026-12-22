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
package org.conductoross.conductor.ai.agentspan.runtime.service;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.agentspan.runtime.compiler.AgentCompiler;
import org.conductoross.conductor.ai.agentspan.runtime.normalizer.NormalizerRegistry;
import org.conductoross.conductor.ai.agentspan.runtime.util.AgentExecutionTokenUsageAggregator;
import org.conductoross.conductor.common.metadata.agent.AgentConfig;
import org.conductoross.conductor.common.metadata.agent.AgentStartRequest;
import org.conductoross.conductor.common.metadata.agent.AgentStartResponse;
import org.conductoross.conductor.common.metadata.agent.ToolConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.dao.ExecutionDAO;
import com.netflix.conductor.service.MetadataService;
import com.netflix.conductor.service.TaskService;
import com.netflix.conductor.service.WorkflowService;
import com.netflix.conductor.sqlite.dao.metadata.SqliteEventHandlerMetadataDAO;
import com.netflix.conductor.sqlite.dao.metadata.SqliteMetadataDAO;
import com.netflix.conductor.sqlite.dao.metadata.SqliteTaskMetadataDAO;
import com.netflix.conductor.sqlite.dao.metadata.SqliteWorkflowMetadataDAO;

import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Regression tests for issue #1567: re-registering (deploy) or re-starting inline an agent whose
 * incoming config does not specify tools must not wipe the tools already stored for that agent. An
 * explicit tool list (including an empty list) is authoritative and replaces the stored tools.
 *
 * <p>Wiring mirrors {@link StrandsAgentPipelineTest}: a real SQLite metadata store behind a {@link
 * MetadataService} that delegates straight to it, a real {@link AgentCompiler}, and a mocked
 * execution engine that only captures what {@link AgentService} hands it.
 */
class AgentServicePreserveAgentToolsTest {

    private static final ObjectMapper JSON = new ObjectMapperProvider().getObjectMapper();

    @TempDir Path tempDir;

    private SqliteMetadataDAO metadataStore;
    private AgentService agentService;

    @BeforeEach
    void wireTheServer() throws Exception {
        SQLiteDataSource dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + tempDir.resolve("conductor.db"));
        applySqliteSchema(dataSource);

        metadataStore =
                new SqliteMetadataDAO(
                        new SqliteTaskMetadataDAO(
                                new org.springframework.core.retry.RetryTemplate(
                                        org.springframework.core.retry.RetryPolicy.withMaxRetries(
                                                0)),
                                JSON,
                                dataSource),
                        new SqliteWorkflowMetadataDAO(
                                new org.springframework.core.retry.RetryTemplate(
                                        org.springframework.core.retry.RetryPolicy.withMaxRetries(
                                                0)),
                                JSON,
                                dataSource),
                        new SqliteEventHandlerMetadataDAO(
                                new org.springframework.core.retry.RetryTemplate(
                                        org.springframework.core.retry.RetryPolicy.withMaxRetries(
                                                0)),
                                JSON,
                                dataSource));

        WorkflowExecutor engine = mock(WorkflowExecutor.class);
        when(engine.startAgentExecution(any(), any(), any(), any()))
                .thenReturn(AgentStartResponse.builder().executionId("execution-1").build());

        WorkflowService workflowService = mock(WorkflowService.class);
        agentService =
                new AgentService(
                        new AgentCompiler(),
                        new NormalizerRegistry(List.of()),
                        mock(ExecutionDAO.class),
                        metadataStore,
                        workflowService,
                        new AgentExecutionTokenUsageAggregator(workflowService),
                        mock(TaskService.class),
                        engine,
                        mock(AgentStreamRegistry.class),
                        mock(SkillRegistryService.class),
                        writesStraightTo(metadataStore));
    }

    private static MetadataService writesStraightTo(SqliteMetadataDAO store) {
        MetadataService service = mock(MetadataService.class);
        doAnswer(
                        call -> {
                            store.createWorkflowDef(call.getArgument(0));
                            return null;
                        })
                .when(service)
                .registerWorkflowDef(any(WorkflowDef.class));
        doAnswer(
                        call -> {
                            store.updateWorkflowDef(call.getArgument(0));
                            return null;
                        })
                .when(service)
                .updateWorkflowDef(any(WorkflowDef.class));
        doAnswer(
                        call -> {
                            ((List<TaskDef>) call.getArgument(0)).forEach(store::createTaskDef);
                            return null;
                        })
                .when(service)
                .registerTaskDef(any());
        doAnswer(call -> store.updateTaskDef(call.getArgument(0)))
                .when(service)
                .updateTaskDef(any(TaskDef.class));
        return service;
    }

    private static ToolConfig workerTool(String name, String description) {
        return ToolConfig.builder().name(name).description(description).toolType("worker").build();
    }

    private static AgentConfig agent(String name, List<ToolConfig> tools) {
        AgentConfig config = new AgentConfig();
        config.setName(name);
        config.setModel("openai/gpt-4o");
        config.setInstructions("You are a helpful agent.");
        config.setTools(tools);
        return config;
    }

    private AgentStartResponse deploy(AgentConfig config) {
        AgentStartRequest request = new AgentStartRequest();
        request.setAgentConfig(config);
        return agentService.deploy(request);
    }

    @SuppressWarnings("unchecked")
    private static List<String> storedToolNames(WorkflowDef def) {
        Map<String, Object> normalized =
                (Map<String, Object>) def.getMetadata().get("normalizedAgentDef");
        if (normalized == null || !(normalized.get("tools") instanceof List<?> tools)) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (Object tool : tools) {
            names.add((String) ((Map<String, Object>) tool).get("name"));
        }
        return names;
    }

    @Test
    void redeployWithoutToolsField_preservesExistingTools() {
        AgentStartResponse first =
                deploy(
                        agent(
                                "preserve_agent",
                                List.of(
                                        workerTool("get_weather", "Get the weather."),
                                        workerTool("get_time", "Get the time."))));
        assertThat(first.getRequiredWorkers()).contains("get_weather", "get_time");
        WorkflowDef stored = metadataStore.getLatestWorkflowDef("preserve_agent").orElseThrow();
        assertThat(storedToolNames(stored)).containsExactly("get_weather", "get_time");

        // Same agent again, but the incoming config carries no tools field at all (null).
        AgentStartResponse second = deploy(agent("preserve_agent", null));

        assertThat(second.getRequiredWorkers()).contains("get_weather", "get_time");
        WorkflowDef after = metadataStore.getLatestWorkflowDef("preserve_agent").orElseThrow();
        assertThat(storedToolNames(after)).containsExactly("get_weather", "get_time");
    }

    @Test
    void startInlineAgainWithoutToolsField_preservesExistingTools() {
        AgentStartRequest first = new AgentStartRequest();
        first.setAgentConfig(
                agent("inline_agent", List.of(workerTool("lookup", "Look up a term."))));
        first.setPrompt("What is Conductor?");
        agentService.start(first);

        AgentStartRequest second = new AgentStartRequest();
        second.setAgentConfig(agent("inline_agent", null));
        second.setPrompt("And what does it do?");
        agentService.start(second);

        WorkflowDef stored = metadataStore.getLatestWorkflowDef("inline_agent").orElseThrow();
        assertThat(storedToolNames(stored)).containsExactly("lookup");
    }

    @Test
    void redeployWithExplicitEmptyTools_clearsStoredTools() {
        deploy(agent("clear_agent", List.of(workerTool("get_weather", "Get the weather."))));

        AgentStartResponse second = deploy(agent("clear_agent", List.of()));

        assertThat(second.getRequiredWorkers()).doesNotContain("get_weather");
        WorkflowDef stored = metadataStore.getLatestWorkflowDef("clear_agent").orElseThrow();
        assertThat(storedToolNames(stored)).isEmpty();
    }

    @Test
    void redeployWithExplicitTools_replacesStoredToolsAddingUpdatingAndRemoving() {
        deploy(
                agent(
                        "replace_agent",
                        List.of(
                                workerTool("get_weather", "Get the weather."),
                                workerTool("old_tool", "No longer used."))));

        // get_weather updated, old_tool removed, get_time added.
        deploy(
                agent(
                        "replace_agent",
                        List.of(
                                workerTool("get_weather", "Get the weather forecast."),
                                workerTool("get_time", "Get the time."))));

        WorkflowDef stored = metadataStore.getLatestWorkflowDef("replace_agent").orElseThrow();
        assertThat(storedToolNames(stored)).containsExactly("get_weather", "get_time");
        @SuppressWarnings("unchecked")
        Map<String, Object> normalized =
                (Map<String, Object>) stored.getMetadata().get("normalizedAgentDef");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tools = (List<Map<String, Object>>) normalized.get("tools");
        assertThat(tools.get(0)).containsEntry("description", "Get the weather forecast.");
    }

    @Test
    void redeployWithoutTools_preservesUnrelatedWorkflowMetadata() {
        deploy(agent("metadata_agent", List.of(workerTool("lookup", "Look up a term."))));

        WorkflowDef stored = metadataStore.getLatestWorkflowDef("metadata_agent").orElseThrow();
        Map<String, Object> metadata = new LinkedHashMap<>(stored.getMetadata());
        metadata.put("custom_owner_note", "team-x");
        stored.setMetadata(metadata);
        metadataStore.updateWorkflowDef(stored);

        deploy(agent("metadata_agent", null));

        WorkflowDef after = metadataStore.getLatestWorkflowDef("metadata_agent").orElseThrow();
        assertThat(after.getMetadata()).containsEntry("custom_owner_note", "team-x");
        assertThat(storedToolNames(after)).containsExactly("lookup");
    }

    @Test
    void redeployWithoutTools_preservesSubAgentTools() {
        AgentConfig sub = agent("worker_agent", List.of(workerTool("lookup", "Look up a term.")));
        AgentConfig parent = agent("coordinator", null);
        parent.setAgents(List.of(sub));
        deploy(parent);

        AgentConfig subAgain = agent("worker_agent", null);
        AgentConfig parentAgain = agent("coordinator", null);
        parentAgain.setAgents(List.of(subAgain));
        deploy(parentAgain);

        WorkflowDef stored = metadataStore.getLatestWorkflowDef("coordinator").orElseThrow();
        @SuppressWarnings("unchecked")
        Map<String, Object> normalized =
                (Map<String, Object>) stored.getMetadata().get("normalizedAgentDef");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> subs = (List<Map<String, Object>>) normalized.get("agents");
        assertThat(subs).hasSize(1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> subTools = (List<Map<String, Object>>) subs.get(0).get("tools");
        assertThat(subTools).extracting(t -> t.get("name")).containsExactly("lookup");
    }

    @Test
    void firstDeployWithoutTools_storesNoToolsAndLeavesPlainWorkflowsUntouched() {
        WorkflowDef plain = new WorkflowDef();
        plain.setName("plain_flow");
        plain.setVersion(1);
        plain.setTasks(List.of());
        metadataStore.createWorkflowDef(plain);

        deploy(agent("toolless_agent", null));

        WorkflowDef stored = metadataStore.getLatestWorkflowDef("toolless_agent").orElseThrow();
        assertThat(storedToolNames(stored)).isEmpty();
        WorkflowDef plainAfter = metadataStore.getLatestWorkflowDef("plain_flow").orElseThrow();
        assertThat(plainAfter.getName()).isEqualTo("plain_flow");
        assertThat(plainAfter.getMetadata()).isEmpty();
    }

    private static void applySqliteSchema(SQLiteDataSource dataSource) throws Exception {
        String sql;
        try (var is =
                AgentServicePreserveAgentToolsTest.class.getResourceAsStream(
                        "/db/migration_sqlite/V1__initial_schema.sql")) {
            sql = new String(is.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            for (String part : sql.replaceAll("(?m)^\\s*--.*$", "").split(";")) {
                if (!part.isBlank()) {
                    statement.execute(part);
                }
            }
        }
    }
}
