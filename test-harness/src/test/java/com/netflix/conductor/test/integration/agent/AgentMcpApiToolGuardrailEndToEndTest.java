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
package com.netflix.conductor.test.integration.agent;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import org.awaitility.Awaitility;
import org.conductoross.conductor.ai.agentspan.runtime.service.AgentService;
import org.conductoross.conductor.common.metadata.agent.AgentConfig;
import org.conductoross.conductor.common.metadata.agent.AgentStartRequest;
import org.conductoross.conductor.common.metadata.agent.GuardrailConfig;
import org.conductoross.conductor.common.metadata.agent.ToolConfig;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.output.Slf4jLogConsumer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import com.netflix.conductor.ConductorTestApp;
import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.tasks.TaskResult;
import com.netflix.conductor.common.run.Workflow;
import com.netflix.conductor.core.execution.AsyncSystemTaskExecutor;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.core.execution.tasks.SystemTaskRegistry;
import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask;
import com.netflix.conductor.core.utils.ExternalPayloadStorageUtils;
import com.netflix.conductor.dao.QueueDAO;
import com.netflix.conductor.service.ExecutionService;
import com.netflix.conductor.service.MetadataService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guardrails on MCP and API tools (CCOR-13882).
 *
 * <p>An MCP tool ({@code toolType: mcp}) or an API tool ({@code toolType: api}) is one tool config
 * for a whole server: an MCP server URL, or an OpenAPI spec URL. The model never calls the name of
 * that config. It calls the names of the tools that the server lists at run time ({@code
 * LIST_MCP_TOOLS}, {@code LIST_API_TOOLS}). The guardrails of such a config must check the calls
 * and the results of the tools of its server, and its {@code approval_required} must hold the calls
 * of those tools for a person.
 *
 * <p>Each test names the tool config after the server ({@code testkit_mcp}, {@code testkit_api}),
 * as the SDKs do ({@code mcp_tools}, {@code api_tools} by default), and the model calls the
 * server's tool {@code math_add}. Real engine, Redis and a real MCP server (mcp-testkit, which also
 * serves an OpenAPI surface); the test scripts the model, so no request reaches an LLM provider.
 */
@Tag("agentspan-deterministic-e2e")
@SpringBootTest(classes = ConductorTestApp.class)
@TestPropertySource(
        locations = "classpath:application-integrationtest.properties",
        properties = {
            "conductor.db.type=redis_standalone",
            "conductor.queue.type=redis_standalone",
            "conductor.app.sweeperThreadCount=1",
            "conductor.app.sweeper.sweepBatchSize=10",
            "conductor.app.sweeper.queuePopTimeout=10",
            "conductor.integrations.ai.enabled=true",
            "conductor.ai.outbound.allow-private-networks=true"
        })
class AgentMcpApiToolGuardrailEndToEndTest {

    private static final String MODEL = "openai/gpt-4o-mini";
    private static final String TESTKIT_AUTH = "mcp-tool-guardrail-e2e-key";

    /** The server's tool that the model calls. Its result for 40000 + 2 holds "40002". */
    private static final String SERVER_TOOL = "math_add";

    private static final Map<String, Object> ADD_ARGUMENTS = Map.of("a", 40000, "b", 2);

    /**
     * Above the tool count of mcp-testkit's MCP and OpenAPI surfaces together, so that discovery
     * never adds the tool filter (an LLM call before the agent's first turn).
     */
    private static final int MAX_TOOLS = 1000;

    private static final String WORKER_ID = "mcp-api-tool-guardrail-test";

    /** The custom guardrails of a test: task name → the output of the worker for an input. */
    private final Map<String, Function<Map<String, Object>, Map<String, Object>>> guardrailWorkers =
            new ConcurrentHashMap<>();

    @SuppressWarnings("resource")
    private static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:6.2-alpine"))
                    .withExposedPorts(6379);

    // The log-message wait matters: the default port check is satisfied by Docker's published-port
    // proxy before the process inside the container has bound anything.
    @SuppressWarnings("resource")
    private static final GenericContainer<?> MCP_TESTKIT =
            new GenericContainer<>(DockerImageName.parse("python:3.12-slim"))
                    .withExposedPorts(3001)
                    .withCommand(
                            "sh",
                            "-c",
                            "pip install --no-cache-dir mcp-testkit==1.1.0"
                                    + " && mcp-testkit --transport http --host 0.0.0.0 --port 3001"
                                    + " --auth "
                                    + TESTKIT_AUTH)
                    .withLogConsumer(
                            new Slf4jLogConsumer(
                                    org.slf4j.LoggerFactory.getLogger("mcp-testkit-guardrails")))
                    .waitingFor(
                            Wait.forLogMessage(".*Application startup complete.*\\n", 1)
                                    .withStartupTimeout(Duration.ofMinutes(3)));

