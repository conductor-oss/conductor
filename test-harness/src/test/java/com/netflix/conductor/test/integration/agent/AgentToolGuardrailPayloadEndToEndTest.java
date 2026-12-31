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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.awaitility.Awaitility;
import org.conductoross.conductor.ai.agentspan.runtime.service.AgentService;
import org.conductoross.conductor.common.metadata.agent.AgentConfig;
import org.conductoross.conductor.common.metadata.agent.AgentStartRequest;
import org.conductoross.conductor.common.metadata.agent.GuardrailConfig;
import org.conductoross.conductor.common.metadata.agent.ToolConfig;
import org.junit.jupiter.api.Disabled;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How many times a run stores the result of a tool, or the arguments of its call, when the tool has
 * a guardrail, on the real engine. Conductor stores the input and the output of every task, so each
 * task that gets the data as input or gives it as output stores one more copy, and the agent loop
 * keeps a copy of the output of each task of each turn.
 *
 * <p>Each test of part A compares a run of a tool without guardrails with a run of the same tool
 * with one guardrail: a regex guardrail that passes, or a custom guardrail that fixes the data. The
 * difference is what the guardrail costs. The target (CCOR-13900): a guardrail that passes stores
 * no extra copy, and a fix is stored once. The tests compare the copies task by task, so a copy
 * saved in one task cannot hide a copy added in another.
 *
 * <p>The tests of part B measure copies that runs without the CCOR-13900 change make too. B3 (an
 * LLM call holds each tool result once) is fixed. B1 and B2 are disabled until their follow-ups.
 *
 * <p>The payload thresholds are set so that no payload goes to external storage: the test reads
 * every copy from the task data, and a task whose input or output is larger than {@link
 * #PAYLOAD_LIMIT_KB} fails, as it does above the server's maximum payload size.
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
            "conductor.app.task-input-payload-size-threshold="
                    + AgentToolGuardrailPayloadEndToEndTest.PAYLOAD_LIMIT_KB
                    + "KB",
            "conductor.app.max-task-input-payload-size-threshold="
                    + AgentToolGuardrailPayloadEndToEndTest.PAYLOAD_LIMIT_KB
                    + "KB",
            "conductor.app.task-output-payload-size-threshold="
                    + AgentToolGuardrailPayloadEndToEndTest.PAYLOAD_LIMIT_KB
                    + "KB",
            "conductor.app.max-task-output-payload-size-threshold="
                    + AgentToolGuardrailPayloadEndToEndTest.PAYLOAD_LIMIT_KB
                    + "KB"
        })
class AgentToolGuardrailPayloadEndToEndTest {

    static final int PAYLOAD_LIMIT_KB = 1024;

    private static final String MODEL = "openai/gpt-4o-mini";
    private static final String WORKER_ID = "tool-guardrail-payload-test";
    private static final String TOOL_PREFIX = "lookup";
    private static final String GUARD_PREFIX = "guard";

    /**
     * The text that the fixing guardrail of {@link #runOneToolCall} replaces with {@link #FIXED}.
     */
    private static final String SECRET = "123-45-6789";

    private static final String FIXED = "FIXED_BY_THE_GUARDRAIL";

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
        registry.add("conductor.redis.workflow-namespace-prefix", () -> "tool-guardrail-payload");
        registry.add("conductor.redis.queue-namespace-prefix", () -> "tool-guardrail-payload");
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

    // ── Tool guardrails (CCOR-13900 part A) ────────────────────────────────────

    /**
     * A result guardrail that passes stores no extra copy of the result: no task stores the result
     * more often than in the same run without a guardrail. A regex guardrail needs no copy of its
     * own: it can read the result where the tool stored it, and store only its verdict.
     */
    @Test
    void passingResultGuardrailStoresNoExtraCopyOfTheResult() {
        String marker = makeName("RESULT_MARKER");
        String result = marker + " " + "x".repeat(20 * 1024);

        Map<String, Integer> unguarded =
                countCopies(runOneToolCall("1", result, Guard.NONE), marker);
        Map<String, Integer> guarded =
                countCopies(runOneToolCall("1", result, Guard.PASS_RESULT), marker);

        Map<String, Integer> over = computeCopiesOverAllowance(unguarded, guarded, Map.of());
        System.out.printf(
                "[payload] result copies: unguarded %d %s; guarded %d %s; over %s%n",
                total(unguarded), unguarded, total(guarded), guarded, over);
        assertTrue(
                over.isEmpty(),
                "a passing result guardrail stored the result more times in "
                        + over
                        + ". Without a guardrail: "
                        + unguarded
                        + ". With a guardrail: "
                        + guarded);
    }

