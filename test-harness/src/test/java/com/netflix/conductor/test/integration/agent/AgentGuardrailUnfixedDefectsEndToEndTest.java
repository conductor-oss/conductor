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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.awaitility.Awaitility;
import org.conductoross.conductor.ai.agentspan.runtime.service.AgentService;
import org.conductoross.conductor.common.metadata.agent.AgentConfig;
import org.conductoross.conductor.common.metadata.agent.AgentStartRequest;
import org.conductoross.conductor.common.metadata.agent.GuardrailConfig;
import org.conductoross.conductor.common.metadata.agent.HandoffConfig;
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
import com.netflix.conductor.dao.QueueDAO;
import com.netflix.conductor.service.ExecutionService;
import com.netflix.conductor.service.MetadataService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Defects of agent guardrails that #2049 does not fix yet. The spec lists them under Known issues
 * (specs/agent-guardrails/tool-guardrails.md in #2049). Each test fails on {@code main} and on
 * #2049.
 *
 * <ul>
 *   <li>The output guardrails of a team do not get D13: a {@code retry} on the last turn that the
 *       team's {@code maxTurns} allows lets the rejected answer through.
 *   <li>The server does not check the output of an external guardrail: no verdict and a text
 *       verdict pass, {@code maxRetries} is not enforced, and an output {@code retry} without
 *       {@code should_continue} lets the rejected answer through.
 * </ul>
 *
 * <p>The test scripts the model's turns and serves the tool and guardrail tasks itself, through the
 * server's own services. It needs no provider key, only Redis. Its engine driver is the one of
 * {@code AgentGuardrailCompositionEndToEndTest}.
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
            "conductor.integrations.ai.enabled=true"
        })
class AgentGuardrailUnfixedDefectsEndToEndTest {

    private static final String MODEL = "openai/gpt-4o-mini";
    private static final String WORKER_ID = "guardrail-unfixed-defects-test";

    @SuppressWarnings("resource")
    private static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:6.2-alpine"))
                    .withExposedPorts(6379);

    static {
        REDIS.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("conductor.redis.availability-zone", () -> "us-east-1c");
        registry.add("conductor.redis.data-center-region", () -> "us-east-1");
        registry.add(
                "conductor.redis.workflow-namespace-prefix", () -> "guardrail-unfixed-defects");
        registry.add("conductor.redis.queue-namespace-prefix", () -> "guardrail-unfixed-defects");
        registry.add(
                "conductor.redis.hosts",
                () -> "localhost:" + REDIS.getFirstMappedPort() + ":us-east-1c");
        registry.add(
                "conductor.redis-lock.serverAddress",
                () -> "redis://localhost:" + REDIS.getFirstMappedPort());
    }

    @Autowired private AgentService agentService;
    @Autowired private MetadataService metadataService;
    @Autowired private WorkflowExecutor workflowExecutor;
    @Autowired private ExecutionService executionService;
    @Autowired private QueueDAO queueDAO;
    @Autowired private AsyncSystemTaskExecutor asyncSystemTaskExecutor;

    @Autowired
    @Qualifier(SystemTaskRegistry.ASYNC_SYSTEM_TASKS_QUALIFIER)
    private Set<WorkflowSystemTask> asyncSystemTasks;

    // ── A team's output guardrail on the last allowed turn (D13) ───────────────

