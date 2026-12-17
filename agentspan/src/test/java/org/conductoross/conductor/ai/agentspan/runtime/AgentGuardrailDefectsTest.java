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
package org.conductoross.conductor.ai.agentspan.runtime;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.conductoross.conductor.ai.agentspan.runtime.ai.AgentChatCompleteTaskMapper;
import org.conductoross.conductor.ai.agentspan.runtime.compiler.AgentCompiler;
import org.conductoross.conductor.ai.agentspan.runtime.compiler.HumanTaskBuilder;
import org.conductoross.conductor.ai.agentspan.runtime.compiler.ToolCompiler;
import org.conductoross.conductor.ai.agentspan.runtime.util.JavaScriptBuilder;
import org.conductoross.conductor.common.metadata.agent.AgentConfig;
import org.conductoross.conductor.common.metadata.agent.GuardrailConfig;
import org.conductoross.conductor.common.metadata.agent.TerminationConfig;
import org.conductoross.conductor.common.metadata.agent.ToolConfig;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.core.events.ScriptEvaluator;
import com.netflix.conductor.core.execution.DeciderService;
import com.netflix.conductor.core.execution.mapper.TaskMapper;
import com.netflix.conductor.core.execution.mapper.TaskMapperContext;
import com.netflix.conductor.core.execution.tasks.DoWhile;
import com.netflix.conductor.core.utils.IDGenerator;
import com.netflix.conductor.core.utils.ParametersUtils;
import com.netflix.conductor.dao.MetadataDAO;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Agent guardrail defects found by the JavaScript SDK guardrail suites (suites 17 and 24) and by
 * the work on #2049.
 *
 * <p>Each test asserts the correct behavior. They use only the public compile and task APIs, so the
 * same tests run against any implementation. On {@code main} every test here fails.
 *
 * <p>#2049 fixes all of them. The retry tests of section 7 need its fix E2 (from #2054): a retried
 * LLM task keeps the input that its task mapper built.
 */
class AgentGuardrailDefectsTest {

    private static final Pattern TASK_REF = Pattern.compile("\\$\\{([A-Za-z0-9_\\-]+)[.}]");

    private final AgentCompiler compiler = new AgentCompiler();
    private final ParametersUtils parametersUtils =
            new ParametersUtils(new ObjectMapperProvider().getObjectMapper());

    // ── 1. Tool-result guardrails ────────────────────────────────────────────

    /**
     * A tool guardrail with position {@code output} must check what the tool returned. It can only
     * do that if it runs after the tool, on data that comes from the tool's JOIN. Position {@code
     * input}, and a tool guardrail without a position, check the call before the tool runs (see
     * specs/agent-guardrails/tool-guardrails.md, decision D1).
     */
    @Test
    void toolResultGuardrailChecksTheToolResult() {
        WorkflowDef wf = compile(agentWithToolGuardrail(regex("no_secret", "output", "fix")));
        List<WorkflowTask> branch = toolCallBranch(wf);

        WorkflowTask check = guardrailCheck(branch, "no_secret");
        WorkflowTask join = toolJoin(branch);

        assertThat(dependsOn(check, join.getTaskReferenceName(), byRef(wf)))
                .as(
                        "the guardrail input %s must come from the tool results (%s)",
                        check.getInputParameters(), join.getTaskReferenceName())
                .isTrue();
    }

    // ── 2. Tool-input guardrail, on_fail=retry ───────────────────────────────

    /**
     * When a tool-input guardrail rejects a call with retry, the tool must not run. So the tool
     * execution must sit in a branch that the guardrail verdict can skip.
     */
    @Test
    void toolInputRetryCanSkipTheTool() {
        WorkflowDef wf = compile(agentWithToolGuardrail(regex("no_sql", "input", "retry")));
        List<WorkflowTask> branch = toolCallBranch(wf);
        Map<String, WorkflowTask> byRef = byRef(wf);

        String checkRef = guardrailCheck(branch, "no_sql").getTaskReferenceName();
        String forkRef = toolFork(branch).getTaskReferenceName();

        boolean gated =
                flatten(branch).stream()
                        .filter(t -> "SWITCH".equals(t.getType()))
                        .anyMatch(
                                s ->
                                        branches(s).stream().anyMatch(b -> contains(b, forkRef))
                                                && branches(s).stream()
                                                        .anyMatch(b -> !contains(b, forkRef))
                                                && dependsOn(s, checkRef, byRef));
        assertThat(gated)
                .as("no SWITCH on the verdict of %s can skip the tool fork %s", checkRef, forkRef)
                .isTrue();
    }

    // ── 3. Tool-input guardrail, on_fail=fix ─────────────────────────────────

    /** On fix, the tool must run with the arguments that the guardrail fixed. */
    @Test
    void toolInputFixRunsTheToolWithTheFixedArguments() {
        WorkflowDef wf = compile(agentWithToolGuardrail(regex("no_sql", "input", "fix")));
        List<WorkflowTask> branch = toolCallBranch(wf);

        String checkRef = guardrailCheck(branch, "no_sql").getTaskReferenceName();
        WorkflowTask fork = toolFork(branch);

        assertThat(dependsOn(fork, checkRef, byRef(wf)))
                .as("the tool calls that %s runs must come from %s", fork, checkRef)
                .isTrue();
    }

