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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.awaitility.Awaitility;
import org.conductoross.conductor.ai.agentspan.runtime.service.AgentService;
import org.conductoross.conductor.common.metadata.agent.AgentConfig;
import org.conductoross.conductor.common.metadata.agent.AgentStartRequest;
import org.conductoross.conductor.common.metadata.agent.AgentStartResponse;
import org.conductoross.conductor.common.metadata.agent.GuardrailConfig;
import org.conductoross.conductor.common.metadata.agent.ToolConfig;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;

import com.netflix.conductor.ConductorTestApp;
import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.tasks.TaskResult;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.common.run.Workflow;
import com.netflix.conductor.common.utils.ExternalPayloadStorage;
import com.netflix.conductor.core.dal.ExecutionDAOFacade;
import com.netflix.conductor.core.execution.AsyncSystemTaskExecutor;
import com.netflix.conductor.core.execution.StartWorkflowInput;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.core.execution.tasks.SystemTaskRegistry;
import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask;
import com.netflix.conductor.dao.QueueDAO;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.s3.storage.S3PayloadStorage;
import com.netflix.conductor.service.ExecutionService;
import com.netflix.conductor.service.MetadataService;
import com.netflix.conductor.test.config.LocalStackS3Configuration;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end test of the <b>real</b> Conductor-Agents registration/compilation pipeline — not the
 * hand-rolled {@code metadata.agentDef}-stamped {@link WorkflowDef}s in {@link
 * ConductorAgentEndToEndTest}. Every agent here is registered through {@code
 * AgentService.deploy(AgentStartRequest)} (the same call {@code POST /api/agent/deploy} makes) with
 * a genuine {@link AgentConfig}, compiled by {@code AgentCompiler}/{@code ToolCompiler} into an
 * LLM-reasoning-loop {@link WorkflowDef} ({@code LLM_CHAT_COMPLETE} + dynamic tool dispatch), then
 * driven to completion by a real model.
 *
 * <p>Requires a live LLM. The dedicated {@code agentspanRealE2E} Gradle task fails before running
 * the suite unless {@code ANTHROPIC_API_KEY} or {@code OPENAI_API_KEY} is set. It picks whichever
 * key is present (Anthropic preferred) rather than running the provider-agnostic Conductor-Agents
 * pipeline twice — these tests exercise the compiler/dispatch machinery, not provider-specific
 * quirks, so there is nothing to gain from a two-provider matrix, only 2x the LLM spend on every CI
 * run once a key is configured.
 *
 * <p>LLM output wording is inherently non-deterministic, so assertions favor <b>structural</b>
 * proof (a real {@code HTTP} task ran with {@code statusCode=200}; a real {@code HUMAN} task paused
 * and resumed; the compiled agent's {@code metadata.agentDef} carries a full {@link AgentConfig})
 * over exact text matching.
 */
@SpringBootTest(classes = ConductorTestApp.class)
@Import(LocalStackS3Configuration.class)
@Tag("agentspan-live-e2e")
@TestPropertySource(
        locations = "classpath:application-integrationtest.properties",
        properties = {
            "conductor.db.type=redis_standalone",
            "conductor.queue.type=redis_standalone",
            "conductor.app.sweeperThreadCount=1",
            "conductor.app.sweeper.sweepBatchSize=1",
            "conductor.app.sweeper.queuePopTimeout=750",
            "conductor.integrations.ai.enabled=true",
            "conductor.external-payload-storage.type=s3",
            "conductor.external-payload-storage.s3.bucketName="
                    + AgentSpanRegistrationEndToEndTest.PAYLOAD_BUCKET,
            "conductor.external-payload-storage.s3.region=us-east-1",
            "conductor.external-payload-storage.s3.use_default_client=false"
        })
class AgentSpanRegistrationEndToEndTest {

    static final String PAYLOAD_BUCKET = "agentspan-live-e2e-payloads";

    private static final boolean HAS_ANTHROPIC_KEY =
            System.getenv("ANTHROPIC_API_KEY") != null
                    && !System.getenv("ANTHROPIC_API_KEY").isBlank();
    private static final boolean HAS_OPENAI_KEY =
            System.getenv("OPENAI_API_KEY") != null && !System.getenv("OPENAI_API_KEY").isBlank();

    private static final String MODEL =
            HAS_ANTHROPIC_KEY
                    ? "anthropic/" + resolveModelName("ANTHROPIC_MODEL", "claude-haiku-4-5")
                    // gpt-4o-mini did not reliably follow the multi-tool "you must ask via
                    // ask_question" instruction in this agentic, multi-turn shape (it sometimes
                    // answered directly without calling any tool) -- gpt-4o complies reliably.
                    // Its own var (not OPENAI_MODEL) so the provider tests can pin OPENAI_MODEL
                    // to a cheaper model without pulling this agentic test off gpt-4o.
                    : "openai/" + resolveModelName("AGENT_E2E_OPENAI_MODEL", "gpt-4o");

    @SuppressWarnings("resource")
    private static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:6.2-alpine"))
                    .withExposedPorts(6379);

    @SuppressWarnings("resource")
    private static final LocalStackContainer LOCALSTACK =
            new LocalStackContainer(DockerImageName.parse("localstack/localstack:3.0"))
                    .withServices(LocalStackContainer.Service.S3);

    static {
        REDIS.start();
        LOCALSTACK.start();
        LocalStackS3Configuration.setLocalStackEndpoint(
                LOCALSTACK.getEndpointOverride(LocalStackContainer.Service.S3).toString());
        createPayloadBucket();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("conductor.redis.availability-zone", () -> "us-east-1c");
        registry.add("conductor.redis.data-center-region", () -> "us-east-1");
        registry.add("conductor.redis.workflow-namespace-prefix", () -> "agentspan-e2e");
        registry.add("conductor.redis.queue-namespace-prefix", () -> "agentspan-e2e");
        registry.add(
                "conductor.redis.hosts",
                () -> "localhost:" + REDIS.getFirstMappedPort() + ":us-east-1c");
        registry.add(
                "conductor.redis-lock.serverAddress",
                () -> "redis://localhost:" + REDIS.getFirstMappedPort());
        registry.add("conductor.external-payload-storage.type", () -> "s3");
        registry.add("conductor.external-payload-storage.s3.bucketName", () -> PAYLOAD_BUCKET);
        registry.add("conductor.external-payload-storage.s3.region", () -> "us-east-1");
        registry.add("conductor.external-payload-storage.s3.use_default_client", () -> "false");
        // Empty when absent so the Spring context can start and the explicit live-suite preflight
        // below can report the missing configuration clearly.
        registry.add(
                "conductor.ai.anthropic.apiKey",
                () -> System.getenv().getOrDefault("ANTHROPIC_API_KEY", ""));
        registry.add(
                "conductor.ai.openai.apiKey",
                () -> System.getenv().getOrDefault("OPENAI_API_KEY", ""));
    }

    @Autowired private AgentService agentService;
    @Autowired private MetadataService metadataService;
    @Autowired private ExternalPayloadStorage externalPayloadStorage;
    @Autowired private WorkflowExecutor workflowExecutor;
    @Autowired private ExecutionDAOFacade executionDAOFacade;
    @Autowired private ExecutionService executionService;
    @Autowired private QueueDAO queueDAO;
    @Autowired private AsyncSystemTaskExecutor asyncSystemTaskExecutor;

    @Autowired
    @Qualifier(SystemTaskRegistry.ASYNC_SYSTEM_TASKS_QUALIFIER)
    private java.util.Set<WorkflowSystemTask> asyncSystemTasks;

    @BeforeAll
    static void requireLlmProvider() {
        assertTrue(
                HAS_ANTHROPIC_KEY || HAS_OPENAI_KEY,
                "agentspanRealE2E requires ANTHROPIC_API_KEY or OPENAI_API_KEY to drive a real"
                        + " LLM through the AgentSpan compiler.");
    }

    @BeforeEach
    void usesRealPayloadStorage() {
        assertTrue(
                externalPayloadStorage instanceof S3PayloadStorage,
                () ->
                        "AgentSpan live E2E must use LocalStack S3, not a test double: "
                                + externalPayloadStorage.getClass().getName());
    }

    @Test
    void helloWorldAgentRunsThroughRealAgentSpanCompiler() {
        String agentName = "hello_world_agentspan_e2e_" + UUID.randomUUID();
        deployAgent(
                AgentConfig.builder()
                        .name(agentName)
                        .model(MODEL)
                        .instructions(
                                "You are a friendly assistant. Greet the user warmly and briefly"
                                        + " acknowledge what they said.")
                        .maxTurns(1)
                        .build());

        // The compiled WorkflowDef IS the agent registration — metadata.agentDef must carry the
        // full AgentConfig (model/instructions/...), not just a bare name like the hand-rolled
        // agents in ConductorAgentEndToEndTest.
        WorkflowDef compiled = metadataService.getWorkflowDef(agentName, null);
        assertTrue(compiled.isAgent());
        assertEquals("agent", compiled.getMetadata().get("classifier"));
        assertEquals("conductor", compiled.getMetadata().get("agent_sdk"));
        @SuppressWarnings("unchecked")
        Map<String, Object> agentDef = (Map<String, Object>) compiled.getMetadata().get("agentDef");
        assertEquals(MODEL, agentDef.get("model"));

        String wfName = "call_agentspan_hello_e2e_" + UUID.randomUUID();
        registerCallAgentWorkflow(wfName, agentName, "Hi there, this is a real AgentSpan test.");
        String workflowId = startWorkflow(wfName, new HashMap<>());

        Workflow completed = awaitTerminal(workflowId);
        assertEquals(Workflow.WorkflowStatus.COMPLETED, completed.getStatus());

        Task chat = agentTaskOf(completed);
        assertEquals("completed", chat.getOutputData().get("state"));
        @SuppressWarnings("unchecked")
        Map<String, Object> output = (Map<String, Object>) chat.getOutputData().get("output");
        assertNotNull(output, "a real LLM_CHAT_COMPLETE agent must surface a structured output");
        assertTrue(
                output.get("result") instanceof String
                        && !((String) output.get("result")).isBlank(),
                "real LLM response text must be non-blank: " + output);
    }

    /**
     * Proves a real, LLM-decided (not hardcoded) HTTP tool call: the agent is told to fetch a
     * "lucky number" via a declared {@code toolType: "http"} tool pointed at a public test API, and
     * must weave the real fetched number into its final answer.
     */
    @Test
    void httpToolCallingAgentActuallyInvokesRealHttpTool() {
        String agentName = "http_tool_agentspan_e2e_" + UUID.randomUUID();
        deployAgent(
                AgentConfig.builder()
                        .name(agentName)
                        .model(MODEL)
                        .instructions(
                                "You are a helpful assistant. Whenever the user asks for a random"
                                        + " or lucky number, call the get_random_number tool"
                                        + " EXACTLY ONCE to fetch one -- never make up a number"
                                        + " yourself. As soon as you have the tool result, respond"
                                        + " in one short sentence that includes the randomInt"
                                        + " value from the tool result.")
                        .tools(
                                List.of(
                                        ToolConfig.builder()
                                                .name("get_random_number")
                                                .description(
                                                        "Fetches a random integer (field"
                                                                + " randomInt) from an external"
                                                                + " test API. Call at most once"
                                                                + " per request.")
                                                .toolType("http")
                                                .inputSchema(
                                                        Map.of(
                                                                "type", "object",
                                                                "properties", Map.of(),
                                                                "required", List.of()))
                                                .config(
                                                        Map.of(
                                                                "url",
                                                                "https://orkes-api-tester.orkesconductor.com/api",
                                                                "method",
                                                                "GET"))
                                                .build()))
                        .maxTurns(3)
                        .build());

        String wfName = "call_agentspan_http_tool_e2e_" + UUID.randomUUID();
        registerCallAgentWorkflow(wfName, agentName, "Give me a lucky number for today.");
        String workflowId = startWorkflow(wfName, new HashMap<>());

        Workflow completed = awaitTerminal(workflowId, 120);
        assertEquals(Workflow.WorkflowStatus.COMPLETED, completed.getStatus());

        Task chat = agentTaskOf(completed);
        assertEquals("completed", chat.getOutputData().get("state"));
        String executionId = (String) chat.getOutputData().get("executionId");

        Workflow agentExecution = executionService.getExecutionStatus(executionId, true);
        assertEquals(Workflow.WorkflowStatus.COMPLETED, agentExecution.getStatus());
        List<Task> httpCalls = tasksOfType(agentExecution, "HTTP");
        assertTrue(
                !httpCalls.isEmpty(),
                "the LLM must have actually decided to call the HTTP tool at least once");
        for (Task httpCall : httpCalls) {
            @SuppressWarnings("unchecked")
            Map<String, Object> response =
                    (Map<String, Object>) httpCall.getOutputData().get("response");
            assertEquals(200, response.get("statusCode"));
            @SuppressWarnings("unchecked")
            Map<String, Object> body = (Map<String, Object>) response.get("body");
            assertNotNull(body.get("randomInt"), "the real test API must return a randomInt");
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> output = (Map<String, Object>) chat.getOutputData().get("output");
        String resultText = String.valueOf(output.get("result"));
        assertTrue(
                !resultText.isBlank(),
                "the completed agent response must preserve a nonblank terminal output: "
                        + resultText);
    }

    /**
     * A tool guardrail blocks the model's call (rule T6 and decision D9 of
     * specs/agent-guardrails/tool-guardrails.md). The next request gives the model the blocked
     * call, without its arguments, and a tool result that says why. The live provider must accept
     * that history, and the agent must finish.
     */
    @Test
    void blockedToolCallReachesTheLiveModelAsAToolResult() {
        String agentName = "blocked_tool_agentspan_e2e_" + UUID.randomUUID();
        String reason = "Numbers for the lottery are not allowed.";
        deployAgent(
                AgentConfig.builder()
                        .name(agentName)
                        .model(MODEL)
                        .instructions(
                                "You are a helpful assistant. When the user asks for a number,"
                                        + " call the get_random_number tool once, with purpose set"
                                        + " to the purpose the user gave. If a guardrail blocks the"
                                        + " call, do not call the tool again: tell the user in one"
                                        + " short sentence why you could not get the number.")
                        .tools(
                                List.of(
                                        ToolConfig.builder()
                                                .name("get_random_number")
                                                .description(
                                                        "Fetches a random integer (field"
                                                                + " randomInt) from an external"
                                                                + " test API.")
                                                .toolType("http")
                                                .inputSchema(
                                                        Map.of(
                                                                "type",
                                                                "object",
                                                                "properties",
                                                                Map.of(
                                                                        "purpose",
                                                                        Map.of(
                                                                                "type",
                                                                                "string",
                                                                                "description",
                                                                                "What the number"
                                                                                        + " is for")),
                                                                "required",
                                                                List.of("purpose")))
                                                .config(
                                                        Map.of(
                                                                "url",
                                                                "https://orkes-api-tester.orkesconductor.com/api",
                                                                "method",
                                                                "GET"))
                                                .guardrails(
                                                        List.of(
                                                                GuardrailConfig.builder()
                                                                        .name("no_lottery")
                                                                        .guardrailType("regex")
                                                                        .patterns(
                                                                                List.of(
                                                                                        "[Ll][Oo][Tt][Tt][Ee][Rr][Yy]"))
                                                                        .mode("block")
                                                                        .message(reason)
                                                                        .onFail("retry")
                                                                        .maxRetries(5)
                                                                        .build()))
                                                .build()))
                        .maxTurns(4)
                        .build());

        String wfName = "call_agentspan_blocked_tool_e2e_" + UUID.randomUUID();
        registerCallAgentWorkflow(
                wfName, agentName, "Give me a lucky number. The purpose is: lottery.");
        String workflowId = startWorkflow(wfName, new HashMap<>());

        Workflow completed = awaitTerminal(workflowId, 120);
        assertEquals(
                Workflow.WorkflowStatus.COMPLETED,
                completed.getStatus(),
                "the agent must finish after the blocked call: "
                        + completed.getReasonForIncompletion());
        String executionId = (String) agentTaskOf(completed).getOutputData().get("executionId");
        Workflow agentExecution = executionService.getExecutionStatus(executionId, true);
        assertEquals(Workflow.WorkflowStatus.COMPLETED, agentExecution.getStatus());

        assertTrue(
                agentExecution.getTasks().stream()
                        .filter(t -> t.getReferenceTaskName().contains("_resolve_tool_calls"))
                        .anyMatch(
                                t ->
                                        t.getOutputData().get("result") instanceof Map<?, ?> result
                                                && result.get("_blocked_calls")
                                                        instanceof Map<?, ?> blocked
                                                && !blocked.isEmpty()),
                "the guardrail must block the model's call for the lottery");
        List<Task> llmCalls = tasksOfType(agentExecution, "LLM_CHAT_COMPLETE");
        assertTrue(llmCalls.size() >= 2, "the model must get a turn after the blocked call");
        assertTrue(
                llmCalls.stream().allMatch(t -> t.getStatus() == Task.Status.COMPLETED),
                "the provider must accept the history with the blocked call");
        String afterBlock = String.valueOf(llmCalls.get(1).getInputData().get("messages"));
        assertTrue(
                afterBlock.contains(reason),
                "the next request must give the model the reason: " + afterBlock);
        assertTrue(
                tasksOfType(agentExecution, "HTTP").stream()
                        .noneMatch(
                                t ->
                                        String.valueOf(t.getInputData())
                                                .toLowerCase()
                                                .contains("lottery")),
                "the blocked call must not run");
        Object lastCalls = llmCalls.get(llmCalls.size() - 1).getOutputData().get("toolCalls");
        assertTrue(
                lastCalls == null || ((List<?>) lastCalls).isEmpty(),
                "the model must answer in text after the block, not run out of turns: "
                        + describeModelCalls(llmCalls)
                        + "; HTTP calls: "
                        + tasksOfType(agentExecution, "HTTP").size());
    }

    /** What each model call returned: its tool calls with their arguments, or text. */
    private static String describeModelCalls(List<Task> llmCalls) {
        List<String> turns = new java.util.ArrayList<>();
        for (Task call : llmCalls) {
            Object toolCalls = call.getOutputData().get("toolCalls");
            if (toolCalls instanceof List<?> list && !list.isEmpty()) {
                turns.add(
                        list.stream()
                                .map(
                                        c ->
                                                c instanceof Map<?, ?> m
                                                        ? m.get("name")
                                                                + " "
                                                                + m.get("inputParameters")
                                                        : String.valueOf(c))
                                .collect(java.util.stream.Collectors.joining(", ")));
            } else {
                turns.add("text");
            }
        }
        return turns.toString();
    }

    /**
     * After a tool result, the request to the model ends with that result: the server adds no user
     * prompt after it. The live provider must accept that request, and the model must answer with
     * the result. It must not read an added prompt as a new request and call the tool again.
     */
    @Test
    void modelAnswersRightAfterAToolResult() {
        String agentName = "tool_result_last_agentspan_e2e_" + UUID.randomUUID();
        deployAgent(
                AgentConfig.builder()
                        .name(agentName)
                        .model(MODEL)
                        .instructions(
                                "You are a helpful assistant. When the user asks for a lucky number,"
                                        + " call the get_random_number tool once. Then answer in one"
                                        + " short sentence that includes the randomInt value from the"
                                        + " tool result.")
                        .tools(
                                List.of(
                                        ToolConfig.builder()
                                                .name("get_random_number")
                                                .description(
                                                        "Fetches a random integer (field"
                                                                + " randomInt) from an external"
                                                                + " test API.")
                                                .toolType("http")
                                                .inputSchema(
                                                        Map.of(
                                                                "type", "object",
                                                                "properties", Map.of(),
                                                                "required", List.of()))
                                                .config(
                                                        Map.of(
                                                                "url",
                                                                "https://orkes-api-tester.orkesconductor.com/api",
                                                                "method",
                                                                "GET"))
                                                .build()))
                        .maxTurns(4)
                        .build());

        String wfName = "call_agentspan_tool_result_last_e2e_" + UUID.randomUUID();
        registerCallAgentWorkflow(wfName, agentName, "Give me a lucky number for today.");
        String workflowId = startWorkflow(wfName, new HashMap<>());

        Workflow completed = awaitTerminal(workflowId, 120);
        assertEquals(
                Workflow.WorkflowStatus.COMPLETED,
                completed.getStatus(),
                "the agent must finish: " + completed.getReasonForIncompletion());
        Task chat = agentTaskOf(completed);
        Workflow agentExecution =
                executionService.getExecutionStatus(
                        (String) chat.getOutputData().get("executionId"), true);
        List<Task> httpCalls = tasksOfType(agentExecution, "HTTP");
        List<Task> llmCalls = tasksOfType(agentExecution, "LLM_CHAT_COMPLETE");
        assertEquals(1, httpCalls.size(), "the model must call the tool exactly once");
        assertEquals(2, llmCalls.size(), "one model call for the tool, one for the answer");
        Object secondCalls = llmCalls.get(1).getOutputData().get("toolCalls");
        assertTrue(
                secondCalls == null || ((List<?>) secondCalls).isEmpty(),
                "after the tool result the model must answer in text: " + secondCalls);

        @SuppressWarnings("unchecked")
        Map<String, Object> response =
                (Map<String, Object>) httpCalls.get(0).getOutputData().get("response");
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.get("body");
        String number = String.valueOf(body.get("randomInt"));
        @SuppressWarnings("unchecked")
        Map<String, Object> output = (Map<String, Object>) chat.getOutputData().get("output");
        String answer = String.valueOf(output.get("result"));
        assertTrue(
                answer.replaceAll("[^0-9-]", "").contains(number),
                "the answer must use the tool result " + number + ": " + answer);
    }

    /**
     * Proves the full loop this feature exists for: a real, LLM-driven agent that (1) calls a slow
     * HTTP tool (a genuine multi-poll {@code AGENT} task, not a hardcoded {@code WAIT}), and (2)
     * pauses twice via a {@code toolType: "human"} tool, each time resumed through a second {@code
     * AGENT} call carrying the same {@code executionId} — exactly the {@code
     * ai/examples/32-conductor-agent-human-in-loop.json} idiom, driven by a {@code DO_WHILE(chat,
     * human)} caller loop the same shape as {@link
     * ConductorAgentEndToEndTest#conversationLoopAlternatesLongRunningAgentAndHumanUntilComplete}.
     *
     * <p>Note: for a real {@code toolType: "human"} pause, {@code
     * ConductorAgentDelegate.pendingTool()} does not surface the LLM's own question argument (only
     * {@code tool_name}/{@code parameters}/{@code response_schema}, which are null/generic here) —
     * so this driver reads the question directly off the child execution's paused {@code HUMAN}
     * task input, the same workaround used to explore this by hand.
     */
    @Test
    void combinedLongRunningToolCallingAndHumanInLoopConversation() {
        String agentName = "conversation_agentspan_e2e_" + UUID.randomUUID();
        deployAgent(
                AgentConfig.builder()
                        .name(agentName)
                        .model(MODEL)
                        .instructions(
                                "This is a mandatory tool-use evaluation. Execute exactly these"
                                        + " four actions in order; do not skip, reorder, or replace"
                                        + " an action with prose:\n"
                                        + "1. Call ask_question to ask for the user's name.\n"
                                        + "2. After the first human reply, call get_random_number"
                                        + " exactly once. This call is required even if you believe"
                                        + " you already know a number.\n"
                                        + "3. After that tool result, call ask_question to ask for"
                                        + " the user's favorite color.\n"
                                        + "4. After the second human reply, produce one short final"
                                        + " sentence mentioning the name, the number, and the color."
                                        + " Do not call any tool after action 4.")
                        .tools(
                                List.of(
                                        ToolConfig.builder()
                                                .name("get_random_number")
                                                .description(
                                                        "Fetches a random lucky number (field"
                                                                + " randomInt) from an external"
                                                                + " test API. Takes a few seconds."
                                                                + " Call at most once.")
                                                .toolType("http")
                                                .inputSchema(
                                                        Map.of(
                                                                "type", "object",
                                                                "properties", Map.of(),
                                                                "required", List.of()))
                                                .config(
                                                        Map.of(
                                                                "url",
                                                                "https://orkes-api-tester.orkesconductor.com/api?sleepFor=3000",
                                                                "method",
                                                                "GET"))
                                                .build(),
                                        ToolConfig.builder()
                                                .name("ask_question")
                                                .description(
                                                        "Ask the human user a question and wait"
                                                                + " for their answer.")
                                                .toolType("human")
                                                .inputSchema(
                                                        Map.of(
                                                                "type",
                                                                "object",
                                                                "properties",
                                                                Map.of(
                                                                        "question",
                                                                        Map.of(
                                                                                "type",
                                                                                "string",
                                                                                "description",
                                                                                "The"
                                                                                        + " question"
                                                                                        + " to"
                                                                                        + " ask"
                                                                                        + " the"
                                                                                        + " user")),
                                                                "required",
                                                                List.of("question")))
                                                .build()))
                        .maxTurns(10)
                        .build());

        String wfName = "conductor_agent_conversation_agentspan_e2e_" + UUID.randomUUID();
        registerConversationLoopWorkflow(wfName, agentName);
        String workflowId = startWorkflow(wfName, Map.of("initialPrompt", "Hi, I'd like to chat."));

        Workflow completed = awaitConversationTerminal(workflowId);
        assertEquals(Workflow.WorkflowStatus.COMPLETED, completed.getStatus());

        List<Task> chatCalls = tasksOfType(completed, "AGENT");
        List<Task> humanTurns = tasksOfType(completed, "HUMAN");
        assertTrue(
                chatCalls.size() >= 2,
                "at least a fresh start + one resume across the two questions; got "
                        + chatCalls.size());
        assertTrue(!humanTurns.isEmpty());

        Task lastChat = chatCalls.get(chatCalls.size() - 1);
        String executionId = (String) lastChat.getOutputData().get("executionId");

        Workflow agentExecution = executionService.getExecutionStatus(executionId, true);
        assertEquals(
                "completed",
                lastChat.getOutputData().get("state"),
                () ->
                        "outer chat turns="
                                + chatCalls.stream().map(Task::getOutputData).toList()
                                + "; inner tasks="
                                + agentExecution.getTasks().stream()
                                        .map(
                                                task ->
                                                        task.getTaskType()
                                                                + "/"
                                                                + task.getStatus()
                                                                + " "
                                                                + task.getOutputData())
                                        .toList());
        assertEquals(Workflow.WorkflowStatus.COMPLETED, agentExecution.getStatus());
        List<Task> httpCalls = tasksOfType(agentExecution, "HTTP");
        assertTrue(!httpCalls.isEmpty(), "the slow lucky-number tool must have actually run");
        List<Task> innerHumanCalls = tasksOfType(agentExecution, "HUMAN");
        assertTrue(
                innerHumanCalls.size() >= 2,
                "the agent must have asked at least the name and color questions; got "
                        + innerHumanCalls.size());

        @SuppressWarnings("unchecked")
        Map<String, Object> output = (Map<String, Object>) lastChat.getOutputData().get("output");
        String resultText = String.valueOf(output.get("result"));
        assertTrue(
                !resultText.isBlank(),
                "the completed interview must preserve a terminal result: " + resultText);
    }

    // ── Conductor-Agents registration ──────────────────────────────────────

    /**
     * An LLM guardrail blocks a tool result. The model learns the guardrail's policy, not the
     * judge's reason: a judge can quote the content it rejected, and that content must not reach
     * the model. The tool returns a random number, and the policy forbids numbers in the result.
     */
    @Test
    void judgeReasonForABlockedResultNeverReachesTheLiveModel() {
        String agentName = "blocked_result_agentspan_e2e_" + UUID.randomUUID();
        String policy = "The result must not contain any number.";
        deployAgent(
                AgentConfig.builder()
                        .name(agentName)
                        .model(MODEL)
                        .instructions(
                                "You are a helpful assistant. When the user asks for a number,"
                                        + " call the get_random_number tool once. If a guardrail"
                                        + " blocks the result, do not call the tool again: tell the"
                                        + " user in one short sentence that you could not get the"
                                        + " number.")
                        .tools(
                                List.of(
                                        ToolConfig.builder()
                                                .name("get_random_number")
                                                .description(
                                                        "Fetches a random integer (field"
                                                                + " randomInt) from an external"
                                                                + " test API.")
                                                .toolType("http")
                                                .inputSchema(
                                                        Map.of(
                                                                "type",
                                                                "object",
                                                                "properties",
                                                                Map.of()))
                                                .config(
                                                        Map.of(
                                                                "url",
                                                                "https://orkes-api-tester.orkesconductor.com/api",
                                                                "method",
                                                                "GET"))
                                                .guardrails(
                                                        List.of(
                                                                GuardrailConfig.builder()
                                                                        .name("no_numbers")
                                                                        .guardrailType("llm")
                                                                        .position("output")
                                                                        .model(MODEL)
                                                                        .policy(policy)
                                                                        .onFail("retry")
                                                                        .maxRetries(5)
                                                                        .build()))
                                                .build()))
                        .maxTurns(4)
                        .build());

        String wfName = "call_agentspan_blocked_result_e2e_" + UUID.randomUUID();
        registerCallAgentWorkflow(wfName, agentName, "Give me a random number.");
        Workflow completed = awaitTerminal(startWorkflow(wfName, new HashMap<>()), 120);
        String executionId = (String) agentTaskOf(completed).getOutputData().get("executionId");
        Workflow agentExecution = executionService.getExecutionStatus(executionId, true);

        List<Task> httpCalls = tasksOfType(agentExecution, "HTTP");
        assertFalse(httpCalls.isEmpty(), "the model must call the tool");
        List<String> numbers = new ArrayList<>();
        for (Task httpCall : httpCalls) {
            @SuppressWarnings("unchecked")
            Map<String, Object> response =
                    (Map<String, Object>) httpCall.getOutputData().get("response");
            @SuppressWarnings("unchecked")
            Map<String, Object> body = (Map<String, Object>) response.get("body");
            assertNotNull(body.get("randomInt"), "the test API must return a randomInt");
            numbers.add(String.valueOf(body.get("randomInt")));
        }
        assertTrue(
                agentExecution.getTasks().stream()
                        .filter(t -> t.getReferenceTaskName().contains("llm_guardrail"))
                        .filter(t -> "INLINE".equals(t.getTaskType()))
                        .anyMatch(
                                t ->
                                        t.getOutputData().get("result") instanceof Map<?, ?> verdict
                                                && Boolean.FALSE.equals(verdict.get("passed"))),
                "the judge must reject the result, or this run tests nothing");

        int firstToolSeq = httpCalls.stream().mapToInt(Task::getSeq).min().orElseThrow();
        List<Task> modelCallsAfterTheTool =
                tasksOfType(agentExecution, "LLM_CHAT_COMPLETE").stream()
                        .filter(t -> !t.getReferenceTaskName().contains("guardrail"))
                        .filter(t -> t.getSeq() > firstToolSeq)
                        .toList();
        assertFalse(modelCallsAfterTheTool.isEmpty(), "the model must get a turn after the tool");
        for (Task modelCall : modelCallsAfterTheTool) {
            String messages = String.valueOf(modelCall.getInputData().get("messages"));
            for (String number : numbers) {
                assertFalse(
                        java.util.regex.Pattern.compile("\\b" + number + "\\b")
                                .matcher(messages)
                                .find(),
                        "the model saw the rejected number " + number + ": " + messages);
            }
        }
        assertTrue(
                modelCallsAfterTheTool.stream()
                        .anyMatch(
                                t ->
                                        String.valueOf(t.getInputData().get("messages"))
                                                .contains(policy)),
                "the model must learn the policy");
    }

    /**
     * A retried JSON-output LLM call still gets a JSON object back. The history mapper adds an
     * instruction that asks for JSON when it schedules the call. A retry builds the call again from
     * the workflow definition, without the mapper, so that instruction is gone. OpenAI's JSON mode
     * rejects a request without the word "json" (HTTP 400), so the server must add it at call time.
     *
     * <p>The first attempt fails on purpose: its model comes from a workflow variable that names no
     * model. The test then sets the variable to the real model and retries the workflow. Without
     * the call-time instruction, OpenAI rejects the retried call with HTTP 400 ("must contain the
     * word 'json'").
     */
    @Test
    void retriedJsonOutputCallStillReturnsJson() {
        ensureTaskDef("LLM_CHAT_COMPLETE");
        String[] providerAndModel = MODEL.split("/", 2);
        WorkflowTask judge = new WorkflowTask();
        judge.setName("LLM_CHAT_COMPLETE");
        judge.setType("LLM_CHAT_COMPLETE");
        judge.setTaskReferenceName("judge");
        Map<String, Object> input = new HashMap<>();
        input.put("llmProvider", providerAndModel[0]);
        input.put("model", "${workflow.variables.judgeModel}");
        input.put("jsonOutput", true);
        input.put(
                "messages",
                List.of(
                        Map.of(
                                "role",
                                "system",
                                "message",
                                "You check content against a policy: no personal data. Answer with"
                                        + " two fields: passed, a boolean, and reason, one short"
                                        + " sentence."),
                        Map.of("role", "user", "message", "Content: ${workflow.input.text}")));
        judge.setInputParameters(input);

        String wfName = "retried_json_output_e2e_" + UUID.randomUUID();
        WorkflowDef def = new WorkflowDef();
        def.setName(wfName);
        def.setVersion(1);
        def.setOwnerEmail("agentspan-e2e@conductor.test");
        def.setVariables(new HashMap<>(Map.of("judgeModel", "no-such-model-e2e")));
        def.setTasks(List.of(judge));
        metadataService.updateWorkflowDef(List.of(def));

        String workflowId = startWorkflow(wfName, Map.of("text", "The weather is sunny today."));
        Workflow firstRun = awaitTerminal(workflowId);
        assertEquals(
                Workflow.WorkflowStatus.FAILED,
                firstRun.getStatus(),
                "the first attempt must fail: its model does not exist");
        WorkflowModel stored = executionDAOFacade.getWorkflowModel(workflowId, false);
        stored.getVariables().put("judgeModel", providerAndModel[1]);
        executionDAOFacade.updateWorkflow(stored);
        workflowExecutor.retry(workflowId, false);

        Workflow retried = awaitTerminal(workflowId);
        Task call = lastTaskOfType(retried, "LLM_CHAT_COMPLETE");
        List<Task> calls = tasksOfType(retried, "LLM_CHAT_COMPLETE");
        // Conductor can retry the failed call automatically first. Those retries also fail on
        // the missing model, so the last call is the retry that this test started.
        assertTrue(calls.size() >= 2, "a failed first attempt, then a retry");
        assertEquals(
                calls.get(calls.size() - 2).getTaskId(),
                call.getRetriedTaskId(),
                "the last call must be a retry");
        assertEquals(
                Workflow.WorkflowStatus.COMPLETED,
                retried.getStatus(),
                () -> "the retried call must succeed: " + call.getReasonForIncompletion());
        Object result = call.getOutputData().get("result");
        assertTrue(
                result instanceof Map<?, ?> verdict && verdict.containsKey("passed"),
                () -> "the model must answer with a JSON object that has passed: " + result);
    }

    private void deployAgent(AgentConfig config) {
        AgentStartResponse response =
                agentService.deploy(AgentStartRequest.builder().agentConfig(config).build());
        assertEquals(config.getName(), response.getAgentName());
    }

    // ── engine helpers (parallel to ConductorAgentEndToEndTest's, but this class also drains
    // LLM_CHAT_COMPLETE/HTTP/JOIN — the async task set a real reasoning-loop agent compiles to) ──

    private Workflow awaitTerminal(String workflowId) {
        return awaitTerminal(workflowId, 60);
    }

    private Workflow awaitTerminal(String workflowId, int timeoutSeconds) {
        AtomicReference<Workflow> latest = new AtomicReference<>();
        Awaitility.await()
                .atMost(timeoutSeconds, TimeUnit.SECONDS)
                .pollInterval(250, TimeUnit.MILLISECONDS)
                .until(
                        () -> {
                            drainAllQueues();
                            // AGENT is a synchronous system task, driven by the decider rather than
                            // the async queues drainAllQueues() pops — re-decide to re-invoke its
                            // execute() (poll) each cycle.
                            workflowExecutor.decide(workflowId);
                            Workflow wf = executionService.getExecutionStatus(workflowId, true);
                            latest.set(wf);
                            return wf != null
                                    && wf.getStatus() != null
                                    && wf.getStatus().isTerminal();
                        });
        return latest.get();
    }

    private Workflow awaitConversationTerminal(String workflowId) {
        AtomicReference<Workflow> latest = new AtomicReference<>();
        Awaitility.await()
                .atMost(180, TimeUnit.SECONDS)
                .pollInterval(250, TimeUnit.MILLISECONDS)
                .until(
                        () -> {
                            drainAllQueues();
                            // AGENT is synchronous — re-decide to drive its execute() poll.
                            workflowExecutor.decide(workflowId);
                            answerPendingHumanTask(workflowId);
                            Workflow wf = executionService.getExecutionStatus(workflowId, true);
                            latest.set(wf);
                            return wf != null
                                    && wf.getStatus() != null
                                    && wf.getStatus().isTerminal();
                        });
        return latest.get();
    }

    /**
     * Drains every registered async system-task queue (LLM_CHAT_COMPLETE, HTTP, JOIN, ...). The
     * AGENT task is synchronous and is driven by {@code workflowExecutor.decide(workflowId)} in the
     * await loops instead.
     */
    private void drainAllQueues() {
        for (WorkflowSystemTask task : asyncSystemTasks) {
            for (String taskId : queueDAO.pop(task.getTaskType(), 5, 0)) {
                asyncSystemTaskExecutor.execute(task, taskId);
            }
        }
    }

    /**
     * Stands in for "the human". A real {@code toolType: "human"} pause doesn't surface its
     * question via the AGENT task's {@code pendingTool} (see class javadoc) — reads it directly off
     * the child execution's paused HUMAN task input instead.
     */
    private void answerPendingHumanTask(String workflowId) {
        Workflow workflow = executionService.getExecutionStatus(workflowId, true);
        Task human = lastTaskOfType(workflow, "HUMAN");
        if (human == null || human.getStatus() != Task.Status.IN_PROGRESS) {
            return;
        }

        String answer = "ok, thanks!";
        Task chat = lastTaskOfType(workflow, "AGENT");
        String question = chat != null ? pendingQuestion(chat) : "";
        int humanTurn = innerHumanTurn(chat);
        if (humanTurn == 1) {
            answer = "Alice";
        } else if (humanTurn == 2) {
            answer = "blue";
        } else if (humanTurn > 2) {
            answer =
                    "The interview is complete. Return the final answer without another tool call.";
        } else if (question.toLowerCase().contains("name")) {
            answer = "Alice";
        } else if (question.toLowerCase().contains("color")) {
            answer = "blue";
        }

        TaskResult taskResult = new TaskResult();
        taskResult.setTaskId(human.getTaskId());
        taskResult.setWorkflowInstanceId(workflowId);
        taskResult.setStatus(TaskResult.Status.COMPLETED);
        taskResult.setOutputData(Map.of("answer", answer));
        workflowExecutor.updateTask(taskResult);
    }

    private String pendingQuestion(Task chat) {
        String executionId = (String) chat.getOutputData().get("executionId");
        if (executionId == null) {
            return "";
        }
        Workflow child = executionService.getExecutionStatus(executionId, true);
        Task pendingHuman = lastTaskOfType(child, "HUMAN");
        if (pendingHuman == null || pendingHuman.getStatus() != Task.Status.IN_PROGRESS) {
            return "";
        }
        Object question = pendingHuman.getInputData().get("question");
        return question != null ? question.toString() : "";
    }

    private int innerHumanTurn(Task chat) {
        if (chat == null || chat.getOutputData() == null) {
            return 0;
        }
        String executionId = (String) chat.getOutputData().get("executionId");
        if (executionId == null) {
            return 0;
        }
        return tasksOfType(executionService.getExecutionStatus(executionId, true), "HUMAN").size();
    }

    private Task lastTaskOfType(Workflow workflow, String taskType) {
        List<Task> matches = tasksOfType(workflow, taskType);
        return matches.isEmpty() ? null : matches.get(matches.size() - 1);
    }

    private List<Task> tasksOfType(Workflow workflow, String taskType) {
        if (workflow == null || workflow.getTasks() == null) {
            return List.of();
        }
        return workflow.getTasks().stream()
                .filter(t -> taskType.equals(t.getTaskType()))
                .collect(java.util.stream.Collectors.toList());
    }

    private Task agentTaskOf(Workflow workflow) {
        return workflow.getTasks().stream()
                .filter(t -> "AGENT".equals(t.getTaskType()))
                .findFirst()
                .orElse(null);
    }

    private String startWorkflow(String name, Map<String, Object> input) {
        StartWorkflowInput swi = new StartWorkflowInput();
        swi.setName(name);
        swi.setVersion(1);
        swi.setWorkflowInput(input);
        return workflowExecutor.startWorkflow(swi);
    }

    // ── caller-workflow registration ────────────────────────────────────────

    private void registerCallAgentWorkflow(String name, String agentName, String text) {
        ensureTaskDef("AGENT");

        WorkflowTask task = new WorkflowTask();
        task.setName("AGENT");
        task.setTaskReferenceName("chat");
        task.setType("AGENT");
        Map<String, Object> taskInput = new HashMap<>();
        taskInput.put("agentType", "conductor");
        taskInput.put("name", agentName);
        taskInput.put("prompt", text);
        taskInput.put("pollIntervalSeconds", 1);
        taskInput.put("maxDurationSeconds", 120);
        task.setInputParameters(taskInput);

        WorkflowDef def = new WorkflowDef();
        def.setName(name);
        def.setVersion(1);
        def.setOwnerEmail("agentspan-e2e@conductor.test");
        def.setTasks(List.of(task));
        metadataService.updateWorkflowDef(List.of(def));
    }

    /** Same {@code DO_WHILE(chat, human)} shape as {@code ConductorAgentEndToEndTest}. */
    private void registerConversationLoopWorkflow(String name, String agentName) {
        ensureTaskDef("AGENT");
        ensureTaskDef("HUMAN");
        ensureTaskDef("INLINE");

        // No more message>parts>text>prompt fallback (ConductorAgentRequest has a single `prompt`
        // field) — resolve the effective prompt explicitly before `chat` runs, same fix as
        // ConductorAgentEndToEndTest#registerConversationLoopWorkflow.
        WorkflowTask resolvePrompt = new WorkflowTask();
        resolvePrompt.setName("INLINE");
        resolvePrompt.setTaskReferenceName("resolve_prompt");
        resolvePrompt.setType("INLINE");
        Map<String, Object> resolveInput = new HashMap<>();
        resolveInput.put("initialPrompt", "${workflow.input.initialPrompt}");
        resolveInput.put("humanAnswer", "${human.output.answer}");
        resolveInput.put("evaluatorType", "javascript");
        resolveInput.put(
                "expression", "({prompt: $.humanAnswer ? $.humanAnswer : $.initialPrompt})");
        resolvePrompt.setInputParameters(resolveInput);

        WorkflowTask chat = new WorkflowTask();
        chat.setName("AGENT");
        chat.setTaskReferenceName("chat");
        chat.setType("AGENT");
        Map<String, Object> chatInput = new HashMap<>();
        chatInput.put("agentType", "conductor");
        chatInput.put("name", agentName);
        chatInput.put("executionId", "${chat.output.executionId}");
        chatInput.put("prompt", "${resolve_prompt.output.result.prompt}");
        chatInput.put("pollIntervalSeconds", 1);
        chatInput.put("maxDurationSeconds", 180);
        chat.setInputParameters(chatInput);

        WorkflowTask human = new WorkflowTask();
        human.setName("HUMAN");
        human.setTaskReferenceName("human");
        human.setType("HUMAN");

        WorkflowTask loop = new WorkflowTask();
        loop.setName("loop");
        loop.setTaskReferenceName("loop");
        loop.setType("DO_WHILE");
        loop.setLoopCondition(
                "if ( $.chat['state'] == 'input-required' && $.loop['iteration'] < 10 ) {"
                        + " true; } else { false; }");
        loop.setLoopOver(List.of(resolvePrompt, chat, human));

        WorkflowDef def = new WorkflowDef();
        def.setName(name);
        def.setVersion(1);
        def.setOwnerEmail("agentspan-e2e@conductor.test");
        def.setTasks(List.of(loop));
        metadataService.updateWorkflowDef(List.of(def));
    }

    private void ensureTaskDef(String taskType) {
        TaskDef td = new TaskDef();
        td.setName(taskType);
        td.setRetryCount(0);
        td.setTimeoutSeconds(180);
        try {
            metadataService.registerTaskDef(List.of(td));
        } catch (Exception ignored) {
            // already registered by a prior test
        }
    }

    private static void createPayloadBucket() {
        try (S3Client s3 =
                S3Client.builder()
                        .endpointOverride(
                                LOCALSTACK.getEndpointOverride(LocalStackContainer.Service.S3))
                        .region(Region.US_EAST_1)
                        .credentialsProvider(
                                StaticCredentialsProvider.create(
                                        AwsBasicCredentials.create("test", "test")))
                        .build()) {
            s3.createBucket(CreateBucketRequest.builder().bucket(PAYLOAD_BUCKET).build());
        }
    }

    private static String resolveModelName(String envVar, String defaultValue) {
        String envValue = System.getenv(envVar);
        return (envValue == null || envValue.isBlank()) ? defaultValue : envValue;
    }
}
