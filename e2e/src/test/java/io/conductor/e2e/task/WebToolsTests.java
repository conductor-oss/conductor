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
package io.conductor.e2e.task;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import com.netflix.conductor.client.http.MetadataClient;
import com.netflix.conductor.client.http.WorkflowClient;
import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.workflow.StartWorkflowRequest;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.common.run.Workflow;

import io.conductor.e2e.util.ApiUtil;
import io.orkes.conductor.client.AgentClient;
import io.orkes.conductor.client.model.agent.AgentRequest;
import io.orkes.conductor.client.model.agent.AgentStatusResponse;
import io.orkes.conductor.client.model.agent.StartResponse;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code WEB_FETCH} and {@code WEB_SEARCH} system tasks, run by a workflow and by an agent's
 * {@code web_fetch} and {@code web_search} tools.
 *
 * <p>{@code WEB_FETCH} needs no model, so its tests need only outbound internet access. The {@code
 * WEB_SEARCH} and agent tests call a live provider and skip when its API key is not set.
 */
@DisabledIfSystemProperty(
        named = "E2E_DISABLED_CAPABILITIES",
        matches = ".*\\bai\\b.*",
        disabledReason = "target server runs without AI integrations")
class WebToolsTests {

    private static final MetadataClient metadataClient = ApiUtil.METADATA_CLIENT;
    private static final WorkflowClient workflowClient = ApiUtil.WORKFLOW_CLIENT;
    private static final AgentClient agentClient = ApiUtil.AGENT_CLIENT;

    /** This project's README, served as plain text by GitHub. */
    private static final String README_URL =
            "https://raw.githubusercontent.com/conductor-oss/conductor/main/README.md";

    /** A PDF that has been online, unchanged, for years: "Attention Is All You Need". */
    private static final String PDF_URL = "https://arxiv.org/pdf/1706.03762";

    @BeforeAll
    static void registerTaskDefs() {
        for (String name : List.of("WEB_FETCH", "WEB_SEARCH")) {
            TaskDef def = new TaskDef(name);
            def.setRetryCount(0);
            def.setTimeoutSeconds(120);
            def.setOwnerEmail("web-tools-e2e@conductor.test");
            try {
                metadataClient.registerTaskDefs(List.of(def));
            } catch (Exception ignored) {
                // already registered by a prior run against this server
            }
        }
    }

    @Test
    void webFetchReadsAPublicPage() {
        Map<String, Object> output =
                runOneTask("web_tools_e2e_fetch_page", "WEB_FETCH", Map.of("url", README_URL));

        assertEquals(null, output.get("error"), "output: " + output);
        assertTrue(output.get("text").toString().contains("Conductor"), "output: " + output);
    }

    @Test
    void webFetchFindsTheLinesThatMentionWordsInAPdf() {
        Map<String, Object> output =
                runOneTask(
                        "web_tools_e2e_fetch_pdf",
                        "WEB_FETCH",
                        Map.of("url", PDF_URL, "find", "Scaled Dot-Product Attention"));

        assertEquals(null, output.get("error"), "output: " + output);
        assertTrue(
                output.get("text").toString().contains("Scaled Dot-Product Attention"),
                "output: " + output);
    }

