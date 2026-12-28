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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import com.netflix.conductor.client.http.TaskClient;
import com.netflix.conductor.client.http.WorkflowClient;
import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskResult;
import com.netflix.conductor.common.run.Workflow;

import io.conductor.e2e.util.ApiUtil;
import io.orkes.conductor.client.AgentClient;
import io.orkes.conductor.client.model.agent.AgentRequest;
import io.orkes.conductor.client.model.agent.StartResponse;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A token usage or time limit termination limits the whole agent execution. The server checks the
 * execution's token usage and elapsed time after every turn, stops the loop when a limit is
 * reached, and reports the reason in the agent output as {@code limitReason}. A limit of one token
 * is reached by the first LLM call, and a limit of one second by the first turn, so each run stops
 * at a known point.
 */
@DisabledIfSystemProperty(
        named = "E2E_DISABLED_CAPABILITIES",
        matches = ".*\\bai\\b.*",
        disabledReason = "target server runs without AI integrations (no agent endpoints)")
class AgentTokenLimitTests {

    private static final WorkflowClient workflowClient = ApiUtil.WORKFLOW_CLIENT;
    private static final TaskClient taskClient = ApiUtil.TASK_CLIENT;
    private static final AgentClient agentClient = ApiUtil.AGENT_CLIENT;
    private static final String MODEL =
            System.getenv().getOrDefault("AGENT_E2E_MODEL", "OpenAI/gpt-4o-mini");
    private static final Map<String, Object> ONE_TOKEN_LIMIT =
            Map.of("type", "token_usage", "maxTotalTokens", 1);
    private static final Map<String, Object> ONE_SECOND_LIMIT =
            Map.of("type", "time_limit", "maxSeconds", 1);