    /**
     * {@code _fixed_output} replaces the agent's final answer. A tool guardrail fixes a tool call,
     * so it must not write the final answer.
     */
    @Test
    void toolInputFixDoesNotReplaceTheAgentsFinalAnswer() {
        WorkflowDef wf = compile(agentWithToolGuardrail(regex("no_sql", "input", "fix")));

        List<WorkflowTask> writes =
                flatten(toolCallBranch(wf)).stream()
                        .filter(t -> "SET_VARIABLE".equals(t.getType()))
                        .filter(t -> t.getInputParameters().containsKey("_fixed_output"))
                        .toList();
        assertThat(writes).as("tool guardrail tasks that set _fixed_output").isEmpty();
    }

    // ── 4. Loop condition ────────────────────────────────────────────────────

    /**
     * A tool guardrail runs only on tool-call turns. On a later turn where the LLM answers with
     * text, the loop must stop, even though the guardrail's last (stale) result was a retry.
     * Evaluated with Conductor's own DO_WHILE condition code.
     */
    @Test
    void agentLoopStopsOnATextTurnAfterAToolGuardrailRetry() throws Exception {
        WorkflowDef wf = compile(agentWithToolGuardrail(regex("no_sql", "input", "retry")));
        WorkflowTask loop =
                wf.collectTasks().stream()
                        .filter(t -> "DO_WHILE".equals(t.getType()))
                        .findFirst()
                        .orElseThrow();
        WorkflowTask llm =
                loop.getLoopOver().stream()
                        .filter(t -> "LLM_CHAT_COMPLETE".equals(t.getType()))
                        .findFirst()
                        .orElseThrow();
        String checkRef = guardrailCheck(toolCallBranch(wf), "no_sql").getTaskReferenceName();

        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(wf);
        workflow.setWorkflowId("wf");

        TaskModel loopTask = task(loop.getTaskReferenceName(), loop, Map.of("iteration", 2));
        loopTask.setIteration(2);
        // Turn 1: the LLM called the tool and the guardrail asked for a retry.
        Map<String, Object> retryVerdict = new HashMap<>();
        retryVerdict.put("passed", false);
        retryVerdict.put("on_fail", "retry");
        retryVerdict.put("should_continue", true);
        retryVerdict.put("message", "blocked");
        Map<String, Object> staleCheckOutput = new HashMap<>(retryVerdict);
        staleCheckOutput.put("result", retryVerdict);
        TaskModel llm1 =
                task(
                        llm.getTaskReferenceName() + "__1",
                        llm,
                        Map.of("toolCalls", List.of(Map.of("name", "db")), "finishReason", "STOP"));
        TaskModel check1 = task(checkRef + "__1", null, staleCheckOutput);
        // Turn 2: the LLM answered with text. No tool call, so no guardrail ran.
        TaskModel llm2 =
                task(
                        llm.getTaskReferenceName() + "__2",
                        llm,
                        Map.of(
                                "toolCalls", List.of(),
                                "finishReason", "STOP",
                                "result", "I cannot run that query."));
        workflow.setTasks(new ArrayList<>(List.of(loopTask, llm1, check1, llm2)));

        DoWhile doWhile = new DoWhile(parametersUtils, null);
        Method evaluate =
                DoWhile.class.getDeclaredMethod(
                        "evaluateCondition", WorkflowModel.class, TaskModel.class);
        evaluate.setAccessible(true);
        boolean continues = (boolean) evaluate.invoke(doWhile, workflow, loopTask);

        assertThat(continues)
                .as("loop condition %s continues on a text turn", loop.getLoopCondition())
                .isFalse();
    }

    // ── 7. LLM task retry ────────────────────────────────────────────────────

    /**
     * E2 (fixed by #2049, from #2054). For JSON output, the server adds a user message that asks
     * for JSON (OpenAI's JSON mode requires the word "json" in a user message). A retried call must
     * still have it in its stored input. #2024 also adds the instruction when the request is sent.
     */
    @Test
    void retriedJsonOutputLlmCallStillAsksForJson() throws Exception {
        WorkflowTask judge = new WorkflowTask();
        judge.setName("LLM_CHAT_COMPLETE");
        judge.setType("LLM_CHAT_COMPLETE");
        judge.setTaskReferenceName("judge");
        judge.setInputParameters(
                new LinkedHashMap<>(
                        Map.of(
                                "llmProvider",
                                "openai",
                                "model",
                                "gpt-4o",
                                "jsonOutput",
                                true,
                                "messages",
                                List.of(
                                        Map.of(
                                                "role",
                                                "system",
                                                "message",
                                                "Decide if the content follows the policy."),
                                        Map.of(
                                                "role",
                                                "user",
                                                "message",
                                                "Content: ${workflow.input.text}")))));
        WorkflowModel workflow = workflow(judge, Map.of("text", "hello"));

        TaskModel first = map(judge, workflow, 0, null);
        assertThat(userMessages(first))
                .as("first attempt (precondition)")
                .anyMatch(m -> m.toLowerCase().contains("json"));

        TaskModel retried = retryAfterFailure(first, judge, workflow);

        assertThat(userMessages(retried))
                .as("user messages of the retried call")
                .anyMatch(m -> m.toLowerCase().contains("json"));
    }