    @Test
    void webFetchRefusesTheCloudMetadataService() {
        Map<String, Object> output =
                runOneTask(
                        "web_tools_e2e_fetch_metadata",
                        "WEB_FETCH",
                        Map.of("url", "http://169.254.169.254/latest/meta-data/"));

        assertNotNull(output.get("error"), "output: " + output);
        assertTrue(output.get("error").toString().contains("blocked"), "output: " + output);
        assertFalse(output.containsKey("text"), "output: " + output);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
    void webSearchReturnsResultsFromOpenAi() {
        assertSearchResults("openai", "gpt-4.1-mini");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "ANTHROPIC_API_KEY", matches = ".+")
    void webSearchReturnsResultsFromAnthropic() {
        assertSearchResults("anthropic", "claude-haiku-4-5");
    }

    @Test
    void anAgentWhoseSearchModelHasNoBuiltInSearchIsRejectedAtDeploy() {
        Map<String, Object> config =
                agentConfig(
                        "web_search_rejected_e2e",
                        "mistral/mistral-large-latest",
                        Map.of("name", "search", "toolType", "web_search"));

        Exception e =
                assertThrows(
                        Exception.class,
                        () -> agentClient.deployAgent(AgentRequest.nativeAgent(config).build()));
        assertTrue(e.getMessage().contains("no built-in web search"), e.getMessage());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
    void anAgentReadsAPageWithItsWebFetchTool() {
        Map<String, Object> config =
                agentConfig(
                        "web_fetch_agent_e2e",
                        "openai/gpt-4o-mini",
                        Map.of("name", "fetch", "toolType", "web_fetch"));

        StartResponse started =
                agentClient.startAgent(
                        AgentRequest.nativeAgent(config)
                                .prompt(
                                        "Use the fetch tool to read "
                                                + README_URL
                                                + " and tell me in one sentence what the project"
                                                + " is.")
                                .build());

        AgentStatusResponse status = awaitAgentComplete(started.getExecutionId(), 120);
        assertEquals("COMPLETED", status.getStatus(), "status: " + status);
        Workflow execution = workflowClient.getWorkflow(started.getExecutionId(), true);
        List<Task> fetches =
                collectTasks(execution).stream()
                        .filter(t -> "WEB_FETCH".equals(t.getTaskType()))
                        .toList();
        assertFalse(fetches.isEmpty(), "the agent must call its web_fetch tool");
        assertEquals(Task.Status.COMPLETED, fetches.get(0).getStatus());
        assertTrue(
                String.valueOf(fetches.get(0).getOutputData().get("text")).contains("Conductor"),
                "fetch output: " + fetches.get(0).getOutputData());
    }

    private static void assertSearchResults(String provider, String model) {
        Map<String, Object> output =
                runOneTask(
                        "web_tools_e2e_search_" + provider,
                        "WEB_SEARCH",
                        Map.of(
                                "llmProvider",
                                provider,
                                "model",
                                model,
                                "query",
                                "Conductor OSS workflow orchestration GitHub repository",
                                "maxResults",
                                3));

        assertEquals(null, output.get("error"), "output: " + output);
        List<?> results = (List<?>) output.get("results");
        assertFalse(results.isEmpty(), "output: " + output);
        assertTrue(results.size() <= 3, "output: " + output);
        for (Object result : results) {
            String url = String.valueOf(((Map<?, ?>) result).get("url"));
            assertTrue(url.startsWith("http"), "output: " + output);
        }
    }

    private static Map<String, Object> agentConfig(
            String name, String model, Map<String, Object> tool) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("name", name);
        config.put("model", model);
        config.put("instructions", "You are a concise test agent. Use your tools when asked.");
        config.put("tools", List.of(tool));
        config.put("maxTurns", 4);
        config.put("timeoutSeconds", 120);
        config.put("temperature", 0.0);
        return config;
    }

    /**
     * Registers a workflow with one task of the given type, runs it and returns the task's output.
     * Each test uses its own fixed name, so a rerun overwrites the definition.
     */
    private static Map<String, Object> runOneTask(
            String name, String taskType, Map<String, Object> input) {
        WorkflowTask task = new WorkflowTask();
        task.setName(taskType);
        task.setTaskReferenceName("tool");
        task.setType(taskType);
        task.setInputParameters(input);
        WorkflowDef def = new WorkflowDef();
        def.setName(name);
        def.setVersion(1);
        def.setOwnerEmail("web-tools-e2e@conductor.test");
        def.setTasks(List.of(task));
        metadataClient.updateWorkflowDefs(List.of(def));

        StartWorkflowRequest request = new StartWorkflowRequest();
        request.setName(name);
        request.setVersion(1);
        String workflowId = workflowClient.startWorkflow(request);

        Workflow[] latest = new Workflow[1];
        await().atMost(120, TimeUnit.SECONDS)
                .pollInterval(500, TimeUnit.MILLISECONDS)
                .untilAsserted(
                        () -> {
                            latest[0] = workflowClient.getWorkflow(workflowId, true);
                            assertTrue(latest[0].getStatus().isTerminal());
                        });
        assertEquals(
                Workflow.WorkflowStatus.COMPLETED,
                latest[0].getStatus(),
                "tasks: " + latest[0].getTasks());
        return latest[0].getTasks().get(0).getOutputData();
    }

    private static AgentStatusResponse awaitAgentComplete(String executionId, int seconds) {
        AgentStatusResponse[] latest = new AgentStatusResponse[1];
        await().atMost(seconds, TimeUnit.SECONDS)
                .pollInterval(1, TimeUnit.SECONDS)
                .untilAsserted(
                        () -> {
                            latest[0] = agentClient.getAgentStatus(executionId);
                            assertTrue(latest[0].isComplete());
                        });
        return latest[0];
    }

    /** The tasks of a workflow and of every sub-workflow it ran. */
    private static List<Task> collectTasks(Workflow workflow) {
        List<Task> tasks = new ArrayList<>();
        for (Task task : workflow.getTasks()) {
            tasks.add(task);
            if (task.getSubWorkflowId() != null && !task.getSubWorkflowId().isBlank()) {
                tasks.addAll(
                        collectTasks(workflowClient.getWorkflow(task.getSubWorkflowId(), true)));
            }
        }
        return tasks;
    }
}