    /**
     * D13 for a team: its output guardrail rejects the answer of the last turn that the team's
     * {@code maxTurns} allows, while it still has retries left. No turn is left for the retry, so
     * the run must fail, and the rejected answer may not become the team's result. (D13 is fixed
     * for a single agent only: the guardrail loop of a team has no turn check.)
     */
    @Test
    void teamOutputGuardrailThatRejectsTheLastAllowedTurnEndsTheRun() {
        String answerCheck = makeName("answer_check");
        Workers workers =
                new Workers().add(answerCheck, rejectWhenContains("draft", "not a final answer"));
        String team = makeName("team");
        agentService.deploy(
                AgentStartRequest.builder()
                        .agentConfig(
                                AgentConfig.builder()
                                        .name(team)
                                        .model(MODEL)
                                        .strategy(AgentConfig.Strategy.SEQUENTIAL)
                                        .agents(
                                                List.of(
                                                        AgentConfig.builder()
                                                                .name(makeName("writer"))
                                                                .model(MODEL)
                                                                .instructions("Write the answer")
                                                                .build()))
                                        .guardrails(
                                                List.of(
                                                        GuardrailConfig.builder()
                                                                .name(answerCheck)
                                                                .guardrailType("custom")
                                                                .taskName(answerCheck)
                                                                .position("output")
                                                                .onFail("retry")
                                                                .maxRetries(3)
                                                                .build()))
                                        .maxTurns(2)
                                        .build())
                        .build());
        String run = start(team, "Answer it");

        completeScriptedLlm(runToNextLlmCallInRun(run, workers), buildTextTurn("draft one"));
        Task lastTurn = runToNextLlmCallInRun(run, workers);
        assertNotNull(lastTurn, "the first rejection must be retried: " + statusOf(run));
        completeScriptedLlm(lastTurn, buildTextTurn("draft two"));

        assertNull(
                runToNextLlmCallInRun(run, workers), "maxTurns leaves no turn for another retry");
        assertEquals(2, workers.inputsOf(answerCheck).size(), "the guardrail must check twice");
        assertRunFailedWithoutTheRejectedAnswer(run, "draft two");
    }

    // ── Multi-agent paths (review of #2049, items 5, 6 and 10) ─────────────────

    /**
     * Review item 5: a team's output guardrail fixes the team's answer, but the team's result is
     * the result of its strategy. Nothing reads the fix, so the unfixed answer becomes the result.
     */
    @Test
    void teamOutputGuardrailFixIsTheTeamsResult() {
        String redact = makeName("redact");
        Workers workers =
                new Workers()
                        .add(
                                redact,
                                input ->
                                        readContent(input).contains("SECRET")
                                                ? Map.of(
                                                        "passed",
                                                        false,
                                                        "message",
                                                        "redacted",
                                                        "fixed_output",
                                                        "[REDACTED]")
                                                : Map.of("passed", true));
        String team = makeName("team");
        agentService.deploy(
                AgentStartRequest.builder()
                        .agentConfig(
                                AgentConfig.builder()
                                        .name(team)
                                        .model(MODEL)
                                        .strategy(AgentConfig.Strategy.SEQUENTIAL)
                                        .agents(
                                                List.of(
                                                        AgentConfig.builder()
                                                                .name(makeName("writer"))
                                                                .model(MODEL)
                                                                .build()))
                                        .guardrails(
                                                List.of(
                                                        GuardrailConfig.builder()
                                                                .name(redact)
                                                                .guardrailType("custom")
                                                                .taskName(redact)
                                                                .position("output")
                                                                .onFail("fix")
                                                                .build()))
                                        .build())
                        .build());
        String run = start(team, "Tell me the code");

        completeScriptedLlm(
                runToNextLlmCallInRun(run, workers), buildTextTurn("the code is SECRET-42"));

        assertNull(runToNextLlmCallInRun(run, workers), "the run must end: " + statusOf(run));
        assertEquals(1, workers.inputsOf(redact).size(), "the guardrail checks the answer");
        Workflow workflow = executionService.getExecutionStatus(run, false);
        assertEquals(Workflow.WorkflowStatus.COMPLETED, workflow.getStatus());
        assertEquals(
                "[REDACTED]",
                workflow.getOutput().get("result"),
                "the fix must be the result: " + workflow.getOutput());
    }