    /**
     * E2 (fixed by #2049, from #2054). The server builds an agent LLM call's conversation (earlier
     * turns, tool calls and tool results) when it schedules the task. A retried call must keep that
     * conversation.
     */
    @Test
    void retriedAgentLlmCallKeepsTheConversation() throws Exception {
        AgentTurn turn = agentAfterOneToolCall();

        TaskModel turn2 = map(turn.llm(), turn.workflow(), 0, null);
        turn2.setIteration(2);
        assertThat(String.valueOf(turn2.getInputData().get("messages")))
                .as("turn 2, first attempt (precondition)")
                .contains("ORDER-42-SHIPPED");

        TaskModel retried = retryAfterFailure(turn2, turn.llm(), turn.workflow());

        assertThat(String.valueOf(retried.getInputData().get("messages")))
                .as("messages of the retried turn-2 call")
                .contains("ORDER-42-SHIPPED");
    }

    /**
     * E2 (fixed by #2049, from #2054). The failed attempt is in the workflow when the server maps
     * the retry. It is not a turn of the conversation: the retried call keeps the tool result and
     * does not get the text that the failed attempt returned.
     */
    @Test
    void theFailedAttemptIsNotATurnOfTheRetriedCall() throws Exception {
        AgentTurn turn = agentAfterOneToolCall();

        TaskModel turn2 = map(turn.llm(), turn.workflow(), 0, null);
        turn2.setIteration(2);
        // The provider returned some text before the call failed.
        turn2.setOutputData(new HashMap<>(Map.of("result", "HALF-WRITTEN ANSWER")));

        TaskModel retried = retryAfterFailure(turn2, turn.llm(), turn.workflow());

        assertThat(String.valueOf(retried.getInputData().get("messages")))
                .as("messages of the retried turn-2 call")
                .contains("ORDER-42-SHIPPED")
                .doesNotContain("HALF-WRITTEN ANSWER");
    }

    // ── 8. A tool guardrail checks only the calls of its own tool (#1990) ───────

    /** The format step of a tool's guardrails gives them only the calls of that tool. */
    @Test
    void formatGivesOnlyTheCallsOfTheNamedTool() {
        Map<String, Object> input = new HashMap<>();
        input.put(
                "tool_calls",
                new ArrayList<>(
                        List.of(toolCall("db", "q", "SELECT 1"), toolCall("mail", "to", "a@b.c"))));
        input.put("tool", "db");

        Map<String, Object> out = evalScript(JavaScriptBuilder.formatToolCallsScript(), input);

        assertThat(out.get("formatted"))
                .isEqualTo("Tool: db\nArguments: {\"q\":\"SELECT 1\"}\n---");
        assertThat(((Number) out.get("count")).intValue()).isEqualTo(1);
    }

    // ── 9. A guardrail without a known type (#1992) ──────────────────────────

    /**
     * A guardrail without a known type compiles to no task. It may not move the routing of the next
     * guardrail of the tool onto its own configuration.
     */
    @Test
    void aGuardrailWithoutAKnownTypeDoesNotShiftTheRoutingOfTheNextOne() {
        GuardrailConfig untyped =
                GuardrailConfig.builder().name("untyped").position("input").onFail("raise").build();
        ToolCompiler tc = new ToolCompiler();
        ToolCompiler.ToolCallRoutingResult result =
                tc.buildToolCallRoutingWithResult(
                        "agent",
                        "agent_llm",
                        List.of(workerTool("db", untyped, guardrailAt("no_sql", "input", "retry"))),
                        false,
                        "openai/gpt-4o");
        List<WorkflowTask> all =
                flatten(result.getRouterTask().getDecisionCases().get("tool_call"));

        // The routing of no_sql reads the verdict of no_sql and has its retry case.
        WorkflowTask routing =
                all.stream()
                        .filter(t -> "SWITCH".equals(t.getType()))
                        .filter(t -> String.valueOf(t.getInputParameters()).contains("no_sql"))
                        .findFirst()
                        .orElseThrow();
        assertThat(routing.getDecisionCases()).containsKey("retry");
        Map<?, ?> group =
                (Map<?, ?>)
                        ((List<?>)
                                        findByRef(all, "agent_resolve_tool_calls")
                                                .getInputParameters()
                                                .get("groups"))
                                .get(0);
        assertThat((List<?>) group.get("guards")).hasSize(1);
    }

    // ── 10. A custom guardrail without a verdict (#2006, #2050) ──────────────
    //
    // A worker that does not use an SDK wrapper (an external guardrail, or a worker of its own)
    // can return any shape. Without a verdict the server must not let the content through, and
    // a retry would get the same answer, so the result is raise.

    /** A {@code passed} that is not true or false is no verdict (#2050). */
    @Test
    void passedThatIsNotTrueOrFalseHasNoVerdictAndRaises() {
        for (String passed : new String[] {"'yes'", "'true'", "1", "null"}) {
            Value result =
                    normalize(
                            "{worker_output: {passed: "
                                    + passed
                                    + ", on_fail: 'retry'}, guardrail_name: 'g', "
                                    + "default_on_fail: 'retry', iteration: 0, max_retries: 3}");
            assertThat(result.getMember("passed").asBoolean()).as(passed).isFalse();
            assertThat(result.getMember("on_fail").asString()).as(passed).isEqualTo("raise");
            assertThat(result.getMember("message").asString())
                    .as(passed)
                    .isEqualTo("g returned no verdict: its passed field is not true or false");
        }
    }