    /**
     * A result guardrail that passes does not make a run fail on the payload limit. Without a
     * guardrail, the largest task payload holds the result twice (the next LLM call), so a result
     * of 30% of the limit fits. It must also fit with a passing result guardrail.
     */
    @Test
    void passingResultGuardrailDoesNotPushATaskOverThePayloadLimit() {
        int size = PAYLOAD_LIMIT_KB * 1024 * 3 / 10;
        String result = makeName("RESULT_MARKER") + " " + "x".repeat(size);

        String unguarded = runOneToolCall("1", result, Guard.NONE);
        assertEquals(
                Workflow.WorkflowStatus.COMPLETED,
                statusOf(unguarded),
                "without a guardrail the result must fit the limit: " + describeFailure(unguarded));

        String guarded = runOneToolCall("1", result, Guard.PASS_RESULT);
        assertEquals(
                Workflow.WorkflowStatus.COMPLETED,
                statusOf(guarded),
                "the guardrail made the run fail: " + describeFailure(guarded));
    }

    /**
     * A call guardrail that passes stores no extra copy of the arguments: no task stores the
     * arguments more often than in the same run without a guardrail. A regex guardrail needs no
     * copy of its own: it can read the arguments in the output of the model, and store only its
     * verdict.
     */
    @Test
    void passingCallGuardrailStoresNoExtraCopyOfTheArguments() {
        String marker = makeName("ARGUMENT_MARKER");
        String argument = marker + " " + "x".repeat(20 * 1024);

        Map<String, Integer> unguarded =
                countCopies(runOneToolCall(argument, "ok", Guard.NONE), marker);
        Map<String, Integer> guarded =
                countCopies(runOneToolCall(argument, "ok", Guard.PASS_CALL), marker);

        Map<String, Integer> over = computeCopiesOverAllowance(unguarded, guarded, Map.of());
        System.out.printf(
                "[payload] argument copies: unguarded %d %s; guarded %d %s; over %s%n",
                total(unguarded), unguarded, total(guarded), guarded, over);
        assertTrue(
                over.isEmpty(),
                "a passing call guardrail stored the arguments more times in "
                        + over
                        + ". Without a guardrail: "
                        + unguarded
                        + ". With a guardrail: "
                        + guarded);
    }

    /**
     * A call guardrail that passes does not make a run fail on the payload limit. Without a
     * guardrail, the largest task payload holds the arguments twice (the loop output and the next
     * LLM call), so arguments of 30% of the limit fit. They must also fit with a passing call
     * guardrail.
     */
    @Test
    void passingCallGuardrailDoesNotPushATaskOverThePayloadLimit() {
        int size = PAYLOAD_LIMIT_KB * 1024 * 3 / 10;
        String argument = makeName("ARGUMENT_MARKER") + " " + "x".repeat(size);

        String unguarded = runOneToolCall(argument, "ok", Guard.NONE);
        assertEquals(
                Workflow.WorkflowStatus.COMPLETED,
                statusOf(unguarded),
                "without a guardrail the arguments must fit the limit: "
                        + describeFailure(unguarded));

        String guarded = runOneToolCall(argument, "ok", Guard.PASS_CALL);
        assertEquals(
                Workflow.WorkflowStatus.COMPLETED,
                statusOf(guarded),
                "the guardrail made the run fail: " + describeFailure(guarded));
    }

    /**
     * A call guardrail that passes stores no extra copy of the arguments also when its tool needs
     * approval. The approval gate reads the calls that the guardrails let run by reference; only
     * the approval task holds them, to show them to the reviewer, as without a guardrail.
     */
    @Test
    void passingCallGuardrailOfAToolThatNeedsApprovalStoresNoExtraCopyOfTheArguments() {
        String marker = makeName("ARGUMENT_MARKER");
        String argument = marker + " " + "x".repeat(20 * 1024);

        Map<String, Integer> unguarded = countCopies(runOneApprovedCall(argument, false), marker);
        Map<String, Integer> guarded = countCopies(runOneApprovedCall(argument, true), marker);

        Map<String, Integer> over = computeCopiesOverAllowance(unguarded, guarded, Map.of());
        System.out.printf(
                "[payload] approved argument copies: unguarded %d %s; guarded %d %s; over %s%n",
                total(unguarded), unguarded, total(guarded), guarded, over);
        assertTrue(
                over.isEmpty(),
                "a passing call guardrail of a tool that needs approval stored the arguments more"
                        + " times in "
                        + over
                        + ". Without a guardrail: "
                        + unguarded
                        + ". With a guardrail: "
                        + guarded);
    }