    static {
        REDIS.start();
        MCP_TESTKIT.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("conductor.redis.availability-zone", () -> "us-east-1c");
        registry.add("conductor.redis.data-center-region", () -> "us-east-1");
        registry.add("conductor.redis.workflow-namespace-prefix", () -> "mcp-api-tool-guardrails");
        registry.add("conductor.redis.queue-namespace-prefix", () -> "mcp-api-tool-guardrails");
        registry.add(
                "conductor.redis.hosts",
                () -> "localhost:" + REDIS.getFirstMappedPort() + ":us-east-1c");
        registry.add(
                "conductor.redis-lock.serverAddress",
                () -> "redis://localhost:" + REDIS.getFirstMappedPort());
    }

    @Autowired private AgentService agentService;
    @Autowired private WorkflowExecutor workflowExecutor;
    @Autowired private ExecutionService executionService;
    @Autowired private QueueDAO queueDAO;
    @Autowired private AsyncSystemTaskExecutor asyncSystemTaskExecutor;
    @Autowired private ExternalPayloadStorageUtils externalPayloadStorageUtils;
    @Autowired private MetadataService metadataService;

    @Autowired
    @Qualifier(SystemTaskRegistry.ASYNC_SYSTEM_TASKS_QUALIFIER)
    private Set<WorkflowSystemTask> asyncSystemTasks;

    // ── MCP tools ──────────────────────────────────────────────────────────────

    /**
     * A call guardrail on an MCP tool checks the calls of its server's tools before they run. A
     * {@code raise} ends the run, and the MCP server never gets the call.
     */
    @Test
    void mcpToolCallGuardrailChecksTheCallOfAServerToolBeforeItRuns() {
        String run =
                startAgent(
                        mcpTool("testkit_mcp", regex("no_big_numbers", "input", "40000")),
                        "Add 40000 and 2");

        completeScriptedLlm(
                runToNextLlmCall(run),
                toolCallTurn(toolCall("call_1", SERVER_TOOL, "CALL_MCP_TOOL", ADD_ARGUMENTS)));
        Task next = runToNextLlmCall(run);
        Workflow workflow = executionService.getExecutionStatus(run, true);

        assertEquals(
                List.of(),
                tasksOfType(workflow, "CALL_MCP_TOOL"),
                "the call guardrail of MCP tool testkit_mcp must check the call of "
                        + SERVER_TOOL
                        + ", a tool of its server, before it runs; the MCP server got the call");
        assertCallGuardrailEndedTheRun(run, next, "no_big_numbers");
    }

    /**
     * A result guardrail on an MCP tool checks the results of its server's tools after they run. A
     * {@code raise} ends the run before the model gets the result.
     */
    @Test
    void mcpToolResultGuardrailChecksTheResultOfAServerTool() {
        String run =
                startAgent(
                        mcpTool("testkit_mcp", regex("no_big_sums", "output", "40002")),
                        "Add 40000 and 2");

        completeScriptedLlm(
                runToNextLlmCall(run),
                toolCallTurn(toolCall("call_1", SERVER_TOOL, "CALL_MCP_TOOL", ADD_ARGUMENTS)));
        Task next = runToNextLlmCall(run);
        Workflow workflow = executionService.getExecutionStatus(run, true);

        assertEquals(
                1,
                tasksOfType(workflow, "CALL_MCP_TOOL").size(),
                "the call must run: a result guardrail checks the result after the tool runs");
        assertResultGuardrailEndedTheRun(run, next, "testkit_mcp", "no_big_sums");
    }

    // ── API tools ──────────────────────────────────────────────────────────────

    /**
     * A call guardrail on an API tool checks the calls of the operations of its spec before they
     * run. A {@code raise} ends the run, and the API never gets the request.
     */
    @Test
    void apiToolCallGuardrailChecksTheCallOfAnApiOperationBeforeItRuns() {
        String run =
                startAgent(
                        apiTool("testkit_api", regex("no_big_numbers", "input", "40000")),
                        "Add 40000 and 2");

        completeScriptedLlm(
                runToNextLlmCall(run),
                toolCallTurn(toolCall("call_1", SERVER_TOOL, "HTTP", ADD_ARGUMENTS)));
        Task next = runToNextLlmCall(run);
        Workflow workflow = executionService.getExecutionStatus(run, true);

        assertEquals(
                List.of(),
                tasksOfType(workflow, "HTTP"),
                "the call guardrail of API tool testkit_api must check the call of "
                        + SERVER_TOOL
                        + ", an operation of its spec, before it runs; the API got the request");
        assertCallGuardrailEndedTheRun(run, next, "no_big_numbers");
    }

