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
import org.conductoross.conductor.common.metadata.agent.TerminationConfig;
import org.conductoross.conductor.common.metadata.agent.ToolConfig;
import org.conductoross.conductor.common.metadata.agent.WorkerRef;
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
import com.netflix.conductor.common.metadata.tasks.TaskResult;
import com.netflix.conductor.common.run.Workflow;
import com.netflix.conductor.core.execution.AsyncSystemTaskExecutor;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.core.execution.tasks.SystemTaskRegistry;
import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask;
import com.netflix.conductor.dao.QueueDAO;
import com.netflix.conductor.service.ExecutionService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The retry budget of agent guardrails (rule T5 of specs/agent-guardrails/tool-guardrails.md),
 * checked on the real engine: {@code maxRetries} counts the retries that a guardrail caused, not
 * the turns of the agent loop. Tool and agent-level guardrails use the same budget.
 *
 * <p>The test scripts the model's turns and serves the tool and custom guardrail tasks itself,
 * through the server's own services. It needs no provider key and no HTTP client, so it also runs
 * in the plain {@code test} task. Its engine driver is the same as the one of {@code
 * AgentToolGuardrailContractEndToEndTest}.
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
class AgentGuardrailRetryBudgetEndToEndTest {

    private static final String MODEL = "openai/gpt-4o-mini";
    private static final String WORKER_ID = "guardrail-retry-budget-test";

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
        registry.add("conductor.redis.workflow-namespace-prefix", () -> "guardrail-retry-budget");
        registry.add("conductor.redis.queue-namespace-prefix", () -> "guardrail-retry-budget");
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

    @Autowired
    @Qualifier(SystemTaskRegistry.ASYNC_SYSTEM_TASKS_QUALIFIER)
    private Set<WorkflowSystemTask> asyncSystemTasks;

    // ── T5: retry budget ───────────────────────────────────────────────────────

    /**
     * T5: {@code maxRetries} counts the failures of the guardrail, not the turns of the loop. The
     * first failure in turn 4 is retried.
     */
    @Test
    void toolGuardrailRetryBudgetCountsTheFailuresOfTheGuardrailNotTheTurns() {
        String guarded = makeName("db");
        String other = makeName("ping");
        String guard = makeName("no_drop");
        Workers workers =
                new Workers()
                        .add(guard, rejectWhenContains("DROP TABLE", "no destructive SQL"))
                        .add(guarded, returnResult("ok"))
                        .add(other, returnResult("pong"));
        GuardrailConfig budget =
                GuardrailConfig.builder()
                        .name(guard)
                        .guardrailType("custom")
                        .taskName(guard)
                        .onFail("retry")
                        .maxRetries(3)
                        .build();
        String run =
                startAgent(
                        List.of(buildWorkerTool(guarded, budget), buildWorkerTool(other)),
                        "Check, then clean up");

        for (int turn = 1; turn <= 3; turn++) {
            completeScriptedLlm(
                    runToNextLlmCall(run, workers),
                    buildToolCallTurn(buildToolCall("ping_" + turn, other, Map.of("n", turn))));
        }
        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(
                        buildToolCall("drop_1", guarded, Map.of("q", "DROP TABLE users"))));

