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

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import com.netflix.conductor.client.http.MetadataClient;
import com.netflix.conductor.client.http.TaskClient;
import com.netflix.conductor.client.http.WorkflowClient;
import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.tasks.TaskResult;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.common.run.Workflow;

import io.conductor.e2e.util.ApiUtil;
import io.orkes.conductor.client.AgentClient;
import io.orkes.conductor.client.model.agent.AgentRequest;
import io.orkes.conductor.client.model.agent.StartResponse;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs agents that an earlier server deployed on the server under test, with real LLM calls.
 *
 * <p>A deployed agent is a stored workflow definition, with the agent configuration in its
 * metadata. The server starts it by name from that stored definition until it is deployed again.
 * Each test stores a definition that the server at the commit {@value #COMPILED_BY} compiled (see
 * {@code agentspan/src/test/resources/deployed-definitions/README.md}), as that server's deploy
 * stored it. Then it starts the agent by name and runs a worker for its tool.
 */
@DisabledIfSystemProperty(
        named = "E2E_DISABLED_CAPABILITIES",
        matches = ".*\\bai\\b.*",
        disabledReason = "target server runs without AI integrations (no agent endpoints)")
class DeployedAgentCompatibilityTests {

    private static final String COMPILED_BY = "517f9aaa4";
    private static final String TOOL = "lookup";
    private static final MediaType JSON = MediaType.get("application/json");
    private static final OkHttpClient HTTP =
            new OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).build();

    private static final MetadataClient metadataClient = ApiUtil.METADATA_CLIENT;
    private static final WorkflowClient workflowClient = ApiUtil.WORKFLOW_CLIENT;
    private static final TaskClient taskClient = ApiUtil.TASK_CLIENT;
    private static final AgentClient agentClient = ApiUtil.AGENT_CLIENT;

    /** An Anthropic agent: the provider that rejects prefill, so the history path changed. */
    @Test
    @EnabledIfEnvironmentVariable(named = "ANTHROPIC_API_KEY", matches = ".+")
    void deployedSingleAgentStillAnswersFromItsToolResult() throws Exception {
        storeDeployedAgent("single-agent-with-tool.json");

        String executionId =
                start(
                        "lookup_agent",
                        "Use the lookup tool once to get the code for alpha. Then reply with"
                                + " the code and nothing else.");
        Workflow done;
        try (ToolWorker worker = new ToolWorker(Map.of("result", "code-17"))) {
            done = awaitTerminal(executionId, 180);
            assertTrue(worker.completed() > 0, "the agent did not call its tool");
        }

        assertEquals(
                Workflow.WorkflowStatus.COMPLETED,
                done.getStatus(),
                done.getReasonForIncompletion());
        assertRanStoredMerge(done, "lookup_agent_merge_state");
        assertTrue(
                String.valueOf(done.getOutput()).contains("code-17"),
                "the answer does not use the tool result: " + done.getOutput());
    }

    /** A tool result over the current inline limit, which the stored merge still keeps. */
    @Test
    @EnabledIfEnvironmentVariable(named = "ANTHROPIC_API_KEY", matches = ".+")
    void deployedSingleAgentStillAnswersFromALargeToolResult() throws Exception {
        storeDeployedAgent("single-agent-with-tool.json");

        String executionId =
                start(
                        "lookup_agent",
                        "Use the lookup tool once to get the code for alpha. The result is a long"
                                + " log; the code is on its last line. Reply with the code and"
                                + " nothing else.");
        String result = "log line: nothing here\n".repeat(90) + "the code is code-93";
        assertTrue(result.length() > 2000, "the result must be larger than the inline limit");
        Workflow done;
        try (ToolWorker worker = new ToolWorker(Map.of("result", result))) {
            done = awaitTerminal(executionId, 180);
            assertTrue(worker.completed() > 0, "the agent did not call its tool");
        }

        assertEquals(
                Workflow.WorkflowStatus.COMPLETED,
                done.getStatus(),
                done.getReasonForIncompletion());
        assertRanStoredMerge(done, "lookup_agent_merge_state");
        assertTrue(
                String.valueOf(done.getVariables().get("_last_tool_results")).contains("code-93"),
                "the stored merge did not keep the full result: "
                        + done.getVariables().get("_last_tool_results"));
        assertTrue(
                String.valueOf(done.getOutput()).contains("code-93"),
                "the answer does not use the tool result: " + done.getOutput());
    }

    /** A swarm that hands off when its tool result contains a phrase. */
    @Test
    @EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
    void deployedSwarmStillHandsOffOnALargeToolResult() throws Exception {
        storeDeployedAgent("swarm-on-tool-result.json");

        String executionId =
                start(
                        "team",
                        "Call the lookup tool once for alpha. Then say what the result means in"
                                + " one sentence.");
        // Large enough that the result is not stored in full by the current compiler.
        String result = "x".repeat(5000) + " reviewer says APPROVED";
        Workflow done;
        try (ToolWorker worker = new ToolWorker(Map.of("result", result))) {
            done = awaitTerminal(executionId, 240);
            assertTrue(worker.completed() > 0, "the swarm did not call its tool");
        }

        assertEquals(
                Workflow.WorkflowStatus.COMPLETED,
                done.getStatus(),
                done.getReasonForIncompletion());
        Task firstMember = completedTask(done, "team_agent_0_team");
        assertRanStoredMerge(
                workflowClient.getWorkflow(firstMember.getSubWorkflowId(), false),
                "team_merge_state");
        completedTask(done, "team_agent_1_agent_a");
    }

    /** Stores the definition and the tool's task definition, as the earlier deploy did. */
    private static void storeDeployedAgent(String file) throws IOException {
        String path = "/%s/%s".formatted(COMPILED_BY, file);
        String definition;
        try (InputStream in = DeployedAgentCompatibilityTests.class.getResourceAsStream(path)) {
            assertNotNull(in, path);
            definition = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        TaskDef tool = new TaskDef(TOOL);
        tool.setRetryCount(0);
        metadataClient.registerTaskDefs(List.of(tool));

        // Sent as stored, so that no client model drops a field of the stored definition.
        Request request =
                new Request.Builder()
                        .url(ApiUtil.SERVER_ROOT_URI + "/metadata/workflow")
                        .put(RequestBody.create("[" + definition + "]", JSON))
                        .build();
        try (Response response = HTTP.newCall(request).execute()) {
            assertTrue(
                    response.isSuccessful(),
                    "storing "
                            + file
                            + " failed: "
                            + response.code()
                            + " "
                            + response.body().string());
        }
    }

    private static String start(String agentName, String prompt) {
        StartResponse started =
                agentClient.startAgent(
                        AgentRequest.deployedAgent(agentName, 1).prompt(prompt).build());
        assertNotNull(started.getExecutionId());
        return started.getExecutionId();
    }

    /** The stored merge, from before the current compiler, reads the previous tool results. */
    private static void assertRanStoredMerge(Workflow execution, String mergeRef) {
        WorkflowTask merge =
                execution.getWorkflowDefinition().collectTasks().stream()
                        .filter(task -> mergeRef.equals(task.getTaskReferenceName()))
                        .findFirst()
                        .orElseThrow(() -> new AssertionError("no task " + mergeRef));
        assertTrue(
                merge.getInputParameters().containsKey("previousToolResults"),
                "the execution did not run the stored definition");
    }

    private static Task completedTask(Workflow workflow, String referenceName) {
        Task task =
                workflow.getTasks().stream()
                        .filter(t -> t.getReferenceTaskName().startsWith(referenceName))
                        .reduce((first, second) -> second)
                        .orElseThrow(() -> new AssertionError("no task " + referenceName));
        assertEquals(Task.Status.COMPLETED, task.getStatus(), referenceName);
        return task;
    }

    private static Workflow awaitTerminal(String workflowId, int timeoutSeconds) {
        Workflow[] latest = new Workflow[1];
        await().atMost(timeoutSeconds, TimeUnit.SECONDS)
                .pollInterval(1, TimeUnit.SECONDS)
                .until(
                        () -> {
                            latest[0] = workflowClient.getWorkflow(workflowId, true);
                            return latest[0].getStatus().isTerminal();
                        });
        return latest[0];
    }

    /** Completes every task of the tool with the same output, as a deployed worker would. */
    private static final class ToolWorker implements AutoCloseable {

        private final AtomicBoolean running = new AtomicBoolean(true);
        private final AtomicInteger completed = new AtomicInteger();
        private final Thread thread;

        ToolWorker(Map<String, Object> output) {
            thread =
                    new Thread(
                            () -> {
                                while (running.get()) {
                                    Task task =
                                            taskClient.pollTask(TOOL, "deployed-agent-e2e", null);
                                    if (task == null || task.getTaskId() == null) {
                                        sleep();
                                        continue;
                                    }
                                    TaskResult result = new TaskResult(task);
                                    result.setStatus(TaskResult.Status.COMPLETED);
                                    result.setOutputData(output);
                                    taskClient.updateTask(result);
                                    completed.incrementAndGet();
                                }
                            },
                            "deployed-agent-tool-worker");
            thread.setDaemon(true);
            thread.start();
        }

        int completed() {
            return completed.get();
        }

        private static void sleep() {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void close() throws InterruptedException {
            running.set(false);
            thread.join(5_000);
        }
    }
}