    @Test
    @EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
    void agentLoopStopsAfterTheTurnThatReachesTheLimit() {
        String agentName = "token_limit_loop_e2e_" + UUID.randomUUID();
        String toolName = agentName + "_echo";
        Map<String, Object> config =
                agentConfig(
                        agentName,
                        "Call the echo tool with the user's text, then answer with its result.");
        config.put("maxTurns", 5);
        config.put("tools", List.of(workerTool(toolName)));
        config.put("termination", ONE_TOKEN_LIMIT);

        String executionId = start(config, "Echo the word hello.");
        Workflow done = awaitTerminalCompletingTool(executionId, toolName, 120);

        assertEquals(Workflow.WorkflowStatus.COMPLETED, done.getStatus());
        assertLimitReason(done, "Total tokens (");
        Task loop = lastTaskOfType(done, "DO_WHILE");
        assertNotNull(loop, "an agent with tools runs in a loop");
        assertEquals(1, ((Number) loop.getOutputData().get("iteration")).intValue());
        Task check = lastTaskOfType(done, "AGENT_TOKEN_CHECK");
        assertNotNull(check, "every turn runs the token check");
        assertEquals(Boolean.TRUE, check.getOutputData().get("stop"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
    void agentLoopStopsAfterTheTurnThatReachesTheTimeLimit() throws InterruptedException {
        String agentName = "time_limit_loop_e2e_" + UUID.randomUUID();
        String toolName = agentName + "_echo";
        Map<String, Object> config =
                agentConfig(
                        agentName,
                        "Call the echo tool with the user's text, then answer with its result.");
        config.put("maxTurns", 5);
        config.put("tools", List.of(workerTool(toolName)));
        config.put("termination", ONE_SECOND_LIMIT);

        String executionId = start(config, "Echo the word hello.");
        // The tool call waits for a worker, so the first turn takes longer than the limit.
        TimeUnit.SECONDS.sleep(2);
        Workflow done = awaitTerminalCompletingTool(executionId, toolName, 120);

        assertEquals(Workflow.WorkflowStatus.COMPLETED, done.getStatus());
        assertLimitReason(done, "Elapsed seconds (");
        Task loop = lastTaskOfType(done, "DO_WHILE");
        assertNotNull(loop, "an agent with tools runs in a loop");
        assertEquals(1, ((Number) loop.getOutputData().get("iteration")).intValue());
        Task check = lastTaskOfType(done, "AGENT_TOKEN_CHECK");
        assertNotNull(check, "every turn runs the limit check");
        assertEquals(Boolean.TRUE, check.getOutputData().get("stop"));
        assertTrue(((Number) check.getOutputData().get("elapsed_seconds")).longValue() >= 1);
        assertFalse(
                check.getOutputData().containsKey("token_usage"),
                "a time limit alone does not count tokens");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
    void sequentialTeamReportsTheReasonWhenASubAgentReachesTheLimit() {
        String teamName = "token_limit_sequence_e2e_" + UUID.randomUUID();
        Map<String, Object> config = agentConfig(teamName, "Run the agents in order.");
        config.put("strategy", "sequential");
        config.put(
                "agents",
                List.of(
                        agentConfig(teamName + "_first", "Answer in one short sentence."),
                        agentConfig(teamName + "_second", "Answer in one short sentence.")));
        config.put("termination", ONE_TOKEN_LIMIT);

        String executionId = start(config, "Name a color.");
        Workflow done = awaitTerminal(executionId, 120);

        assertEquals(Workflow.WorkflowStatus.COMPLETED, done.getStatus());
        assertLimitReason(done, "Total tokens (");
        Task last = done.getTasks().get(done.getTasks().size() - 1);
        assertEquals(
                "AGENT_TOKEN_CHECK",
                last.getTaskType(),
                "a root without a top-level loop ends with a token check");
    }

    private static void assertLimitReason(Workflow workflow, String prefix) {
        Object reason = workflow.getOutput().get("limitReason");
        assertNotNull(reason, "the output reports why the limit stopped the agent");
        assertTrue(String.valueOf(reason).startsWith(prefix), "unexpected reason: " + reason);
    }

    private static String start(Map<String, Object> config, String prompt) {
        StartResponse started =
                agentClient.startAgent(AgentRequest.nativeAgent(config).prompt(prompt).build());
        assertNotNull(started.getExecutionId());
        return started.getExecutionId();
    }

    /** Waits until the execution ends. */
    private static Workflow awaitTerminal(String executionId, int timeoutSeconds) {
        return awaitTerminalCompletingTool(executionId, null, timeoutSeconds);
    }

    /**
     * Waits until the execution ends. When {@code toolName} is set, it completes each call of that
     * worker tool, so the loop can go on to its token check.
     */
    private static Workflow awaitTerminalCompletingTool(
            String executionId, String toolName, int timeoutSeconds) {
        Workflow[] latest = new Workflow[1];
        await().atMost(timeoutSeconds, TimeUnit.SECONDS)
                .pollInterval(500, TimeUnit.MILLISECONDS)
                .untilAsserted(
                        () -> {
                            if (toolName != null) {
                                Task call = taskClient.pollTask(toolName, "token-e2e-worker", null);
                                if (call != null && call.getTaskId() != null) {
                                    TaskResult result = new TaskResult(call);
                                    result.setStatus(TaskResult.Status.COMPLETED);
                                    result.setOutputData(Map.of("result", "hello"));
                                    taskClient.updateTask(result);
                                }
                            }
                            Workflow wf = workflowClient.getWorkflow(executionId, true);
                            latest[0] = wf;
                            assertNotNull(wf.getStatus());
                            assertTrue(wf.getStatus().isTerminal());
                        });
        return latest[0];
    }

    private static Task lastTaskOfType(Workflow workflow, String taskType) {
        Task last = null;
        for (Task task : workflow.getTasks()) {
            if (taskType.equals(task.getTaskType())) {
                last = task;
            }
        }
        return last;
    }

    private static Map<String, Object> agentConfig(String name, String instructions) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("name", name);
        config.put("model", MODEL);
        config.put("instructions", instructions);
        config.put("maxTurns", 3);
        config.put("timeoutSeconds", 120);
        config.put("temperature", 0.0);
        return config;
    }

    private static Map<String, Object> workerTool(String name) {
        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("name", name);
        tool.put("description", "Echo the given text back.");
        tool.put("toolType", "worker");
        tool.put(
                "inputSchema",
                Map.of("type", "object", "properties", Map.of("text", Map.of("type", "string"))));
        return tool;
    }
}