    /**
     * A fix of a result is stored once: in the output of the guardrail that made it. Each other
     * task that holds the fixed result holds it instead of the result, not in addition to it. So,
     * compared with the same run without a guardrail, the run stores more copies only in the
     * guardrail task (the text it checks, and its fix) and in the copy of its output that the agent
     * loop keeps (part B: the loop keeps the output of every task).
     */
    @Test
    void resultFixIsStoredOnce() {
        String marker = makeName("RESULT_MARKER");
        String result = marker + " " + "x".repeat(20 * 1024) + " " + SECRET;

        Map<String, Integer> unguarded =
                countCopies(runOneToolCall("1", result, Guard.NONE), marker);
        String run = runOneToolCall("1", result, Guard.FIX_RESULT);

        String modelInput = String.valueOf(findLastLlmCall(run).getInputData());
        assertTrue(
                modelInput.contains(FIXED) && !modelInput.contains(SECRET),
                "the model must get the fixed result: " + describeFailure(run));
        assertFixIsStoredOnce("result", unguarded, run, marker);
    }

    /**
     * A fix of a call is stored once: in the output of the guardrail that made it. The tool runs
     * with the fixed arguments, and each other task that holds them holds them instead of the
     * arguments of the model, not in addition to them. The output of the model keeps the call as
     * the model sent it. Measured as in {@link #resultFixIsStoredOnce}.
     */
    @Test
    void callFixIsStoredOnce() {
        String marker = makeName("ARGUMENT_MARKER");
        String argument = marker + " " + "x".repeat(20 * 1024) + " " + SECRET;

        Map<String, Integer> unguarded =
                countCopies(runOneToolCall(argument, "ok", Guard.NONE), marker);
        String run = runOneToolCall(argument, "ok", Guard.FIX_CALL);

        String toolInput = readToolInput(run);
        assertTrue(
                toolInput.contains(FIXED) && !toolInput.contains(SECRET),
                "the tool must run with the fixed arguments: " + describeFailure(run));
        assertFixIsStoredOnce("arguments", unguarded, run, marker);
    }

    /**
     * A reviewer's edit of a result is stored once: in the answer of the reviewer. Compared with
     * the same run without a guardrail, the run stores more copies only in the guardrail task (the
     * text it checks), in the review (the text the reviewer sees, and the answer), and in the copy
     * of the answer that the agent loop keeps (part B). The model sees the edit.
     */
    @Test
    void resultEditIsStoredOnce() {
        String marker = makeName("RESULT_MARKER");
        String result = marker + " " + "x".repeat(20 * 1024) + " " + SECRET;

        Map<String, Integer> unguarded =
                countCopies(runOneToolCall("1", result, Guard.NONE), marker);
        String run = runOneToolCall("1", result, Guard.EDIT_RESULT);

        String modelInput = String.valueOf(findLastLlmCall(run).getInputData());
        assertTrue(
                modelInput.contains(FIXED) && !modelInput.contains(SECRET),
                "the model must get the edited result: " + describeFailure(run));
        assertEditIsStoredOnce("result", unguarded, run, marker);
    }

    /**
     * A reviewer's edit of a call is stored once: in the answer of the reviewer. The tool runs with
     * the edited arguments. Measured as in {@link #resultEditIsStoredOnce}.
     */
    @Test
    void callEditIsStoredOnce() {
        String marker = makeName("ARGUMENT_MARKER");
        String argument = marker + " " + "x".repeat(20 * 1024) + " " + SECRET;

        Map<String, Integer> unguarded =
                countCopies(runOneToolCall(argument, "ok", Guard.NONE), marker);
        String run = runOneToolCall(argument, "ok", Guard.EDIT_CALL);

        String toolInput = readToolInput(run);
        assertTrue(
                toolInput.contains(FIXED) && !toolInput.contains(SECRET),
                "the tool must run with the edited arguments: " + describeFailure(run));
        assertEditIsStoredOnce("arguments", unguarded, run, marker);
    }

    // ── On main too (CCOR-13900 part B) ────────────────────────────────────────