    /**
     * A result guardrail on an API tool checks the results of the operations of its spec after they
     * run. A {@code raise} ends the run before the model gets the result.
     */
    @Test
    void apiToolResultGuardrailChecksTheResultOfAnApiOperation() {
        String run =
                startAgent(
                        apiTool("testkit_api", regex("no_big_sums", "output", "40002")),
                        "Add 40000 and 2");

        completeScriptedLlm(
                runToNextLlmCall(run),
                toolCallTurn(toolCall("call_1", SERVER_TOOL, "HTTP", ADD_ARGUMENTS)));
        Task next = runToNextLlmCall(run);
        Workflow workflow = executionService.getExecutionStatus(run, true);

        List<Task> requests = tasksOfType(workflow, "HTTP");
        assertEquals(
                1,
                requests.size(),
                "the call must run: a result guardrail checks the result after the tool runs");
        assertEquals(
                Task.Status.COMPLETED,
                requests.get(0).getStatus(),
                "the API request must succeed, so that its result has 40002: "
                        + requests.get(0).getReasonForIncompletion());
        assertResultGuardrailEndedTheRun(run, next, "testkit_api", "no_big_sums");
    }

    // ── Approval ───────────────────────────────────────────────────────────────

    /**
     * {@code approval_required} on an MCP tool applies to the calls of its server's tools: the call
     * waits for a person, and runs only after the approval.
     */
    @Test
    void mcpToolThatNeedsApprovalWaitsForAPersonBeforeAServerToolRuns() {
        assertCallWaitsForApprovalThenRuns(
                mcpTool("testkit_mcp", List.of(), true), "CALL_MCP_TOOL", "MCP server");
    }

    /**
     * {@code approval_required} on an API tool applies to the calls of the operations of its spec:
     * the call waits for a person, and runs only after the approval.
     */
    @Test
    void apiToolThatNeedsApprovalWaitsForAPersonBeforeAnApiOperationRuns() {
        assertCallWaitsForApprovalThenRuns(apiTool("testkit_api", List.of(), true), "HTTP", "API");
    }

    private void assertCallWaitsForApprovalThenRuns(
            ToolConfig tool, String toolTaskType, String server) {
        String run = startAgent(tool, "Add 40000 and 2");
        completeScriptedLlm(
                runToNextLlmCall(run),
                toolCallTurn(
                        toolCall(
                                "call_1",
                                SERVER_TOOL,
                                "mcp".equals(tool.getToolType()) ? "CALL_MCP_TOOL" : "HTTP",
                                ADD_ARGUMENTS)));

        Task approval = runToApprovalOrNextLlmCall(run);
        Workflow workflow = executionService.getExecutionStatus(run, true);
        assertEquals(
                List.of(),
                tasksOfType(workflow, toolTaskType),
                tool.getName()
                        + " needs approval, so the call of "
                        + SERVER_TOOL
                        + ", a tool of its server, must wait for a person; the "
                        + server
                        + " got the call without one");
        assertNotNull(approval, "the call must wait for a person");

        completeHumanTask(approval, Map.of("approved", true));
        assertNotNull(runToNextLlmCall(run), "after the approval the model gets the result");
        assertEquals(
                1,
                tasksOfType(executionService.getExecutionStatus(run, true), toolTaskType).size(),
                "the approved call runs once");
    }

    /**
     * A person rejects the call of a server tool that needs approval: the MCP server never gets the
     * call, and the run ends through the rejection.
     */
    @Test
    void mcpToolCallThatAPersonRejectsNeverRuns() {
        String run = startAgent(mcpTool("testkit_mcp", List.of(), true), "Add 40000 and 2");
        completeScriptedLlm(
                runToNextLlmCall(run),
                toolCallTurn(toolCall("call_1", SERVER_TOOL, "CALL_MCP_TOOL", ADD_ARGUMENTS)));
        Task approval = runToApprovalOrNextLlmCall(run);
        assertNotNull(approval, "the call must wait for a person");

        completeHumanTask(approval, Map.of("approved", false, "reason", "not today"));
        Task next = runToNextLlmCall(run);
        Workflow workflow = executionService.getExecutionStatus(run, true);

        assertNull(next, "the run must end after the rejection");
        assertEquals(
                List.of(),
                tasksOfType(workflow, "CALL_MCP_TOOL"),
                "the MCP server must never get a call that a person rejected");
        assertEquals(
                "rejected",
                workflow.getVariables().get("finishReason"),
                "the run must end through the rejection: " + workflow.getVariables());
    }

    // ── Two tool configs of one server ─────────────────────────────────────────