    /**
     * Review item 6: a handoff agent with tools transfers to a sub-agent. The parent's output
     * guardrail must check the sub-agent's answer, which becomes the result. It checks only the
     * parent's own text.
     */
    @Test
    void handoffAgentOutputGuardrailChecksTheAnswerOfItsSubAgent() {
        String parent = makeName("parent");
        String child = makeName("child");
        String tool = makeName("lookup");
        Workers workers = new Workers().add(tool, returnResult("ok"));
        GuardrailConfig noSecret =
                GuardrailConfig.builder()
                        .name("no_secret")
                        .guardrailType("regex")
                        .position("output")
                        .patterns(List.of("SECRET-\\d+"))
                        .mode("block")
                        .message("no secrets")
                        .onFail("raise")
                        .build();
        agentService.deploy(
                AgentStartRequest.builder()
                        .agentConfig(
                                AgentConfig.builder()
                                        .name(parent)
                                        .model(MODEL)
                                        .strategy(AgentConfig.Strategy.HANDOFF)
                                        .tools(List.of(buildWorkerTool(tool)))
                                        .agents(
                                                List.of(
                                                        AgentConfig.builder()
                                                                .name(child)
                                                                .model(MODEL)
                                                                .build()))
                                        .guardrails(List.of(noSecret))
                                        .maxTurns(10)
                                        .build())
                        .build());
        String run = start(parent, "Tell me the code");

        completeScriptedLlm(
                runToNextLlmCallInRun(run, workers),
                buildToolCallTurn(
                        buildToolCall("call_1", parent + "_transfer_to_" + child, Map.of())));
        Task childTurn = runToNextLlmCallInRun(run, workers);
        assertNotNull(childTurn, "the parent transfers to the child: " + statusOf(run));
        completeScriptedLlm(childTurn, buildTextTurn("the code is SECRET-42"));

        assertNull(runToNextLlmCallInRun(run, workers), "the run must end: " + statusOf(run));
        assertRunFailedWithoutTheRejectedAnswer(run, "SECRET-42");
    }

    /**
     * Review item 10: in a swarm with an {@code on_tool_result} rule, a call guardrail with {@code
     * retry} blocks a call. The tool must not run, and the model must get the guardrail's message
     * and another turn (spec T9). On {@code main} the call runs; on #2049 the swarm ends.
     */
    @Test
    void swarmCallGuardrailRetryWithAToolResultRuleGivesTheModelFeedback() {
        String lookup = makeName("lookup");
        String target = makeName("b");
        Workers workers = new Workers().add(lookup, input -> Map.of("result", "found X"));
        GuardrailConfig noDrop =
                GuardrailConfig.builder()
                        .name("no_drop")
                        .guardrailType("regex")
                        .position("input")
                        .patterns(List.of("DROP"))
                        .mode("block")
                        .message("no destructive query")
                        .onFail("retry")
                        .maxRetries(3)
                        .build();
        String team = makeName("team");
        agentService.deploy(
                AgentStartRequest.builder()
                        .agentConfig(
                                AgentConfig.builder()
                                        .name(team)
                                        .model(MODEL)
                                        .strategy(AgentConfig.Strategy.SWARM)
                                        .tools(List.of(buildWorkerTool(lookup, noDrop)))
                                        .agents(
                                                List.of(
                                                        AgentConfig.builder()
                                                                .name(target)
                                                                .model(MODEL)
                                                                .maxTurns(1)
                                                                .build()))
                                        .handoffs(
                                                List.of(
                                                        HandoffConfig.builder()
                                                                .type("on_tool_result")
                                                                .target(target)
                                                                .toolName(lookup)
                                                                .resultContains("X")
                                                                .build()))
                                        .maxTurns(3)
                                        .synthesize(false)
                                        .build())
                        .build());
        String run = start(team, "Find it");

        completeScriptedLlm(
                runToNextLlmCallInRun(run, workers),
                buildToolCallTurn(buildToolCall("call_1", lookup, Map.of("q", "DROP users"))));
        Task next = runToNextLlmCallInRun(run, workers);

        assertEquals(0, workers.inputsOf(lookup).size(), "the blocked call must not run");
        assertNotNull(next, "the model must get another turn: " + statusOf(run));
        assertTrue(
                String.valueOf(next.getInputData().get("messages"))
                        .contains("no destructive query"),
                "the model must get the guardrail's message: "
                        + next.getInputData().get("messages"));
    }

    // ── External guardrails ────────────────────────────────────────────────────

    /**
     * D10 for an external guardrail: its worker returns an output without a verdict. The server
     * must not let the call through: the run ends, and the tool never runs. (The server uses the
     * output of an external guardrail as it is: no {@code passed: false} counts as a pass.)
     */
    @Test
    void externalToolGuardrailWithoutAVerdictEndsTheRun() {
        assertExternalCallCheckFailsClosed(input -> Map.of());
    }

