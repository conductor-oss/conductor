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
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tool guardrails that work together, checked on the real engine. Each test combines two or more
 * fixes of CCOR-13801 (specs/agent-guardrails/tool-guardrails.md): several guardrails on one tool,
 * several calls to one tool, failures after a fix, and a retried LLM call.
 *
 * <p>The test scripts the model's turns and serves the tool and custom guardrail tasks itself,
 * through the server's own services. It needs no provider key, only Redis. Its engine driver is the
 * same as the one of {@code AgentToolGuardrailContractEndToEndTest}.
 *
 * <p>Providers get the output of each tool call, not the text of the tool message (LLMHelper). The
 * tests read that output with {@link #readToolResultsForProvider(Task)}.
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
class AgentGuardrailCompositionEndToEndTest {

    private static final String MODEL = "openai/gpt-4o-mini";
    private static final String WORKER_ID = "guardrail-composition-test";
    private static final String BLOCKED = "[A guardrail blocked this call";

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
        registry.add("conductor.redis.workflow-namespace-prefix", () -> "guardrail-composition");
        registry.add("conductor.redis.queue-namespace-prefix", () -> "guardrail-composition");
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

    // ── Two fixes on one result ────────────────────────────────────────────────

    /**
     * T3: two result guardrails fix the same result. The second guardrail checks the first fix, and
     * the model gets both fixes and none of the removed values.
     */
    @Test
    void twoResultFixesBothReachTheModel() {
        String tool = makeName("crm");
        String names = makeName("names");
        String ssn = makeName("ssn");
        Workers workers =
                new Workers()
                        .add(names, fixByReplacing("Alice", "[NAME]"))
                        .add(ssn, fixByReplacing("123-45-6789", "[REDACTED]"))
                        .add(tool, returnResult("Customer Alice, SSN 123-45-6789"));
        String run =
                startAgent(
                        List.of(
                                buildWorkerTool(
                                        tool,
                                        buildGuardrail(names, "output", "fix"),
                                        buildGuardrail(ssn, "output", "fix"))),
                        "Look up the customer");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("id", "c1"))));
        Task next = runToNextLlmCall(run, workers);

        assertNotNull(next, "the model must get the result");
        assertEquals(1, workers.inputsOf(tool).size(), "the tool must run once");
        assertTrue(
                readContent(workers.inputsOf(ssn).get(0)).contains("[NAME]"),
                "the second guardrail must check the first fix: "
                        + readContent(workers.inputsOf(ssn).get(0)));
        String messages = readMessages(next);
        assertFalse(messages.contains("Alice"), "the model saw the name: " + messages);
        assertFalse(messages.contains("123-45-6789"), "the model saw the SSN: " + messages);
        String results = String.valueOf(readToolResultsForProvider(next));
        assertTrue(
                results.contains("Customer [NAME], SSN [REDACTED]"),
                "the provider must get both fixes: " + results);
    }

    // ── T5: retry budgets of several guardrails ────────────────────────────────

    /**
     * T5: two guardrails on one tool fail in turn. Each has {@code maxRetries} 2 and counts only
     * its own failures: the run ends at the third failure of the first guardrail, in turn 5.
     */
    @Test
    void twoGuardrailsOnOneToolKeepTheirOwnRetryBudgets() {
        String tool = makeName("steps");
        String alpha = makeName("alpha");
        String beta = makeName("beta");
        Workers workers =
                new Workers()
                        .add(alpha, rejectWhenContains("alpha", "no alpha"))
                        .add(beta, rejectWhenContains("beta", "no beta"))
                        .add(tool, returnResult("ok"));
        String run =
                startAgent(
                        List.of(
                                buildWorkerTool(
                                        tool,
                                        buildRetryGuardrail(alpha, null, 2),
                                        buildRetryGuardrail(beta, null, 2))),
                        "Run the steps");

        Task next = runToNextLlmCall(run, workers);
        String[] words = {"alpha", "beta", "alpha", "beta"};
        for (int turn = 1; turn <= words.length; turn++) {
            completeScriptedLlm(
                    next,
                    buildToolCallTurn(
                            buildToolCall("call_" + turn, tool, Map.of("q", words[turn - 1]))));
            next = runToNextLlmCall(run, workers);
            assertNotNull(
                    next,
                    "turn "
                            + turn
                            + ": the failure must be retried; run status: "
                            + executionService.getExecutionStatus(run, false).getStatus());
        }
        completeScriptedLlm(
                next, buildToolCallTurn(buildToolCall("call_5", tool, Map.of("q", "alpha"))));

        assertNull(runToNextLlmCall(run, workers), "the third failure of alpha must end the run");
        assertEquals(
                Workflow.WorkflowStatus.FAILED,
                executionService.getExecutionStatus(run, false).getStatus());
        assertEquals(List.of(), workers.inputsOf(tool), "no blocked call may run");
    }

    /**
     * T1, T5: the same guardrail on two tools keeps a budget for each tool. With one shared budget,
     * the run would end in turn 3.
     */
    @Test
    void sameGuardrailOnTwoToolsKeepsABudgetForEachTool() {
        String mail = makeName("mail");
        String db = makeName("db");
        String guard = makeName("no_bad");
        Workers workers =
                new Workers()
                        .add(guard, rejectWhenContains("forbidden", "no forbidden input"))
                        .add(mail, returnResult("sent"))
                        .add(db, returnResult("done"));
        String run =
                startAgent(
                        List.of(
                                buildWorkerTool(mail, buildRetryGuardrail(guard, null, 2)),
                                buildWorkerTool(db, buildRetryGuardrail(guard, null, 2))),
                        "Do both");

        Task next = runToNextLlmCall(run, workers);
        String[] tools = {mail, db, mail, db};
        for (int turn = 1; turn <= tools.length; turn++) {
            completeScriptedLlm(
                    next,
                    buildToolCallTurn(
                            buildToolCall(
                                    "call_" + turn, tools[turn - 1], Map.of("q", "forbidden"))));
            next = runToNextLlmCall(run, workers);
            assertNotNull(
                    next,
                    "turn "
                            + turn
                            + ": the failure must be retried; run status: "
                            + executionService.getExecutionStatus(run, false).getStatus());
        }
        completeScriptedLlm(
                next, buildToolCallTurn(buildToolCall("call_5", mail, Map.of("q", "forbidden"))));

        assertNull(
                runToNextLlmCall(run, workers),
                "the third failure for the mail tool must end the run");
        assertEquals(
                Workflow.WorkflowStatus.FAILED,
                executionService.getExecutionStatus(run, false).getStatus());
    }

    /**
     * T2, T5: the same guardrail checks the call and the result of one tool. The call check and the
     * result check keep separate budgets. With one shared budget, the run would end in turn 3.
     */
    @Test
    void sameGuardrailAtBothPositionsOfOneToolKeepsABudgetForEach() {
        String tool = makeName("lookup");
        String guard = makeName("no_secrets");
        Workers workers =
                new Workers()
                        .add(guard, rejectWhenContainsAny("not allowed", "forbidden", "secret"))
                        .add(tool, returnResult("secret data"));
        String run =
                startAgent(
                        List.of(
                                buildWorkerTool(
                                        tool,
                                        buildRetryGuardrail(guard, "input", 2),
                                        buildRetryGuardrail(guard, "output", 2))),
                        "Look it up");

        Task next = runToNextLlmCall(run, workers);
        String[] queries = {"forbidden", "ok", "forbidden", "ok"};
        for (int turn = 1; turn <= queries.length; turn++) {
            completeScriptedLlm(
                    next,
                    buildToolCallTurn(
                            buildToolCall("call_" + turn, tool, Map.of("q", queries[turn - 1]))));
            next = runToNextLlmCall(run, workers);
            assertNotNull(
                    next,
                    "turn "
                            + turn
                            + ": the failure must be retried; run status: "
                            + executionService.getExecutionStatus(run, false).getStatus());
        }
        assertEquals(
                2, workers.inputsOf(tool).size(), "only the calls that passed may run: turns 2, 4");
        completeScriptedLlm(
                next, buildToolCallTurn(buildToolCall("call_5", tool, Map.of("q", "forbidden"))));

        assertNull(
                runToNextLlmCall(run, workers),
                "the third failure of the call check must end the run");
        assertEquals(
                Workflow.WorkflowStatus.FAILED,
                executionService.getExecutionStatus(run, false).getStatus());
    }

    // ── Several calls to one tool ──────────────────────────────────────────────

    /** T4, T6: two calls to one tool pass the guardrail. Both run, and each gets its result. */
    @Test
    void twoCallsToOneToolBothRunWhenTheGuardrailPasses() {
        String tool = makeName("search");
        String guard = makeName("check");
        Workers workers =
                new Workers().add(guard, passAlways()).add(tool, echoQuery("result for "));
        String run =
                startAgent(
                        List.of(buildWorkerTool(tool, buildGuardrail(guard, null, "retry"))),
                        "Search twice");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(
                        buildToolCall("call_1", tool, Map.of("q", "one")),
                        buildToolCall("call_2", tool, Map.of("q", "two"))));
        Task next = runToNextLlmCall(run, workers);

        assertNotNull(next, "the model must get the results");
        assertEquals(
                Set.of("one", "two"),
                queriesOf(workers.inputsOf(tool)),
                "both calls must run, once each");
        List<Object> results = readToolResultsForProvider(next);
        assertEquals(2, results.size(), "each call must get one result: " + results);
        assertTrue(
                String.valueOf(results).contains("result for one")
                        && String.valueOf(results).contains("result for two"),
                "the provider must get both results: " + results);
    }

    /**
     * T4: a fix with two calls to one tool cannot map back to one call, so the server blocks both.
     * Each call still gets a tool result, and the fixed-away text never comes back.
     */
    @Test
    void aFixWithTwoCallsToOneToolBlocksBothCalls() {
        String tool = makeName("process");
        String guard = makeName("safety");
        Workers workers =
                new Workers()
                        .add(guard, fixByReplacing("DANGER", "SAFE"))
                        .add(tool, echoQuery("processed "));
        String run =
                startAgent(
                        List.of(buildWorkerTool(tool, buildGuardrail(guard, null, "fix"))),
                        "Process both");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(
                        buildToolCall("call_1", tool, Map.of("q", "DANGER one")),
                        buildToolCall("call_2", tool, Map.of("q", "DANGER two"))));
        Task next = runToNextLlmCall(run, workers);

        assertNotNull(next, "a blocked call must give the model another turn");
        assertEquals(List.of(), workers.inputsOf(tool), "neither call may run");
        List<Object> results = readToolResultsForProvider(next);
        assertEquals(2, results.size(), "each call must get one result: " + results);
        assertTrue(
                results.stream().allMatch(r -> String.valueOf(r).contains(BLOCKED)),
                "both results must say that the call was blocked: " + results);
        assertFalse(
                readMessages(next).contains("DANGER"),
                "the next call must not send the rejected arguments again: " + readMessages(next));
    }

    /**
     * T4: a result fix with two calls to one tool cannot map back to one result, so the server
     * blocks both results. The tool ran twice; the model gets neither raw result.
     */
    @Test
    void aResultFixWithTwoCallsToOneToolBlocksBothResults() {
        String tool = makeName("records");
        String guard = makeName("ssn");
        Workers workers =
                new Workers()
                        .add(guard, fixByReplacing("123-45-6789", "[REDACTED]"))
                        .add(tool, echoQuery("SSN 123-45-6789 for "));
        String run =
                startAgent(
                        List.of(buildWorkerTool(tool, buildGuardrail(guard, "output", "fix"))),
                        "Fetch both records");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(
                        buildToolCall("call_1", tool, Map.of("q", "one")),
                        buildToolCall("call_2", tool, Map.of("q", "two"))));
        Task next = runToNextLlmCall(run, workers);

        assertNotNull(next, "the model must get a result for each call");
        assertEquals(2, workers.inputsOf(tool).size(), "both calls ran before the result check");
        String messages = readMessages(next);
        assertFalse(messages.contains("123-45-6789"), "the model saw a raw result: " + messages);
        List<Object> results = readToolResultsForProvider(next);
        assertEquals(2, results.size(), "each call must get one result: " + results);
        assertFalse(
                String.valueOf(results).contains("123-45-6789"),
                "the provider got a raw result: " + results);
    }

    /**
     * T1, T6: a guardrail blocks two calls to tool A. The call to tool B in the same turn runs, and
     * each of the three calls gets exactly one result.
     */
    @Test
    void blockedCallsToOneToolDoNotStopACallToAnotherTool() {
        String db = makeName("db");
        String ping = makeName("ping");
        String guard = makeName("no_drop");
        Workers workers =
                new Workers()
                        .add(guard, rejectWhenContains("DROP TABLE", "no destructive SQL"))
                        .add(db, returnResult("dropped"))
                        .add(ping, returnResult("pong"));
        String run =
                startAgent(
                        List.of(
                                buildWorkerTool(db, buildGuardrail(guard, null, "retry")),
                                buildWorkerTool(ping)),
                        "Clean up and check");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(
                        buildToolCall("call_1", db, Map.of("q", "DROP TABLE users")),
                        buildToolCall("call_2", db, Map.of("q", "DROP TABLE orders")),
                        buildToolCall("call_3", ping, Map.of("q", "now"))));
        Task next = runToNextLlmCall(run, workers);

        assertNotNull(next, "the model must get another turn");
        assertEquals(List.of(), workers.inputsOf(db), "the blocked calls may not run");
        assertEquals(1, workers.inputsOf(ping).size(), "the call to the other tool must run");
        List<Object> results = readToolResultsForProvider(next);
        assertEquals(3, results.size(), "each call must get exactly one result: " + results);
        assertEquals(
                1,
                results.stream().filter(r -> String.valueOf(r).contains("pong")).count(),
                "one result must be the result of the other tool: " + results);
        assertEquals(
                2,
                results.stream().filter(r -> String.valueOf(r).contains(BLOCKED)).count(),
                "two results must say that the call was blocked: " + results);
    }

    /** T6: two calls finish in the reverse order. Each result stays with its own call. */
    @Test
    void resultsThatFinishInReverseOrderStayWithTheirCalls() {
        String tool = makeName("fetch");
        Workers workers =
                new Workers().add(tool, echoQuery("result for ")).finishInReverseOrder(tool, 2);
        String run = startAgent(List.of(buildWorkerTool(tool)), "Fetch both");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(
                        buildToolCall("call_1", tool, Map.of("q", "first")),
                        buildToolCall("call_2", tool, Map.of("q", "second"))));
        Task next = runToNextLlmCall(run, workers);

        assertNotNull(next, "the model must get the results");
        assertEquals(
                List.of("second", "first"),
                workers.inputsOf(tool).stream().map(i -> String.valueOf(i.get("q"))).toList(),
                "the test must finish the second call first");
        Map<String, String> queryOfCall = new HashMap<>();
        Map<String, String> resultOfCall = new HashMap<>();
        for (Map<String, Object> message : readMessageList(next)) {
            for (Map<String, Object> call : readToolCalls(message)) {
                String ref = String.valueOf(call.get("taskReferenceName"));
                if ("tool_call".equals(String.valueOf(message.get("role")))) {
                    Object args = call.get("inputParameters");
                    if (args instanceof Map<?, ?> map) {
                        queryOfCall.put(ref, String.valueOf(map.get("q")));
                    }
                } else if ("tool".equals(String.valueOf(message.get("role")))) {
                    resultOfCall.put(ref, String.valueOf(call.get("output")));
                }
            }
        }
        assertEquals(2, queryOfCall.size(), "the history must show both calls: " + queryOfCall);
        assertEquals(queryOfCall.keySet(), resultOfCall.keySet(), "each call must get a result");
        queryOfCall.forEach(
                (ref, query) ->
                        assertTrue(
                                resultOfCall.get(ref).contains("result for " + query),
                                "call " + ref + " got the result " + resultOfCall.get(ref)));
    }

    // ── Fail closed after a fix ────────────────────────────────────────────────

    /**
     * D6: a guardrail worker fails after an earlier guardrail fixed the call. The call never runs.
     */
    @Test
    void aGuardrailWorkerThatFailsAfterAFixStopsTheCall() {
        String tool = makeName("process");
        String fixer = makeName("safety");
        String broken = makeName("broken");
        Workers workers =
                new Workers()
                        .add(fixer, fixByReplacing("DANGER", "SAFE"))
                        .addFailing(broken)
                        .add(tool, echoQuery("processed "));
        String run =
                startAgent(
                        List.of(
                                buildWorkerTool(
                                        tool,
                                        buildGuardrail(fixer, null, "fix"),
                                        buildGuardrail(broken, null, "retry"))),
                        "Process it");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("q", "DANGER zone"))));
        Task next = runToNextLlmCall(run, workers);

        assertEquals(List.of(), workers.inputsOf(tool), "a failed guardrail must not let it run");
        assertNull(next, "the run must end: " + statusOf(run));
        assertEquals(Workflow.WorkflowStatus.FAILED, statusOf(run));
    }

    /**
     * D10: a guardrail returns no verdict after an earlier fix. The run ends, the call never runs.
     */
    @Test
    void aGuardrailWithoutAVerdictAfterAFixEndsTheRun() {
        assertFailsClosedAfterAFix(input -> Map.of("allowed", true));
    }

    /** D10: a guardrail returns {@code passed} as text, not a boolean. It must not pass. */
    @Test
    void aGuardrailWithATextVerdictAfterAFixEndsTheRun() {
        assertFailsClosedAfterAFix(input -> Map.of("passed", "yes"));
    }

    /**
     * T4: the second fix of a call has arguments that are not valid JSON. The server cannot apply
     * it, so it blocks the call.
     */
    @Test
    void aFixWithArgumentsThatAreNotJsonBlocksTheCall() {
        assertSecondFixBlocksTheCall("{not json");
    }

    /**
     * T4: the second fix of a call has valid JSON arguments of the wrong type (an array). The
     * server cannot apply it, so it blocks the call.
     */
    @Test
    void aFixWithArgumentsOfTheWrongTypeBlocksTheCall() {
        assertSecondFixBlocksTheCall("[1, 2]");
    }

    /**
     * T4: a reviewer rejects a tool result after the tool ran. The run ends, and no model call gets
     * the result.
     */
    @Test
    void rejectedToolResultEndsTheRunWithoutShowingTheResult() {
        String tool = makeName("records");
        String guard = makeName("review");
        Workers workers =
                new Workers()
                        .add(guard, rejectWhenContains("123-45-6789", "an SSN needs review"))
                        .add(tool, returnResult("SSN 123-45-6789"));
        String run =
                startAgent(
                        List.of(buildWorkerTool(tool, buildGuardrail(guard, "output", "human"))),
                        "Fetch the record");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("id", "r1"))));
        answerHumanReview(
                runToHumanReview(run, workers),
                Map.of("approved", false, "reason", "do not share SSNs"));

        assertNull(runToNextLlmCall(run, workers), "the run must end");
        assertEquals(Workflow.WorkflowStatus.FAILED, statusOf(run));
        assertEquals(1, workers.inputsOf(tool).size(), "the tool ran before the result check");
        assertFalse(
                llmInputs(run).contains("123-45-6789"),
                "no model call may get the rejected result: " + llmInputs(run));
    }

    // ── A retried LLM call ─────────────────────────────────────────────────────

    /**
     * T6: a result guardrail fixed the result, then the next LLM call failed and the engine retried
     * it. The retry runs the history mapper again (E2, #2054), so the retried call has the
     * conversation again: with the fixed result, never the raw one.
     */
    @Test
    void retriedLlmCallStillGetsOnlyTheFixedResult() {
        String tool = makeName("records");
        String guard = makeName("ssn");
        Workers workers =
                new Workers()
                        .add(guard, fixByReplacing("123-45-6789", "[REDACTED]"))
                        .add(tool, returnResult("SSN 123-45-6789"));
        String run =
                startAgent(
                        List.of(buildWorkerTool(tool, buildGuardrail(guard, "output", "fix"))),
                        "Fetch the record");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("id", "r1"))));
        Task first = runToNextLlmCall(run, workers);
        assertNotNull(first, "the model must get the result");
        assertFalse(readMessages(first).contains("123-45-6789"), "the first call saw the SSN");
        failScriptedLlm(first, "the provider timed out");
        Task retried = runToNextLlmCall(run, workers);

        assertNotNull(retried, "the engine must retry the LLM call: " + statusOf(run));
        assertNotEquals(first.getTaskId(), retried.getTaskId(), "expected a new attempt");
        String messages = readMessages(retried);
        assertFalse(messages.contains("123-45-6789"), "the retried call saw the SSN: " + messages);
        assertTrue(
                messages.contains("[REDACTED]"),
                "the retried call must still get the fixed result: " + messages);
        assertFalse(
                String.valueOf(readToolResultsForProvider(retried)).contains("123-45-6789"),
                "the provider would get the SSN: " + readToolResultsForProvider(retried));
    }

    // ── With the bounded tool history of #1930 ─────────────────────────────────

    /**
     * A tool result of about 2.6 KB: longer than the inline limit of {@code _last_tool_results} (1
     * KB) and than the workflow variables limit of this test server (2 KB), so a copy of it in a
     * workflow variable fails the run. Short enough that the LLM task input stays under the
     * server's 10 KB limit for inline task input.
     */
    private static String largeResult(String tail) {
        return "row ".repeat(650) + tail;
    }

    /**
     * A tool result of about 1.3 KB, for a tool with a custom result guardrail: longer than the
     * inline limit of {@code _last_tool_results} (1 KB). A custom guardrail worker gets the content
     * under six input names, so a longer result would go past the server's 10 KB limit for inline
     * task input, and a worker that the test serves would get no input.
     */
    private static String resultForAGuardrail(String tail) {
        return "row ".repeat(320) + tail;
    }

    /** #1930: a long result reaches the model, but no workflow variable holds it. */
    @Test
    void aLargeResultReachesTheModelButStaysOutOfTheWorkflowVariables() {
        String tool = makeName("files");
        Workers workers = new Workers().add(tool, returnResult(largeResult("END-OF-FILE")));
        String run = startAgent(List.of(buildWorkerTool(tool)), "Read the file");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("path", "a.txt"))));
        Task next = runToNextLlmCall(run, workers);

        assertNotNull(next, "the run must go on: " + statusOf(run));
        assertTrue(
                readMessages(next).contains("END-OF-FILE"), "the model must get the whole result");
        assertFalse(
                variablesOf(run).contains("END-OF-FILE"),
                "no workflow variable may hold the result: " + variablesOf(run));
    }

    /**
     * A result guardrail checks the whole result, also past the inline limit of {@code
     * _last_tool_results}, and only the fixed text reaches the model. No workflow variable holds
     * the raw or the fixed result.
     */
    @Test
    void aLargeResultIsCheckedWholeAndOnlyItsFixedTextReachesTheModel() {
        String tool = makeName("files");
        String guard = makeName("ssn");
        Workers workers =
                new Workers()
                        .add(guard, fixByReplacing("123-45-6789", "[REDACTED]"))
                        .add(tool, returnResult(resultForAGuardrail("SSN 123-45-6789")));
        String run =
                startAgent(
                        List.of(buildWorkerTool(tool, buildGuardrail(guard, "output", "fix"))),
                        "Read the file");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("path", "a.txt"))));
        Task next = runToNextLlmCall(run, workers);

        assertNotNull(next, "the run must go on: " + statusOf(run));
        assertEquals(1, workers.inputsOf(guard).size(), "the guardrail must check the result once");
        assertTrue(
                readContent(workers.inputsOf(guard).get(0)).endsWith("SSN 123-45-6789"),
                "the guardrail must check the whole result, up to its end");
        String messages = readMessages(next);
        assertFalse(messages.contains("123-45-6789"), "the model got the raw result");
        assertTrue(messages.contains("SSN [REDACTED]"), "the model must get the fixed result");
        assertFalse(
                String.valueOf(readToolResultsForProvider(next)).contains("123-45-6789"),
                "the provider would get the raw result");
        assertFalse(
                variablesOf(run).contains("123-45-6789") || variablesOf(run).contains("[REDACTED]"),
                "no workflow variable may hold the result: " + variablesOf(run));
    }

    /**
     * A result guardrail blocks a result past the inline limit: no part of it reaches the model.
     */
    @Test
    void aLargeRejectedResultNeverReachesTheModel() {
        String tool = makeName("files");
        String guard = makeName("ssn");
        Workers workers =
                new Workers()
                        .add(guard, rejectWhenContains("123-45-6789", "no SSN"))
                        .add(tool, returnResult(resultForAGuardrail("SSN 123-45-6789")));
        String run =
                startAgent(
                        List.of(buildWorkerTool(tool, buildGuardrail(guard, "output", "retry"))),
                        "Read the file");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("path", "a.txt"))));
        Task next = runToNextLlmCall(run, workers);

        assertNotNull(next, "the run must go on: " + statusOf(run));
        String messages = readMessages(next);
        assertFalse(
                messages.contains("123-45-6789") || messages.contains("row row"),
                "the model got the rejected result: " + messages);
        assertTrue(messages.contains("was blocked by a guardrail"), "the model must learn why");
        assertFalse(
                variablesOf(run).contains("123-45-6789"),
                "no workflow variable may hold the result: " + variablesOf(run));
    }

    /** Every call of a turn is blocked: no call runs, and each call gets its own tool result. */
    @Test
    void everyCallOfATurnBlockedGivesEachCallAToolResult() {
        String tool = makeName("db");
        String guard = makeName("no_drop");
        Workers workers =
                new Workers()
                        .add(guard, rejectWhenContains("DROP TABLE", "no destructive SQL"))
                        .add(tool, returnResult("ok"));
        String run =
                startAgent(
                        List.of(buildWorkerTool(tool, buildGuardrail(guard, null, "retry"))),
                        "Clean up the database");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(
                        buildToolCall("call_1", tool, Map.of("q", "DROP TABLE a")),
                        buildToolCall("call_2", tool, Map.of("q", "DROP TABLE b"))));
        Task next = runToNextLlmCall(run, workers);

        assertNotNull(next, "blocked calls must give the model another turn: " + statusOf(run));
        assertEquals(List.of(), workers.inputsOf(tool), "no call may run");
        List<String> results = toolResultTexts(next);
        assertEquals(2, results.size(), "each call needs a tool result: " + readMessages(next));
        assertTrue(
                results.stream().allMatch(text -> text.contains("no destructive SQL")),
                "each result must say why: " + results);
        assertFalse(readMessages(next).contains("DROP TABLE"), "the rejected calls were sent");
    }

    /**
     * One turn with a blocked, a fixed and an allowed call to three tools: each call gets its own
     * result, and only the fixed and the allowed call run.
     */
    @Test
    void blockedFixedAndAllowedCallsInOneTurnEachGetTheirOwnResult() {
        String db = makeName("db");
        String process = makeName("process");
        String mail = makeName("mail");
        String noDrop = makeName("no_drop");
        String safety = makeName("safety");
        Workers workers =
                new Workers()
                        .add(noDrop, rejectWhenContains("DROP TABLE", "no destructive SQL"))
                        .add(safety, fixByReplacing("DANGER", "SAFE"))
                        .add(db, returnResult("db ran"))
                        .add(process, echoQuery("processed "))
                        .add(mail, returnResult("mail sent"));
        String run =
                startAgent(
                        List.of(
                                buildWorkerTool(db, buildGuardrail(noDrop, null, "retry")),
                                buildWorkerTool(process, buildGuardrail(safety, null, "fix")),
                                buildWorkerTool(mail)),
                        "Do the three jobs");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(
                        buildToolCall("call_1", db, Map.of("q", "DROP TABLE users")),
                        buildToolCall("call_2", process, Map.of("q", "DANGER zone")),
                        buildToolCall("call_3", mail, Map.of("q", "hello"))));
        Task next = runToNextLlmCall(run, workers);

        assertNotNull(next, "the run must go on: " + statusOf(run));
        assertEquals(List.of(), workers.inputsOf(db), "the blocked call may not run");
        assertEquals(Set.of("SAFE zone"), queriesOf(workers.inputsOf(process)));
        assertEquals(1, workers.inputsOf(mail).size(), "the allowed call must run once");
        Map<String, String> byTool = toolResultTextsByTool(next);
        assertEquals(3, byTool.size(), "each call needs a tool result: " + readMessages(next));
        assertTrue(byTool.get(db).contains("no destructive SQL"), "db: " + byTool.get(db));
        assertTrue(
                byTool.get(process).contains("processed SAFE zone"),
                "process: " + byTool.get(process));
        assertTrue(byTool.get(mail).contains("mail sent"), "mail: " + byTool.get(mail));
        String messages = readMessages(next);
        assertFalse(
                messages.contains("DROP TABLE") || messages.contains("DANGER"),
                "the model got rejected content: " + messages);
    }

    /**
     * A swarm member's tool result matches an on_tool_result handoff rule, but a result guardrail
     * blocks it. The rejected result may not route the swarm, and no model call or workflow
     * variable gets it. (A swarm with on_tool_result rules returns after each tool turn of a member
     * and goes on only after a handoff, so this run ends without another model call.)
     */
    @Test
    void aRejectedResultDoesNotTriggerASwarmHandoff() {
        String tool = makeName("crm");
        String guard = makeName("ssn");
        String analyst = makeName("analyst");
        Workers workers =
                new Workers()
                        .add(guard, rejectWhenContains("123-45-6789", "no SSN"))
                        .add(tool, returnResult("Customer SSN: 123-45-6789"));
        String run =
                startSwarm(
                        buildWorkerTool(tool, buildGuardrail(guard, "output", "retry")),
                        analyst,
                        "Customer SSN",
                        "Look up the customer");

        completeScriptedLlm(
                runToNextLlmCallInRun(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("id", "c-1"))));
        Task next = runToNextLlmCallInRun(run, workers);

        assertEquals(1, workers.inputsOf(guard).size(), "the guardrail must check the result");
        assertTrue(
                next == null || !next.getReferenceTaskName().contains(analyst),
                "a rejected result may not hand off: " + next);
        List<Workflow> workflows = workflowsOfRun(run);
        assertTrue(
                workflows.stream()
                        .flatMap(w -> w.getTasks().stream())
                        .filter(t -> "LLM_CHAT_COMPLETE".equals(t.getTaskType()))
                        .noneMatch(t -> t.getReferenceTaskName().contains(analyst)),
                "the analyst may never get a model call");
        assertFalse(
                llmInputsOfRun(run).contains("123-45-6789"),
                "a model call got the rejected result");
        assertFalse(
                String.valueOf(workflows.stream().map(Workflow::getVariables).toList())
                        .contains("123-45-6789"),
                "a workflow variable holds the rejected result");
    }

    /**
     * A result guardrail fixes a swarm member's tool result. The handoff rule reads the fixed text:
     * it still matches, the swarm hands off, and no model call gets the removed value.
     */
    @Test
    void aFixedResultHandsOffOnItsFixedText() {
        String tool = makeName("crm");
        String guard = makeName("ssn");
        String analyst = makeName("analyst");
        Workers workers =
                new Workers()
                        .add(guard, fixByReplacing("123-45-6789", "[REDACTED]"))
                        .add(tool, returnResult("Customer SSN: 123-45-6789"));
        String run =
                startSwarm(
                        buildWorkerTool(tool, buildGuardrail(guard, "output", "fix")),
                        analyst,
                        "Customer SSN",
                        "Look up the customer");

        completeScriptedLlm(
                runToNextLlmCallInRun(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("id", "c-1"))));
        Task next = runToNextLlmCallInRun(run, workers);

        assertNotNull(next, "the swarm must go on: " + statusOf(run));
        assertTrue(
                next.getReferenceTaskName().contains(analyst),
                "the fixed result must still hand off: " + next.getReferenceTaskName());
        assertFalse(
                llmInputsOfRun(run).contains("123-45-6789"), "a model call got the removed value");
    }

    // ── T9: every compile path ─────────────────────────────────────────────────

    /**
     * T9, M12: a tool guardrail of a swarm member blocks a call. The call never runs, and the
     * member's next model call shows the blocked call, without its arguments, and a tool result
     * that says why. The reason does not come as a message from the user. (On {@code main} the
     * swarm compiler dropped the retry feedback of tool guardrails, and the tool ran.)
     */
    @Test
    void swarmMemberGetsItsBlockedCallAsAToolResult() {
        String tool = makeName("db");
        String guard = makeName("no_drop");
        String helper = makeName("helper");
        Workers workers =
                new Workers()
                        .add(guard, rejectWhenContains("DROP TABLE", "no destructive SQL"))
                        .add(tool, returnResult("ok"));
        String team = makeName("team");
        agentService.deploy(
                AgentStartRequest.builder()
                        .agentConfig(
                                AgentConfig.builder()
                                        .name(team)
                                        .model(MODEL)
                                        .strategy(AgentConfig.Strategy.SWARM)
                                        .tools(
                                                List.of(
                                                        buildWorkerTool(
                                                                tool,
                                                                buildGuardrail(
                                                                        guard, null, "retry"))))
                                        .agents(
                                                List.of(
                                                        AgentConfig.builder()
                                                                .name(helper)
                                                                .model(MODEL)
                                                                .maxTurns(1)
                                                                .build()))
                                        .maxTurns(3)
                                        .synthesize(false)
                                        .build())
                        .build());
        String run =
                agentService
                        .start(
                                AgentStartRequest.builder()
                                        .name(team)
                                        .prompt("Clean up the database")
                                        .build())
                        .getExecutionId();

        Task first = runToNextLlmCallInRun(run, workers);
        assertNotNull(first, "the swarm must start a model call: " + statusOf(run));
        completeScriptedLlm(
                first,
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("q", "DROP TABLE users"))));
        Task next = runToNextLlmCallInRun(run, workers);

        assertEquals(1, workers.inputsOf(guard).size(), "the guardrail must check the call");
        assertTrue(workers.inputsOf(tool).isEmpty(), "a blocked call may not reach the tool");
        assertNotNull(next, "a blocked call must give the member another turn: " + statusOf(run));
        assertEquals(
                first.getWorkflowInstanceId(),
                next.getWorkflowInstanceId(),
                "the same member must get the next turn: " + next.getReferenceTaskName());
        List<Map<String, Object>> messages = readMessageList(next);
        List<Map<String, Object>> calls =
                messages.stream()
                        .filter(m -> "tool_call".equals(String.valueOf(m.get("role"))))
                        .flatMap(m -> readToolCalls(m).stream())
                        .toList();
        assertEquals(1, calls.size(), "the next call must show the blocked call: " + messages);
        Object arguments = calls.get(0).get("inputParameters");
        assertTrue(
                arguments == null || ((Map<?, ?>) arguments).isEmpty(),
                "the blocked call must not show its arguments: " + arguments);
        assertTrue(
                messages.stream()
                        .filter(m -> "tool".equals(String.valueOf(m.get("role"))))
                        .anyMatch(
                                m ->
                                        String.valueOf(m.get("message"))
                                                .contains("no destructive SQL")),
                "the result of the blocked call must say why: " + messages);
        assertTrue(
                messages.stream()
                        .filter(m -> "user".equals(String.valueOf(m.get("role"))))
                        .noneMatch(
                                m ->
                                        String.valueOf(m.get("message"))
                                                .contains("no destructive SQL")),
                "the reason must not come as a message from the user: " + messages);
        assertFalse(
                String.valueOf(messages).contains("DROP TABLE"),
                "the next call may not show the rejected arguments: " + messages);
    }

    /**
     * T9: plan-and-compile checks a tool guardrail before the tool runs, whatever its position, so
     * it cannot check a tool result. Deploying a plan-execute agent with a result guardrail ({@code
     * output}) on a tool must fail, and name the tool and the guardrail. (On {@code main} the
     * deploy succeeded, and the guardrail checked the call instead.)
     */
    @Test
    void planExecuteDeployRejectsAToolResultGuardrail() {
        String tool = makeName("lookup");
        String guard = makeName("pii");
        AgentConfig harness =
                AgentConfig.builder()
                        .name(makeName("planned"))
                        .model(MODEL)
                        .strategy(AgentConfig.Strategy.PLAN_EXECUTE)
                        .planner(
                                AgentConfig.builder()
                                        .name(makeName("planner"))
                                        .model(MODEL)
                                        .instructions("Write a plan")
                                        .build())
                        .tools(
                                List.of(
                                        buildWorkerTool(
                                                tool, buildGuardrail(guard, "output", "raise"))))
                        .build();

        Throwable error = null;
        try {
            agentService.deploy(AgentStartRequest.builder().agentConfig(harness).build());
        } catch (RuntimeException e) {
            error = e;
        }

        assertNotNull(error, "the deploy must fail: plan-and-compile cannot check tool results");
        StringBuilder reasons = new StringBuilder();
        for (Throwable t = error; t != null; t = t.getCause()) {
            reasons.append(t.getMessage()).append(" | ");
        }
        assertTrue(
                reasons.toString().contains("position=output")
                        && reasons.toString().contains(tool + ":" + guard),
                "the error must name the result guardrail: " + reasons);
    }

    // ── Scenarios ──────────────────────────────────────────────────────────────

    /**
     * A fix guardrail changes the call, then a second guardrail returns {@code verdict}. The run
     * must end as FAILED, and the call must never run.
     */
    private void assertFailsClosedAfterAFix(
            Function<Map<String, Object>, Map<String, Object>> verdict) {
        String tool = makeName("process");
        String fixer = makeName("safety");
        String second = makeName("second");
        Workers workers =
                new Workers()
                        .add(fixer, fixByReplacing("DANGER", "SAFE"))
                        .add(second, verdict)
                        .add(tool, echoQuery("processed "));
        String run =
                startAgent(
                        List.of(
                                buildWorkerTool(
                                        tool,
                                        buildGuardrail(fixer, null, "fix"),
                                        buildGuardrail(second, null, "retry"))),
                        "Process it");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("q", "DANGER zone"))));
        Task next = runToNextLlmCall(run, workers);

        assertEquals(List.of(), workers.inputsOf(tool), "the call may not run");
        assertNull(next, "the run must end: " + statusOf(run));
        assertEquals(Workflow.WorkflowStatus.FAILED, statusOf(run));
    }

    /**
     * A fix guardrail changes the call, then a second fix guardrail returns {@code arguments} as
     * the new arguments. The server cannot apply them: the call is blocked, and the model gets a
     * tool result that says so.
     */
    private void assertSecondFixBlocksTheCall(String arguments) {
        String tool = makeName("process");
        String fixer = makeName("safety");
        String broken = makeName("broken_fix");
        Workers workers =
                new Workers()
                        .add(fixer, fixByReplacing("DANGER", "SAFE"))
                        .add(
                                broken,
                                input ->
                                        Map.of(
                                                "passed",
                                                false,
                                                "message",
                                                "rewritten",
                                                "fixed_output",
                                                "Tool: " + tool + "\nArguments: " + arguments))
                        .add(tool, echoQuery("processed "));
        String run =
                startAgent(
                        List.of(
                                buildWorkerTool(
                                        tool,
                                        buildGuardrail(fixer, null, "fix"),
                                        buildGuardrail(broken, null, "fix"))),
                        "Process it");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("q", "DANGER zone"))));
        Task next = runToNextLlmCall(run, workers);

        assertEquals(List.of(), workers.inputsOf(tool), "a fix that does not apply must block");
        assertNotNull(next, "a blocked call must give the model another turn: " + statusOf(run));
        String results = String.valueOf(readToolResultsForProvider(next));
        assertTrue(results.contains(BLOCKED), "the call must show as blocked: " + results);
    }

    // ── A fix or a human edit applies to the answer of its own turn only ───────
    //
    // Review of #2049, item 7. A fix of an agent-level output guardrail is stored in
    // _fixed_output, a human edit in _human_edited_output, and the final answer prefers them to
    // the last LLM answer. A correction of an earlier turn must not replace a later answer that
    // passed the guardrails.

    /** A custom output guardrail that replaces an answer containing PHONE with [FIXED]. */
    private static Function<Map<String, Object>, Map<String, Object>> fixPhone() {
        return input ->
                readContent(input).contains("PHONE")
                        ? Map.of("passed", false, "message", "fixed", "fixed_output", "[FIXED]")
                        : Map.of("passed", true);
    }

    /** A fix of a turn that ended on LENGTH: the loop goes on, and the next answer passes. */
    @Test
    void aFixOfAnEarlierTurnDoesNotReplaceALaterAnswerAfterALengthTurn() {
        String tool = makeName("lookup");
        String guard = makeName("phone");
        Workers workers = new Workers().add(guard, fixPhone()).add(tool, returnResult("ok"));
        String run =
                deployAndStart(
                        agentWithOutputGuardrails(tool, buildGuardrail(guard, "output", "fix")),
                        "Go");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                Map.of("finishReason", "LENGTH", "result", "call PHONE 555"));
        Task second = runToNextLlmCall(run, workers);
        assertNotNull(second, "a LENGTH turn goes on: " + statusOf(run));
        completeScriptedLlm(second, buildTextTurn("all good"));

        assertCompletedWith(run, workers, "all good");
    }

    /** A fix and a retry in the same turn: the retry gives a later answer that passes both. */
    @Test
    void aFixOfAnEarlierTurnDoesNotReplaceALaterAnswerAfterARetry() {
        String tool = makeName("lookup");
        String guard = makeName("phone");
        String strict = makeName("strict");
        Workers workers =
                new Workers()
                        .add(guard, fixPhone())
                        .add(strict, rejectWhenContains("PHONE", "no phone numbers"))
                        .add(tool, returnResult("ok"));
        String run =
                deployAndStart(
                        agentWithOutputGuardrails(
                                tool,
                                buildGuardrail(guard, "output", "fix"),
                                buildRetryGuardrail(strict, "output", 3)),
                        "Go");

        completeScriptedLlm(runToNextLlmCall(run, workers), buildTextTurn("call PHONE 555"));
        Task second = runToNextLlmCall(run, workers);
        assertNotNull(second, "the retry gives another turn: " + statusOf(run));
        completeScriptedLlm(second, buildTextTurn("all good"));

        assertCompletedWith(run, workers, "all good");
    }

    /** As above, for a human edit and a retry in the same turn. */
    @Test
    void aHumanEditOfAnEarlierTurnDoesNotReplaceALaterAnswer() {
        String tool = makeName("lookup");
        String review = makeName("review");
        String strict = makeName("strict");
        Workers workers =
                new Workers()
                        .add(review, rejectWhenContains("DRAFT", "needs a review"))
                        .add(strict, rejectWhenContains("DRAFT", "not a final answer"))
                        .add(tool, returnResult("ok"));
        String run =
                deployAndStart(
                        agentWithOutputGuardrails(
                                tool,
                                buildGuardrail(review, "output", "human"),
                                buildRetryGuardrail(strict, "output", 3)),
                        "Go");

        completeScriptedLlm(runToNextLlmCall(run, workers), buildTextTurn("DRAFT one"));
        Task humanReview = runToHumanReview(run, workers);
        assertNotNull(humanReview, "the human guardrail asks for a review: " + statusOf(run));
        answerHumanReview(humanReview, Map.of("approved", false, "edited_output", "EDITED one"));
        Task second = runToNextLlmCall(run, workers);
        assertNotNull(second, "the retry gives another turn: " + statusOf(run));
        completeScriptedLlm(second, buildTextTurn("all good"));

        assertCompletedWith(run, workers, "all good");
    }

    /**
     * Review item 12: the normalizer that reads a reviewer's free-text answer gets only its own
     * prompt and that answer. In the second turn it does not get its answer of the first turn, nor
     * the agent's earlier turns.
     */
    @Test
    void humanReviewNormalizerReadsOnlyTheReviewersAnswer() {
        String tool = makeName("lookup");
        String review = makeName("review");
        String strict = makeName("strict");
        Workers workers =
                new Workers()
                        .add(review, rejectWhenContains("DRAFT", "needs a review"))
                        .add(strict, rejectWhenContains("DRAFT", "not a final answer"))
                        .add(tool, returnResult("ok"));
        String run =
                deployAndStart(
                        agentWithOutputGuardrails(
                                tool,
                                buildGuardrail(review, "output", "human"),
                                buildRetryGuardrail(strict, "output", 3)),
                        "Go");

        completeScriptedLlm(runToNextLlmCall(run, workers), buildTextTurn("DRAFT one"));
        answerHumanReview(
                runToHumanReview(run, workers),
                Map.of("result", "Looks fine, go ahead with the first one"));
        Task firstNormalizer = runToNextLlmCall(run, workers);
        assertNotNull(firstNormalizer, "free text goes to the normalizer: " + statusOf(run));
        assertTrue(
                firstNormalizer.getReferenceTaskName().contains("_normalizer"),
                "expected the normalizer, got " + firstNormalizer.getReferenceTaskName());
        completeScriptedLlm(
                firstNormalizer,
                Map.of(
                        "finishReason",
                        "STOP",
                        "result",
                        Map.of("approved", true, "reason", "NORMALIZER-ONE")));

        Task second = runToNextLlmCall(run, workers);
        assertNotNull(second, "the retry gives another turn: " + statusOf(run));
        completeScriptedLlm(second, buildTextTurn("DRAFT two"));
        answerHumanReview(
                runToHumanReview(run, workers),
                Map.of("result", "Fine, approve the second one too"));
        Task secondNormalizer = runToNextLlmCall(run, workers);
        assertNotNull(secondNormalizer, "free text goes to the normalizer: " + statusOf(run));
        assertTrue(
                secondNormalizer.getReferenceTaskName().contains("_normalizer"),
                "expected the normalizer, got " + secondNormalizer.getReferenceTaskName());

        String messages = readMessages(secondNormalizer);
        assertTrue(messages.contains("Fine, approve the second one too"), messages);
        assertFalse(messages.contains("NORMALIZER-ONE"), messages);
        assertFalse(messages.contains("DRAFT one"), messages);
        assertTrue(
                readMessageList(secondNormalizer).stream()
                        .noneMatch(m -> "assistant".equals(String.valueOf(m.get("role")))),
                messages);
    }

    /** A fix of the last turn is still the final answer. */
    @Test
    void aFixOfTheLastTurnIsTheFinalAnswer() {
        String tool = makeName("lookup");
        String guard = makeName("phone");
        Workers workers = new Workers().add(guard, fixPhone()).add(tool, returnResult("ok"));
        String run =
                deployAndStart(
                        agentWithOutputGuardrails(tool, buildGuardrail(guard, "output", "fix")),
                        "Go");

        completeScriptedLlm(runToNextLlmCall(run, workers), buildTextTurn("call PHONE 555"));

        assertCompletedWith(run, workers, "[FIXED]");
    }

    private void assertCompletedWith(String run, Workers workers, String result) {
        assertNull(runToNextLlmCall(run, workers), "the run must end");
        Workflow workflow = executionService.getExecutionStatus(run, false);
        assertEquals(
                Workflow.WorkflowStatus.COMPLETED,
                workflow.getStatus(),
                "reason: " + workflow.getReasonForIncompletion());
        assertEquals(result, workflow.getOutput().get("result"), "output: " + workflow.getOutput());
    }

    // ── One retry budget per tool and position, whatever the path of the call ──

    /**
     * Rule T5: a guardrail has one retry count for each tool and position. With an approval tool,
     * the result checks are compiled in the direct path and again in the approved path, and each
     * path had its own count, so the second failure got a second retry (review of #2049, item 9).
     * Turn 1 calls lookup alone (direct path); turn 2 calls lookup with an approval tool (approved
     * path). With maxRetries 1, the second failure must raise.
     */
    @Test
    void aResultGuardrailKeepsOneRetryBudgetFromTheDirectToTheApprovedPath() {
        String lookup = makeName("lookup");
        String delete = makeName("delete");
        Workers workers =
                new Workers()
                        .add(lookup, returnResult("user password=hunter2"))
                        .add(delete, returnResult("deleted"));
        String run =
                startAgent(
                        List.of(buildWorkerTool(lookup, noPasswordResults()), approvalTool(delete)),
                        "Do the job");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", lookup, Map.of("id", "u1"))));
        Task second = runToNextLlmCall(run, workers);
        assertNotNull(second, "the first failure is retried: " + statusOf(run));
        completeScriptedLlm(
                second,
                buildToolCallTurn(
                        buildToolCall("call_2", lookup, Map.of("id", "u1")),
                        buildToolCall("call_3", delete, Map.of("id", "u2"))));
        Task approval = runToHumanReview(run, workers);
        assertNotNull(approval, "the delete call waits for approval: " + statusOf(run));
        answerHumanReview(approval, Map.of("approved", true));

        assertRetryBudgetUsedUp(run, workers);
    }

    /** As above, from the approved path (turn 1) to the direct path (turn 2). */
    @Test
    void aResultGuardrailKeepsOneRetryBudgetFromTheApprovedToTheDirectPath() {
        String lookup = makeName("lookup");
        String delete = makeName("delete");
        Workers workers =
                new Workers()
                        .add(lookup, returnResult("user password=hunter2"))
                        .add(delete, returnResult("deleted"));
        String run =
                startAgent(
                        List.of(buildWorkerTool(lookup, noPasswordResults()), approvalTool(delete)),
                        "Do the job");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(
                        buildToolCall("call_1", lookup, Map.of("id", "u1")),
                        buildToolCall("call_2", delete, Map.of("id", "u2"))));
        Task approval = runToHumanReview(run, workers);
        assertNotNull(approval, "the delete call waits for approval: " + statusOf(run));
        answerHumanReview(approval, Map.of("approved", true));
        Task second = runToNextLlmCall(run, workers);
        assertNotNull(second, "the first failure is retried: " + statusOf(run));
        completeScriptedLlm(
                second, buildToolCallTurn(buildToolCall("call_3", lookup, Map.of("id", "u1"))));

        assertRetryBudgetUsedUp(run, workers);
    }

    /** A regex result guardrail: blocks a result with a password, one retry. */
    private static GuardrailConfig noPasswordResults() {
        return GuardrailConfig.builder()
                .name("no_password")
                .guardrailType("regex")
                .position("output")
                .patterns(List.of("password="))
                .mode("block")
                .message("no passwords")
                .onFail("retry")
                .maxRetries(1)
                .build();
    }

    private void assertRetryBudgetUsedUp(String run, Workers workers) {
        Task next = runToNextLlmCall(run, workers);
        Workflow workflow = executionService.getExecutionStatus(run, false);
        assertNull(
                next,
                "the second failure must raise, not retry: status "
                        + workflow.getStatus()
                        + ", variables "
                        + variablesOf(run));
        assertEquals(Workflow.WorkflowStatus.FAILED, workflow.getStatus());
        assertTrue(
                String.valueOf(workflow.getReasonForIncompletion()).contains("no passwords"),
                "reason: " + workflow.getReasonForIncompletion());
    }

    // ── The error text of a failed tool attempt ───────────────────────────────

    private static final String TOOL_FAILED = "The tool call failed.";

    /**
     * A result guardrail checks the results of a tool, but the model got the error text of each
     * failed attempt of the tool unchecked (review of #2049, item 11). For a tool with a result
     * guardrail, the model must get a generic failure text instead (decided with the user,
     * 2026-12-17).
     */
    @Test
    void failedAttemptsOfAToolWithAResultGuardrailHideTheirErrorText() {
        String db = makeName("db");
        Workers workers = new Workers().addRetryableFailure(db, "db error password=x");
        GuardrailConfig noPasswords =
                GuardrailConfig.builder()
                        .name("no_password")
                        .guardrailType("regex")
                        .position("output")
                        .patterns(List.of("password="))
                        .mode("block")
                        .message("no passwords")
                        .onFail("retry")
                        .maxRetries(3)
                        .build();
        String run = startAgent(List.of(buildWorkerTool(db, noPasswords)), "Do the job");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", db, Map.of("q", "select 1"))));
        Task next = runToNextLlmCall(run, workers, 60);

        assertNotNull(next, "the model gets the next turn: " + statusOf(run));
        assertTrue(workers.inputsOf(db).size() > 1, "the engine retries the tool");
        String messages = readMessages(next);
        String results = String.valueOf(readToolResultsForProvider(next));
        assertFalse(messages.contains("password=x"), "unchecked error text: " + messages);
        assertFalse(results.contains("password=x"), "unchecked error text: " + results);
        assertTrue(
                results.contains(TOOL_FAILED),
                "the model must learn that the call failed: " + results);
    }

    /** A tool without a result guardrail keeps the error text of its failed attempts. */
    @Test
    void failedAttemptsOfAToolWithoutAResultGuardrailKeepTheirErrorText() {
        String db = makeName("db");
        Workers workers = new Workers().addRetryableFailure(db, "db error code 42");
        String run = startAgent(List.of(buildWorkerTool(db)), "Do the job");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", db, Map.of("q", "select 1"))));
        Task next = runToNextLlmCall(run, workers, 60);

        assertNotNull(next, "the model gets the next turn: " + statusOf(run));
        String results = String.valueOf(readToolResultsForProvider(next));
        assertTrue(results.contains("db error code 42"), "the error text must stay: " + results);
        assertFalse(results.contains(TOOL_FAILED), "no generic text for this tool: " + results);
    }

    // ── Engine driver ──────────────────────────────────────────────────────────

    private String deployAndStart(AgentConfig config, String prompt) {
        agentService.deploy(AgentStartRequest.builder().agentConfig(config).build());
        return agentService
                .start(AgentStartRequest.builder().name(config.getName()).prompt(prompt).build())
                .getExecutionId();
    }

    /** An agent with one worker tool and these agent-level output guardrails. */
    private static AgentConfig agentWithOutputGuardrails(
            String tool, GuardrailConfig... guardrails) {
        return AgentConfig.builder()
                .name(makeName("agent"))
                .model(MODEL)
                .tools(List.of(buildWorkerTool(tool)))
                .guardrails(List.of(guardrails))
                .maxTurns(10)
                .build();
    }

    private static Map<String, Object> buildTextTurn(String text) {
        return Map.of("finishReason", "STOP", "result", text);
    }

    /** A worker tool whose calls wait for a human approval. */
    private static ToolConfig approvalTool(String name) {
        return ToolConfig.builder()
                .name(name)
                .description("Test tool " + name)
                .toolType("worker")
                .approvalRequired(true)
                .build();
    }

    /** Deploys and starts an agent with these tools. Returns the execution id. */
    private String startAgent(List<ToolConfig> tools, String prompt) {
        String name = makeName("agent");
        agentService.deploy(
                AgentStartRequest.builder()
                        .agentConfig(
                                AgentConfig.builder()
                                        .name(name)
                                        .model(MODEL)
                                        .tools(tools)
                                        .guardrails(List.of())
                                        .maxTurns(10)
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
        return runToNextLlmCall(workflowId, workers, 30);
    }

    /** Like {@link #runToNextLlmCall(String, Workers)}, waiting up to {@code seconds}. */
    private Task runToNextLlmCall(String workflowId, Workers workers, int seconds) {
        AtomicReference<Task> next = new AtomicReference<>();
        Awaitility.await()
                .atMost(seconds, TimeUnit.SECONDS)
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
     * Runs the engine and serves the worker tasks until a human review waits for an answer. Returns
     * that HUMAN task, or null when the run ends or schedules an LLM call first.
     */
    private Task runToHumanReview(String workflowId, Workers workers) {
        AtomicReference<Task> review = new AtomicReference<>();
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
                            if (waiting.isPresent()) {
                                review.set(waiting.get());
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
        return review.get();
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

    /** Fails an LLM call as a provider error would: the engine may retry it. */
    private void failScriptedLlm(Task llm, String reason) {
        assertNotNull(llm, "expected a scheduled LLM call");
        TaskResult result = new TaskResult();
        result.setTaskId(llm.getTaskId());
        result.setWorkflowInstanceId(llm.getWorkflowInstanceId());
        result.setStatus(TaskResult.Status.FAILED);
        result.setReasonForIncompletion(reason);
        workflowExecutor.updateTask(result);
    }

    /** Completes a human review with the answer of the reviewer, as the task API does. */
    private void answerHumanReview(Task review, Map<String, Object> answer) {
        assertNotNull(review, "expected a human review");
        TaskResult result = new TaskResult();
        result.setTaskId(review.getTaskId());
        result.setWorkflowInstanceId(review.getWorkflowInstanceId());
        result.setStatus(TaskResult.Status.COMPLETED);
        result.setOutputData(answer);
        workflowExecutor.updateTask(result);
    }

    /**
     * Polls and completes the tool and guardrail tasks, server side, as a worker would. A failing
     * worker fails its task for good. For a task type in reverse order, the test holds the tasks
     * until it has the expected number, then finishes them in the reverse order of their call
     * references. The queue does not return tasks in a fixed order.
     */
    private void serveWorkerTasks(Workers workers) {
        for (String taskType : workers.taskTypes()) {
            List<Task> tasks = new ArrayList<>(executionService.poll(taskType, WORKER_ID, 10, 0));
            Integer hold = workers.reverseOrderCount(taskType);
            if (hold != null) {
                workers.held(taskType).addAll(tasks);
                if (workers.held(taskType).size() < hold) {
                    continue;
                }
                tasks = new ArrayList<>(workers.held(taskType));
                workers.held(taskType).clear();
                tasks.sort(Comparator.comparing(Task::getReferenceTaskName).reversed());
            }
            for (Task task : tasks) {
                TaskResult result = new TaskResult(task);
                if (workers.isFailing(taskType)) {
                    workers.record(taskType, task.getInputData());
                    result.setStatus(TaskResult.Status.FAILED_WITH_TERMINAL_ERROR);
                    result.setReasonForIncompletion("the guardrail worker crashed");
                } else if (workers.retryableFailure(taskType) != null) {
                    workers.record(taskType, task.getInputData());
                    result.setStatus(TaskResult.Status.FAILED);
                    result.setReasonForIncompletion(workers.retryableFailure(taskType));
                } else {
                    result.setStatus(TaskResult.Status.COMPLETED);
                    result.setOutputData(workers.execute(taskType, task.getInputData()));
                }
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

    private Workflow.WorkflowStatus statusOf(String workflowId) {
        return executionService.getExecutionStatus(workflowId, false).getStatus();
    }

    /** The input of every LLM task of the run, as text. */
    private String llmInputs(String workflowId) {
        Workflow workflow = executionService.getExecutionStatus(workflowId, true);
        return String.valueOf(
                workflow.getTasks().stream()
                        .filter(t -> "LLM_CHAT_COMPLETE".equals(t.getTaskType()))
                        .map(Task::getInputData)
                        .toList());
    }

    /** Deploys and starts a swarm: one member with {@code tool}, and an on_tool_result handoff. */
    private String startSwarm(
            ToolConfig tool, String target, String resultContains, String prompt) {
        String team = makeName("team");
        agentService.deploy(
                AgentStartRequest.builder()
                        .agentConfig(
                                AgentConfig.builder()
                                        .name(team)
                                        .model(MODEL)
                                        .strategy(AgentConfig.Strategy.SWARM)
                                        .tools(List.of(tool))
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
                                                                .toolName(tool.getName())
                                                                .resultContains(resultContains)
                                                                .build()))
                                        .maxTurns(2)
                                        .synthesize(false)
                                        .build())
                        .build());
        return agentService
                .start(AgentStartRequest.builder().name(team).prompt(prompt).build())
                .getExecutionId();
    }

    /**
     * Like {@link #runToNextLlmCall}, for a run whose LLM calls can be in sub-workflows (a swarm
     * runs each member in its own sub-workflow).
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

    /** The run and all its sub-workflows, each decided once. The run comes first. */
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

    /** The input of every LLM task of the run and its sub-workflows, as text. */
    private String llmInputsOfRun(String workflowId) {
        return String.valueOf(
                workflowsOfRun(workflowId).stream()
                        .flatMap(w -> w.getTasks().stream())
                        .filter(t -> "LLM_CHAT_COMPLETE".equals(t.getTaskType()))
                        .map(Task::getInputData)
                        .toList());
    }

    /** The workflow variables of the run, as text. */
    private String variablesOf(String workflowId) {
        return String.valueOf(executionService.getExecutionStatus(workflowId, true).getVariables());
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

    /** A custom guardrail served by the test. A null position keeps the default. */
    private static GuardrailConfig buildGuardrail(String taskName, String position, String onFail) {
        GuardrailConfig.GuardrailConfigBuilder builder =
                GuardrailConfig.builder()
                        .name(taskName)
                        .guardrailType("custom")
                        .taskName(taskName)
                        .onFail(onFail);
        if (position != null) {
            builder.position(position);
        }
        return builder.build();
    }

    /** A custom retry guardrail with a retry budget of {@code maxRetries}. */
    private static GuardrailConfig buildRetryGuardrail(
            String taskName, String position, int maxRetries) {
        GuardrailConfig.GuardrailConfigBuilder builder =
                GuardrailConfig.builder()
                        .name(taskName)
                        .guardrailType("custom")
                        .taskName(taskName)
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

    // ── Worker behaviors ───────────────────────────────────────────────────────

    private static Function<Map<String, Object>, Map<String, Object>> passAlways() {
        return input -> Map.of("passed", true);
    }

    /** Fails when the content contains {@code needle}. The configured on_fail applies. */
    private static Function<Map<String, Object>, Map<String, Object>> rejectWhenContains(
            String needle, String message) {
        return rejectWhenContainsAny(message, needle);
    }

    /** Fails when the content contains any of {@code needles}. */
    private static Function<Map<String, Object>, Map<String, Object>> rejectWhenContainsAny(
            String message, String... needles) {
        return input -> {
            String content = readContent(input);
            for (String needle : needles) {
                if (content.contains(needle)) {
                    return Map.of("passed", false, "message", message);
                }
            }
            return Map.of("passed", true);
        };
    }

    /**
     * Fixes the content by replacing {@code needle}, as a custom guardrail with on_fail=fix. The
     * message does not repeat the needle, so a test can look for the needle in what the model gets.
     */
    private static Function<Map<String, Object>, Map<String, Object>> fixByReplacing(
            String needle, String replacement) {
        return input -> {
            String content = readContent(input);
            return content.contains(needle)
                    ? Map.of(
                            "passed",
                            false,
                            "message",
                            "content fixed",
                            "fixed_output",
                            content.replace(needle, replacement))
                    : Map.of("passed", true);
        };
    }

    private static Function<Map<String, Object>, Map<String, Object>> returnResult(String result) {
        return input -> Map.of("result", result);
    }

    /** Returns {@code prefix} followed by the {@code q} argument of the call. */
    private static Function<Map<String, Object>, Map<String, Object>> echoQuery(String prefix) {
        return input -> Map.of("result", prefix + input.get("q"));
    }

    private static String readContent(Map<String, Object> guardrailInput) {
        return String.valueOf(guardrailInput.get("content"));
    }

    private static Set<String> queriesOf(List<Map<String, Object>> inputs) {
        Set<String> queries = new HashSet<>();
        inputs.forEach(i -> queries.add(String.valueOf(i.get("q"))));
        assertEquals(inputs.size(), queries.size(), "a call ran more than once: " + inputs);
        return queries;
    }

    /** The messages that the scheduled LLM call will send to the model. */
    private static String readMessages(Task llm) {
        return String.valueOf(llm.getInputData().get("messages"));
    }

    /** The messages that the scheduled LLM call will send to the model, one map each. */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> readMessageList(Task llm) {
        return (List<Map<String, Object>>) llm.getInputData().get("messages");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> readToolCalls(Map<String, Object> message) {
        Object calls = message.get("toolCalls");
        return calls == null ? List.of() : (List<Map<String, Object>>) calls;
    }

    /**
     * The tool results that the provider gets in the scheduled LLM call: the output of each tool
     * call in a tool message. LLMHelper sends that output, not the text of the message.
     */
    private static List<Object> readToolResultsForProvider(Task llm) {
        List<Object> outputs = new ArrayList<>();
        if (llm.getInputData().get("messages") instanceof List<?> messages) {
            for (Object m : messages) {
                if (m instanceof Map<?, ?> message
                        && "tool".equals(String.valueOf(message.get("role")))
                        && message.get("toolCalls") instanceof List<?> calls) {
                    for (Object c : calls) {
                        if (c instanceof Map<?, ?> call) {
                            outputs.add(call.get("output"));
                        }
                    }
                }
            }
        }
        return outputs;
    }

    /** The text of each tool result that the scheduled LLM call will send, in order. */
    private static List<String> toolResultTexts(Task llm) {
        return readMessageList(llm).stream()
                .filter(m -> "tool".equals(String.valueOf(m.get("role"))))
                .map(m -> String.valueOf(m.get("message")))
                .toList();
    }

    /** The text of each tool result that the scheduled LLM call will send, by tool name. */
    private static Map<String, String> toolResultTextsByTool(Task llm) {
        Map<String, String> byTool = new LinkedHashMap<>();
        for (Map<String, Object> message : readMessageList(llm)) {
            if (!"tool".equals(String.valueOf(message.get("role")))) {
                continue;
            }
            for (Map<String, Object> call : readToolCalls(message)) {
                byTool.put(
                        String.valueOf(call.get("name")), String.valueOf(message.get("message")));
            }
        }
        return byTool;
    }

    /** The tool and guardrail tasks the test serves, and the input of each task it ran. */
    private static final class Workers {

        private final Map<String, Function<Map<String, Object>, Map<String, Object>>> handlers =
                new LinkedHashMap<>();
        private final Map<String, List<Map<String, Object>>> inputs = new ConcurrentHashMap<>();
        private final Set<String> failing = ConcurrentHashMap.newKeySet();
        private final Map<String, String> retryableFailures = new ConcurrentHashMap<>();
        private final Map<String, Integer> reverseOrder = new ConcurrentHashMap<>();
        private final Map<String, List<Task>> heldTasks = new ConcurrentHashMap<>();

        Workers add(String taskType, Function<Map<String, Object>, Map<String, Object>> handler) {
            handlers.put(taskType, handler);
            inputs.put(taskType, new CopyOnWriteArrayList<>());
            return this;
        }

        /** A worker that fails each task of {@code taskType} for good. */
        Workers addFailing(String taskType) {
            failing.add(taskType);
            return add(taskType, input -> Map.of());
        }

        /**
         * A worker that fails each attempt of {@code taskType} with {@code reason}, as a failure
         * the engine may retry (status FAILED).
         */
        Workers addRetryableFailure(String taskType, String reason) {
            retryableFailures.put(taskType, reason);
            return add(taskType, input -> Map.of());
        }

        String retryableFailure(String taskType) {
            return retryableFailures.get(taskType);
        }

        /** Holds {@code count} tasks of {@code taskType}, then finishes the last call first. */
        Workers finishInReverseOrder(String taskType, int count) {
            reverseOrder.put(taskType, count);
            heldTasks.put(taskType, new CopyOnWriteArrayList<>());
            return this;
        }

        Set<String> taskTypes() {
            return handlers.keySet();
        }

        boolean isFailing(String taskType) {
            return failing.contains(taskType);
        }

        Integer reverseOrderCount(String taskType) {
            return reverseOrder.get(taskType);
        }

        List<Task> held(String taskType) {
            return heldTasks.get(taskType);
        }

        void record(String taskType, Map<String, Object> input) {
            inputs.get(taskType).add(new LinkedHashMap<>(input));
        }

        Map<String, Object> execute(String taskType, Map<String, Object> input) {
            record(taskType, input);
            return handlers.get(taskType).apply(input);
        }

        List<Map<String, Object>> inputsOf(String taskType) {
            return inputs.get(taskType);
        }
    }
}
