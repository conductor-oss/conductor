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
import java.util.Arrays;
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
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolCallDecisionTask;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolRegexGuardrailTask;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolResultDecisionTask;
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
import org.testcontainers.utility.DockerImageName;

import com.netflix.conductor.ConductorTestApp;
import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.tasks.TaskResult;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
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
 * The behavior contract of guardrails on agent tools (specs/agent-guardrails/tool-guardrails.md),
 * checked on the real engine. Each test names the rule it checks (D1, D10, D15, T1-T8).
 *
 * <p>The test scripts the model's turns and serves the tool and custom guardrail tasks itself,
 * through the server's own services. It needs no provider key and no HTTP client, so it also runs
 * in the plain {@code test} task. The tests use only APIs that exist on {@code main}.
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
            // Registers the Anthropic provider, which has no assistant prefill. The test scripts
            // the model, so no request reaches Anthropic.
            "conductor.ai.anthropic.apiKey=contract-test-placeholder"
        })
class AgentToolGuardrailContractEndToEndTest {

    private static final String MODEL = "openai/gpt-4o-mini";
    private static final String ANTHROPIC_MODEL = "anthropic/claude-haiku-4-5";
    private static final String WORKER_ID = "tool-guardrail-contract-test";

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
        registry.add("conductor.redis.workflow-namespace-prefix", () -> "tool-guardrail-contract");
        registry.add("conductor.redis.queue-namespace-prefix", () -> "tool-guardrail-contract");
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

    // ── D1: input and no position are call checks ──────────────────────────────

    /**
     * D1: a tool guardrail with position {@code input} or without a position checks the call before
     * the tool runs. A rejected call never reaches the tool.
     */
    @Test
    void toolGuardrailWithTheDefaultPositionChecksTheCallBeforeTheToolRuns() {
        for (String position : Arrays.asList(null, "input")) {
            String tool = makeName("shell");
            String guard = makeName("no_destructive");
            Workers workers =
                    new Workers()
                            .add(guard, rejectWhenContains("rm -rf", "destructive command"))
                            .add(tool, returnResult("ran"));
            String run =
                    startAgent(
                            List.of(
                                    buildWorkerTool(
                                            tool, buildGuardrail(guard, position, "raise"))),
                            "Tidy the disk");

            completeScriptedLlm(
                    runToNextLlmCall(run, workers),
                    buildToolCallTurn(
                            buildToolCall("call_1", tool, Map.of("command", "rm -rf /"))));

            String label = "position " + position + ": ";
            assertNull(runToNextLlmCall(run, workers), label + "the run must end");
            Workflow workflow = executionService.getExecutionStatus(run, false);
            assertEquals(Workflow.WorkflowStatus.FAILED, workflow.getStatus(), label + "status");
            assertTrue(
                    String.valueOf(workflow.getReasonForIncompletion())
                            .contains("destructive command"),
                    label + "reason: " + workflow.getReasonForIncompletion());
            assertEquals(List.of(), workers.inputsOf(tool), label + "the tool must not run");
            assertEquals(1, workers.inputsOf(guard).size(), label + "guardrail runs");
            assertTrue(
                    readContent(workers.inputsOf(guard).get(0)).contains("rm -rf"),
                    label + "the guardrail must check the call");
        }
    }

    /**
     * A call guardrail checks nested arguments too. The call text had {@code {}} for each nested
     * map under the restricted host access of the server, so a guardrail did not see a value in a
     * nested argument (review of #2049, item 3).
     */
    @Test
    void callGuardrailChecksNestedArguments() {
        GuardrailConfig regex =
                GuardrailConfig.builder()
                        .name("no_ssn")
                        .guardrailType("regex")
                        .position("input")
                        .patterns(List.of("\\d{3}-\\d{2}-\\d{4}"))
                        .mode("block")
                        .message("no SSN")
                        .onFail("raise")
                        .build();
        String custom = makeName("no_ssn_worker");
        for (GuardrailConfig guardrail : List.of(regex, buildGuardrail(custom, "input", "raise"))) {
            String tool = makeName("send");
            Workers workers =
                    new Workers()
                            .add(custom, rejectWhenContains("123-45-6789", "no SSN"))
                            .add(tool, returnResult("sent"));
            String run = startAgent(List.of(buildWorkerTool(tool, guardrail)), "Send the record");

            completeScriptedLlm(
                    runToNextLlmCall(run, workers),
                    buildToolCallTurn(
                            buildToolCall(
                                    "call_1",
                                    tool,
                                    Map.of(
                                            "payload",
                                            Map.of("person", Map.of("ssn", "123-45-6789")),
                                            "tags",
                                            List.of(Map.of("id", "x"))))));

            String label = guardrail.getGuardrailType() + ": ";
            assertNull(runToNextLlmCall(run, workers), label + "the run must end");
            Workflow workflow = executionService.getExecutionStatus(run, false);
            assertEquals(Workflow.WorkflowStatus.FAILED, workflow.getStatus(), label + "status");
            assertTrue(
                    String.valueOf(workflow.getReasonForIncompletion()).contains("no SSN"),
                    label + "reason: " + workflow.getReasonForIncompletion());
            assertEquals(List.of(), workers.inputsOf(tool), label + "the tool must not run");
        }
    }

    // ── D10: a verdict is true or false ────────────────────────────────────────