    /**
     * Two tool configs use one MCP server, so both own its tools. A result block of one config
     * stays a block when the other config fixes the same result, whichever config comes first: each
     * config checks the original result, so the fix still holds what the block rejected.
     */
    @Test
    void resultBlockOfOneConfigWinsOverAFixOfAnotherConfigOfTheSameServer() {
        for (boolean blockFirst : List.of(true, false)) {
            String order = blockFirst ? "blocking config first" : "fixing config first";
            GuardrailConfig noBigSums = regex("no_big_sums", "output", "40002");
            noBigSums.setOnFail("retry");
            ToolConfig blocking = mcpTool("testkit_block", List.of(noBigSums), false);
            ToolConfig fixing =
                    mcpTool(
                            "testkit_fix",
                            List.of(fixGuardrail("tag", "output", text -> text + " (checked)")),
                            false);
            String run =
                    startAgent(
                            blockFirst ? List.of(blocking, fixing) : List.of(fixing, blocking),
                            "Add 40000 and 2");

            completeScriptedLlm(
                    runToNextLlmCall(run),
                    toolCallTurn(toolCall("call_1", SERVER_TOOL, "CALL_MCP_TOOL", ADD_ARGUMENTS)));
            Task next = runToNextLlmCall(run);

            assertNotNull(next, order + ": after a retry the model gets another turn");
            String messages = messagesOf(next);
            assertFalse(
                    messages.contains("40002"),
                    order + ": the model got the result that no_big_sums blocked: " + messages);
            assertTrue(
                    messages.contains("[The result of math_add was blocked by a guardrail"),
                    order + ": the model must learn that the result was blocked: " + messages);
        }
    }

    /**
     * Two tool configs use one MCP server, and each fixes the same call in another way. Each fix
     * starts from the original call, so neither holds the change of the other: the call is blocked,
     * and the MCP server never gets it.
     */
    @Test
    void callFixesOfTwoConfigsOfTheSameServerThatDifferBlockTheCall() {
        GuardrailConfig smallA = fixGuardrail("small_a", "input", t -> t.replace("40000", "400"));
        GuardrailConfig smallB =
                fixGuardrail("small_b", "input", t -> t.replace("\"b\":2", "\"b\":1"));
        String run =
                startAgent(
                        List.of(
                                mcpTool("testkit_a", List.of(smallA), false),
                                mcpTool("testkit_b", List.of(smallB), false)),
                        "Add 40000 and 2");

        completeScriptedLlm(
                runToNextLlmCall(run),
                toolCallTurn(toolCall("call_1", SERVER_TOOL, "CALL_MCP_TOOL", ADD_ARGUMENTS)));
        Task next = runToNextLlmCall(run);
        Workflow workflow = executionService.getExecutionStatus(run, true);

        assertNotNull(next, "after a blocked call the model gets another turn");
        List<Task> calls = tasksOfType(workflow, "CALL_MCP_TOOL");
        assertEquals(
                List.of(),
                calls,
                "the call must not run with one of the two fixes; it ran with "
                        + calls.stream().map(t -> t.getInputData().get("arguments")).toList());
        String blocked =
                String.valueOf(
                        ((Map<?, ?>)
                                        resultOf(workflow, "_resolve_tool_calls")
                                                .get("_blocked_calls"))
                                .get("call_1"));
        assertTrue(
                blocked.contains(smallA.getName()) && blocked.contains(smallB.getName()),
                "the model gets a tool result for call_1 that names both guardrails: " + blocked);
    }

    /**
     * Two tool configs use one MCP server. testkit_check passes the original call, and testkit_fix
     * changes it. testkit_check never checks the fixed call, so the call is blocked. Here the fixed
     * call is one that testkit_check rejects: a = 400.
     */
    @Test
    void callFixOfOneConfigBlocksTheCallWhenAnotherConfigOfTheSameServerPassedIt() {
        GuardrailConfig noSmallA = regex("no_small_a", "input", "\"a\":400[,}]");
        GuardrailConfig smallA = fixGuardrail("small_a", "input", t -> t.replace("40000", "400"));
        String run =
                startAgent(
                        List.of(
                                mcpTool("testkit_check", List.of(noSmallA), false),
                                mcpTool("testkit_fix", List.of(smallA), false)),
                        "Add 40000 and 2");

        completeScriptedLlm(
                runToNextLlmCall(run),
                toolCallTurn(toolCall("call_1", SERVER_TOOL, "CALL_MCP_TOOL", ADD_ARGUMENTS)));
        Task next = runToNextLlmCall(run);
        Workflow workflow = executionService.getExecutionStatus(run, true);

        assertNotNull(next, "after a blocked call the model gets another turn");
        List<Task> calls = tasksOfType(workflow, "CALL_MCP_TOOL");
        assertEquals(
                List.of(),
                calls,
                "testkit_check never checked the fixed call, so it must not run; it ran with "
                        + calls.stream().map(t -> t.getInputData().get("arguments")).toList());
        String blocked =
                String.valueOf(
                        ((Map<?, ?>)
                                        resultOf(workflow, "_resolve_tool_calls")
                                                .get("_blocked_calls"))
                                .get("call_1"));
        assertTrue(
                blocked.contains(smallA.getName()),
                "the model gets a tool result for call_1 that names the fix: " + blocked);
    }

    // ── D15: the error text of a failed attempt ────────────────────────────────