    @Test
    void nullWorkerOutputHasNoVerdictAndRaises() {
        assertNoVerdict("null");
    }

    @Test
    void emptyObjectHasNoVerdictAndRaises() {
        assertNoVerdict("{}");
    }

    @Test
    void objectWithUnknownFieldsHasNoVerdictAndRaises() {
        assertNoVerdict("{allowed: false, reason: 'card number'}");
        assertNoVerdict("{valid: true}");
    }

    @Test
    void outputThatIsNotAnObjectHasNoVerdictAndRaises() {
        assertNoVerdict("false");
        assertNoVerdict("'BLOCK'");
        assertNoVerdict("0");
    }

    @Test
    void resultWrapperWithoutAVerdictRaises() {
        assertNoVerdict("{result: false}");
        assertNoVerdict("{result: null}");
        assertNoVerdict("{result: {}}");
    }

    @Test
    void fixedOutputWithoutPassedOrOnFailHasNoVerdictAndRaises() {
        assertNoVerdict("{fixed_output: 'redacted'}");
        assertNoVerdict("{on_fail: null}");
    }

    @Test
    void noVerdictRaisesWhateverTheConfiguredOnFail() {
        for (String onFail : new String[] {"retry", "fix", "human", "raise"}) {
            Value result =
                    normalize(
                            "{worker_output: {}, guardrail_name: 'no_pii', default_on_fail: '"
                                    + onFail
                                    + "', iteration: 0, max_retries: 3}");
            assertThat(result.getMember("on_fail").asString()).as(onFail).isEqualTo("raise");
        }
    }

    // ── 11. A regex guardrail on an answer that is valid JSON ────────────────

    /**
     * The server parses an answer that is valid JSON into an object. A regex guardrail must test
     * the JSON text of that object, not "[object Object]".
     */
    @Test
    void answerParsedAsJsonIsCheckedAsText() {
        // The model echoed a tool result: {"result":"The marker value is MARKER42, query: test"}.
        Map<String, Object> answer = Map.of("result", "The marker value is MARKER42, query: test");

        Map<String, Object> verdict = regexVerdict(answer);

        assertThat(verdict.get("passed")).isEqualTo(false);
        assertThat(verdict.get("on_fail")).isEqualTo("raise");
    }

    @Test
    void nestedListsAndMapsAreCheckedAsText() {
        Map<String, Object> answer = Map.of("items", List.of(Map.of("code", "MARKER7")));

        assertThat(regexVerdict(answer).get("passed")).isEqualTo(false);
    }

    // ── 12. Review of #2049: an LLM judge verdict is the boolean true (item 1, #2076) ──
    //
    // The judge's reply reaches the parser as a map when the server parsed its JSON. These tests
    // run the script through the engine of the INLINE task (ScriptEvaluator, restricted host
    // access), with the input types of the server.

    private static final String NO_VERDICT =
            "no_pii returned no verdict: its passed field is not true or false";

    @Test
    void llmJudgePassedThatIsNotABooleanFailsAndFollowsOnFail() {
        for (Object passed : new Object[] {"false", "true", "yes", 1, 0}) {
            Map<String, Object> verdict =
                    parseJudgeReply(Map.of("passed", passed, "reason", "It contains an SSN."), 1);

            assertThat(verdict.get("passed")).as("passed=%s", passed).isEqualTo(false);
            assertThat(verdict.get("on_fail")).as("passed=%s", passed).isEqualTo("retry");
            assertThat(verdict.get("message")).as("passed=%s", passed).isEqualTo(NO_VERDICT);
        }
    }

    @Test
    void llmJudgeReplyWithoutAVerdictRaisesWhenTheRetriesAreUsedUp() {
        Map<String, Object> verdict = parseJudgeReply(Map.of("passed", "false"), 3);

        assertThat(verdict.get("passed")).isEqualTo(false);
        assertThat(verdict.get("on_fail")).isEqualTo("raise");
    }

    @Test
    void llmJudgeTextReplyWithATextVerdictFails() {
        assertThat(parseJudgeReply("{\"passed\": \"true\"}", 1).get("passed")).isEqualTo(false);
    }

    // ── 13. Review of #2049: a tripwire verdict is true or false (item 2, #2076) ──

    @Test
    void tripwireThatIsNotTrueOrFalseHasNoVerdictAndRaises() {
        for (String field : new String[] {"tripwire_triggered", "tripwireTriggered"}) {
            for (String value : new String[] {"'true'", "'false'", "1", "0", "null"}) {
                Value result =
                        normalize(
                                "{worker_output: {"
                                        + field
                                        + ": "
                                        + value
                                        + ", output_info: 'pii'}, guardrail_name: 'g', "
                                        + "default_on_fail: 'retry', iteration: 0, max_retries: 3}");
                String as = field + "=" + value;
                assertThat(result.getMember("passed").asBoolean()).as(as).isFalse();
                assertThat(result.getMember("on_fail").asString()).as(as).isEqualTo("raise");
            }
        }
    }