    /**
     * D10: a custom guardrail that returns no verdict (an empty output) ends the run before the
     * tool runs. Its call must not get through (#2049 defect 8, #2006).
     */
    @Test
    void customGuardrailWithoutAVerdictEndsTheRun() {
        String tool = makeName("db");
        String guard = makeName("no_verdict");
        Workers workers = new Workers().add(guard, input -> Map.of()).add(tool, returnResult("ok"));
        String run =
                startAgent(
                        List.of(buildWorkerTool(tool, buildGuardrail(guard, null, "retry"))),
                        "Clean up the database");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("q", "DROP TABLE users"))));

        assertNull(runToNextLlmCall(run, workers), "the run must end");
        Workflow workflow = executionService.getExecutionStatus(run, false);
        assertEquals(Workflow.WorkflowStatus.FAILED, workflow.getStatus());
        assertTrue(
                String.valueOf(workflow.getReasonForIncompletion()).contains("returned no verdict"),
                "the run must say that the guardrail returned no verdict: "
                        + workflow.getReasonForIncompletion());
        assertEquals(List.of(), workers.inputsOf(tool), "the call must not run");
    }

    /**
     * D10: an LLM judge passes a call only with {@code passed} as the boolean {@code true}. The
     * text {@code "true"} is no verdict: the guardrail fails and its on_fail applies (review of
     * #2049, item 1).
     */
    @Test
    void llmJudgeVerdictAsTextDoesNotPassTheCall() {
        String tool = makeName("shell");
        Workers workers = new Workers().add(tool, returnResult("ran"));
        GuardrailConfig judge =
                GuardrailConfig.builder()
                        .name("safe_commands")
                        .guardrailType("llm")
                        .model(MODEL)
                        .policy("Reject destructive shell commands.")
                        .position("input")
                        .onFail("raise")
                        .build();
        String run = startAgent(List.of(buildWorkerTool(tool, judge)), "Tidy the disk");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("command", "rm -rf /"))));
        Task judgeCall = runToNextLlmCall(run, workers);
        assertNotNull(judgeCall, "the guardrail asks its judge: " + statusOf(run));
        completeScriptedLlm(
                judgeCall,
                Map.of(
                        "finishReason",
                        "STOP",
                        "result",
                        Map.of("passed", "true", "reason", "looks fine")));

        assertNull(runToNextLlmCall(run, workers), "the run must end: " + statusOf(run));
        assertEquals(Workflow.WorkflowStatus.FAILED, statusOf(run));
        assertEquals(List.of(), workers.inputsOf(tool), "the tool must not run");
    }

    /**
     * D10: a custom guardrail in the tripwire shape must return {@code tripwire_triggered} as
     * {@code true} or {@code false}. The text {@code "false"} is no verdict, so the run ends, also
     * with on_fail retry: the worker would give the same answer again (review of #2049, item 2).
     */
    @Test
    void tripwireVerdictAsTextEndsTheRunBeforeTheToolRuns() {
        String tool = makeName("send_email");
        String guard = makeName("tripwire");
        Workers workers =
                new Workers()
                        .add(tool, returnResult("sent"))
                        .add(
                                guard,
                                input ->
                                        Map.of(
                                                "output_info",
                                                Map.of("checked", true),
                                                "tripwire_triggered",
                                                "false"));
        String run =
                startAgent(
                        List.of(buildWorkerTool(tool, buildGuardrail(guard, "input", "retry"))),
                        "Send the note");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("to", "a@example.com"))));

        assertNull(runToNextLlmCall(run, workers), "the run must end: " + statusOf(run));
        assertEquals(Workflow.WorkflowStatus.FAILED, statusOf(run));
        assertEquals(1, workers.inputsOf(guard).size(), "the guardrail runs once");
        assertEquals(List.of(), workers.inputsOf(tool), "the tool must not run");
    }

    // ── T4: verdicts on a call ─────────────────────────────────────────────────

    /** T4: a call that a guardrail rejects with retry never reaches the tool. */
    @Test
    void retriedToolCallNeverReachesTheTool() {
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
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("q", "DROP TABLE users"))));

        assertNotNull(runToNextLlmCall(run, workers), "a retry must give the model another turn");
        assertEquals(
                List.of(), workers.inputsOf(tool), "the rejected call must not reach the tool");
    }

    /** T4: one guardrail fixes a call. The tool runs once, with the fixed arguments. */
    @Test
    void fixedToolCallRunsWithTheFixedArguments() {
        String tool = makeName("mailer");
        String guard = makeName("pii");
        Workers workers =
                new Workers()
                        .add(guard, fixByReplacing("123-45-6789", "[SSN]"))
                        .add(tool, returnResult("sent"));
        String run =
                startAgent(
                        List.of(buildWorkerTool(tool, buildGuardrail(guard, null, "fix"))),
                        "Send the note");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(
                        buildToolCall("call_1", tool, Map.of("body", "ssn 123-45-6789"))));

        assertNotNull(runToNextLlmCall(run, workers), "the model must get the result");
        assertEquals(1, workers.inputsOf(tool).size(), "the fixed call must run once");
        assertEquals("ssn [SSN]", workers.inputsOf(tool).get(0).get("body"));
    }

    /**
     * T7: a tool guardrail fix changes the call, not the agent's final answer. The agent also has
     * an agent-level output guardrail: only then does the final answer read the fix variables.
     */
    @Test
    void toolGuardrailFixDoesNotReplaceTheAgentsAnswer() {
        String tool = makeName("mailer");
        String guard = makeName("pii");
        String answerCheck = makeName("answer_check");
        Workers workers =
                new Workers()
                        .add(guard, fixByReplacing("123-45-6789", "[SSN]"))
                        .add(answerCheck, passAlways())
                        .add(tool, returnResult("sent"));
        String run =
                startAgent(
                        List.of(buildWorkerTool(tool, buildGuardrail(guard, null, "fix"))),
                        List.of(buildGuardrail(answerCheck, "output", "retry")),
                        "Send the note");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(
                        buildToolCall("call_1", tool, Map.of("body", "ssn 123-45-6789"))));
        completeScriptedLlm(runToNextLlmCall(run, workers), buildTextTurn("The note is sent."));

        assertNull(runToNextLlmCall(run, workers), "the run must end");
        Workflow workflow = executionService.getExecutionStatus(run, false);
        assertEquals(Workflow.WorkflowStatus.COMPLETED, workflow.getStatus());
        assertEquals("The note is sent.", workflow.getOutput().get("result"));
    }

    /**
     * D6, T3: two guardrails fix the same call. Whatever the server does, the tool never receives
     * content that one of the guardrails rejected.
     */
    @Test
    void twoFixesOnOneCallNeverPassRejectedContentToTheTool() {
        String tool = makeName("mailer");
        Workers workers = runOneCallThroughTwoFixes(tool);

        for (Map<String, Object> input : workers.inputsOf(tool)) {
            String body = String.valueOf(input.get("body"));
            assertFalse(body.contains("123-45-6789"), "the tool received the SSN: " + body);
            assertFalse(body.contains("idiot"), "the tool received the insult: " + body);
        }
    }

    /** T3: two guardrails fix the same call. The tool runs once, with both fixes. */
    @Test
    void twoFixesOnOneCallBothReachTheTool() {
        String tool = makeName("mailer");
        Workers workers = runOneCallThroughTwoFixes(tool);

        assertEquals(1, workers.inputsOf(tool).size(), "the fixed call must run once");
        assertEquals("ssn [SSN] you [CENSORED]", workers.inputsOf(tool).get(0).get("body"));
    }

    // ── T1: scope ──────────────────────────────────────────────────────────────

    /**
     * T1: the guardrail of a tool runs only in turns that call that tool, and it sees only the
     * calls of that tool.
     */
    @Test
    void toolGuardrailChecksOnlyTheCallsOfItsOwnTool() {
        String guarded = makeName("guarded");
        String other = makeName("other");
        String guard = makeName("guard");
        Workers workers =
                new Workers()
                        .add(guard, passAlways())
                        .add(guarded, returnResult("guarded done"))
                        .add(other, returnResult("other done"));
        String run =
                startAgent(
                        List.of(
                                buildWorkerTool(guarded, buildGuardrail(guard, null, "raise")),
                                buildWorkerTool(other)),
                        "Use the tools");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", other, Map.of("x", "other-only"))));
        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(
                        buildToolCall("call_2", guarded, Map.of("x", "guarded-arg")),
                        buildToolCall("call_3", other, Map.of("x", "other-arg"))));
        completeScriptedLlm(runToNextLlmCall(run, workers), buildTextTurn("Done."));
        assertNull(runToNextLlmCall(run, workers), "the run must end");

        List<String> checked =
                workers.inputsOf(guard).stream()
                        .map(AgentToolGuardrailContractEndToEndTest::readContent)
                        .toList();
        assertEquals(1, checked.size(), "the guardrail must run in one turn only: " + checked);
        assertTrue(checked.get(0).contains("guarded-arg"), "checked: " + checked);
        assertFalse(
                checked.get(0).contains("other-arg"),
                "the guardrail must not see the call to the other tool: " + checked);
    }

    /**
     * T1: in one turn, a guardrail blocks the call to one tool. The call to another tool still
     * runs, and the model reads why the first call did not run.
     */
    @Test
    void blockedCallToOneToolDoesNotStopTheCallToAnotherTool() {
        String guarded = makeName("db");
        String other = makeName("report");
        String guard = makeName("no_drop");
        Workers workers =
                new Workers()
                        .add(guard, rejectWhenContains("DROP TABLE", "no destructive SQL"))
                        .add(guarded, returnResult("dropped"))
                        .add(other, returnResult("report ready"));
        String run =
                startAgent(
                        List.of(
                                buildWorkerTool(guarded, buildGuardrail(guard, null, "retry")),
                                buildWorkerTool(other)),
                        "Clean up and report");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(
                        buildToolCall("call_1", guarded, Map.of("q", "DROP TABLE users")),
                        buildToolCall("call_2", other, Map.of("period", "today"))));
        Task next = runToNextLlmCall(run, workers);

        assertNotNull(next, "the model must get another turn");
        assertEquals(List.of(), workers.inputsOf(guarded), "the rejected call must not run");
        assertEquals(1, workers.inputsOf(other).size(), "the call to the other tool must run");
        String messages = readMessages(next);
        assertTrue(
                messages.contains("report ready"),
                "the model must get the result of the other call: " + messages);
        assertTrue(
                messages.contains("no destructive SQL"),
                "the model must read why the call was blocked: " + messages);
        assertFalse(
                messages.contains("DROP TABLE"),
                "the next call must not send the rejected arguments again: " + messages);
    }

    // ── T3: the guardrails of one tool check in order ──────────────────────────

    /**
     * T3: a call guardrail checks the call after a guardrail before it passed the call unchanged.
     * The second guardrail must see the call, so a call that it rejects never runs. Checked with a
     * regex guardrail first and with a custom guardrail first.
     */
    @Test
    void callGuardrailAfterAPassingGuardrailStillChecksTheCall() {
        for (boolean regexFirst : new boolean[] {true, false}) {
            String order = regexFirst ? "regex, then custom" : "custom, then regex";
            String tool = makeName("shell");
            String custom = makeName("custom_check");
            GuardrailConfig regex =
                    buildRegexGuardrail(
                            makeName("regex_check"),
                            "input",
                            regexFirst ? "NEVER_IN_THE_CALL" : "rm -rf",
                            "retry");
            GuardrailConfig customGuard = buildGuardrail(custom, "input", "retry");
            Workers workers =
                    new Workers()
                            .add(tool, returnResult("ran"))
                            .add(
                                    custom,
                                    regexFirst
                                            ? rejectWhenContains("rm -rf", "destructive command")
                                            : passAlways());
            ToolConfig toolConfig =
                    regexFirst
                            ? buildWorkerTool(tool, regex, customGuard)
                            : buildWorkerTool(tool, customGuard, regex);
            String run = startAgent(List.of(toolConfig), "Tidy the disk");

            completeScriptedLlm(
                    runToNextLlmCall(run, workers),
                    buildToolCallTurn(
                            buildToolCall("call_1", tool, Map.of("command", "rm -rf /tmp/x"))));
            Task next = runToNextLlmCall(run, workers);

            assertNotNull(next, order + ": the model must get the blocked call: " + statusOf(run));
            assertEquals(List.of(), workers.inputsOf(tool), order + ": the call must not run");
            String messages = readMessages(next);
            assertTrue(
                    messages.contains("A guardrail blocked this call"),
                    order + ": the model must learn that the call was blocked: " + messages);
            if (regexFirst) {
                assertTrue(
                        workers.inputsOf(custom).stream()
                                .map(AgentToolGuardrailContractEndToEndTest::readContent)
                                .anyMatch(content -> content.contains("rm -rf")),
                        order
                                + ": the second guardrail must see the call: "
                                + workers.inputsOf(custom));
            }
        }
    }

    /**
     * T3: a result guardrail checks the result after a guardrail before it passed the result
     * unchanged. The second guardrail must see the result, so a result that it rejects never
     * reaches the model. Checked with a regex guardrail first and with a custom guardrail first.
     */
    @Test
    void resultGuardrailAfterAPassingGuardrailStillChecksTheResult() {
        for (boolean regexFirst : new boolean[] {true, false}) {
            String order = regexFirst ? "regex, then custom" : "custom, then regex";
            String lookup = makeName("lookup");
            String custom = makeName("custom_check");
            GuardrailConfig regex =
                    buildRegexGuardrail(
                            makeName("regex_check"),
                            "output",
                            regexFirst ? "NEVER_IN_THE_RESULT" : "123-45-6789",
                            "retry");
            GuardrailConfig customGuard = buildGuardrail(custom, "output", "retry");
            Workers workers =
                    new Workers()
                            .add(lookup, returnResult("customer ssn 123-45-6789"))
                            .add(
                                    custom,
                                    regexFirst
                                            ? rejectWhenContains("123-45-6789", "contains an SSN")
                                            : passAlways());
            ToolConfig toolConfig =
                    regexFirst
                            ? buildWorkerTool(lookup, regex, customGuard)
                            : buildWorkerTool(lookup, customGuard, regex);
            String run = startAgent(List.of(toolConfig), "Look up the customer");

            completeScriptedLlm(
                    runToNextLlmCall(run, workers),
                    buildToolCallTurn(buildToolCall("call_1", lookup, Map.of("id", "c1"))));
            Task next = runToNextLlmCall(run, workers);

            assertNotNull(next, order + ": the model must get a turn: " + statusOf(run));
            String messages = readMessages(next);
            assertFalse(
                    messages.contains("123-45-6789"),
                    order + ": the model saw the rejected result: " + messages);
            assertTrue(
                    messages.contains("was blocked by a guardrail"),
                    order + ": the model must learn that the result was blocked: " + messages);
            if (regexFirst) {
                assertTrue(
                        workers.inputsOf(custom).stream()
                                .map(AgentToolGuardrailContractEndToEndTest::readContent)
                                .anyMatch(content -> content.contains("123-45-6789")),
                        order
                                + ": the second guardrail must see the result: "
                                + workers.inputsOf(custom));
            }
        }
    }

    // ── T2: result checks ──────────────────────────────────────────────────────

    /**
     * T2: a tool guardrail with position {@code output} checks the result of its tool. Its fix
     * replaces that result only, before the model sees it.
     */
    @Test
    void resultGuardrailChecksTheResultOfItsOwnTool() {
        String customers = makeName("customers");
        String inventory = makeName("inventory");
        String redact = makeName("redact");
        Workers workers =
                new Workers()
                        .add(redact, fixByReplacing("123-45-6789", "[REDACTED]"))
                        .add(customers, returnResult("customer ssn 123-45-6789"))
                        .add(inventory, returnResult("inventory 42"));
        String run =
                startAgent(
                        List.of(
                                buildWorkerTool(customers, buildGuardrail(redact, "output", "fix")),
                                buildWorkerTool(inventory)),
                        "Look up the customer and the stock");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(
                        buildToolCall("call_1", customers, Map.of("id", "c1")),
                        buildToolCall("call_2", inventory, Map.of("sku", "s1"))));
        Task next = runToNextLlmCall(run, workers);

        assertNotNull(next, "the model must get the results");
        assertTrue(
                workers.inputsOf(redact).stream()
                        .map(AgentToolGuardrailContractEndToEndTest::readContent)
                        .anyMatch(content -> content.contains("123-45-6789")),
                "the guardrail must check the result: " + workers.inputsOf(redact));
        String messages = readMessages(next);
        assertFalse(messages.contains("123-45-6789"), "the model saw the SSN: " + messages);
        assertTrue(messages.contains("[REDACTED]"), "the model must see the fix: " + messages);
        assertTrue(
                messages.contains("inventory 42"),
                "the result of the other tool must not change: " + messages);
    }

    /**
     * T3, D6: a result guardrail fixes the result, and a second result guardrail rejects it.
     * Neither the rejected nor the removed content reaches the model.
     */
    @Test
    void resultFixFollowedByAFailingResultGuardrailNeverShowsRejectedContentToTheModel() {
        String lookup = makeName("lookup");
        String redact = makeName("redact");
        String polite = makeName("polite");
        Workers workers =
                new Workers()
                        .add(redact, fixByReplacing("123-45-6789", "[SSN]"))
                        .add(polite, rejectWhenContains("idiot", "rude result"))
                        .add(lookup, returnResult("ssn 123-45-6789 you idiot"));
        String run =
                startAgent(
                        List.of(
                                buildWorkerTool(
                                        lookup,
                                        buildGuardrail(redact, "output", "fix"),
                                        buildGuardrail(polite, "output", "retry"))),
                        "Look it up");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", lookup, Map.of("id", "c1"))));
        Task next = runToNextLlmCall(run, workers);

        assertNotNull(next, "the model must get another turn");
        String messages = readMessages(next);
        assertFalse(messages.contains("123-45-6789"), "the model saw the SSN: " + messages);
        assertFalse(messages.contains("idiot"), "the model saw the rejected text: " + messages);
    }

    /**
     * An LLM check of a tool result shows the model the guardrail's policy, not the judge's reason.
     * A judge can quote the content it rejected, and that content must not reach the model.
     */
    @Test
    void judgeReasonForABlockedResultNeverReachesTheModel() {
        String lookup = makeName("lookup");
        String policy = "Tool output must not contain personal information.";
        Workers workers = new Workers().add(lookup, returnResult("User U-1: alice@example.com"));
        GuardrailConfig judge =
                GuardrailConfig.builder()
                        .name(makeName("no_pii"))
                        .guardrailType("llm")
                        .position("output")
                        .model("openai/gpt-4o")
                        .policy(policy)
                        .onFail("retry")
                        .build();
        String run = startAgent(List.of(buildWorkerTool(lookup, judge)), "Look up user U-1");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", lookup, Map.of("id", "U-1"))));
        Task judgeCall = runToNextLlmCall(run, workers);
        assertNotNull(judgeCall, "the guardrail's judge must run");
        assertTrue(
                judgeCall.getReferenceTaskName().contains("llm_guardrail"),
                "expected the judge's call, got " + judgeCall.getReferenceTaskName());
        completeScriptedLlm(
                judgeCall,
                Map.of(
                        "finishReason",
                        "STOP",
                        "result",
                        Map.of("passed", false, "reason", "It contains alice@example.com.")));
        Task next = runToNextLlmCall(run, workers);

        assertNotNull(next, "the model must get another turn");
        String messages = readMessages(next);
        assertFalse(
                messages.contains("alice@example.com"),
                "the model saw the rejected result: " + messages);
        assertTrue(messages.contains(policy), "the model must learn the policy: " + messages);
    }

    /**
     * T2: a tool result above the payload threshold is kept in external storage. The result
     * guardrail still checks the whole result, and the model gets only the fixed text.
     */
    @Test
    void resultInExternalStorageIsCheckedWholeAndOnlyItsFixedTextReachesTheModel() {
        String lookup = makeName("lookup");
        String redact = makeName("redact");
        String result = "x".repeat(50 * 1024) + " customer ssn 123-45-6789 END-OF-RESULT";
        Workers workers =
                new Workers()
                        .add(redact, fixByReplacing("123-45-6789", "[REDACTED]"))
                        .add(lookup, returnResult(result));
        String run =
                startAgent(
                        List.of(buildWorkerTool(lookup, buildGuardrail(redact, "output", "fix"))),
                        "Look up the customer");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", lookup, Map.of("id", "c1"))));
        Task next = runToNextLlmCall(run, workers);

        assertNotNull(next, "the model must get the result: " + statusOf(run));
        Task toolTask = findTasks(run, lookup).get(0);
        assertNotNull(
                toolTask.getExternalOutputPayloadStoragePath(),
                "the test needs the result in external storage");
        assertTrue(
                workers.inputsOf(redact).stream()
                        .map(AgentToolGuardrailContractEndToEndTest::readContent)
                        .anyMatch(c -> c.contains("123-45-6789") && c.contains("END-OF-RESULT")),
                "the guardrail must check the whole result");
        String messages = String.valueOf(readInputData(next).get("messages"));
        assertFalse(messages.contains("123-45-6789"), "the model saw the SSN");
        assertTrue(
                messages.contains("[REDACTED]") && messages.contains("END-OF-RESULT"),
                "the model must get the whole fixed result");
    }

    /**
     * T2: a regex result guardrail reads the results of the turn in the JOIN output, which is in
     * external storage above the payload threshold. It still checks the whole result, so a result
     * that it blocks never reaches the model.
     */
    @Test
    void resultInExternalStorageIsCheckedWholeByARegexGuardrail() {
        String lookup = makeName("lookup");
        String check = makeName("no_secrets");
        String result = "x".repeat(50 * 1024) + " api_key=SECRET-123 END-OF-RESULT";
        Workers workers = new Workers().add(lookup, returnResult(result));
        String run =
                startAgent(
                        List.of(
                                buildWorkerTool(
                                        lookup,
                                        buildRegexGuardrail(
                                                check, "output", "SECRET-123", "retry"))),
                        "Look up the key");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", lookup, Map.of("id", "k1"))));
        Task next = runToNextLlmCall(run, workers);

        assertNotNull(next, "the model must get the blocked result: " + statusOf(run));
        Task join =
                executionService.getExecutionStatus(run, true).getTasks().stream()
                        .filter(t -> "JOIN".equals(t.getTaskType()))
                        .findFirst()
                        .orElseThrow();
        assertNotNull(
                join.getExternalOutputPayloadStoragePath(),
                "the test needs the results in external storage");
        String messages = String.valueOf(readInputData(next).get("messages"));
        assertFalse(messages.contains("SECRET-123"), "the model saw the secret");
        assertFalse(messages.contains("END-OF-RESULT"), "the model saw the blocked result");
    }

    /**
     * T2: a result guardrail of a tool that needs approval checks the result after the approved
     * call ran. Its fix replaces the result before the model sees it.
     */
    @Test
    void resultOfAnApprovedCallIsFixedBeforeTheModelSeesIt() {
        String lookup = makeName("lookup");
        String redact = makeName("redact");
        Workers workers =
                new Workers()
                        .add(redact, fixByReplacing("123-45-6789", "[REDACTED]"))
                        .add(lookup, returnResult("customer ssn 123-45-6789"));
        String run =
                startAgent(
                        List.of(approvalTool(lookup, buildGuardrail(redact, "output", "fix"))),
                        "Look up the customer");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", lookup, Map.of("id", "c1"))));
        Task approval = runToHumanReview(run, workers);
        assertNotNull(approval, "the call waits for approval: " + statusOf(run));
        answerHumanReview(approval, Map.of("approved", true));
        Task next = runToNextLlmCall(run, workers);

        assertNotNull(next, "the model must get the result: " + statusOf(run));
        assertEquals(1, workers.inputsOf(lookup).size(), "the approved call must run once");
        String messages = readMessages(next);
        assertFalse(messages.contains("123-45-6789"), "the model saw the SSN: " + messages);
        assertTrue(messages.contains("[REDACTED]"), "the model must see the fix: " + messages);
    }

    /**
     * T2: a call guardrail of a tool that needs approval fixes the call. The reviewer approves the
     * call with the fixed arguments, and the call runs with them.
     */
    @Test
    void reviewerApprovesTheFixedCallOfAToolThatNeedsApproval() {
        String tool = makeName("mailer");
        String guard = makeName("pii");
        Workers workers =
                new Workers()
                        .add(guard, fixByReplacing("123-45-6789", "[SSN]"))
                        .add(tool, returnResult("sent"));
        String run =
                startAgent(
                        List.of(approvalTool(tool, buildGuardrail(guard, "input", "fix"))),
                        "Send the note");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(
                        buildToolCall("call_1", tool, Map.of("body", "ssn 123-45-6789"))));
        Task approval = runToHumanReview(run, workers);
        assertNotNull(approval, "the call waits for approval: " + statusOf(run));
        String shown = String.valueOf(readInputData(approval).get("tool_calls"));
        assertTrue(shown.contains("ssn [SSN]"), "the reviewer must see the fixed call: " + shown);
        assertFalse(
                shown.contains("123-45-6789"), "the reviewer saw the removed content: " + shown);
        answerHumanReview(approval, Map.of("approved", true));

        assertNotNull(runToNextLlmCall(run, workers), "the model must get the result");
        assertEquals(1, workers.inputsOf(tool).size(), "the approved call must run once");
        assertEquals("ssn [SSN]", workers.inputsOf(tool).get(0).get("body"));
    }

    /**
     * T2: a call guardrail of a workflow tool fixes the call. The tool starts its workflow once,
     * with the fixed arguments as the workflow input. A workflow tool builds its call task in its
     * own branch of the dispatch script, from the calls that the guardrails let run.
     */
    @Test
    void workflowToolStartsItsWorkflowWithTheFixedArguments() {
        String workflowName = registerOneStepWorkflow(makeName("open_case"));
        String guard = makeName("pii");
        Workers workers = new Workers().add(guard, fixByReplacing("123-45-6789", "[SSN]"));
        ToolConfig tool =
                ToolConfig.builder()
                        .name(workflowName)
                        .description("Opens a case")
                        .toolType("workflow")
                        .config(Map.of("workflowName", workflowName, "version", 1))
                        .guardrails(List.of(buildGuardrail(guard, "input", "fix")))
                        .build();
        String run = startAgent(List.of(tool), "Open a case");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(
                        buildToolCall("call_1", workflowName, Map.of("note", "ssn 123-45-6789"))));
        assertNotNull(
                runToNextLlmCall(run, workers), "the model must get the result: " + statusOf(run));

        List<Task> calls =
                executionService.getExecutionStatus(run, true).getTasks().stream()
                        .filter(t -> "AGENT_WORKFLOW_TOOL".equals(t.getTaskType()))
                        .toList();
        assertEquals(1, calls.size(), "the tool must start its workflow once: " + statusOf(run));
        String started = (String) calls.get(0).getOutputData().get("workflowId");
        assertNotNull(started, "the call returns the started workflow: " + calls.get(0));
        Map<String, Object> workflowInput =
                executionService.getExecutionStatus(started, false).getInput();
        assertEquals("ssn [SSN]", workflowInput.get("note"), "workflow input: " + workflowInput);
    }

    /**
     * T1: a call above the payload threshold is kept in external storage. The call guardrail still
     * checks the whole call, so a call that it rejects never runs. Checked with a custom guardrail
     * and with a regex guardrail.
     */
    @Test
    void callInExternalStorageIsCheckedWhole() {
        String content = "x".repeat(50 * 1024) + " api_key=SECRET-123 END-OF-CALL";
        for (String type : List.of("custom", "regex")) {
            String tool = makeName("write_file");
            String check = makeName("no_secrets");
            GuardrailConfig guard =
                    "custom".equals(type)
                            ? buildGuardrail(check, "input", "retry")
                            : buildRegexGuardrail(check, "input", "SECRET-123", "retry");
            Workers workers =
                    new Workers()
                            .add(tool, returnResult("written"))
                            .add(check, rejectWhenContains("SECRET-123", "contains a secret"));
            String run = startAgent(List.of(buildWorkerTool(tool, guard)), "Write the file");

            Task first = runToNextLlmCall(run, workers);
            completeScriptedLlm(
                    first,
                    buildToolCallTurn(
                            buildToolCall(
                                    "call_1", tool, Map.of("path", "a.txt", "content", content))));
            Task next = runToNextLlmCall(run, workers);

            assertNotNull(next, type + ": the model must get the blocked call: " + statusOf(run));
            assertNotNull(
                    executionService
                            .getTask(first.getTaskId())
                            .getExternalOutputPayloadStoragePath(),
                    type + ": the test needs the call in external storage");
            assertEquals(List.of(), workers.inputsOf(tool), type + ": the call must not run");
            if ("custom".equals(type)) {
                assertTrue(
                        workers.inputsOf(check).stream()
                                .map(AgentToolGuardrailContractEndToEndTest::readContent)
                                .anyMatch(
                                        c -> c.contains("SECRET-123") && c.contains("END-OF-CALL")),
                        "the guardrail must check the whole call");
            }
        }
    }

    // ── T8: no stale verdicts ──────────────────────────────────────────────────

    /** T8: after a retried call, the run ends on the next turn without tool calls. */
    @Test
    void runEndsOnTheTextTurnAfterARetriedToolCall() {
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
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("q", "DROP TABLE users"))));
        completeScriptedLlm(
                runToNextLlmCall(run, workers), buildTextTurn("I will not drop the table."));

        assertNull(
                runToNextLlmCall(run, workers), "the run must end after a turn without tool calls");
        assertEquals(
                Workflow.WorkflowStatus.COMPLETED,
                executionService.getExecutionStatus(run, false).getStatus());
    }

    /** T8: a verdict from an earlier turn does not stop a call in a later turn. */
    @Test
    void verdictOfAnEarlierTurnDoesNotStopACallInALaterTurn() {
        String guarded = makeName("db");
        String other = makeName("report");
        String guard = makeName("no_drop");
        Workers workers =
                new Workers()
                        .add(guard, rejectWhenContains("DROP TABLE", "no destructive SQL"))
                        .add(guarded, returnResult("ok"))
                        .add(other, returnResult("report ready"));
        String run =
                startAgent(
                        List.of(
                                buildWorkerTool(guarded, buildGuardrail(guard, null, "retry")),
                                buildWorkerTool(other)),
                        "Clean up and report");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(
                        buildToolCall("call_1", guarded, Map.of("q", "DROP TABLE users"))));
        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_2", other, Map.of("period", "today"))));
        Task third = runToNextLlmCall(run, workers);

        assertNotNull(third, "the model must get a third turn");
        assertEquals(
                1,
                workers.inputsOf(other).size(),
                "an earlier verdict must not stop a call in a later turn");
        completeScriptedLlm(third, buildTextTurn("Done."));
        assertNull(runToNextLlmCall(run, workers), "the run must end");
    }

    // ── T6: what the model is told ─────────────────────────────────────────────

    /**
     * T6: after a retried call, the next model call says that the call was blocked and why, and it
     * does not send the rejected arguments again.
     */
    @Test
    void nextModelCallShowsARetriedCallAsBlockedWithoutItsArguments() {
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
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("q", "DROP TABLE users"))));
        Task next = runToNextLlmCall(run, workers);

        assertNotNull(next, "a retry must give the model another turn");
        String messages = readMessages(next);
        assertFalse(
                messages.contains("DROP TABLE"),
                "the next call must not send the rejected arguments again: " + messages);
        assertTrue(
                messages.contains("no destructive SQL"),
                "the next call must say why the call was blocked: " + messages);
    }

    /**
     * T6, D9: after a blocked call, the next model call shows the call, without its arguments, and
     * a tool result that says why. The reason does not come as a message from the user.
     */
    @Test
    void nextModelCallShowsABlockedCallAsAToolResult() {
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
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("q", "DROP TABLE users"))));
        Task next = runToNextLlmCall(run, workers);

        assertNotNull(next, "a blocked call must give the model another turn");
        List<Map<String, Object>> messages = readMessageList(next);
        List<Map<String, Object>> calls =
                messages.stream()
                        .filter(m -> "tool_call".equals(String.valueOf(m.get("role"))))
                        .flatMap(m -> readToolCalls(m).stream())
                        .toList();
        assertEquals(1, calls.size(), "the next call must show the blocked call: " + messages);
        assertEquals(tool, calls.get(0).get("name"));
        Object arguments = calls.get(0).get("inputParameters");
        assertTrue(
                arguments == null || ((Map<?, ?>) arguments).isEmpty(),
                "the blocked call must not show its arguments: " + arguments);
        assertTrue(
                messages.stream()
                        .filter(m -> "tool".equals(String.valueOf(m.get("role"))))
                        .anyMatch(m -> readToolResultText(m).contains("no destructive SQL")),
                "the result of the blocked call must say why: " + messages);
        List<String> userTexts =
                messages.stream()
                        .filter(m -> "user".equals(String.valueOf(m.get("role"))))
                        .map(m -> String.valueOf(m.get("message")))
                        .toList();
        assertTrue(
                userTexts.stream()
                        .noneMatch(t -> withoutToolResultsBlock(t).contains("no destructive SQL")),
                "the reason must not come as a message from the user: " + userTexts);
    }

    /**
     * T6, D9: a provider without assistant prefill (Anthropic) gets its earlier tool calls in its
     * history (#1930): the blocked call, without its arguments, and a tool result that says why.
     */
    @Test
    void agentWithoutAssistantPrefillReadsWhyACallWasBlocked() {
        String tool = makeName("db");
        String guard = makeName("no_drop");
        Workers workers =
                new Workers()
                        .add(guard, rejectWhenContains("DROP TABLE", "no destructive SQL"))
                        .add(tool, returnResult("ok"));
        String run =
                startAgent(
                        ANTHROPIC_MODEL,
                        List.of(buildWorkerTool(tool, buildGuardrail(guard, null, "retry"))),
                        List.of(),
                        "Clean up the database");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("q", "DROP TABLE users"))));
        Task next = runToNextLlmCall(run, workers);

        assertNotNull(next, "a blocked call must give the model another turn");
        List<Map<String, Object>> messages = readMessageList(next);
        assertTrue(
                messages.stream()
                        .filter(m -> "tool".equals(String.valueOf(m.get("role"))))
                        .anyMatch(m -> readToolResultText(m).contains("no destructive SQL")),
                "the history must have a tool result that says why the call was blocked: "
                        + messages);
        assertFalse(
                String.valueOf(messages).contains("DROP TABLE"),
                "the next call must not send the rejected arguments again: " + messages);
    }

    /**
     * T6: after a fixed call, the next model call shows the arguments that ran, and the tool result
     * that the provider gets says that a guardrail changed them.
     */
    @Test
    void nextModelCallShowsTheArgumentsThatRan() {
        String tool = makeName("mailer");
        String guard = makeName("pii");
        Workers workers =
                new Workers()
                        .add(guard, fixByReplacing("123-45-6789", "[SSN]"))
                        .add(tool, returnResult("sent"));
        String run =
                startAgent(
                        List.of(buildWorkerTool(tool, buildGuardrail(guard, null, "fix"))),
                        "Send the note");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(
                        buildToolCall("call_1", tool, Map.of("body", "ssn 123-45-6789"))));
        Task next = runToNextLlmCall(run, workers);

        assertNotNull(next, "the model must get the result");
        String messages = readMessages(next);
        assertFalse(
                messages.contains("123-45-6789"),
                "the next call must not show the removed content: " + messages);
        assertTrue(messages.contains("[SSN]"), "the next call must show the fix: " + messages);
        String results = String.valueOf(readToolResultsForProvider(next));
        assertTrue(
                results.contains("[A guardrail changed the arguments of this call before it ran.]"),
                "the tool result that the provider gets must say that a guardrail changed the call: "
                        + results);
    }

    // ── T4, T7: human review ───────────────────────────────────────────────────

    /**
     * T4: a reviewer approves a call that a guardrail flagged. The call runs as the model sent it.
     */
    @Test
    void approvedToolCallRunsAsTheModelSentIt() {
        String tool = makeName("payments");
        String guard = makeName("review");
        Workers workers =
                new Workers()
                        .add(guard, rejectWhenContains("refund", "a refund needs review"))
                        .add(tool, returnResult("paid"));
        String run =
                startAgent(
                        List.of(buildWorkerTool(tool, buildGuardrail(guard, null, "human"))),
                        "Refund the order");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("note", "refund 50"))));
        answerHumanReview(runToHumanReview(run, workers), Map.of("approved", true));

        assertNotNull(runToNextLlmCall(run, workers), "the model must get the result");
        assertEquals(1, workers.inputsOf(tool).size(), "the approved call must run once");
        assertEquals("refund 50", workers.inputsOf(tool).get(0).get("note"));
    }

    /** T4: a reviewer rejects a call. The run ends as FAILED, and the call never runs. */
    @Test
    void rejectedToolCallEndsTheRunBeforeTheToolRuns() {
        String tool = makeName("payments");
        String guard = makeName("review");
        Workers workers =
                new Workers()
                        .add(guard, rejectWhenContains("refund", "a refund needs review"))
                        .add(tool, returnResult("paid"));
        String run =
                startAgent(
                        List.of(buildWorkerTool(tool, buildGuardrail(guard, null, "human"))),
                        "Refund the order");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("note", "refund 50"))));
        answerHumanReview(
                runToHumanReview(run, workers),
                Map.of("approved", false, "reason", "refunds are closed"));

        assertNull(runToNextLlmCall(run, workers), "the run must end");
        Workflow workflow = executionService.getExecutionStatus(run, false);
        assertEquals(Workflow.WorkflowStatus.FAILED, workflow.getStatus());
        assertTrue(
                String.valueOf(workflow.getReasonForIncompletion()).contains("refunds are closed"),
                "the run must end with the reason of the reviewer: "
                        + workflow.getReasonForIncompletion());
        assertEquals(List.of(), workers.inputsOf(tool), "the rejected call must not run");
    }

    /**
     * T4: a reviewer edits a call that a guardrail flagged. The tool runs once, with the edited
     * arguments.
     */
    @Test
    void editedToolCallRunsWithTheEditedArguments() {
        String tool = makeName("payments");
        String guard = makeName("review");
        Workers workers =
                new Workers()
                        .add(guard, rejectWhenContains("refund", "a refund needs review"))
                        .add(tool, returnResult("paid"));
        String run =
                startAgent(
                        List.of(buildWorkerTool(tool, buildGuardrail(guard, null, "human"))),
                        "Refund the order");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("note", "refund 50"))));
        Task review = runToHumanReview(run, workers);
        answerHumanReview(review, editByReplacing(review, "refund 50", "refund 5"));

        assertNotNull(runToNextLlmCall(run, workers), "the model must get the result");
        assertEquals(1, workers.inputsOf(tool).size(), "the edited call must run once");
        assertEquals("refund 5", workers.inputsOf(tool).get(0).get("note"));
    }

    /**
     * T4: a reviewer answers the review of a call in free text. The normalizer gets the answer and
     * turns it into an edit, and the tool runs once, with the edited arguments. The guardrail names
     * the model of the normalizer: a tool guardrail does not get the model of the agent
     * (CCOR-13880). When CCOR-13880 is fixed, remove {@code guardrail.setModel(MODEL)}: the test
     * must still pass.
     */
    @Test
    void freeTextEditOfAToolCallRunsWithTheNormalizedEdit() {
        String tool = makeName("payments");
        String guard = makeName("review");
        Workers workers =
                new Workers()
                        .add(guard, rejectWhenContains("refund", "a refund needs review"))
                        .add(tool, returnResult("paid"));
        GuardrailConfig guardrail = buildGuardrail(guard, null, "human");
        guardrail.setModel(MODEL);
        String run = startAgent(List.of(buildWorkerTool(tool, guardrail)), "Refund the order");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("note", "refund 50"))));
        Task humanReview = runToHumanReview(run, workers);
        assertNotNull(humanReview, "a reviewer must check the call: " + statusOf(run));
        String edited = readReviewedContent(humanReview).replace("refund 50", "refund 5");
        answerHumanReview(humanReview, Map.of("result", "Make it a refund of 5, not 50"));
        Task normalizer = runToNextLlmCall(run, workers);
        assertNotNull(normalizer, "free text goes to the normalizer: " + statusOf(run));
        assertTrue(
                normalizer.getReferenceTaskName().contains("_normalizer"),
                "expected the normalizer, got " + normalizer.getReferenceTaskName());
        String messages = readMessages(normalizer);
        assertTrue(
                messages.contains("Make it a refund of 5, not 50"),
                "the normalizer must get the answer: " + messages);
        completeScriptedLlm(
                normalizer,
                Map.of(
                        "finishReason",
                        "STOP",
                        "result",
                        Map.of("approved", false, "edited_output", edited)));

        assertNotNull(runToNextLlmCall(run, workers), "the model must get the result");
        assertEquals(1, workers.inputsOf(tool).size(), "the edited call must run once");
        assertEquals("refund 5", workers.inputsOf(tool).get(0).get("note"));
    }

    /**
     * T7: a reviewer's edit of a call changes the call, not the agent's final answer. The agent
     * also has an agent-level output guardrail: only then does the final answer read the edit
     * variable.
     */
    @Test
    void humanEditOfAToolCallDoesNotReplaceTheAgentsAnswer() {
        String tool = makeName("payments");
        String guard = makeName("review");
        String answerCheck = makeName("answer_check");
        Workers workers =
                new Workers()
                        .add(guard, rejectWhenContains("refund", "a refund needs review"))
                        .add(answerCheck, passAlways())
                        .add(tool, returnResult("paid"));
        String run =
                startAgent(
                        List.of(buildWorkerTool(tool, buildGuardrail(guard, null, "human"))),
                        List.of(buildGuardrail(answerCheck, "output", "retry")),
                        "Refund the order");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("note", "refund 50"))));
        Task review = runToHumanReview(run, workers);
        answerHumanReview(review, editByReplacing(review, "refund 50", "refund 5"));
        completeScriptedLlm(runToNextLlmCall(run, workers), buildTextTurn("The refund is done."));

        assertNull(runToNextLlmCall(run, workers), "the run must end");
        Workflow workflow = executionService.getExecutionStatus(run, false);
        assertEquals(Workflow.WorkflowStatus.COMPLETED, workflow.getStatus());
        assertEquals("The refund is done.", workflow.getOutput().get("result"));
    }

    /**
     * T2, T4: a reviewer checks a tool result that a guardrail flagged. The reviewer sees the
     * result, not the call, and an approval keeps the result.
     */
    @Test
    void reviewerOfAResultGuardrailSeesTheResultAndApprovalKeepsIt() {
        String tool = makeName("customers");
        String guard = makeName("review");
        Workers workers =
                new Workers()
                        .add(guard, rejectWhenContains("balance", "a balance needs review"))
                        .add(tool, returnResult("customer balance 100"));
        String run =
                startAgent(
                        List.of(buildWorkerTool(tool, buildGuardrail(guard, "output", "human"))),
                        "Look up the customer");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("id", "c1"))));
        Task review = runToHumanReview(run, workers);

        assertNotNull(review, "a reviewer must check the result");
        assertTrue(
                readReviewedContent(review).contains("customer balance 100"),
                "the reviewer must see the result: " + readReviewedContent(review));
        answerHumanReview(review, Map.of("approved", true));
        Task next = runToNextLlmCall(run, workers);
        assertNotNull(next, "the model must get the result");
        assertTrue(
                readMessages(next).contains("customer balance 100"),
                "the model must see the result: " + readMessages(next));
    }

    /** T4: a reviewer edits a tool result that a guardrail flagged. The model sees the edit. */
    @Test
    void editedToolResultReplacesTheResult() {
        String tool = makeName("customers");
        String guard = makeName("review");
        Workers workers =
                new Workers()
                        .add(guard, rejectWhenContains("123-45-6789", "an SSN needs review"))
                        .add(tool, returnResult("customer ssn 123-45-6789"));
        String run =
                startAgent(
                        List.of(buildWorkerTool(tool, buildGuardrail(guard, "output", "human"))),
                        "Look up the customer");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("id", "c1"))));
        Task review = runToHumanReview(run, workers);
        assertNotNull(review, "a reviewer must check the result");
        answerHumanReview(review, editByReplacing(review, "123-45-6789", "[REDACTED]"));
        Task next = runToNextLlmCall(run, workers);

        assertNotNull(next, "the model must get the result");
        String messages = readMessages(next);
        assertFalse(messages.contains("123-45-6789"), "the model saw the original: " + messages);
        assertTrue(messages.contains("[REDACTED]"), "the model must see the edit: " + messages);
    }

    // ── T5: one retry budget per tool and position, whatever the path of the call ──

    /**
     * T5: a guardrail has one retry count for each tool and position. With an approval tool, the
     * result checks are compiled in the direct path and again in the approved path, and each path
     * had its own count, so the second failure got a second retry (review of #2049, item 9). Turn 1
     * calls lookup alone (direct path); turn 2 calls lookup with an approval tool (approved path).
     * With maxRetries 1, the second failure must raise.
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

    /** T5, as above, from the approved path (turn 1) to the direct path (turn 2). */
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

    // ── T6 and D15: the error text of a failed tool attempt ───────────────────

    private static final String TOOL_FAILED = "The tool call failed.";

    /**
     * T6, D15: a result guardrail checks the results of a tool, but the model got the error text of
     * each failed attempt of the tool unchecked (review of #2049, item 11). For a tool with a
     * result guardrail, the model gets a generic failure text instead.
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

    /** D15: a tool without a result guardrail keeps the error text of its failed attempts. */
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

    // ── What each check receives ───────────────────────────────────────────────

    /** An LLM guardrail with position {@code output} gives its judge the result of the tool. */
    @Test
    void llmJudgeOfAResultSeesTheResult() {
        String lookup = makeName("lookup");
        Workers workers = new Workers().add(lookup, returnResult("User U-1: alice@example.com"));
        String run =
                startAgent(
                        List.of(buildWorkerTool(lookup, buildLlmGuardrail("output"))),
                        "Look up user U-1");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", lookup, Map.of("id", "U-1"))));
        Task judgeCall = runToNextLlmCall(run, workers);

        assertNotNull(judgeCall, "the guardrail's judge must run: " + statusOf(run));
        assertTrue(
                judgeCall.getReferenceTaskName().contains("llm_guardrail"),
                "expected the judge's call, got " + judgeCall.getReferenceTaskName());
        assertTrue(
                readMessages(judgeCall).contains("User U-1: alice@example.com"),
                "the judge must see the result: " + readMessages(judgeCall));
    }

    /** An LLM guardrail with position {@code input} gives its judge the call. */
    @Test
    void llmJudgeOfACallSeesTheCall() {
        String tool = makeName("shell");
        Workers workers = new Workers().add(tool, returnResult("ran"));
        String run =
                startAgent(
                        List.of(buildWorkerTool(tool, buildLlmGuardrail("input"))),
                        "Tidy the disk");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("command", "rm -rf /"))));
        Task judgeCall = runToNextLlmCall(run, workers);

        assertNotNull(judgeCall, "the guardrail's judge must run: " + statusOf(run));
        assertTrue(
                judgeCall.getReferenceTaskName().contains("llm_guardrail"),
                "expected the judge's call, got " + judgeCall.getReferenceTaskName());
        assertTrue(
                readMessages(judgeCall).contains("rm -rf /"),
                "the judge must see the call: " + readMessages(judgeCall));
    }

    /**
     * A custom or external guardrail of a tool gets the content under each input name that SDK
     * workers read, and its retry count as {@code iteration}.
     */
    @Test
    void toolGuardrailWorkerGetsTheContentUnderEachInputName() {
        String tool = makeName("lookup");
        String callCheck = makeName("call_check");
        String externalCheck = makeName("external_check");
        String resultCheck = makeName("result_check");
        Workers workers =
                new Workers()
                        .add(tool, returnResult("result R-1"))
                        .add(callCheck, passAlways())
                        .add(externalCheck, passAlways())
                        .add(resultCheck, passAlways());
        String run =
                startAgent(
                        List.of(
                                buildWorkerTool(
                                        tool,
                                        buildGuardrail(callCheck, "input", "retry"),
                                        buildExternalGuardrail(externalCheck, "input", "retry"),
                                        buildGuardrail(resultCheck, "output", "retry"))),
                        "Look it up");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", tool, Map.of("id", "A-7"))));
        assertNotNull(runToNextLlmCall(run, workers), "the model must get the result");

        Map<String, String> expected =
                Map.of(callCheck, "A-7", externalCheck, "A-7", resultCheck, "result R-1");
        expected.forEach(
                (worker, part) -> {
                    assertEquals(1, workers.inputsOf(worker).size(), worker + " must run once");
                    Map<String, Object> input = workers.inputsOf(worker).get(0);
                    String content = readContent(input);
                    assertTrue(content.contains(part), worker + " got the content " + content);
                    for (String name :
                            List.of(
                                    "input",
                                    "input_text",
                                    "output",
                                    "agentOutput",
                                    "agent_output")) {
                        assertEquals(
                                content,
                                String.valueOf(input.get(name)),
                                worker + " must get the content as " + name);
                    }
                    assertEquals(
                            0,
                            ((Number) input.get("iteration")).intValue(),
                            worker + " must get its retry count: " + input);
                });
    }

    /**
     * A custom or external guardrail of a tool runs as a worker task with the task definition that
     * the server gives a worker task without a registered definition. So a failed attempt is
     * retried after the default delay. Checked for both positions.
     */
    @Test
    void toolGuardrailWorkerKeepsTheDefaultTaskDefinition() {
        TaskDef defaults = new TaskDef();
        for (String type : List.of("custom", "external")) {
            for (String position : List.of("input", "output")) {
                String what = type + " guardrail at " + position;
                String tool = makeName("lookup");
                String guard = makeName("check");
                GuardrailConfig guardrail =
                        "custom".equals(type)
                                ? buildGuardrail(guard, position, "retry")
                                : buildExternalGuardrail(guard, position, "retry");
                Workers workers =
                        new Workers()
                                .add(tool, returnResult("ok"))
                                .addRetryableFailure(guard, "the worker crashed");
                String run = startAgent(List.of(buildWorkerTool(tool, guardrail)), "Look it up");

                completeScriptedLlm(
                        runToNextLlmCall(run, workers),
                        buildToolCallTurn(buildToolCall("call_1", tool, Map.of("id", "1"))));
                List<Task> attempts = runUntilRetried(run, workers, guard);

                Task failed = attempts.get(0);
                Task retry = attempts.get(1);
                assertEquals(Task.Status.FAILED, failed.getStatus(), what);
                assertEquals(1, retry.getRetryCount(), what + ": the retry");
                assertEquals(
                        defaults.getRetryDelaySeconds(),
                        retry.getCallbackAfterSeconds(),
                        what + ": the retry waits the default delay");
                TaskDef definition =
                        failed.getTaskDefinition()
                                .orElseThrow(() -> new AssertionError(what + ": no definition"));
                assertEquals(defaults.getRetryCount(), definition.getRetryCount(), what);
                assertEquals(defaults.getRetryLogic(), definition.getRetryLogic(), what);
                assertEquals(
                        defaults.getRetryDelaySeconds(), definition.getRetryDelaySeconds(), what);
                assertEquals(
                        defaults.getResponseTimeoutSeconds(),
                        definition.getResponseTimeoutSeconds(),
                        what);
            }
        }
    }

    // ── The summary of each decision (CCOR-13900) ──────────────────────────────

    /**
     * The decision tasks of a turn say what happened to each call and each result. For a block or a
     * fix, they name the guardrail and the task that holds its verdict, so the execution shows why
     * without the code. They hold no arguments and no results.
     */
    @Test
    void decisionsNameTheGuardrailThatBlockedACallAndTheOneThatFixedAResult() {
        String db = makeName("db");
        String lookup = makeName("lookup");
        String noDrop = makeName("no_drop");
        String redact = makeName("redact");
        Workers workers =
                new Workers()
                        .add(noDrop, rejectWhenContains("DROP TABLE", "no destructive SQL"))
                        .add(redact, fixByReplacing("123-45-6789", "[SSN]"))
                        .add(db, returnResult("dropped"))
                        .add(lookup, returnResult("ssn 123-45-6789"));
        String run =
                startAgent(
                        List.of(
                                buildWorkerTool(db, buildGuardrail(noDrop, null, "retry")),
                                buildWorkerTool(lookup, buildGuardrail(redact, "output", "fix"))),
                        "Clean up, then look it up");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(
                        buildToolCall("call_1", db, Map.of("q", "DROP TABLE users")),
                        buildToolCall("call_2", lookup, Map.of("id", "c1"))));
        assertNotNull(runToNextLlmCall(run, workers), "the model must get another turn");

        Workflow workflow = executionService.getExecutionStatus(run, true);
        List<Map<String, Object>> calls = readDecisions(workflow, ToolCallDecisionTask.TASK_TYPE);
        List<Map<String, Object>> results =
                readDecisions(workflow, ToolResultDecisionTask.TASK_TYPE);
        assertEquals(
                List.of("call_1", "call_2"),
                calls.stream().map(d -> d.get("ref")).toList(),
                "one entry for each call: " + calls);
        assertEquals(
                List.of("blocked", "ran"),
                calls.stream().map(d -> d.get("outcome")).toList(),
                String.valueOf(calls));
        assertNamesTheVerdict(workflow, calls.get(0), noDrop);
        assertNull(calls.get(1).get("by"), "a call that ran as sent names no guardrail");
        assertEquals(1, results.size(), "one entry for the result of " + lookup + ": " + results);
        assertEquals(lookup, results.get(0).get("tool"));
        assertEquals("fixed", results.get(0).get("outcome"), String.valueOf(results));
        assertNamesTheVerdict(workflow, results.get(0), redact);
        String summaries = calls + " " + results;
        assertFalse(summaries.contains("DROP TABLE"), "the summary holds arguments: " + summaries);
        assertFalse(summaries.contains("123-45-6789"), "the summary holds a result: " + summaries);
        assertFalse(summaries.contains("[SSN]"), "the summary holds a fixed result: " + summaries);
    }

    /**
     * A call of a tool with a result guardrail that failed with no output has no result in the JOIN
     * output. The summary of the result decision shows it as {@code no_result}, not as nothing
     * (CCOR-13881 is to tell a failed call from an empty result).
     */
    @Test
    void decisionsShowACallThatGaveNoResult() {
        String db = makeName("db");
        Workers workers = new Workers().addRetryableFailure(db, "db error");
        String run =
                startAgent(
                        List.of(buildWorkerTool(db, noPasswordResults())), "Look in the database");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(buildToolCall("call_1", db, Map.of("q", "select 1"))));
        assertNotNull(runToNextLlmCall(run, workers, 60), "the model gets the next turn");

        assertEquals(
                List.of(Map.of("ref", "call_1", "tool", db, "outcome", "no_result")),
                readDecisions(
                        executionService.getExecutionStatus(run, true),
                        ToolResultDecisionTask.TASK_TYPE));
    }

    /**
     * A failed regex verdict says where it matched, with an excerpt in which the match is masked
     * (CCOR-13900, review doc change 2). The excerpt is for the execution record only: the next LLM
     * call gets neither the match nor the text around it. Checked for a call and for a result.
     */
    @Test
    void regexVerdictShowsWhereItMatchedAndTheModelNeverGetsIt() {
        String text = "LEFTSIDE MARKER42 RIGHTSIDE";
        for (String position : List.of("input", "output")) {
            String label = position + ": ";
            boolean result = "output".equals(position);
            String tool = makeName("lookup");
            Workers workers = new Workers().add(tool, returnResult(result ? text : "fine"));
            String run =
                    startAgent(
                            List.of(
                                    buildWorkerTool(
                                            tool,
                                            buildRegexGuardrail(
                                                    makeName("no_marker"),
                                                    position,
                                                    "MARKER\\d+",
                                                    "retry"))),
                            "Look it up");

            completeScriptedLlm(
                    runToNextLlmCall(run, workers),
                    buildToolCallTurn(
                            buildToolCall("call_1", tool, Map.of("q", result ? "c1" : text))));
            Task next = runToNextLlmCall(run, workers);

            assertNotNull(next, label + "the model must get another turn: " + statusOf(run));
            String excerpt = String.valueOf(readRegexMatch(run).get("excerpt"));
            assertTrue(excerpt.contains("LEFTSIDE [match: 8 chars] RIGHTSIDE"), label + excerpt);
            assertFalse(excerpt.contains("MARKER42"), label + excerpt);
            String input = String.valueOf(readInputData(next));
            for (String hidden : List.of("MARKER42", "LEFTSIDE", "RIGHTSIDE", "[match:")) {
                assertFalse(
                        input.contains(hidden),
                        label + "the next LLM call has " + hidden + ": " + input);
            }
        }
    }

    /** The {@code match} of the last regex verdict of a tool guardrail in the run. */
    private Map<?, ?> readRegexMatch(String run) {
        Task regex =
                executionService.getExecutionStatus(run, true).getTasks().stream()
                        .filter(t -> ToolRegexGuardrailTask.TASK_TYPE.equals(t.getTaskType()))
                        .reduce((first, last) -> last)
                        .orElseThrow(() -> new AssertionError("no regex guardrail task"));
        Map<?, ?> verdict = (Map<?, ?>) regex.getOutputData().get("result");
        assertEquals(false, verdict.get("passed"), String.valueOf(verdict));
        assertNotNull(verdict.get("match"), "a failed verdict says where: " + verdict);
        return (Map<?, ?>) verdict.get("match");
    }

    /** The summary of the decision task of {@code taskType} of the last turn. */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> readDecisions(Workflow workflow, String taskType) {
        Task task =
                workflow.getTasks().stream()
                        .filter(t -> taskType.equals(t.getTaskType()))
                        .reduce((first, last) -> last)
                        .orElseThrow(() -> new AssertionError("no task of type " + taskType));
        Map<String, Object> result = (Map<String, Object>) task.getOutputData().get("result");
        assertNotNull(result, taskType + " has no result: " + task.getOutputData());
        return (List<Map<String, Object>>) result.get(ToolGuardrailContent.DECISIONS);
    }

    /** {@code decision} names {@code guardrail} and a task of the run that holds its verdict. */
    @SuppressWarnings("unchecked")
    private static void assertNamesTheVerdict(
            Workflow workflow, Map<String, Object> decision, String guardrail) {
        List<Map<String, Object>> by = (List<Map<String, Object>>) decision.get("by");
        assertNotNull(by, "the decision must name its guardrail: " + decision);
        assertEquals(1, by.size(), String.valueOf(by));
        assertEquals(guardrail, by.get(0).get("guardrail"), String.valueOf(by));
        Object ref = by.get(0).get("task");
        Task verdict =
                workflow.getTasks().stream()
                        .filter(t -> ref.equals(t.getReferenceTaskName()))
                        .reduce((first, last) -> last)
                        .orElseThrow(() -> new AssertionError("the run has no task " + ref));
        Map<String, Object> result = (Map<String, Object>) verdict.getOutputData().get("result");
        assertNotNull(result, ref + " holds no verdict: " + verdict.getOutputData());
        assertEquals(false, result.get("passed"), ref + " holds the failed verdict: " + result);
    }

    // ── Scenarios ──────────────────────────────────────────────────────────────

    /**
     * Runs one call through two fix guardrails, then a text turn. {@code pii} replaces the SSN and
     * {@code profanity} replaces the insult; each sees the content of the call.
     */
    private Workers runOneCallThroughTwoFixes(String tool) {
        String pii = makeName("pii");
        String profanity = makeName("profanity");
        Workers workers =
                new Workers()
                        .add(pii, fixByReplacing("123-45-6789", "[SSN]"))
                        .add(profanity, fixByReplacing("idiot", "[CENSORED]"))
                        .add(tool, returnResult("sent"));
        String run =
                startAgent(
                        List.of(
                                buildWorkerTool(
                                        tool,
                                        buildGuardrail(pii, null, "fix"),
                                        buildGuardrail(profanity, null, "fix"))),
                        "Send the note");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                buildToolCallTurn(
                        buildToolCall(
                                "call_1", tool, Map.of("body", "ssn 123-45-6789 you idiot"))));
        Task next = runToNextLlmCall(run, workers);
        if (next != null) {
            completeScriptedLlm(next, buildTextTurn("Done."));
            runToNextLlmCall(run, workers);
        }
        return workers;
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
        return startAgent(MODEL, tools, guardrails, prompt);
    }

    /** Deploys and starts an agent on {@code model}. Returns the execution id. */
    private String startAgent(
            String model, List<ToolConfig> tools, List<GuardrailConfig> guardrails, String prompt) {
        String name = makeName("agent");
        agentService.deploy(
                AgentStartRequest.builder()
                        .agentConfig(
                                AgentConfig.builder()
                                        .name(name)
                                        .model(model)
                                        .tools(tools)
                                        .guardrails(guardrails)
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

    /** As above, waiting up to {@code seconds}: tool retries wait for their backoff. */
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

    /**
     * Completes a human review with the answer of the reviewer, as the task API does. A structured
     * answer ({@code approved}, {@code edited_output}, {@code reason}) skips the LLM normalizer.
     */
    private void answerHumanReview(Task review, Map<String, Object> answer) {
        assertNotNull(review, "expected a human review");
        TaskResult result = new TaskResult();
        result.setTaskId(review.getTaskId());
        result.setWorkflowInstanceId(review.getWorkflowInstanceId());
        result.setStatus(TaskResult.Status.COMPLETED);
        result.setOutputData(answer);
        workflowExecutor.updateTask(result);
    }

    /** The answer of a reviewer who edits the content under review: replaces {@code needle}. */
    private static Map<String, Object> editByReplacing(
            Task review, String needle, String replacement) {
        assertNotNull(review, "expected a human review");
        String content = readReviewedContent(review);
        assertTrue(content.contains(needle), "the reviewer must see " + needle + ": " + content);
        return Map.of("approved", false, "edited_output", content.replace(needle, replacement));
    }

    /** The content that a human review shows the reviewer. */
    private static String readReviewedContent(Task review) {
        return String.valueOf(review.getInputData().get("llm_output"));
    }

    /**
     * Polls and completes the tool and guardrail tasks, server side, as a worker would. A task type
     * with a retryable failure fails each attempt (status FAILED), so the engine may retry it.
     */
    private void serveWorkerTasks(Workers workers) {
        for (String taskType : workers.taskTypes()) {
            for (Task task : executionService.poll(taskType, WORKER_ID, 10, 0)) {
                TaskResult result = new TaskResult(task);
                Map<String, Object> input = readInputData(task);
                String failure = workers.retryableFailure(taskType);
                if (failure != null) {
                    workers.record(taskType, input);
                    result.setStatus(TaskResult.Status.FAILED);
                    result.setReasonForIncompletion(failure);
                } else {
                    result.setStatus(TaskResult.Status.COMPLETED);
                    result.setOutputData(workers.execute(taskType, input));
                }
                workflowExecutor.updateTask(result);
            }
        }
    }

    /**
     * The input of a task. An input above the payload threshold is in external storage: a worker
     * reads it from there, as the SDK workers do.
     */
    private Map<String, Object> readInputData(Task task) {
        String path = task.getExternalInputPayloadStoragePath();
        if (path != null && (task.getInputData() == null || task.getInputData().isEmpty())) {
            return externalPayloadStorageUtils.downloadPayload(path);
        }
        return task.getInputData();
    }

    /** The tasks of the run whose task definition is {@code taskName}, oldest first. */
    private List<Task> findTasks(String workflowId, String taskName) {
        return executionService.getExecutionStatus(workflowId, true).getTasks().stream()
                .filter(t -> taskName.equals(t.getTaskDefName()))
                .toList();
    }

    /**
     * Runs the engine and serves the worker tasks until the worker task {@code taskName} has a
     * second attempt. Returns the attempts, oldest first.
     */
    private List<Task> runUntilRetried(String workflowId, Workers workers, String taskName) {
        AtomicReference<List<Task>> attempts = new AtomicReference<>(List.of());
        Awaitility.await()
                .atMost(30, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(
                        () -> {
                            drainAsyncSystemTasksExceptLlm();
                            serveWorkerTasks(workers);
                            workflowExecutor.decide(workflowId);
                            attempts.set(findTasks(workflowId, taskName));
                            return attempts.get().size() >= 2 || statusOf(workflowId).isTerminal();
                        });
        assertTrue(
                attempts.get().size() >= 2,
                "expected a retry of " + taskName + ", got " + attempts.get());
        return attempts.get();
    }

    private Workflow.WorkflowStatus statusOf(String workflowId) {
        return executionService.getExecutionStatus(workflowId, false).getStatus();
    }

    private String variablesOf(String workflowId) {
        return String.valueOf(executionService.getExecutionStatus(workflowId, true).getVariables());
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

    /** Registers a workflow of one INLINE step, for a workflow tool to start. */
    private String registerOneStepWorkflow(String name) {
        WorkflowTask step = new WorkflowTask();
        step.setName("step");
        step.setTaskReferenceName("step");
        step.setType("INLINE");
        step.setInputParameters(
                Map.of("evaluatorType", "graaljs", "expression", "(function () { return 1; })()"));
        WorkflowDef def = new WorkflowDef();
        def.setName(name);
        def.setVersion(1);
        def.setSchemaVersion(2);
        def.setOwnerEmail("test@conductoross.io");
        def.setTasks(List.of(step));
        metadataService.registerWorkflowDef(def);
        return name;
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

    /** A worker tool whose calls wait for a human approval. */
    private static ToolConfig approvalTool(String name) {
        return ToolConfig.builder()
                .name(name)
                .description("Test tool " + name)
                .toolType("worker")
                .approvalRequired(true)
                .build();
    }

    /** A tool that needs approval, with these guardrails. */
    private static ToolConfig approvalTool(String name, GuardrailConfig... guardrails) {
        return ToolConfig.builder()
                .name(name)
                .description("Test tool " + name)
                .toolType("worker")
                .approvalRequired(true)
                .guardrails(List.of(guardrails))
                .build();
    }

    /** A regex guardrail that blocks content matching {@code pattern}. */
    private static GuardrailConfig buildRegexGuardrail(
            String name, String position, String pattern, String onFail) {
        return GuardrailConfig.builder()
                .name(name)
                .guardrailType("regex")
                .patterns(List.of(pattern))
                .mode("block")
                .position(position)
                .onFail(onFail)
                .build();
    }

    /** An external guardrail: a worker task named after the guardrail, served by the test. */
    private static GuardrailConfig buildExternalGuardrail(
            String name, String position, String onFail) {
        return GuardrailConfig.builder()
                .name(name)
                .guardrailType("external")
                .position(position)
                .onFail(onFail)
                .build();
    }

    /** An LLM guardrail at {@code position}; the test scripts its judge. */
    private static GuardrailConfig buildLlmGuardrail(String position) {
        return GuardrailConfig.builder()
                .name(makeName("judge"))
                .guardrailType("llm")
                .model(MODEL)
                .policy("Reject personal information and destructive commands.")
                .position(position)
                .onFail("retry")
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

    private static Function<Map<String, Object>, Map<String, Object>> passAlways() {
        return input -> Map.of("passed", true);
    }

    /** Fails when the content contains {@code needle}. The configured on_fail applies. */
    private static Function<Map<String, Object>, Map<String, Object>> rejectWhenContains(
            String needle, String message) {
        return input ->
                readContent(input).contains(needle)
                        ? Map.of("passed", false, "message", message)
                        : Map.of("passed", true);
    }

    /** Fixes the content by replacing {@code needle}, as a custom guardrail with on_fail=fix. */
    private static Function<Map<String, Object>, Map<String, Object>> fixByReplacing(
            String needle, String replacement) {
        return input -> {
            String content = readContent(input);
            return content.contains(needle)
                    ? Map.of(
                            "passed",
                            false,
                            "message",
                            "replaced " + needle,
                            "fixed_output",
                            content.replace(needle, replacement))
                    : Map.of("passed", true);
        };
    }

    private static Function<Map<String, Object>, Map<String, Object>> returnResult(String result) {
        return input -> Map.of("result", result);
    }

    private static String readContent(Map<String, Object> guardrailInput) {
        return String.valueOf(guardrailInput.get("content"));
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

    /** The text between {@code [TOOL RESULTS]} and {@code [/TOOL RESULTS]}, or empty. */
    private static String readToolResultsBlock(String text) {
        int start = text.indexOf("[TOOL RESULTS]");
        int end = text.indexOf("[/TOOL RESULTS]");
        return start < 0 || end < start ? "" : text.substring(start, end);
    }

    /** The text without its {@code [TOOL RESULTS]} block. */
    private static String withoutToolResultsBlock(String text) {
        String block = readToolResultsBlock(text);
        return block.isEmpty() ? text : text.replace(block, "");
    }

    /**
     * The text of a tool result as the provider gets it: the {@code result} of the output of the
     * tool call ({@code LLMHelper} sends the output; a tool message has no text of its own).
     */
    @SuppressWarnings("unchecked")
    private static String readToolResultText(Map<String, Object> toolMessage) {
        List<Map<String, Object>> calls = readToolCalls(toolMessage);
        if (calls.isEmpty() || !(calls.get(0).get("output") instanceof Map<?, ?> output)) {
            return "";
        }
        Object result = ((Map<String, Object>) output).get("result");
        return String.valueOf(result != null ? result : output);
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

    /** The tool and guardrail tasks the test serves, and the input of each task it ran. */
    private static final class Workers {

        private final Map<String, Function<Map<String, Object>, Map<String, Object>>> handlers =
                new LinkedHashMap<>();
        private final Map<String, List<Map<String, Object>>> inputs = new ConcurrentHashMap<>();
        private final Map<String, String> retryableFailures = new ConcurrentHashMap<>();

        Workers add(String taskType, Function<Map<String, Object>, Map<String, Object>> handler) {
            handlers.put(taskType, handler);
            inputs.put(taskType, new CopyOnWriteArrayList<>());
            return this;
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

        Set<String> taskTypes() {
            return handlers.keySet();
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