    /**
     * A result guardrail on an API tool checks the results of the operations of its spec, so the
     * model gets a generic text instead of the error text of a failed attempt of such an operation
     * (D15). mcp-testkit answers a sum with a non-numeric {@code a} with HTTP 400 and the error
     * text "could not convert string to float".
     *
     * <p>A failed attempt reaches the history only when the engine retries the call. Without a task
     * definition with the name of the operation, the engine does not retry it: the one attempt ends
     * as {@code COMPLETED_WITH_ERRORS} (the call is optional), and the result guardrails check its
     * output like any result. So the test registers a task definition for {@code math_add}.
     */
    @Test
    void failedAttemptsOfAnApiOperationHideTheirErrorTextWhenItsConfigChecksResults() {
        TaskDef retries = new TaskDef();
        retries.setName(SERVER_TOOL);
        retries.setRetryCount(2);
        retries.setRetryLogic(TaskDef.RetryLogic.FIXED);
        retries.setRetryDelaySeconds(0);
        retries.setResponseTimeoutSeconds(20);
        retries.setTimeoutSeconds(30);
        metadataService.registerTaskDef(List.of(retries));
        try {
            GuardrailConfig noConversionErrors = regex("no_conversion_errors", "output", "convert");
            noConversionErrors.setOnFail("retry");
            String run = startAgent(apiTool("testkit_api", noConversionErrors), "Add x and 2");

            completeScriptedLlm(
                    runToNextLlmCall(run),
                    toolCallTurn(
                            toolCall("call_1", SERVER_TOOL, "HTTP", Map.of("a", "x", "b", 2))));
            Task next = runToNextLlmCall(run);
            Workflow workflow = executionService.getExecutionStatus(run, true);

            List<Task> requests = tasksOfType(workflow, "HTTP");
            assertTrue(
                    requests.size() > 1
                            && requests.stream()
                                    .allMatch(
                                            t ->
                                                    String.valueOf(t.getReasonForIncompletion())
                                                            .contains("could not convert")),
                    "the engine must retry the request, and each attempt must fail with the error"
                            + " text of mcp-testkit: "
                            + requests.stream()
                                    .map(t -> t.getStatus() + " " + t.getReasonForIncompletion())
                                    .toList());
            assertNotNull(next, "the model gets the next turn");
            String messages = messagesOf(next);
            assertFalse(
                    messages.contains("could not convert"),
                    "the model got the error text of a failed attempt of math_add: " + messages);
            assertTrue(
                    messages.contains("The tool call failed."),
                    "the model must learn that the call failed: " + messages);
        } finally {
            metadataService.unregisterTaskDef(SERVER_TOOL);
        }
    }

    // ── Variations ─────────────────────────────────────────────────────────────

    /**
     * A {@code retry} on a call of a server tool blocks that call: it does not run, and the model
     * gets a tool result that names the guardrail. ({@code raise} ends the run before the step that
     * blocks calls, so this case needs its own test.)
     */
    @Test
    void mcpToolCallGuardrailRetryBlocksTheCallAndTellsTheModel() {
        GuardrailConfig retry = regex("no_big_numbers", "input", "40000");
        retry.setOnFail("retry");
        String run = startAgent(mcpTool("testkit_mcp", retry), "Add 40000 and 2");

        completeScriptedLlm(
                runToNextLlmCall(run),
                toolCallTurn(toolCall("call_1", SERVER_TOOL, "CALL_MCP_TOOL", ADD_ARGUMENTS)));
        Task next = runToNextLlmCall(run);
        Workflow workflow = executionService.getExecutionStatus(run, true);

        assertNotNull(next, "after a retry the model gets another turn");
        assertEquals(List.of(), tasksOfType(workflow, "CALL_MCP_TOOL"), "the call must not run");
        Map<?, ?> blocked =
                (Map<?, ?>) resultOf(workflow, "_resolve_tool_calls").get("_blocked_calls");
        assertTrue(
                String.valueOf(blocked.get("call_1")).contains("no_big_numbers"),
                "the model gets a tool result for call_1 that names the guardrail: " + blocked);
    }

    /**
     * A result guardrail that blocks the result of a server tool replaces it with a message that
     * names the tool that the model called, not the tool config.
     */
    @Test
    void mcpToolResultGuardrailBlockNamesTheServerToolThatTheModelCalled() {
        GuardrailConfig retry = regex("no_big_sums", "output", "40002");
        retry.setOnFail("retry");
        String run = startAgent(mcpTool("testkit_mcp", retry), "Add 40000 and 2");

        completeScriptedLlm(
                runToNextLlmCall(run),
                toolCallTurn(toolCall("call_1", SERVER_TOOL, "CALL_MCP_TOOL", ADD_ARGUMENTS)));
        assertNotNull(runToNextLlmCall(run), "after a retry the model gets another turn");
        Workflow workflow = executionService.getExecutionStatus(run, true);

        Map<?, ?> overrides =
                (Map<?, ?>) resultOf(workflow, "_apply_tool_results").get("_tool_result_overrides");
        assertEquals(1, overrides.size(), "one result is replaced: " + overrides);
        String replaced = String.valueOf(overrides.values().iterator().next());
        assertTrue(
                replaced.startsWith("[The result of math_add was blocked by a guardrail")
                        && replaced.contains("no_big_sums")
                        && !replaced.contains("40002"),
                "the message names math_add and the guardrail, without the result: " + replaced);
    }