    @Test
    void tripwireOutputWithoutTripwireTriggeredHasNoVerdictAndRaises() {
        for (String output :
                new String[] {
                    "{output_info: {reason: 'pii'}}", "{outputInfo: 'pii'}", "{output_info: null}"
                }) {
            Value result =
                    normalize(
                            "{worker_output: "
                                    + output
                                    + ", guardrail_name: 'g', default_on_fail: 'retry', "
                                    + "iteration: 0, max_retries: 3}");
            assertThat(result.getMember("passed").asBoolean()).as(output).isFalse();
            assertThat(result.getMember("on_fail").asString()).as(output).isEqualTo("raise");
        }
    }

    /** The same cases with the input types of the server (a Java map, ScriptEvaluator). */
    @Test
    void tripwireWithoutABooleanFromAWorkerOnTheServerHasNoVerdict() {
        for (Map<String, Object> workerOutput :
                List.of(
                        Map.<String, Object>of("tripwire_triggered", "true", "output_info", "pii"),
                        Map.<String, Object>of("output_info", Map.of("reason", "pii")))) {
            Map<String, Object> result =
                    evalScript(
                            JavaScriptBuilder.customGuardrailNormalizeScript(),
                            Map.of(
                                    "worker_output",
                                    workerOutput,
                                    "guardrail_name",
                                    "pii_check",
                                    "default_on_fail",
                                    "retry",
                                    "max_retries",
                                    3));
            assertThat(result.get("passed")).as("%s", workerOutput).isEqualTo(false);
            assertThat(result.get("on_fail")).as("%s", workerOutput).isEqualTo("raise");
        }
    }

    // ── 14. Review of #2049: a call guardrail sees nested arguments (item 3, #2076) ──

    @Test
    void formatWritesNestedArgumentsInFull() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ssn", "123-45-6789");
        payload.put("tags", new ArrayList<>(List.of(Map.of("k", "v"), "plain")));
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("payload", payload);
        Map<String, Object> input = new HashMap<>();
        input.put(
                "tool_calls",
                new ArrayList<>(List.of(Map.of("name", "send", "inputParameters", arguments))));

        Map<String, Object> out = evalScript(JavaScriptBuilder.formatToolCallsScript(), input);