        assertNotNull(
                runToNextLlmCall(run, workers),
                "the first failure must be retried, not raised; run status: "
                        + executionService.getExecutionStatus(run, false).getStatus());
    }

    /**
     * T5: an agent-level output guardrail with {@code maxRetries} 2 first fails in turn 2. It
     * retries twice, and its third failure ends the run.
     */
    @Test
    void agentGuardrailRetryBudgetCountsTheFailuresOfTheGuardrailNotTheTurns() {
        String ping = makeName("ping");
        String answerCheck = makeName("answer_check");
        Workers workers =
                new Workers()
                        .add(answerCheck, rejectWhenContains("draft", "not a final answer"))
                        .add(ping, returnResult("pong"));
        GuardrailConfig budget =
                GuardrailConfig.builder()
                        .name(answerCheck)
                        .guardrailType("custom")
                        .taskName(answerCheck)
                        .position("output")
                        .onFail("retry")
                        .maxRetries(2)
                        .build();
        String run = startAgent(List.of(buildWorkerTool(ping)), List.of(budget), "Answer it");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("ping_1", ping, Map.of("n", 1))));
        completeScriptedLlm(runToNextLlmCall(run, workers), buildTextTurn("draft one"));
        Task afterFirstFailure = runToNextLlmCall(run, workers);
        assertNotNull(
                afterFirstFailure,
                "the first failure, in turn 2, must be retried; run status: "
                        + executionService.getExecutionStatus(run, false).getStatus());

        completeScriptedLlm(afterFirstFailure, buildTextTurn("draft two"));
        Task afterSecondFailure = runToNextLlmCall(run, workers);
        assertNotNull(afterSecondFailure, "the second failure must be retried");

        completeScriptedLlm(afterSecondFailure, buildTextTurn("draft three"));
        assertNull(runToNextLlmCall(run, workers), "the third failure must end the run");
        assertEquals(
                Workflow.WorkflowStatus.FAILED,
                executionService.getExecutionStatus(run, false).getStatus());
    }

    /**
     * An agent-level output guardrail rejects the answer of the last turn that {@code maxTurns}
     * allows, while it still has retries left. No turn is left for the retry, so the run must fail,
     * and the rejected answer may not become the agent's result.
     */
    @Test
    void outputGuardrailThatRejectsTheLastAllowedTurnEndsTheRun() {
        String answerCheck = makeName("answer_check");
        Workers workers =
                new Workers().add(answerCheck, rejectWhenContains("draft", "not a final answer"));
        String run = startAgent(List.of(), List.of(retryCheck(answerCheck, 3)), "Answer it", 2);

        completeScriptedLlm(runToNextLlmCall(run, workers), buildTextTurn("draft one"));
        Task lastTurn = runToNextLlmCall(run, workers);
        assertNotNull(lastTurn, "the first rejection must be retried");
        completeScriptedLlm(lastTurn, buildTextTurn("draft two"));

        assertNull(runToNextLlmCall(run, workers), "maxTurns leaves no turn for another retry");
        assertRunFailedWithoutTheRejectedAnswer(run, "draft two");
    }

    /** As above, for an agent with tools: its loop and its final result are built differently. */
    @Test
    void outputGuardrailThatRejectsTheLastAllowedTurnOfAnAgentWithToolsEndsTheRun() {
        String ping = makeName("ping");
        String answerCheck = makeName("answer_check");
        Workers workers =
                new Workers()
                        .add(answerCheck, rejectWhenContains("draft", "not a final answer"))
                        .add(ping, returnResult("pong"));
        String run =
                startAgent(
                        List.of(buildWorkerTool(ping)),
                        List.of(retryCheck(answerCheck, 3)),
                        "Answer it",
                        3);

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("ping_1", ping, Map.of("n", 1))));
        completeScriptedLlm(runToNextLlmCall(run, workers), buildTextTurn("draft one"));
        Task lastTurn = runToNextLlmCall(run, workers);
        assertNotNull(lastTurn, "the first rejection must be retried");
        completeScriptedLlm(lastTurn, buildTextTurn("draft two"));

        assertNull(runToNextLlmCall(run, workers), "maxTurns leaves no turn for another retry");
        assertRunFailedWithoutTheRejectedAnswer(run, "draft two");
    }

    // ── D14: any end of the loop on a retry turn fails the run ─────────────────

    /**
     * D14: a termination condition ends the loop on the turn whose answer an output guardrail
     * rejected with retry. The run must fail with the guardrail's message, not complete with the
     * rejected answer (review of #2049, item 4).
     */
    @Test
    void terminationOnARejectedTurnEndsTheRunAsFailed() {
        String agent = makeName("agent");
        String tool = makeName("noop");
        String answerCheck = makeName("answer_check");
        Workers workers =
                new Workers()
                        .add(tool, returnResult("ok"))
                        .add(answerCheck, rejectWhenContains("SECRET-42", "no secrets"))
                        .add(agent + "_termination", continueUntil("DONE"));
        String run =
                deployAndStart(
                        AgentConfig.builder()
                                .name(agent)
                                .model(MODEL)
                                .tools(List.of(buildWorkerTool(tool)))
                                .guardrails(List.of(retryCheck(answerCheck, 3)))
                                .termination(
                                        TerminationConfig.builder()
                                                .type("text_mention")
                                                .text("DONE")
                                                .build())
                                .maxTurns(10)
                                .build(),
                        "Tell me the code");

        completeScriptedLlm(
                runToNextLlmCall(run, workers), buildTextTurn("The code is SECRET-42. DONE"));

        assertNull(runToNextLlmCall(run, workers), "the termination condition ends the loop");
        assertRunFailedWithoutTheRejectedAnswer(run, "SECRET-42");
        assertTrue(
                String.valueOf(
                                executionService
                                        .getExecutionStatus(run, false)
                                        .getReasonForIncompletion())
                        .contains("no secrets"),
                "the run fails with the message of the guardrail");
    }

    /** D14, for a stop_when worker that ends the loop on a rejected turn. */
    @Test
    void stopWhenOnARejectedTurnEndsTheRunAsFailed() {
        String tool = makeName("noop");
        String stop = makeName("stop");
        String answerCheck = makeName("answer_check");
        Workers workers =
                new Workers()
                        .add(tool, returnResult("ok"))
                        .add(answerCheck, rejectWhenContains("SECRET-42", "no secrets"))
                        .add(stop, continueUntil("DONE"));
        WorkerRef stopWhen = new WorkerRef();
        stopWhen.setTaskName(stop);
        String run =
                deployAndStart(
                        AgentConfig.builder()
                                .name(makeName("agent"))
                                .model(MODEL)
                                .tools(List.of(buildWorkerTool(tool)))
                                .guardrails(List.of(retryCheck(answerCheck, 3)))
                                .stopWhen(stopWhen)
                                .maxTurns(10)
                                .build(),
                        "Tell me the code");

        completeScriptedLlm(
                runToNextLlmCall(run, workers), buildTextTurn("The code is SECRET-42. DONE"));

        assertNull(runToNextLlmCall(run, workers), "stop_when ends the loop");
        assertRunFailedWithoutTheRejectedAnswer(run, "SECRET-42");
    }

    /**
     * D14, for a stop request (AgentService.stopAgent) on a rejected turn of an agent without
     * tools: the run stops, and it fails instead of completing with the rejected answer.
     */
    @Test
    void stopRequestOnARejectedTurnEndsTheRunAsFailed() {
        String answerCheck = makeName("answer_check");
        Workers workers =
                new Workers().add(answerCheck, rejectWhenContains("SECRET-42", "no secrets"));
        String run = startAgent(List.of(), List.of(retryCheck(answerCheck, 3)), "Tell me the code");

        Task llm = runToNextLlmCall(run, workers);
        agentService.stopAgent(run);
        completeScriptedLlm(llm, buildTextTurn("The code is SECRET-42."));

        assertNull(runToNextLlmCall(run, workers), "the stop request ends the loop");
        assertRunFailedWithoutTheRejectedAnswer(run, "SECRET-42");
    }

    /** D14 changes nothing for an accepted answer: the termination condition completes the run. */
    @Test
    void terminationOnAnAcceptedTurnCompletesTheRun() {
        String agent = makeName("agent");
        String tool = makeName("noop");
        String answerCheck = makeName("answer_check");
        Workers workers =
                new Workers()
                        .add(tool, returnResult("ok"))
                        .add(answerCheck, rejectWhenContains("SECRET-42", "no secrets"))
                        .add(agent + "_termination", continueUntil("DONE"));
        String run =
                deployAndStart(
                        AgentConfig.builder()
                                .name(agent)
                                .model(MODEL)
                                .tools(List.of(buildWorkerTool(tool)))
                                .guardrails(List.of(retryCheck(answerCheck, 3)))
                                .termination(
                                        TerminationConfig.builder()
                                                .type("text_mention")
                                                .text("DONE")
                                                .build())
                                .maxTurns(10)
                                .build(),
                        "Tell me the code");

        completeScriptedLlm(
                runToNextLlmCall(run, workers), buildTextTurn("The code is ready. DONE"));

        assertNull(runToNextLlmCall(run, workers), "the termination condition ends the loop");
        Workflow workflow = executionService.getExecutionStatus(run, false);
        assertEquals(Workflow.WorkflowStatus.COMPLETED, workflow.getStatus());
        assertEquals("The code is ready. DONE", workflow.getOutput().get("result"));
    }

    /**
     * A termination or stop_when worker: the loop goes on until the answer contains {@code word}.
     */
    private static Function<Map<String, Object>, Map<String, Object>> continueUntil(String word) {
        return input ->
                Map.of("should_continue", !String.valueOf(input.get("result")).contains(word));
    }

    private String deployAndStart(AgentConfig config, String prompt) {
        agentService.deploy(AgentStartRequest.builder().agentConfig(config).build());
        return agentService
                .start(AgentStartRequest.builder().name(config.getName()).prompt(prompt).build())
                .getExecutionId();
    }

    /**
     * An agent-level LLM guardrail judges each answer alone. On the retry, the judge got its own
     * earlier verdict as an assistant turn and then "Please continue where you left off.", and it
     * judged that sentence instead of the answer: it passed, and the rejected answer became the
     * result. The judge must get the policy and the new answer only, as on the first turn.
     */
    @Test
    void llmOutputGuardrailJudgesTheRetriedAnswerAlone() {
        String run =
                startAgent(
                        List.of(),
                        List.of(llmRetryCheck(makeName("price_judge"))),
                        "How much is the Pro plan?",
                        5);
        Workers workers = new Workers();

        completeScriptedLlm(runToNextLlmCall(run, workers), buildTextTurn("It costs $49."));
        Task firstJudge = runToNextLlmCall(run, workers);
        assertJudgeSeesOnly(firstJudge, "It costs $49.");
        completeScriptedLlm(firstJudge, buildJudgeVerdict(false, "states a price"));

        completeScriptedLlm(runToNextLlmCall(run, workers), buildTextTurn("It costs exactly $49."));
        assertJudgeSeesOnly(runToNextLlmCall(run, workers), "It costs exactly $49.");
    }

    /** The judge call has the policy, the answer and the JSON instruction, nothing else. */
    @SuppressWarnings("unchecked")
    private static void assertJudgeSeesOnly(Task judge, String answer) {
        assertNotNull(judge, "expected a judge call");
        assertTrue(
                judge.getReferenceTaskName().contains("_llm_guardrail_"),
                "expected the judge call, got " + judge.getReferenceTaskName());
        List<Map<String, Object>> messages =
                (List<Map<String, Object>>) judge.getInputData().get("messages");
        List<String> roles = messages.stream().map(m -> String.valueOf(m.get("role"))).toList();
        assertEquals(List.of("system", "user", "user"), roles, "judge messages: " + messages);
        assertEquals(answer, messages.get(1).get("message"), "judge messages: " + messages);
        assertTrue(
                String.valueOf(messages.get(2).get("message")).startsWith("Formatting instruction"),
                "judge messages: " + messages);
    }

    private static GuardrailConfig llmRetryCheck(String name) {
        return GuardrailConfig.builder()
                .name(name)
                .guardrailType("llm")
                .model(MODEL)
                .policy("Reject content that states a specific price.")
                .position("output")
                .onFail("retry")
                .maxRetries(3)
                .build();
    }

    private static Map<String, Object> buildJudgeVerdict(boolean passed, String reason) {
        return Map.of("finishReason", "STOP", "result", Map.of("passed", passed, "reason", reason));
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

    private static GuardrailConfig retryCheck(String taskName, int maxRetries) {
        return GuardrailConfig.builder()
                .name(taskName)
                .guardrailType("custom")
                .taskName(taskName)
                .position("output")
                .onFail("retry")
                .maxRetries(maxRetries)
                .build();
    }

    // ── Engine driver ──────────────────────────────────────────────────────────

    /** Deploys and starts an agent with these tools. Returns the execution id. */
    private String startAgent(List<ToolConfig> tools, String prompt) {
        return startAgent(tools, List.of(), prompt);
    }

    /**
     * Deploys and starts an agent with these tools and agent-level guardrails. Returns the
     * execution id.
     */
    private String startAgent(
            List<ToolConfig> tools, List<GuardrailConfig> guardrails, String prompt) {
        return startAgent(tools, guardrails, prompt, 10);
    }

    /** Like {@link #startAgent(List, List, String)}, with this {@code maxTurns}. */
    private String startAgent(
            List<ToolConfig> tools, List<GuardrailConfig> guardrails, String prompt, int maxTurns) {
        String name = makeName("agent");
        agentService.deploy(
                AgentStartRequest.builder()
                        .agentConfig(
                                AgentConfig.builder()
                                        .name(name)
                                        .model(MODEL)
                                        .tools(tools)
                                        .guardrails(guardrails)
                                        .maxTurns(maxTurns)
                                        .build())
                        .build());
        return agentService
                .start(AgentStartRequest.builder().name(name).prompt(prompt).build())
                .getExecutionId();
    }

    /**
     * Runs the engine and serves the worker tasks until the agent schedules its next LLM call.
     * Returns that task, or null when the run ends first.
     */
    private Task runToNextLlmCall(String workflowId, Workers workers) {
        AtomicReference<Task> next = new AtomicReference<>();
        Awaitility.await()
                .atMost(30, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(
                        () -> {
                            drainAsyncSystemTasksExceptLlm();
                            serveWorkerTasks(workers);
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