    /**
     * Two tool configs can use one MCP server; discovery lists it once. The guardrails of the
     * second config still check the calls of the server's tools.
     */
    @Test
    void secondToolConfigOfAnMcpServerChecksTheCallsOfItsTools() {
        String run =
                startAgent(
                        List.of(
                                mcpTool("testkit_plain", List.of(), false),
                                mcpTool(
                                        "testkit_guarded",
                                        List.of(regex("no_big_numbers", "input", "40000")),
                                        false)),
                        "Add 40000 and 2");

        completeScriptedLlm(
                runToNextLlmCall(run),
                toolCallTurn(toolCall("call_1", SERVER_TOOL, "CALL_MCP_TOOL", ADD_ARGUMENTS)));
        Task next = runToNextLlmCall(run);

        assertEquals(
                List.of(),
                tasksOfType(executionService.getExecutionStatus(run, true), "CALL_MCP_TOOL"),
                "testkit_guarded must check the call; the MCP server got it");
        assertCallGuardrailEndedTheRun(run, next, "no_big_numbers");
    }

    /**
     * A tool name that an MCP server and an API spec both list belongs to both tool configs: the
     * guardrails of either config check its calls, whichever server runs it.
     */
    @Test
    void toolThatAnMcpServerAndAnApiSpecBothListIsCheckedByTheGuardrailsOfEither() {
        String run =
                startAgent(
                        List.of(
                                mcpTool("testkit_mcp", List.of(), false),
                                apiTool(
                                        "testkit_api",
                                        List.of(regex("no_big_numbers", "input", "40000")),
                                        false)),
                        "Add 40000 and 2");

        completeScriptedLlm(
                runToNextLlmCall(run),
                toolCallTurn(toolCall("call_1", SERVER_TOOL, "CALL_MCP_TOOL", ADD_ARGUMENTS)));
        Task next = runToNextLlmCall(run);
        Workflow workflow = executionService.getExecutionStatus(run, true);

        assertEquals(List.of(), tasksOfType(workflow, "CALL_MCP_TOOL"), "no MCP call");
        assertEquals(List.of(), tasksOfType(workflow, "HTTP"), "no API request");
        assertCallGuardrailEndedTheRun(run, next, "no_big_numbers");
    }

    /**
     * A tool config named after one of its server's tools (as some tests and users do) checks the
     * calls of that tool, as before the ownership map.
     */
    @Test
    void mcpToolConfigNamedLikeAServerToolChecksItsCalls() {
        String run =
                startAgent(
                        mcpTool(SERVER_TOOL, regex("no_big_numbers", "input", "40000")),
                        "Add 40000 and 2");

        completeScriptedLlm(
                runToNextLlmCall(run),
                toolCallTurn(toolCall("call_1", SERVER_TOOL, "CALL_MCP_TOOL", ADD_ARGUMENTS)));
        Task next = runToNextLlmCall(run);

        assertEquals(
                List.of(),
                tasksOfType(executionService.getExecutionStatus(run, true), "CALL_MCP_TOOL"),
                "the MCP server must not get the call");
        assertCallGuardrailEndedTheRun(run, next, "no_big_numbers");
    }

    // ── Assertions ─────────────────────────────────────────────────────────────

    private void assertCallGuardrailEndedTheRun(String run, Task next, String guardrail) {
        assertNull(next, "the run must end: the model must not get another turn");
        Workflow workflow = executionService.getExecutionStatus(run, false);
        assertEquals(Workflow.WorkflowStatus.FAILED, workflow.getStatus());
        assertTrue(
                String.valueOf(workflow.getReasonForIncompletion()).contains(guardrail),
                "the run must name the guardrail: " + workflow.getReasonForIncompletion());
    }

    private void assertResultGuardrailEndedTheRun(
            String run, Task next, String toolConfig, String guardrail) {
        assertNull(
                next,
                "the result guardrail of "
                        + toolConfig
                        + " must check the result of "
                        + SERVER_TOOL
                        + " and end the run; the model got another turn with the result");
        Workflow workflow = executionService.getExecutionStatus(run, false);
        assertEquals(Workflow.WorkflowStatus.FAILED, workflow.getStatus());
        assertTrue(
                String.valueOf(workflow.getReasonForIncompletion()).contains(guardrail),
                "the run must name the guardrail: " + workflow.getReasonForIncompletion());
    }

    // ── Builders ───────────────────────────────────────────────────────────────

    /** A block-mode regex guardrail that raises when its pattern matches. */
    private static GuardrailConfig regex(String name, String position, String pattern) {
        return GuardrailConfig.builder()
                .name(name)
                .guardrailType("regex")
                .position(position)
                .patterns(List.of(pattern))
                .mode("block")
                .message(name + " rejected it")
                .onFail("raise")
                .build();
    }