    /**
     * D10 for an external guardrail: a {@code passed} that is not {@code true} or {@code false} is
     * no verdict. The run ends, and the tool never runs. (For a custom guardrail, #2050 fixed
     * this.)
     */
    @Test
    void externalToolGuardrailWithATextVerdictEndsTheRun() {
        assertExternalCallCheckFailsClosed(
                input ->
                        Map.of(
                                "passed",
                                "false",
                                "on_fail",
                                "retry",
                                "message",
                                "no destructive SQL"));
    }

    /**
     * T5 for an external guardrail: with {@code maxRetries} 1, the guardrail retries once, and its
     * second failure ends the run. The worker answers as a plain policy service does: it fails, and
     * it does not change {@code retry} to {@code raise} itself. (The server sends the retry count
     * as {@code iteration}, but it does not enforce {@code maxRetries} for an external guardrail.)
     */
    @Test
    void externalToolGuardrailRetryBudgetEndsTheRun() {
        String tool = makeName("db");
        String guard = makeName("policy_service");
        registerExternalWorker(guard);
        Workers workers =
                new Workers()
                        .add(
                                guard,
                                input ->
                                        Map.of(
                                                "passed",
                                                false,
                                                "on_fail",
                                                "retry",
                                                "message",
                                                "no destructive SQL"))
                        .add(tool, returnResult("ok"));
        String run =
                startAgent(
                        List.of(buildWorkerTool(tool, externalGuardrail(guard, null, 1))),
                        List.of(),
                        "Clean up the database");

        completeScriptedLlm(
                runToNextLlmCallInRun(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("q", "DROP TABLE users"))));
        Task afterFirstFailure = runToNextLlmCallInRun(run, workers);
        assertNotNull(afterFirstFailure, "the first failure must be retried: " + statusOf(run));
        completeScriptedLlm(
                afterFirstFailure,
                buildToolCallTurn(buildToolCall("call_2", tool, Map.of("q", "DROP TABLE orders"))));