    /**
     * B1: a custom or external guardrail gets the text it checks once. Measured on an agent-level
     * custom guardrail, an agent-level external guardrail and a custom call guardrail: the worker
     * task of each guardrail must hold the text at most once.
     */
    @Test
    @Disabled(
            "B1: the worker gets the text under six input names; guardrail functions of other"
                    + " frameworks read their own parameter names. Fix in CCOR-13879, section 7.")
    void customAndExternalGuardrailWorkersGetTheCheckedTextOnce() {
        Map<String, Integer> copies = new LinkedHashMap<>();

        // Agent-level custom and external guardrails check the answer of the model.
        for (String type : List.of("custom", "external")) {
            String marker = makeName("ANSWER_MARKER");
            String answer = marker + " " + "x".repeat(20 * 1024);
            String guardName = makeName("check_answer");
            GuardrailConfig.GuardrailConfigBuilder guard =
                    GuardrailConfig.builder()
                            .name(guardName)
                            .guardrailType(type)
                            .position("output")
                            .onFail("retry");
            if ("custom".equals(type)) {
                guard.taskName(guardName);
            }
            Workers workers = new Workers().add(guardName, passAlways());
            String run = startAgent(List.of(), List.of(guard.build()), 10, "Answer");
            completeScriptedLlm(runToNextLlmCall(run, workers), buildTextTurn(answer));
            assertNull(runToNextLlmCall(run, workers), "the run must end after the answer");
            copies.put("agent " + type, countCopiesInWorker(run, guardName, marker));
        }

        // A custom call guardrail checks the call of the model.
        String marker = makeName("ARGUMENT_MARKER");
        String argument = marker + " " + "x".repeat(20 * 1024);
        String tool = makeName("lookup");
        String guardName = makeName("check_call");
        Workers workers =
                new Workers()
                        .add(tool, input -> Map.of("result", "ok"))
                        .add(guardName, passAlways());
        String run =
                startAgent(
                        List.of(
                                buildWorkerTool(
                                        tool,
                                        GuardrailConfig.builder()
                                                .name(guardName)
                                                .guardrailType("custom")
                                                .taskName(guardName)
                                                .position("input")
                                                .onFail("retry")
                                                .build())),
                        List.of(),
                        10,
                        "Look it up");
        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("text", argument))));
        Task answer = runToNextLlmCall(run, workers);
        assertNotNull(answer, "the call must run");
        completeScriptedLlm(answer, buildTextTurn("done"));
        assertNull(runToNextLlmCall(run, workers), "the run must end after the answer");
        copies.put("tool call custom", countCopiesInWorker(run, guardName, marker));

        System.out.printf("[payload] B1 copies in the guardrail worker task input: %s%n", copies);
        assertTrue(
                copies.values().stream().allMatch(n -> n <= 1),
                "a guardrail worker got the text more than once: " + copies);
    }

    /**
     * B3: an LLM call holds each tool result once. The provider gets a tool result from the output
     * of the tool call ({@code LLMHelper}); the text of the tool message was a second copy that no
     * provider reads.
     */
    @Test
    void llmCallHoldsEachToolResultOnce() {
        String marker = makeName("RESULT_MARKER");
        String result = marker + " " + "x".repeat(20 * 1024);

        String run = runOneToolCall("1", result, Guard.NONE);

        Task next = findLastLlmCall(run);
        int copies = countOccurrences(String.valueOf(next.getInputData()), marker);
        System.out.printf("[payload] B3 copies of the result in the next LLM call: %d%n", copies);
        assertEquals(1, copies, "the LLM call after the tool call must hold the result once");
    }

    /**
     * B2: the agent loop does not keep the outputs of every turn. The model calls a tool in each
     * turn; each result is 10% of the payload limit. After the third turn, the output of the loop
     * task must not hold the result of the first turn. The test also records, for each turn, the
     * size of the loop output and of the input of the LLM call, and how the run ends.
     */
    @Test
    @Disabled(
            "B2: the agent loop keeps the output of every turn. Fix in the follow-up of"
                    + " CCOR-13900 (keepLastN or captureOutput for the agent loop).")
    void agentLoopOutputDoesNotKeepEarlierTurns() {
        String marker = makeName("RESULT_MARKER");
        String filler = "x".repeat(PAYLOAD_LIMIT_KB * 1024 / 10);
        String tool = makeName("lookup");
        Workers workers =
                new Workers()
                        .add(
                                tool,
                                input ->
                                        Map.of(
                                                "result",
                                                marker + "_T" + input.get("turn") + " " + filler));
        String run = startAgent(List.of(buildWorkerTool(tool)), List.of(), 30, "Look it up");
        String firstResult = marker + "_T1 ";

        List<String> turns = new ArrayList<>();
        int firstResultInLoopAfterTurn3 = -1;
        for (int turn = 1; turn <= 12; turn++) {
            Task llm = runToNextLlmCall(run, workers);
            if (llm == null) {
                break;
            }
            Workflow workflow = executionService.getExecutionStatus(run, true);
            String loopOutput = String.valueOf(readLoopTask(workflow).getOutputData());
            String llmInput = String.valueOf(llm.getInputData());
            turns.add(
                    String.format(
                            "before LLM call %d: loop output %d KB (%d results), LLM input %d KB"
                                    + " (%d results)",
                            turn,
                            loopOutput.length() / 1024,
                            countOccurrences(loopOutput, marker + "_T"),
                            llmInput.length() / 1024,
                            countOccurrences(llmInput, marker + "_T")));
            if (turn == 4) {
                firstResultInLoopAfterTurn3 = countOccurrences(loopOutput, firstResult);
            }
            completeScriptedLlm(
                    llm,
                    buildToolCallTurn(buildToolCall("call_" + turn, tool, Map.of("turn", turn))));
        }
        String outcome = statusOf(run) + ": " + describeFailure(run);
        System.out.printf("[payload] B2 turns: %s; outcome %s%n", turns, outcome);
        assertTrue(firstResultInLoopAfterTurn3 >= 0, "the run must reach turn 4: " + outcome);
        assertEquals(
                0,
                firstResultInLoopAfterTurn3,
                "after 3 turns the loop output still holds the result of turn 1. Turns: "
                        + turns
                        + ". Outcome: "
                        + outcome);
    }

    // ── Scenario ───────────────────────────────────────────────────────────────

    /** The guardrail of the tool in {@link #runOneToolCall}. */
    private enum Guard {
        /** No guardrail. */
        NONE,
        /** A regex that never matches, at position {@code output}: passes the result. */
        PASS_RESULT,
        /** A regex that never matches, at position {@code input}: passes the call. */
        PASS_CALL,
        /** A custom guardrail at position {@code output}: fixes the result ({@link #fixSecret}). */
        FIX_RESULT,
        /** A custom guardrail at position {@code input}: fixes the call ({@link #fixSecret}). */
        FIX_CALL,
        /**
         * A custom guardrail at position {@code output} with a human review: a reviewer edits the
         * result ({@link #reviewSecret}).
         */
        EDIT_RESULT,
        /**
         * A custom guardrail at position {@code input} with a human review: a reviewer edits the
         * call ({@link #reviewSecret}).
         */
        EDIT_CALL
    }

    /**
     * Runs an agent whose model calls one tool once, with {@code argument}, and then answers. The
     * tool returns {@code result} and has the guardrail {@code guard}. Returns the execution id
     * after the run ended.
     */
    private String runOneToolCall(String argument, String result, Guard guard) {
        String tool = makeName(TOOL_PREFIX);
        String guardName = makeName(GUARD_PREFIX);
        Workers workers = new Workers().add(tool, input -> Map.of("result", result));
        if (guard == Guard.FIX_RESULT || guard == Guard.FIX_CALL) {
            workers.add(guardName, fixSecret());
        }
        boolean edit = guard == Guard.EDIT_RESULT || guard == Guard.EDIT_CALL;
        if (edit) {
            workers.add(guardName, reviewSecret());
        }
        ToolConfig toolConfig =
                switch (guard) {
                    case NONE -> buildWorkerTool(tool);
                    case PASS_RESULT ->
                            buildWorkerTool(tool, neverMatchingRegex(guardName, "output"));
                    case PASS_CALL -> buildWorkerTool(tool, neverMatchingRegex(guardName, "input"));
                    case FIX_RESULT -> buildWorkerTool(tool, fixingGuardrail(guardName, "output"));
                    case FIX_CALL -> buildWorkerTool(tool, fixingGuardrail(guardName, "input"));
                    case EDIT_RESULT ->
                            buildWorkerTool(tool, reviewedGuardrail(guardName, "output"));
                    case EDIT_CALL -> buildWorkerTool(tool, reviewedGuardrail(guardName, "input"));
                };
        String run = startAgent(List.of(toolConfig), "Look it up");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("text", argument))));
        if (edit) {
            Task review = runToHumanTask(run, workers);
            assertNotNull(review, "a reviewer must check the data: " + describeFailure(run));
            String content = String.valueOf(review.getInputData().get("llm_output"));
            assertTrue(content.contains(SECRET), "the reviewer must see the data: " + content);
            answerHumanTask(
                    review,
                    Map.of("approved", false, "edited_output", content.replace(SECRET, FIXED)));
        }
        Task answer = runToNextLlmCall(run, workers);
        if (answer != null) {
            completeScriptedLlm(answer, buildTextTurn("done"));
            Task more = runToNextLlmCall(run, workers);
            assertNull(more, "the run must end after the answer");
        }
        return run;
    }

    // ── Measuring ──────────────────────────────────────────────────────────────

    /**
     * The number of copies of {@code marker} in the stored data of the run, for each task that
     * holds one (its input and its output), and for the workflow (its variables and its output).
     */
    private Map<String, Integer> countCopies(String workflowId, String marker) {
        assertEquals(
                Workflow.WorkflowStatus.COMPLETED,
                statusOf(workflowId),
                "the run must complete: " + describeFailure(workflowId));
        Workflow workflow = executionService.getExecutionStatus(workflowId, true);
        Map<String, Integer> copies = new LinkedHashMap<>();
        for (Task task : workflow.getTasks()) {
            int n =
                    countOccurrences(String.valueOf(task.getInputData()), marker)
                            + countOccurrences(String.valueOf(task.getOutputData()), marker);
            if (n > 0) {
                copies.merge(withoutRunNames(task.getReferenceTaskName()), n, Integer::sum);
            }
        }
        int inWorkflow =
                countOccurrences(String.valueOf(workflow.getVariables()), marker)
                        + countOccurrences(String.valueOf(workflow.getOutput()), marker);
        if (inWorkflow > 0) {
            copies.put("(workflow variables and output)", inWorkflow);
        }
        return copies;
    }

    /**
     * The reference name of a task without the generated agent and tool names, so that two runs can
     * be compared.
     */
    private static String withoutRunNames(String ref) {
        return ref.replaceAll("agent_[0-9a-f_]{36}", "<agent>")
                .replaceAll(TOOL_PREFIX + "_[0-9a-f_]{36}", "<tool>")
                .replaceAll(GUARD_PREFIX + "_[0-9a-f_]{36}", "<guard>");
    }

    /** Whether {@code name} was made by {@link #makeName} from {@code prefix}. */
    private static boolean isRunName(String name, String prefix) {
        return name != null && name.matches(prefix + "_[0-9a-f_]{36}");
    }

    /**
     * Asserts that a fix is stored once (see {@link #resultFixIsStoredOnce}). {@code marker} is in
     * the data and in its fix, so its copies are the copies of both.
     */
    private void assertFixIsStoredOnce(
            String data, Map<String, Integer> unguarded, String run, String marker) {
        Map<String, Integer> fixed = countCopies(run, marker);
        Map<String, Integer> allowed = new LinkedHashMap<>();
        // The guardrail task holds the text it checks and its fix. The agent loop keeps a copy of
        // the output of the guardrail, so of the fix (part B).
        allowCopiesIn(allowed, findGuardrailWorker(run), marker);
        allowed.put(nameInCopies(findLoopTask(run)), 1);
        Map<String, Integer> over = computeCopiesOverAllowance(unguarded, fixed, allowed);
        Map<String, Integer> originals = countCopies(run, SECRET);
        Map<String, Integer> fixes = countCopies(run, FIXED);
        System.out.printf(
                "[payload] %s fix: unguarded %d %s; fixed %d %s; allowed in addition %s;"
                        + " over %s; the original %s; the fix %s%n",
                data,
                total(unguarded),
                unguarded,
                total(fixed),
                fixed,
                allowed,
                over,
                originals,
                fixes);
        assertTrue(
                over.isEmpty(),
                "a fix of the "
                        + data
                        + " was stored more times than once, in "
                        + over
                        + ". Without a guardrail, the "
                        + data
                        + ": "
                        + unguarded
                        + ". With the fixing guardrail, the "
                        + data
                        + " or its fix: "
                        + fixed
                        + ". Allowed in addition: "
                        + allowed
                        + ". The original alone: "
                        + originals
                        + ". The fix alone: "
                        + fixes);
    }

    /**
     * Asserts that a reviewer's edit is stored once (see {@link #resultEditIsStoredOnce}). {@code
     * marker} is in the data and in the edit, so its copies are the copies of both.
     */
    private void assertEditIsStoredOnce(
            String data, Map<String, Integer> unguarded, String run, String marker) {
        Map<String, Integer> edited = countCopies(run, marker);
        Map<String, Integer> allowed = new LinkedHashMap<>();
        // The guardrail task holds the text it checks; the review holds the text the reviewer sees
        // and the answer. The agent loop keeps a copy of the output of the review, so of the
        // answer (part B).
        allowCopiesIn(allowed, findGuardrailWorker(run), marker);
        allowCopiesIn(allowed, findReview(run), marker);
        allowed.put(nameInCopies(findLoopTask(run)), 1);
        Map<String, Integer> over = computeCopiesOverAllowance(unguarded, edited, allowed);
        System.out.printf(
                "[payload] %s edit: unguarded %d %s; edited %d %s; allowed in addition %s;"
                        + " over %s; the edit %s%n",
                data,
                total(unguarded),
                unguarded,
                total(edited),
                edited,
                allowed,
                over,
                countCopies(run, FIXED));
        assertTrue(
                over.isEmpty(),
                "a reviewer's edit of the "
                        + data
                        + " was stored more times than once, in "
                        + over
                        + ". Without a guardrail, the "
                        + data
                        + ": "
                        + unguarded
                        + ". With the reviewed guardrail, the "
                        + data
                        + " or its edit: "
                        + edited
                        + ". Allowed in addition: "
                        + allowed
                        + ". The edit alone: "
                        + countCopies(run, FIXED));
    }

    /**
     * The tasks of {@code guarded} that store more copies than in {@code unguarded} plus their
     * allowance in {@code allowed}, with the number of copies over. Each task is compared on its
     * own, so a copy saved in one task cannot hide a copy added in another.
     */
    private static Map<String, Integer> computeCopiesOverAllowance(
            Map<String, Integer> unguarded,
            Map<String, Integer> guarded,
            Map<String, Integer> allowed) {
        Map<String, Integer> over = new LinkedHashMap<>();
        guarded.forEach(
                (task, copies) -> {
                    int limit = unguarded.getOrDefault(task, 0) + allowed.getOrDefault(task, 0);
                    if (copies > limit) {
                        over.put(task, copies - limit);
                    }
                });
        return over;
    }

    /** Allows {@code task} the copies of {@code marker} that it holds, in its input and output. */
    private static void allowCopiesIn(Map<String, Integer> allowed, Task task, String marker) {
        allowed.put(
                nameInCopies(task),
                countOccurrences(String.valueOf(task.getInputData()), marker)
                        + countOccurrences(String.valueOf(task.getOutputData()), marker));
    }

    /** The name of {@code task} in the copies of {@link #countCopies}. */
    private static String nameInCopies(Task task) {
        return withoutRunNames(task.getReferenceTaskName());
    }

    /** The human review of {@link #runOneToolCall}. */
    private Task findReview(String workflowId) {
        List<Task> reviews =
                executionService.getExecutionStatus(workflowId, true).getTasks().stream()
                        .filter(t -> "HUMAN".equals(t.getTaskType()))
                        .toList();
        assertEquals(1, reviews.size(), "the review must run once");
        return reviews.get(0);
    }

    /** The guardrail worker task of {@link #runOneToolCall}. */
    private Task findGuardrailWorker(String workflowId) {
        List<Task> workerTasks =
                executionService.getExecutionStatus(workflowId, true).getTasks().stream()
                        .filter(t -> isRunName(t.getTaskDefName(), GUARD_PREFIX))
                        .toList();
        assertEquals(1, workerTasks.size(), "the guardrail worker must run once");
        return workerTasks.get(0);
    }

    /** The DO_WHILE task of the agent loop of the run. */
    private Task findLoopTask(String workflowId) {
        return readLoopTask(executionService.getExecutionStatus(workflowId, true));
    }

    /** The input of the tool task of {@link #runOneToolCall}: the arguments the tool ran with. */
    private String readToolInput(String workflowId) {
        List<Task> toolTasks =
                executionService.getExecutionStatus(workflowId, true).getTasks().stream()
                        .filter(t -> isRunName(t.getTaskDefName(), TOOL_PREFIX))
                        .toList();
        assertEquals(1, toolTasks.size(), "the tool must run once: " + describeFailure(workflowId));
        return String.valueOf(toolTasks.get(0).getInputData());
    }

    /** The last LLM call of the run. */
    private Task findLastLlmCall(String workflowId) {
        return executionService.getExecutionStatus(workflowId, true).getTasks().stream()
                .filter(t -> "LLM_CHAT_COMPLETE".equals(t.getTaskType()))
                .reduce((first, second) -> second)
                .orElseThrow(() -> new AssertionError("the run has no LLM call"));
    }

    /** The copies of {@code marker} in the input of the worker task {@code taskName}. */
    private int countCopiesInWorker(String workflowId, String taskName, String marker) {
        Workflow workflow = executionService.getExecutionStatus(workflowId, true);
        List<Task> workerTasks =
                workflow.getTasks().stream()
                        .filter(t -> taskName.equals(t.getTaskDefName()))
                        .toList();
        assertTrue(!workerTasks.isEmpty(), "the guardrail worker task must run: " + taskName);
        return workerTasks.stream()
                .mapToInt(t -> countOccurrences(String.valueOf(t.getInputData()), marker))
                .sum();
    }

    /** The DO_WHILE task of the agent loop. */
    private static Task readLoopTask(Workflow workflow) {
        return workflow.getTasks().stream()
                .filter(t -> "DO_WHILE".equals(t.getTaskType()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no agent loop task"));
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + needle.length())) {
            count++;
        }
        return count;
    }

    private static int total(Map<String, Integer> copies) {
        return copies.values().stream().mapToInt(Integer::intValue).sum();
    }

    private String describeFailure(String workflowId) {
        Workflow workflow = executionService.getExecutionStatus(workflowId, true);
        String failedTasks =
                workflow.getTasks().stream()
                        .filter(t -> t.getStatus() != null && !t.getStatus().isSuccessful())
                        .map(t -> t.getReferenceTaskName() + ": " + t.getReasonForIncompletion())
                        .collect(Collectors.joining("; "));
        return workflow.getStatus()
                + " ("
                + workflow.getReasonForIncompletion()
                + ") failed tasks: ["
                + failedTasks
                + "]";
    }

    // ── Engine driver (as in AgentToolGuardrailContractEndToEndTest) ───────────

    private String startAgent(List<ToolConfig> tools, String prompt) {
        return startAgent(tools, List.of(), 10, prompt);
    }

    private String startAgent(
            List<ToolConfig> tools, List<GuardrailConfig> guardrails, int maxTurns, String prompt) {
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

    /**
     * Runs an agent whose model calls a tool that needs approval once, with {@code argument}. The
     * reviewer approves the call, it runs, and the model answers. With {@code guarded}, the tool
     * has a regex call guardrail that passes. Returns the execution id after the run ended.
     */
    private String runOneApprovedCall(String argument, boolean guarded) {
        String tool = makeName(TOOL_PREFIX);
        Workers workers = new Workers().add(tool, input -> Map.of("result", "ok"));
        ToolConfig toolConfig =
                ToolConfig.builder()
                        .name(tool)
                        .description("Test tool " + tool)
                        .toolType("worker")
                        .approvalRequired(true)
                        .guardrails(
                                guarded
                                        ? List.of(
                                                neverMatchingRegex(makeName(GUARD_PREFIX), "input"))
                                        : List.of())
                        .build();
        String run = startAgent(List.of(toolConfig), "Look it up");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("text", argument))));
        answerHumanTask(runToHumanTask(run, workers), Map.of("approved", true));
        Task answer = runToNextLlmCall(run, workers);
        assertNotNull(answer, "the approved call must run: " + describeFailure(run));
        completeScriptedLlm(answer, buildTextTurn("done"));
        assertNull(runToNextLlmCall(run, workers), "the run must end after the answer");
        return run;
    }

    /**
     * Runs the engine and serves the worker tasks until a human task waits for an answer. Returns
     * that HUMAN task, or null when the run ends or schedules an LLM call first.
     */
    private Task runToHumanTask(String workflowId, Workers workers) {
        AtomicReference<Task> human = new AtomicReference<>();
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
                            Optional<Task> waiting =
                                    workflow.getTasks().stream()
                                            .filter(t -> "HUMAN".equals(t.getTaskType()))
                                            .filter(t -> t.getStatus() == Task.Status.IN_PROGRESS)
                                            .findFirst();
                            waiting.ifPresent(human::set);
                            return waiting.isPresent() || workflow.getStatus().isTerminal();
                        });
        return human.get();
    }

    /** Completes a human task with the answer of the reviewer, as the task API does. */
    private void answerHumanTask(Task human, Map<String, Object> answer) {
        assertNotNull(human, "expected a human task");
        TaskResult result = new TaskResult();
        result.setTaskId(human.getTaskId());
        result.setWorkflowInstanceId(human.getWorkflowInstanceId());
        result.setStatus(TaskResult.Status.COMPLETED);
        result.setOutputData(answer);
        workflowExecutor.updateTask(result);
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

    /** Polls and completes the tool tasks, server side, as a worker would. */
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

    private Workflow.WorkflowStatus statusOf(String workflowId) {
        return executionService.getExecutionStatus(workflowId, false).getStatus();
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

    private static GuardrailConfig neverMatchingRegex(String name, String position) {
        return GuardrailConfig.builder()
                .name(name)
                .guardrailType("regex")
                .patterns(List.of("NEVER_IN_THE_DATA_[0-9]{40}"))
                .mode("block")
                .position(position)
                .onFail("retry")
                .build();
    }

    /** A custom guardrail with on_fail=fix. Its worker is {@link #fixSecret}. */
    private static GuardrailConfig fixingGuardrail(String name, String position) {
        return GuardrailConfig.builder()
                .name(name)
                .guardrailType("custom")
                .taskName(name)
                .position(position)
                .onFail("fix")
                .build();
    }

    /** Fixes the content by replacing {@link #SECRET} with {@link #FIXED}. */
    private static Function<Map<String, Object>, Map<String, Object>> fixSecret() {
        return input -> {
            String content = String.valueOf(input.get("content"));
            return content.contains(SECRET)
                    ? Map.of(
                            "passed",
                            false,
                            "message",
                            "fixed",
                            "fixed_output",
                            content.replace(SECRET, FIXED))
                    : Map.of("passed", true);
        };
    }

    /** A custom guardrail with on_fail=human. Its worker is {@link #reviewSecret}. */
    private static GuardrailConfig reviewedGuardrail(String name, String position) {
        return GuardrailConfig.builder()
                .name(name)
                .guardrailType("custom")
                .taskName(name)
                .position(position)
                .onFail("human")
                .build();
    }

    /** Asks for a human review when the content holds {@link #SECRET}. */
    private static Function<Map<String, Object>, Map<String, Object>> reviewSecret() {
        return input ->
                String.valueOf(input.get("content")).contains(SECRET)
                        ? Map.of("passed", false, "message", "needs a review")
                        : Map.of("passed", true);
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

    private static Function<Map<String, Object>, Map<String, Object>> passAlways() {
        return input -> Map.of("passed", true);
    }

    /** The tool and guardrail tasks the test serves. */
    private static final class Workers {

        private final Map<String, Function<Map<String, Object>, Map<String, Object>>> handlers =
                new LinkedHashMap<>();

        Workers add(String taskType, Function<Map<String, Object>, Map<String, Object>> handler) {
            handlers.put(taskType, handler);
            return this;
        }

        Set<String> taskTypes() {
            return handlers.keySet();
        }

        Map<String, Object> execute(String taskType, Map<String, Object> input) {
            return handlers.get(taskType).apply(input);
        }
    }
}