    /**
     * A custom guardrail with {@code on_fail: fix} that the test serves: each check fails, with
     * {@code fix} of the checked content as the fixed content. The task name is unique to the test.
     */
    private GuardrailConfig fixGuardrail(
            String prefix, String position, UnaryOperator<String> fix) {
        String taskName = prefix + "_" + UUID.randomUUID().toString().replace('-', '_');
        guardrailWorkers.put(
                taskName,
                input ->
                        Map.of(
                                "passed",
                                false,
                                "message",
                                "fixed by " + prefix,
                                "fixed_output",
                                fix.apply(String.valueOf(input.get("content")))));
        return GuardrailConfig.builder()
                .name(taskName)
                .guardrailType("custom")
                .taskName(taskName)
                .position(position)
                .onFail("fix")
                .build();
    }

    /** An MCP tool for the mcp-testkit server. */
    private static ToolConfig mcpTool(String name, GuardrailConfig guardrail) {
        return mcpTool(name, List.of(guardrail), false);
    }

    private static ToolConfig mcpTool(
            String name, List<GuardrailConfig> guardrails, boolean approvalRequired) {
        return ToolConfig.builder()
                .name(name)
                .description("Tools of the test MCP server")
                .toolType("mcp")
                .config(
                        Map.of(
                                "server_url",
                                origin() + "/mcp",
                                "max_tools",
                                MAX_TOOLS,
                                "headers",
                                Map.of("Authorization", "Bearer " + TESTKIT_AUTH)))
                .guardrails(guardrails)
                .approvalRequired(approvalRequired)
                .build();
    }

    /** An API tool for the OpenAPI surface of mcp-testkit. */
    private static ToolConfig apiTool(String name, GuardrailConfig guardrail) {
        return apiTool(name, List.of(guardrail), false);
    }

    private static ToolConfig apiTool(
            String name, List<GuardrailConfig> guardrails, boolean approvalRequired) {
        return ToolConfig.builder()
                .name(name)
                .description("Operations of the test API")
                .toolType("api")
                .config(
                        Map.of(
                                "url",
                                origin() + "/api-docs",
                                "max_tools",
                                MAX_TOOLS,
                                "headers",
                                Map.of("Authorization", "Bearer " + TESTKIT_AUTH)))
                .guardrails(guardrails)
                .approvalRequired(approvalRequired)
                .build();
    }

    @SafeVarargs
    private static Map<String, Object> toolCallTurn(Map<String, Object>... calls) {
        return Map.of("finishReason", "TOOL_CALLS", "result", "", "toolCalls", List.of(calls));
    }

    private static Map<String, Object> toolCall(
            String reference, String tool, String type, Map<String, Object> arguments) {
        return Map.of(
                "taskReferenceName",
                reference,
                "name",
                tool,
                "type",
                type,
                "inputParameters",
                arguments);
    }

    // ── Engine driver ──────────────────────────────────────────────────────────

    /** Deploys and starts an agent with this tool. Returns the execution id. */
    private String startAgent(ToolConfig tool, String prompt) {
        return startAgent(List.of(tool), prompt);
    }

    /** Deploys and starts an agent with these tools. Returns the execution id. */
    private String startAgent(List<ToolConfig> tools, String prompt) {
        String name = "agent_" + UUID.randomUUID().toString().replace('-', '_');
        agentService.deploy(
                AgentStartRequest.builder()
                        .agentConfig(
                                AgentConfig.builder()
                                        .name(name)
                                        .model(MODEL)
                                        .tools(tools)
                                        .maxTurns(5)
                                        .build())
                        .build());
        return agentService
                .start(AgentStartRequest.builder().name(name).prompt(prompt).build())
                .getExecutionId();
    }