        assertThat(String.valueOf(out.get("formatted"))).contains("123-45-6789");
    }

    // ── 15. Review of #2049: the loop ends on a rejected answer (item 4, #2076) ──

    /**
     * D14: an agent with tools checks the verdict of the last turn after its loop, before the
     * after_agent callback and the output. A termination condition or stop_when can end the loop on
     * a turn where an output guardrail asked for a retry.
     */
    @Test
    void agentWithToolsChecksForARejectedAnswerAfterItsLoop() {
        GuardrailConfig noSecret =
                GuardrailConfig.builder()
                        .name("no_secret")
                        .guardrailType("regex")
                        .position("output")
                        .onFail("retry")
                        .patterns(List.of("SECRET-\\d+"))
                        .mode("block")
                        .build();
        AgentConfig config =
                AgentConfig.builder()
                        .name("tool_agent")
                        .model("openai/gpt-4o")
                        .tools(List.of(workerTool("lookup")))
                        .guardrails(List.of(noSecret))
                        .termination(
                                TerminationConfig.builder()
                                        .type("text_mention")
                                        .text("DONE")
                                        .build())
                        .build();

        List<WorkflowTask> tasks = compile(config).getTasks();

        int loop = -1;
        for (int i = 0; i < tasks.size(); i++) {
            if ("DO_WHILE".equals(tasks.get(i).getType())) loop = i;
        }
        assertThat(loop).as("the agent loop").isGreaterThanOrEqualTo(0);
        assertThat(tasks.size()).as("a task after the loop").isGreaterThan(loop + 1);
        WorkflowTask check = tasks.get(loop + 1);
        assertThat(check.getTaskReferenceName()).isEqualTo("tool_agent_guardrail_final_check");
        assertThat(check.getType()).isEqualTo("SWITCH");
    }

    // ── 16. Review of #2049: the normalizer of a human review (item 12, #2076) ──
    //
    // The LLM normalizer turns a reviewer's free-text answer into JSON. Inside the agent loop it
    // got
    // the loop history: in a later review it read its own earlier answers.

    @Test
    void guardrailReviewNormalizerGetsNoHistory() {
        assertNoHistory(
                HumanTaskBuilder.create("agent_guardrail_human", "Guardrail Review")
                        .guardrailValidation("openai/gpt-4o-mini", "${agent_llm.output.result}")
                        .build());
    }

    @Test
    void toolApprovalNormalizerGetsNoHistory() {
        assertNoHistory(
                HumanTaskBuilder.create("agent_approval_human", "Tool Approval")
                        .contextInput("tool_calls", "${agent_llm.output.toolCalls}")
                        .approvalValidation("openai/gpt-4o-mini")
                        .build());
    }

    @Test
    void graphNodeNormalizerGetsNoHistory() {
        assertNoHistory(
                HumanTaskBuilder.create("graph_human", "Review")
                        .graphNodeValidation("openai/gpt-4o-mini", "Approve the plan?", Map.of())
                        .build());
    }

    /** The pipeline's one LLM call, the normalizer, has the input {@code _no_history: true}. */
    private static void assertNoHistory(HumanTaskBuilder.Pipeline pipeline) {
        List<WorkflowTask> llmCalls =
                flatten(pipeline.getTasks()).stream()
                        .filter(t -> "LLM_CHAT_COMPLETE".equals(t.getType()))
                        .toList();
        assertThat(llmCalls).hasSize(1);
        assertThat(llmCalls.get(0).getTaskReferenceName()).endsWith("_normalizer");
        assertThat(llmCalls.get(0).getInputParameters()).containsEntry("_no_history", true);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseJudgeReply(Object judgeReply, int iteration) {
        Map<String, Object> input = new HashMap<>();
        input.put("llm_result", judgeReply);
        input.put("iteration", iteration);
        return (Map<String, Object>)
                ScriptEvaluator.eval(
                        JavaScriptBuilder.llmGuardrailParserScript("retry", 3, "no_pii"), input);
    }

    // ── Script helpers ───────────────────────────────────────────────────────

    private Context graalCtx;

    @BeforeEach
    void startScriptContext() {
        graalCtx = Context.newBuilder("js").allowAllAccess(true).build();
    }

    @AfterEach
    void closeScriptContext() {
        graalCtx.close();
    }

    private Value normalize(String dollarJs) {
        String script =
                "var $ = " + dollarJs + "; " + JavaScriptBuilder.customGuardrailNormalizeScript();
        return graalCtx.eval("js", script);
    }

    private void assertNoVerdict(String workerOutput) {
        Value result =
                normalize(
                        "{worker_output: "
                                + workerOutput
                                + ", guardrail_name: 'no_pii', default_on_fail: 'retry', "
                                + "iteration: 0, max_retries: 3}");

        assertThat(result.getMember("passed").asBoolean()).as(workerOutput).isFalse();
        assertThat(result.getMember("on_fail").asString()).as(workerOutput).isEqualTo("raise");
        assertThat(result.getMember("should_continue").asBoolean()).as(workerOutput).isFalse();
        assertThat(result.getMember("message").asString())
                .as(workerOutput)
                .isEqualTo("no_pii returned no verdict: its output has no passed or on_fail field");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> regexVerdict(Object content) {
        String script =
                JavaScriptBuilder.regexGuardrailScript(
                        "[\"MARKER\\\\d+\"]",
                        "block",
                        "raise",
                        "Contains a marker.",
                        3,
                        "no_marker");
        Map<String, Object> input = new HashMap<>();
        input.put("content", content);
        input.put("iteration", 0);
        input.put("toolCalls", List.of());
        return (Map<String, Object>) ScriptEvaluator.eval(script, input);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> evalScript(String script, Map<String, Object> input) {
        return (Map<String, Object>) ScriptEvaluator.eval(script, input);
    }

    /** A tool call as the LLM task returns it. {@code args} is key, value, key, value, ... */
    private static Map<String, Object> toolCall(String name, String... args) {
        Map<String, Object> arguments = new HashMap<>();
        for (int i = 0; i < args.length; i += 2) {
            arguments.put(args[i], args[i + 1]);
        }
        Map<String, Object> call = new HashMap<>();
        call.put("name", name);
        call.put("taskReferenceName", "call_" + name);
        call.put("type", "SIMPLE");
        call.put("inputParameters", arguments);
        return call;
    }

    // ── Agent and workflow builders ──────────────────────────────────────────

    private static GuardrailConfig regex(String name, String position, String onFail) {
        return GuardrailConfig.builder()
                .name(name)
                .guardrailType("regex")
                .position(position)
                .onFail(onFail)
                .patterns(List.of("DROP\\s+TABLE|SECRET"))
                .mode("block")
                .build();
    }

    private static AgentConfig agentWithToolGuardrail(GuardrailConfig guard) {
        return AgentConfig.builder()
                .name("agent")
                .model("openai/gpt-4o")
                .tools(
                        List.of(
                                ToolConfig.builder()
                                        .name("db")
                                        .description("Query the database")
                                        .inputSchema(Map.of("type", "object"))
                                        .toolType("worker")
                                        .guardrails(guard == null ? null : List.of(guard))
                                        .build()))
                .build();
    }

    private static GuardrailConfig guardrailAt(String name, String position, String onFail) {
        return GuardrailConfig.builder()
                .name(name)
                .guardrailType("custom")
                .taskName(name + "_worker")
                .position(position)
                .onFail(onFail)
                .build();
    }

    private static ToolConfig workerTool(String name, GuardrailConfig... guards) {
        return ToolConfig.builder()
                .name(name)
                .description("Tool " + name)
                .inputSchema(Map.of("type", "object"))
                .toolType("worker")
                .guardrails(List.of(guards))
                .build();
    }

    private record AgentTurn(WorkflowTask llm, WorkflowModel workflow) {}

    /** An agent whose first LLM turn called the db tool, and the tool returned a result. */
    private AgentTurn agentAfterOneToolCall() {
        WorkflowDef wf = compile(agentWithToolGuardrail(null));
        WorkflowTask loop =
                wf.collectTasks().stream()
                        .filter(t -> "DO_WHILE".equals(t.getType()))
                        .findFirst()
                        .orElseThrow();
        WorkflowTask llm =
                loop.getLoopOver().stream()
                        .filter(t -> "LLM_CHAT_COMPLETE".equals(t.getType()))
                        .findFirst()
                        .orElseThrow();

        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(wf);
        workflow.setWorkflowId("wf");
        workflow.setInput(new HashMap<>(Map.of("prompt", "Look up order 42")));

        // Turn 1: the LLM called the tool, and the tool returned a result.
        TaskModel llm1 =
                task(
                        llm.getTaskReferenceName(),
                        llm,
                        Map.of(
                                "toolCalls",
                                List.of(
                                        Map.of(
                                                "name", "db",
                                                "taskReferenceName", "call_1",
                                                "type", "SIMPLE",
                                                "inputParameters", Map.of("q", "order 42")))));
        llm1.setIteration(1);
        llm1.setTaskType("LLM_CHAT_COMPLETE");
        WorkflowTask toolTask = new WorkflowTask();
        toolTask.setTaskReferenceName("call_1_0");
        toolTask.setType("SIMPLE");
        TaskModel tool = task("call_1_0__1", toolTask, Map.of("result", "ORDER-42-SHIPPED"));
        tool.setTaskType("SIMPLE");
        tool.setTaskDefName("db");
        workflow.setTasks(new ArrayList<>(List.of(llm1, tool)));

        return new AgentTurn(llm, workflow);
    }

    private WorkflowDef compile(AgentConfig config) {
        return compiler.compile(config);
    }

    private static TaskModel task(String ref, WorkflowTask wt, Map<String, Object> output) {
        TaskModel t = new TaskModel();
        t.setTaskId(ref + "_id");
        t.setReferenceTaskName(ref);
        t.setWorkflowTask(wt);
        t.setStatus(TaskModel.Status.COMPLETED);
        t.setOutputData(new HashMap<>(output));
        return t;
    }

    private static WorkflowModel workflow(WorkflowTask only, Map<String, Object> input) {
        WorkflowDef def = new WorkflowDef();
        def.setName("wf");
        def.setTasks(List.of(only));
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(def);
        workflow.setWorkflowId("wf");
        workflow.setInput(new HashMap<>(input));
        workflow.setTasks(new ArrayList<>());
        return workflow;
    }

    // ── Scheduling and retry through the real server code ───────────────────

    /** Schedule {@code wt} the way the decider does: resolve its input, then run the mapper. */
    private TaskModel map(WorkflowTask wt, WorkflowModel workflow, int retryCount, String retriedId)
            throws Exception {
        String taskId = new IDGenerator().generate();
        TaskDef taskDef = new TaskDef();
        Map<String, Object> input =
                parametersUtils.getTaskInputV2(wt.getInputParameters(), workflow, taskId, taskDef);
        TaskMapperContext context =
                TaskMapperContext.newBuilder()
                        .withWorkflowModel(workflow)
                        .withTaskDefinition(taskDef)
                        .withWorkflowTask(wt)
                        .withTaskInput(input)
                        .withRetryCount(retryCount)
                        .withRetryTaskId(retriedId)
                        .withTaskId(taskId)
                        .build();
        Method getMappedTask =
                AgentChatCompleteTaskMapper.class.getDeclaredMethod(
                        "getMappedTask", TaskMapperContext.class);
        getMappedTask.setAccessible(true);
        return (TaskModel)
                getMappedTask.invoke(new AgentChatCompleteTaskMapper(Optional.empty()), context);
    }

    /** Fail {@code task} and let the real {@link DeciderService#retry} schedule the retry. */
    private TaskModel retryAfterFailure(TaskModel task, WorkflowTask wt, WorkflowModel workflow)
            throws Exception {
        task.setStatus(TaskModel.Status.FAILED);
        task.setReasonForIncompletion("provider error");
        workflow.getTasks().add(task);

        // A retry with E2 rebuilds the task input with the mapper of the task type.
        Map<String, TaskMapper> mappers = new HashMap<>();
        mappers.put("LLM_CHAT_COMPLETE", new AgentChatCompleteTaskMapper(Optional.empty()));
        Constructor<DeciderService> constructor =
                DeciderService.class.getDeclaredConstructor(
                        IDGenerator.class,
                        ParametersUtils.class,
                        MetadataDAO.class,
                        com.netflix.conductor.core.utils.ExternalPayloadStorageUtils.class,
                        com.netflix.conductor.core.execution.tasks.SystemTaskRegistry.class,
                        org.conductoross.conductor.core.execution.WorkflowDrivers.class,
                        Map.class,
                        Map.class,
                        Duration.class);
        DeciderService decider =
                constructor.newInstance(
                        new IDGenerator(),
                        parametersUtils,
                        mock(MetadataDAO.class),
                        null,
                        null,
                        null,
                        mappers,
                        new HashMap<String, TaskMapper>(),
                        Duration.ofMinutes(60));
        TaskDef taskDef = new TaskDef();
        taskDef.setRetryCount(3);
        taskDef.setRetryDelaySeconds(0);
        Method retry =
                DeciderService.class.getDeclaredMethod(
                        "retry",
                        TaskDef.class,
                        WorkflowTask.class,
                        TaskModel.class,
                        WorkflowModel.class);
        retry.setAccessible(true);
        try {
            @SuppressWarnings("unchecked")
            java.util.Optional<TaskModel> rescheduled =
                    (java.util.Optional<TaskModel>)
                            retry.invoke(decider, taskDef, wt, task, workflow);
            return rescheduled.orElseThrow();
        } catch (InvocationTargetException e) {
            throw new AssertionError("retry failed", e.getCause());
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> userMessages(TaskModel task) {
        Object messages = task.getInputData().get("messages");
        List<String> out = new ArrayList<>();
        for (Object m : (Collection<Object>) messages) {
            String text = String.valueOf(m);
            if (m instanceof Map<?, ?> map) {
                if (!"user".equals(String.valueOf(map.get("role")))) continue;
                text = String.valueOf(map.get("message"));
            } else if (!text.contains("role=user")) {
                continue;
            }
            out.add(text);
        }
        return out;
    }

    // ── Workflow graph helpers ───────────────────────────────────────────────

    /** The tasks that run when the LLM returns tool calls. */
    private static List<WorkflowTask> toolCallBranch(WorkflowDef wf) {
        return wf.collectTasks().stream()
                .filter(t -> "SWITCH".equals(t.getType()))
                .filter(t -> t.getDecisionCases().containsKey("tool_call"))
                .findFirst()
                .orElseThrow()
                .getDecisionCases()
                .get("tool_call");
    }

    /** The task that evaluates the guardrail {@code name} (not its routing). */
    private static WorkflowTask guardrailCheck(List<WorkflowTask> branch, String name) {
        return flatten(branch).stream()
                .filter(t -> t.getTaskReferenceName().contains("guardrail_" + name))
                .filter(t -> !"SWITCH".equals(t.getType()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no check task for guardrail " + name));
    }

    private static WorkflowTask toolFork(List<WorkflowTask> branch) {
        return flatten(branch).stream()
                .filter(t -> "FORK_JOIN_DYNAMIC".equals(t.getType()))
                .findFirst()
                .orElseThrow();
    }

    /** The JOIN that waits for the tool fork. */
    private static WorkflowTask toolJoin(List<WorkflowTask> branch) {
        String forkRef = toolFork(branch).getTaskReferenceName();
        List<WorkflowTask> list = listContaining(branch, forkRef);
        for (int i = 0; i < list.size() - 1; i++) {
            if (list.get(i).getTaskReferenceName().equals(forkRef)) return list.get(i + 1);
        }
        throw new AssertionError("no JOIN after " + forkRef);
    }

    private static List<WorkflowTask> listContaining(List<WorkflowTask> tasks, String ref) {
        for (WorkflowTask t : tasks) {
            if (t.getTaskReferenceName().equals(ref)) return tasks;
            for (List<WorkflowTask> b : branches(t)) {
                List<WorkflowTask> found = listContaining(b, ref);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static List<List<WorkflowTask>> branches(WorkflowTask t) {
        List<List<WorkflowTask>> out = new ArrayList<>();
        if (t.getDecisionCases() != null) out.addAll(t.getDecisionCases().values());
        if ("SWITCH".equals(t.getType()) || "DECISION".equals(t.getType())) {
            out.add(t.getDefaultCase() == null ? List.of() : t.getDefaultCase());
        }
        if (t.getLoopOver() != null && !t.getLoopOver().isEmpty()) out.add(t.getLoopOver());
        if (t.getForkTasks() != null) out.addAll(t.getForkTasks());
        return out;
    }

    private static boolean contains(List<WorkflowTask> tasks, String ref) {
        return flatten(tasks).stream().anyMatch(t -> t.getTaskReferenceName().equals(ref));
    }

    private static List<WorkflowTask> flatten(List<WorkflowTask> tasks) {
        return tasks.stream().flatMap(t -> t.collectTasks().stream()).toList();
    }

    private static WorkflowTask findByRef(List<WorkflowTask> tasks, String ref) {
        return tasks.stream()
                .filter(t -> ref.equals(t.getTaskReferenceName()))
                .findFirst()
                .orElseThrow();
    }

    private static Map<String, WorkflowTask> byRef(WorkflowDef wf) {
        Map<String, WorkflowTask> map = new HashMap<>();
        for (WorkflowTask t : wf.collectTasks()) map.put(t.getTaskReferenceName(), t);
        return map;
    }

    /** True if {@code task}'s inputs reference {@code target}, directly or through other tasks. */
    private static boolean dependsOn(
            WorkflowTask task, String target, Map<String, WorkflowTask> byRef) {
        Set<String> seen = new HashSet<>();
        Deque<WorkflowTask> todo = new ArrayDeque<>(List.of(task));
        while (!todo.isEmpty()) {
            WorkflowTask t = todo.pop();
            String inputs = t.getInputParameters() + " " + t.getExpression();
            Matcher m = TASK_REF.matcher(inputs);
            while (m.find()) {
                String ref = m.group(1);
                if (ref.equals(target)) return true;
                if (seen.add(ref) && byRef.containsKey(ref)) todo.push(byRef.get(ref));
            }
        }
        return false;
    }
}