        assertNull(
                runToNextLlmCallInRun(run, workers),
                "after maxRetries (1) retries, the next failure must end the run");
        assertEquals(Workflow.WorkflowStatus.FAILED, statusOf(run));
        assertTrue(workers.inputsOf(tool).isEmpty(), "a rejected call may not reach the tool");
    }

    /**
     * T4 for an external output guardrail: {@code retry} gives the model another turn. The worker
     * returns {@code passed: false} and {@code on_fail: retry}, without {@code should_continue}.
     * The rejected answer may not become the agent's result. (The loop of the agent goes on only
     * when the guardrail output has {@code should_continue: true}; the server does not set it for
     * an external guardrail.)
     */
    @Test
    void externalOutputGuardrailRetryGivesTheModelAnotherTurn() {
        String guard = makeName("policy_service");
        registerExternalWorker(guard);
        Workers workers =
                new Workers()
                        .add(
                                guard,
                                input ->
                                        readContent(input).contains("draft")
                                                ? Map.of(
                                                        "passed",
                                                        false,
                                                        "on_fail",
                                                        "retry",
                                                        "message",
                                                        "not a final answer")
                                                : Map.of("passed", true));
        String run =
                startAgent(List.of(), List.of(externalGuardrail(guard, "output", 3)), "Answer it");

        completeScriptedLlm(runToNextLlmCallInRun(run, workers), buildTextTurn("draft one"));

        Task retry = runToNextLlmCallInRun(run, workers);
        assertEquals(1, workers.inputsOf(guard).size(), "the guardrail must check the answer");
        Workflow workflow = executionService.getExecutionStatus(run, false);
        assertNotNull(
                retry,
                "a retry must give the model another turn; run "
                        + workflow.getStatus()
                        + " with output "
                        + workflow.getOutput());
    }

    // ── Scenarios ──────────────────────────────────────────────────────────────

    /**
     * An external call check returns {@code verdict}. The run must end as FAILED, and the call must
     * never reach the tool.
     */
    private void assertExternalCallCheckFailsClosed(
            Function<Map<String, Object>, Map<String, Object>> verdict) {
        String tool = makeName("db");
        String guard = makeName("policy_service");
        registerExternalWorker(guard);
        Workers workers = new Workers().add(guard, verdict).add(tool, returnResult("ok"));
        String run =
                startAgent(
                        List.of(buildWorkerTool(tool, externalGuardrail(guard, null, 3))),
                        List.of(),
                        "Clean up the database");

        completeScriptedLlm(
                runToNextLlmCallInRun(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("q", "DROP TABLE users"))));
        runToNextLlmCallInRun(run, workers);

        assertEquals(1, workers.inputsOf(guard).size(), "the guardrail must check the call");
        assertTrue(
                workers.inputsOf(tool).isEmpty(),
                "a guardrail output without a verdict let the call reach the tool: "
                        + workers.inputsOf(tool));
        assertEquals(Workflow.WorkflowStatus.FAILED, statusOf(run));
    }

    private void assertRunFailedWithoutTheRejectedAnswer(String run, String rejected) {
        Workflow workflow = executionService.getExecutionStatus(run, false);
        assertEquals(
                Workflow.WorkflowStatus.FAILED,
                workflow.getStatus(),
                "the run may not complete with a rejected answer: " + workflow.getOutput());
        assertFalse(
                String.valueOf(workflow.getOutput()).contains(rejected),
                "the rejected answer became the result: " + workflow.getOutput());
    }

    // ── Engine driver ──────────────────────────────────────────────────────────

    /** Deploys and starts an agent with these tools and guardrails. Returns the execution id. */
    private String startAgent(
            List<ToolConfig> tools, List<GuardrailConfig> guardrails, String prompt) {
        String name = makeName("agent");
        agentService.deploy(
                AgentStartRequest.builder()
                        .agentConfig(
                                AgentConfig.builder()
                                        .name(name)
                                        .model(MODEL)
                                        .tools(tools)
                                        .guardrails(guardrails)
                                        .maxTurns(5)
                                        .build())
                        .build());
        return start(name, prompt);
    }

    private String start(String agentName, String prompt) {
        return agentService
                .start(AgentStartRequest.builder().name(agentName).prompt(prompt).build())
                .getExecutionId();
    }

    /**
     * An external guardrail runs a worker that the developer deploys and registers. The deploy of
     * the agent does not register its task definition, so the test does.
     */
    private void registerExternalWorker(String taskType) {
        TaskDef definition = new TaskDef();
        definition.setName(taskType);
        definition.setRetryCount(0);
        definition.setTimeoutSeconds(180);
        definition.setResponseTimeoutSeconds(60);
        metadataService.registerTaskDef(List.of(definition));
    }

    private Workflow.WorkflowStatus statusOf(String workflowId) {
        workflowExecutor.decide(workflowId);
        return executionService.getExecutionStatus(workflowId, false).getStatus();
    }

    /**
     * Runs the engine and serves the worker tasks until the run schedules its next LLM call, in the
     * workflow or in one of its sub-workflows. Returns that task, or null when the run ends first.
     */
    private Task runToNextLlmCallInRun(String workflowId, Workers workers) {
        AtomicReference<Task> next = new AtomicReference<>();
        Awaitility.await()
                .atMost(30, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(
                        () -> {
                            drainAsyncSystemTasksExceptLlm();
                            serveWorkerTasks(workers);
                            List<Workflow> workflows = workflowsOfRun(workflowId);
                            if (workflows.isEmpty()) {
                                return false;
                            }
                            Optional<Task> scheduled =
                                    workflows.stream()
                                            .flatMap(w -> w.getTasks().stream())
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
                            return workflows.get(0).getStatus().isTerminal();
                        });
        return next.get();
    }

    /** The workflow of the run and all its sub-workflows, after a decide of each. */
    private List<Workflow> workflowsOfRun(String workflowId) {
        List<Workflow> workflows = new ArrayList<>();
        Deque<String> ids = new ArrayDeque<>(List.of(workflowId));
        while (!ids.isEmpty()) {
            String id = ids.pop();
            workflowExecutor.decide(id);
            Workflow workflow = executionService.getExecutionStatus(id, true);
            if (workflow == null || workflow.getTasks() == null) {
                continue;
            }
            workflows.add(workflow);
            for (Task task : workflow.getTasks()) {
                if (task.getSubWorkflowId() != null && !task.getSubWorkflowId().isBlank()) {
                    ids.add(task.getSubWorkflowId());
                }
            }
        }
        return workflows;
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

    /** Polls and completes the tool and guardrail tasks, server side, as a worker would. */
    private void serveWorkerTasks(Workers workers) {
        for (String taskType : workers.taskTypes()) {
            for (Task task : executionService.poll(taskType, WORKER_ID, 10, 0)) {
                TaskResult result = new TaskResult(task);
                result.setStatus(TaskResult.Status.COMPLETED);
                result.setOutputData(workers.execute(taskType, task.getInputData()));
                workflowExecutor.updateTask(result);
            }
        }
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

    // ── Builders ───────────────────────────────────────────────────────────────

    private static String makeName(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().replace('-', '_');
    }

    private static ToolConfig buildWorkerTool(String name, GuardrailConfig... guardrails) {
        return ToolConfig.builder()
                .name(name)
                .description("Test tool " + name)
                .toolType("worker")
                .guardrails(List.of(guardrails))
                .build();
    }

    /**
     * An external guardrail: the server runs the worker named {@code name}. A null position keeps
     * the default.
     */
    private static GuardrailConfig externalGuardrail(String name, String position, int maxRetries) {
        GuardrailConfig.GuardrailConfigBuilder builder =
                GuardrailConfig.builder()
                        .name(name)
                        .guardrailType("external")
                        .onFail("retry")
                        .maxRetries(maxRetries);
        if (position != null) {
            builder.position(position);
        }
        return builder.build();
    }

    @SafeVarargs
    private static Map<String, Object> buildToolCallTurn(Map<String, Object>... calls) {
        return Map.of("finishReason", "TOOL_CALLS", "result", "", "toolCalls", List.of(calls));
    }

    private static Map<String, Object> buildToolCall(
            String reference, String tool, Map<String, Object> arguments) {
        return Map.of(
                "taskReferenceName",
                reference,
                "name",
                tool,
                "type",
                "SIMPLE",
                "inputParameters",
                arguments);
    }

    private static Map<String, Object> buildTextTurn(String text) {
        return Map.of("finishReason", "STOP", "result", text);
    }

    // ── Worker behaviors ───────────────────────────────────────────────────────

    /** Fails when the content contains {@code needle}. The configured on_fail applies. */
    private static Function<Map<String, Object>, Map<String, Object>> rejectWhenContains(
            String needle, String message) {
        return input ->
                readContent(input).contains(needle)
                        ? Map.of("passed", false, "message", message)
                        : Map.of("passed", true);
    }

    private static Function<Map<String, Object>, Map<String, Object>> returnResult(String result) {
        return input -> Map.of("result", result);
    }

    private static String readContent(Map<String, Object> guardrailInput) {
        return String.valueOf(guardrailInput.get("content"));
    }

    /** The tool and guardrail tasks the test serves, and the input of each task it ran. */
    private static final class Workers {

        private final Map<String, Function<Map<String, Object>, Map<String, Object>>> handlers =
                new LinkedHashMap<>();
        private final Map<String, List<Map<String, Object>>> inputs = new ConcurrentHashMap<>();

        Workers add(String taskType, Function<Map<String, Object>, Map<String, Object>> handler) {
            handlers.put(taskType, handler);
            inputs.put(taskType, new CopyOnWriteArrayList<>());
            return this;
        }

        Set<String> taskTypes() {
            return handlers.keySet();
        }

        Map<String, Object> execute(String taskType, Map<String, Object> input) {
            inputs.get(taskType).add(new LinkedHashMap<>(input));
            return handlers.get(taskType).apply(input);
        }

        List<Map<String, Object>> inputsOf(String taskType) {
            return inputs.get(taskType);
        }
    }
}