    /**
     * Runs the engine until the agent schedules its next LLM call. Returns that task, or null when
     * the run ends first. Discovery and the tool calls run against the real MCP server.
     */
    private Task runToNextLlmCall(String workflowId) {
        AtomicReference<Task> next = new AtomicReference<>();
        Awaitility.await()
                .atMost(60, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(
                        () -> {
                            drainAsyncSystemTasksExceptLlm();
                            serveGuardrailWorkers();
                            workflowExecutor.decide(workflowId);
                            Workflow workflow =
                                    executionService.getExecutionStatus(workflowId, true);
                            if (workflow == null || workflow.getTasks() == null) {
                                return false;
                            }
                            Optional<Task> scheduled =
                                    workflow.getTasks().stream()
                                            .filter(
                                                    t ->
                                                            "LLM_CHAT_COMPLETE"
                                                                    .equals(t.getTaskType()))
                                            .filter(t -> t.getStatus() == Task.Status.SCHEDULED)
                                            .reduce((first, second) -> second);
                            if (scheduled.isPresent()) {
                                next.set(scheduled.get());
                                return true;
                            }
                            return workflow.getStatus().isTerminal();
                        });
        return next.get();
    }

    /**
     * Runs the engine until a HUMAN task waits for a person. Returns it, or null when the run ends
     * or schedules an LLM call first.
     */
    private Task runToApprovalOrNextLlmCall(String workflowId) {
        AtomicReference<Task> waiting = new AtomicReference<>();
        Awaitility.await()
                .atMost(60, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(
                        () -> {
                            drainAsyncSystemTasksExceptLlm();
                            serveGuardrailWorkers();
                            workflowExecutor.decide(workflowId);
                            Workflow workflow =
                                    executionService.getExecutionStatus(workflowId, true);
                            if (workflow == null || workflow.getTasks() == null) {
                                return false;
                            }
                            Optional<Task> human =
                                    workflow.getTasks().stream()
                                            .filter(t -> "HUMAN".equals(t.getTaskType()))
                                            .filter(t -> t.getStatus() == Task.Status.IN_PROGRESS)
                                            .findFirst();
                            if (human.isPresent()) {
                                waiting.set(human.get());
                                return true;
                            }
                            boolean llmScheduled =
                                    workflow.getTasks().stream()
                                            .anyMatch(
                                                    t ->
                                                            "LLM_CHAT_COMPLETE"
                                                                            .equals(t.getTaskType())
                                                                    && t.getStatus()
                                                                            == Task.Status
                                                                                    .SCHEDULED);
                            return llmScheduled || workflow.getStatus().isTerminal();
                        });
        return waiting.get();
    }

    /** Completes a HUMAN task with this answer, as the task API does. */
    private void completeHumanTask(Task human, Map<String, Object> answer) {
        TaskResult result = new TaskResult();
        result.setTaskId(human.getTaskId());
        result.setWorkflowInstanceId(human.getWorkflowInstanceId());
        result.setStatus(TaskResult.Status.COMPLETED);
        result.setOutputData(answer);
        workflowExecutor.updateTask(result);
    }

    /** Polls and completes the tasks of the custom guardrails of the test, as a worker would. */
    private void serveGuardrailWorkers() {
        guardrailWorkers.forEach(
                (taskName, worker) -> {
                    for (Task task : executionService.poll(taskName, WORKER_ID, 10, 0)) {
                        TaskResult result = new TaskResult(task);
                        result.setStatus(TaskResult.Status.COMPLETED);
                        result.setOutputData(worker.apply(task.getInputData()));
                        workflowExecutor.updateTask(result);
                    }
                });
    }

    private void drainAsyncSystemTasksExceptLlm() {
        for (WorkflowSystemTask task : asyncSystemTasks) {
            if ("LLM_CHAT_COMPLETE".equals(task.getTaskType())) {
                continue;
            }
            for (String taskId : queueDAO.pop(task.getTaskType(), 5, 0)) {
                asyncSystemTaskExecutor.execute(task, taskId);
            }
        }
    }

    private void completeScriptedLlm(Task llm, Map<String, Object> output) {
        assertNotNull(llm, "expected a scheduled LLM call");
        TaskResult result = new TaskResult();
        result.setTaskId(llm.getTaskId());
        result.setWorkflowInstanceId(llm.getWorkflowInstanceId());
        result.setStatus(TaskResult.Status.COMPLETED);
        result.setOutputData(output);
        workflowExecutor.updateTask(result);
    }

    /**
     * The messages that a scheduled LLM call sends to the model. Its input holds the specs of all
     * tools of mcp-testkit, which is above the task input threshold of the test server (10 KB), so
     * the engine keeps the input in the external payload storage.
     */
    private String messagesOf(Task llm) {
        String path = llm.getExternalInputPayloadStoragePath();
        Map<String, Object> input =
                path == null
                        ? llm.getInputData()
                        : externalPayloadStorageUtils.downloadPayload(path);
        assertNotNull(input.get("messages"), "the LLM call has no messages: " + input.keySet());
        return String.valueOf(input.get("messages"));
    }

    /** The {@code result} output of the task whose reference ends with {@code suffix}. */
    private static Map<?, ?> resultOf(Workflow workflow, String suffix) {
        Task task =
                workflow.getTasks().stream()
                        // Tasks in the agent loop end with the iteration: "<ref>__1".
                        .filter(
                                t ->
                                        t.getReferenceTaskName()
                                                .replaceAll("__\\d+$", "")
                                                .endsWith(suffix))
                        .reduce((first, second) -> second)
                        .orElseThrow(() -> new AssertionError("no task " + suffix));
        return (Map<?, ?>) task.getOutputData().get("result");
    }

    private static List<Task> tasksOfType(Workflow workflow, String type) {
        return workflow.getTasks().stream().filter(t -> type.equals(t.getTaskType())).toList();
    }

    private static String origin() {
        return "http://localhost:" + MCP_TESTKIT.getFirstMappedPort();
    }
}
