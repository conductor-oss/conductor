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
package org.conductoross.conductor.ai.agentspan.runtime.util;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.netflix.conductor.core.events.ScriptEvaluator;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs the tool guardrail scripts in the production evaluator, with Java collections as input (as
 * an INLINE task gives them). Most cases have two or more guardrails, tools or calls: the rules for
 * how verdicts combine only show there.
 */
class ToolGuardrailScriptTest {

    private static final String DB_CALL = "Tool: db\nArguments: {\"q\":\"SELECT 1\"}\n---";

    // ── formatToolCallsScript ──────────────────────────────────────────────────

    @Test
    void formatGivesOnlyTheCallsOfTheNamedTool() {
        Map<String, Object> input = new HashMap<>();
        input.put(
                "tool_calls",
                new ArrayList<>(List.of(call("db", "q", "SELECT 1"), call("mail", "to", "a@b.c"))));
        input.put("tool", "db");

        Map<String, Object> out = eval(JavaScriptBuilder.formatToolCallsScript(), input);

        assertThat(out.get("formatted")).isEqualTo(DB_CALL);
        assertThat(((Number) out.get("count")).intValue()).isEqualTo(1);
    }

    @Test
    void formatWithoutAToolGivesAllCalls() {
        Map<String, Object> input = new HashMap<>();
        input.put(
                "tool_calls",
                new ArrayList<>(List.of(call("db", "q", "SELECT 1"), call("mail", "to", "a@b.c"))));

        Map<String, Object> out = eval(JavaScriptBuilder.formatToolCallsScript(), input);

        assertThat(String.valueOf(out.get("formatted")))
                .contains("Tool: db")
                .contains("Tool: mail");
    }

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

        Map<String, Object> out = eval(JavaScriptBuilder.formatToolCallsScript(), input);

        assertThat(out.get("formatted"))
                .isEqualTo(
                        "Tool: send\nArguments: "
                                + "{\"payload\":{\"ssn\":\"123-45-6789\",\"tags\":[{\"k\":\"v\"},\"plain\"]}}"
                                + "\n---");
    }

    @Test
    void formatKeepsTheTypesOfArgumentsAndDropsMethod() {
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("method", "send");
        arguments.put("count", 3);
        arguments.put("dry", false);
        arguments.put("note", null);
        Map<String, Object> input = new HashMap<>();
        input.put(
                "tool_calls",
                new ArrayList<>(List.of(Map.of("name", "send", "inputParameters", arguments))));

        String formatted =
                String.valueOf(
                        eval(JavaScriptBuilder.formatToolCallsScript(), input).get("formatted"));

        assertThat(formatted)
                .contains("\"count\":3")
                .contains("\"dry\":false")
                .contains("\"note\":null")
                .doesNotContain("method");
    }

    // ── carryGuardrailContentScript ────────────────────────────────────────────

    private static Map<String, Object> carry(
            String content, boolean changed, Map<String, Object> verdict, Object human) {
        Map<String, Object> input = new HashMap<>();
        input.put("content", content);
        input.put("changed", changed);
        input.put("verdict", verdict);
        input.put("human", human);
        return eval(JavaScriptBuilder.carryGuardrailContentScript(), input);
    }

    @Test
    void carryPassesOnTheFixOfTheGuardrail() {
        Map<String, Object> out = carry("a", false, failed("pii", "fix", "pii", "b"), "");

        assertThat(out).containsEntry("content", "b").containsEntry("changed", true);
    }

    @Test
    void carryPassesOnTheTextOfAHumanEdit() {
        Map<String, Object> out =
                carry(
                        "a",
                        false,
                        failed("review", "human", "check", null),
                        Map.of("action", "edit", "result", "c", "reason", ""));

        assertThat(out).containsEntry("content", "c").containsEntry("changed", true);
    }

    @Test
    void carryKeepsTheContentAndTheChangeOfEarlierGuardrailsOnOtherVerdicts() {
        assertThat(carry("b", true, passed(), ""))
                .containsEntry("content", "b")
                .containsEntry("changed", true);
        assertThat(carry("a", false, failed("no_sql", "retry", "no", null), ""))
                .containsEntry("content", "a")
                .containsEntry("changed", false);
        assertThat(
                        carry(
                                "a",
                                false,
                                failed("review", "human", "check", null),
                                Map.of("action", "approve", "result", "", "reason", "")))
                .containsEntry("content", "a")
                .containsEntry("changed", false);
    }

    // ── resolveToolCallsScript ─────────────────────────────────────────────────

    @Test
    void passedGuardrailsRunTheOriginalCalls() {
        Map<String, Object> out =
                resolve(List.of(call("db", "q", "SELECT 1")), group("db", passed(), passed()));

        assertThat(out.get("run")).isEqualTo(true);
        assertThat(argsOf(out, 0)).containsEntry("q", "SELECT 1");
        assertThat((List<?>) out.get("blocked")).isEmpty();
    }

    @Test
    void retryBlocksTheCallsOfItsToolAndGivesTheReasonWithoutTheArguments() {
        Map<String, Object> out =
                resolve(
                        List.of(call("db", "q", "DROP TABLE x"), call("db", "q", "SELECT 2")),
                        group(
                                "db",
                                passed(),
                                failed("no_sql", "retry", "no destructive SQL", null)));

        assertThat(out.get("run")).isEqualTo(false);
        assertThat((List<?>) out.get("toolCalls")).isEmpty();
        assertThat(String.valueOf(out.get("blocked")))
                .contains("db (no_sql: no destructive SQL)")
                .doesNotContain("DROP TABLE");
    }

    @Test
    void verdictOfOneToolDoesNotBlockTheCallsOfAnotherTool() {
        Map<String, Object> out =
                resolve(
                        List.of(call("db", "q", "DROP TABLE x"), call("mail", "to", "a@b.c")),
                        group("db", failed("no_sql", "retry", "no SQL", null)),
                        group("mail", passed()));

        assertThat(out.get("run")).isEqualTo(true);
        assertThat(namesOf(out)).containsExactly("mail");
        assertThat(String.valueOf(out.get("blocked"))).contains("db (no_sql: no SQL)");
    }

    @Test
    void callsOfAToolWithoutGuardrailsAlwaysRun() {
        Map<String, Object> out =
                resolve(
                        List.of(call("db", "q", "DROP TABLE x"), call("search", "q", "news")),
                        group("db", failed("no_sql", "retry", "no SQL", null)));

        assertThat(namesOf(out)).containsExactly("search");
    }

    @Test
    void verdictsOfAToolThatIsNotCalledInThisTurnAreIgnored() {
        // The db guardrails did not run in this turn: their results are from an earlier turn.
        Map<String, Object> out =
                resolve(
                        List.of(call("mail", "to", "a@b.c")),
                        group("db", failed("no_sql", "retry", "no SQL", null)),
                        group("mail", passed()));

        assertThat(out.get("run")).isEqualTo(true);
        assertThat(namesOf(out)).containsExactly("mail");
        assertThat((List<?>) out.get("blocked")).isEmpty();
    }

    @Test
    void oneFixRunsTheCallWithTheFixedArgumentsAndKeepsMethod() {
        Map<String, Object> out =
                resolve(
                        List.of(call("proc", "data", "DANGER", "method", "proc")),
                        withContent(
                                group("proc", failed("cleaner", "fix", "fixed", "(see content)")),
                                "Tool: proc\nArguments: {\"data\":\"SAFE\"}\n---"));

        assertThat(out.get("run")).isEqualTo(true);
        assertThat(argsOf(out, 0)).containsEntry("data", "SAFE").containsEntry("method", "proc");
    }

    @Test
    void fixAppliesToTheCallOfItsToolOnly() {
        Map<String, Object> out =
                resolve(
                        List.of(
                                call("mail", "body", "ssn 123-45-6789"),
                                call("db", "q", "SELECT 1")),
                        withContent(
                                group("mail", failed("pii", "fix", "pii", "(see content)")),
                                "Tool: mail\nArguments: {\"body\":\"ssn [SSN]\"}\n---"),
                        group("db", passed()));

        assertThat(out.get("run")).isEqualTo(true);
        assertThat(argsOf(out, 0)).containsEntry("body", "ssn [SSN]");
        assertThat(argsOf(out, 1)).containsEntry("q", "SELECT 1");
    }

    @Test
    @SuppressWarnings("unchecked")
    void twoFixesApplyTheContentAfterTheLastGuardrailAndRecordTheArguments() {
        // The guardrails run as a pipeline: the second one fixed the output of the first.
        String afterBoth = "Tool: send\nArguments: {\"body\":\"ssn [SSN] you [CENSORED]\"}\n---";
        Map<String, Object> out =
                resolve(
                        List.of(call("send", "body", "ssn 123-45-6789 you idiot")),
                        withContent(
                                group(
                                        "send",
                                        failed("pii", "fix", "pii", "(see content)"),
                                        failed("polite", "fix", "rude", "(see content)")),
                                afterBoth));

        assertThat(out.get("run")).isEqualTo(true);
        assertThat(argsOf(out, 0)).containsEntry("body", "ssn [SSN] you [CENSORED]");
        assertThat((Map<String, Object>) out.get(JavaScriptBuilder.TOOL_CALL_OVERRIDES))
                .containsOnlyKeys("call_send");
    }

    @Test
    void fixBlocksWhenTheToolHasMoreThanOneCall() {
        String fixed =
                "Tool: transfer\nArguments: {\"to\":\"bob\"}\n---\n"
                        + "Tool: transfer\nArguments: {\"to\":\"alice\"}\n---";
        Map<String, Object> out =
                resolve(
                        List.of(call("transfer", "to", "alice"), call("transfer", "to", "bob")),
                        withContent(
                                group("transfer", failed("cleaner", "fix", "fixed", fixed)),
                                fixed));

        assertThat(out.get("run")).isEqualTo(false);
    }

    @Test
    void fixBlocksWhenItNamesAnotherTool() {
        Map<String, Object> out =
                resolve(
                        List.of(call("transfer", "to", "alice")),
                        withContent(
                                group(
                                        "transfer",
                                        failed("cleaner", "fix", "fixed", "(see content)")),
                                "Tool: delete_user\nArguments: {\"to\":\"alice\"}\n---"));

        assertThat(out.get("run")).isEqualTo(false);
    }

    @Test
    void fixBlocksWhenItHasNoUsableArguments() {
        for (String fixed :
                List.of(
                        "something else",
                        "Tool: db\nArguments: [1, 2]\n---",
                        "Tool: db\nArguments: {\n  \"q\": \"SELECT 1\"\n}\n---",
                        "Tool: db\nArguments: {\"q\":\"a\"}\nArguments: {\"q\":\"b\"}\n---")) {
            Map<String, Object> out =
                    resolve(
                            List.of(call("db", "q", "DROP TABLE x")),
                            withContent(
                                    group("db", failed("cleaner", "fix", "fixed", fixed)), fixed));

            assertThat(out.get("run")).as("fixed text: %s", fixed).isEqualTo(false);
        }
    }

    @Test
    void fixAndRetryBlockTheCalls() {
        Map<String, Object> out =
                resolve(
                        List.of(call("db", "q", "SELECT 1")),
                        withContent(
                                group(
                                        "db",
                                        failed("cleaner", "fix", "fixed", DB_CALL),
                                        failed("no_sql", "retry", "no SQL", null)),
                                DB_CALL));

        assertThat(out.get("run")).isEqualTo(false);
        assertThat(String.valueOf(out.get("blocked"))).contains("no_sql: no SQL");
    }

    @Test
    void humanApprovalRunsTheOriginalCalls() {
        Map<String, Object> out =
                resolve(
                        List.of(call("db", "q", "DROP TABLE x")),
                        group(
                                "db",
                                List.of(failed("review", "human", "needs review", null)),
                                List.of(Map.of("action", "approve", "result", "", "reason", ""))));

        assertThat(out.get("run")).isEqualTo(true);
        assertThat(argsOf(out, 0)).containsEntry("q", "DROP TABLE x");
    }

    @Test
    void humanEditRunsTheEditedCall() {
        Map<String, Object> out =
                resolve(
                        List.of(call("db", "q", "DROP TABLE x")),
                        withContent(
                                group(
                                        "db",
                                        List.of(failed("review", "human", "needs review", null)),
                                        List.of(
                                                Map.of(
                                                        "action", "edit", "result", DB_CALL,
                                                        "reason", ""))),
                                DB_CALL));

        assertThat(out.get("run")).isEqualTo(true);
        assertThat(argsOf(out, 0)).containsEntry("q", "SELECT 1");
    }

    @Test
    void humanReviewOfAnotherGuardrailDoesNotApproveThisOne() {
        // Only the second guardrail asked for a human; its review must not count for the first.
        Map<String, Object> out =
                resolve(
                        List.of(call("db", "q", "DROP TABLE x")),
                        group(
                                "db",
                                List.of(
                                        failed("no_sql", "retry", "no SQL", null),
                                        failed("review", "human", "needs review", null)),
                                List.of(
                                        "",
                                        Map.of("action", "approve", "result", "", "reason", ""))));

        assertThat(out.get("run")).isEqualTo(false);
    }

    @Test
    void unknownFailedVerdictBlocksTheCalls() {
        Map<String, Object> out =
                resolve(
                        List.of(call("db", "q", "SELECT 1")),
                        group("db", failed("odd", "something_new", "odd verdict", null)));

        assertThat(out.get("run")).isEqualTo(false);
    }

    // ── resolveToolCallsScript: blocked calls ──────────────────────────────────

    @Test
    void eachBlockedCallGetsAMessageThatSaysWhyWithoutTheArguments() {
        Map<String, Object> out =
                resolve(
                        List.of(
                                callWithRef("call_1", "db", "q", "DROP TABLE x"),
                                callWithRef("call_2", "db", "q", "DROP TABLE y"),
                                callWithRef("call_3", "mail", "to", "a@b.c")),
                        group("db", failed("no_sql", "retry", "no destructive SQL.", null)),
                        group("mail", passed()));

        Map<String, Object> blocked = blockedCallsOf(out);
        assertThat(blocked).containsOnlyKeys("call_1", "call_2");
        assertThat(String.valueOf(blocked.get("call_1")))
                .isEqualTo(
                        "[A guardrail blocked this call, so it did not run: no_sql: no"
                                + " destructive SQL. Call the tool again with arguments that"
                                + " comply, or answer without it.]");
        assertThat(String.valueOf(blocked)).doesNotContain("DROP TABLE");
        assertThat(namesOf(out)).containsExactly("mail");
    }

    @Test
    void callsThatRunGetNoBlockedMessage() {
        Map<String, Object> out =
                resolve(List.of(call("db", "q", "SELECT 1")), group("db", passed()));

        assertThat(blockedCallsOf(out)).isEmpty();
    }

    // ── formatToolResultsScript / applyToolResultsScript ───────────────────────

    /** A JOIN output with one entry for each {@code callRef, result} pair, as a fork in turn 1. */
    private static Map<String, Object> joinOutput(Object... refAndResult) {
        Map<String, Object> join = new HashMap<>();
        for (int i = 0; i < refAndResult.length; i += 2) {
            Map<String, Object> out = new HashMap<>();
            out.put("result", refAndResult[i + 1]);
            join.put(refAndResult[i] + "_" + (i / 2) + "__1", out);
        }
        return join;
    }

    private static Map<String, Object> callWithRef(String ref, String name) {
        Map<String, Object> call = call(name);
        call.put("taskReferenceName", ref);
        return call;
    }

    @SafeVarargs
    private static Map<String, Object> applyResults(
            Map<String, Object> join,
            List<Map<String, Object>> calls,
            Map<String, Object>... groups) {
        Map<String, Object> input = new HashMap<>();
        input.put("joinOutput", join);
        input.put("toolCalls", new ArrayList<>(calls));
        input.put("groups", new ArrayList<>(List.of(groups)));
        return eval(JavaScriptBuilder.applyToolResultsScript(), input);
    }

    @SuppressWarnings("unchecked")
    private static String resultOf(Map<String, Object> out, String key) {
        Map<String, Object> join = (Map<String, Object>) out.get("joinOutput");
        return String.valueOf(((Map<String, Object>) join.get(key)).get("result"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> overridesOf(Map<String, Object> out) {
        return (Map<String, Object>) out.get(JavaScriptBuilder.TOOL_RESULT_OVERRIDES);
    }

    @Test
    void formatGivesTheResultsOfTheNamedToolOnly() {
        Map<String, Object> input = new HashMap<>();
        input.put("joinOutput", joinOutput("c1", "ssn 123-45-6789", "c2", "inventory 42"));
        input.put(
                "toolCalls",
                new ArrayList<>(
                        List.of(callWithRef("c1", "customers"), callWithRef("c2", "stock"))));
        input.put("tool", "customers");

        Map<String, Object> out = eval(JavaScriptBuilder.formatToolResultsScript(), input);

        assertThat(out.get("formatted")).isEqualTo("ssn 123-45-6789");
        assertThat(((Number) out.get("count")).intValue()).isEqualTo(1);
    }

    @Test
    void formatGivesOneBlockForEachResultWhenTheToolRanTwice() {
        Map<String, Object> input = new HashMap<>();
        input.put("joinOutput", joinOutput("c1", "one", "c2", Map.of("n", 2)));
        input.put(
                "toolCalls",
                new ArrayList<>(List.of(callWithRef("c1", "lookup"), callWithRef("c2", "lookup"))));
        input.put("tool", "lookup");

        Map<String, Object> out = eval(JavaScriptBuilder.formatToolResultsScript(), input);

        assertThat((String) out.get("formatted"))
                .contains("Tool: lookup\nResult: one\n---")
                .contains("Tool: lookup\nResult: {\"n\":2}\n---");
    }

    @Test
    void resultFixReplacesTheResultOfItsToolOnlyAndKeepsStateUpdates() {
        Map<String, Object> join = joinOutput("c1", "ssn 123-45-6789", "c2", "inventory 42");
        @SuppressWarnings("unchecked")
        Map<String, Object> first = (Map<String, Object>) join.get("c1_0__1");
        first.put("_state_updates", Map.of("seen", true));

        Map<String, Object> out =
                applyResults(
                        join,
                        List.of(callWithRef("c1", "customers"), callWithRef("c2", "stock")),
                        withContent(
                                group("customers", failed("pii", "fix", "pii", "ssn [REDACTED]")),
                                "ssn [REDACTED]"));

        assertThat(resultOf(out, "c1_0__1")).isEqualTo("ssn [REDACTED]");
        assertThat(resultOf(out, "c2_1__1")).isEqualTo("inventory 42");
        assertThat(String.valueOf(((Map<?, ?>) out.get("joinOutput")).get("c1_0__1")))
                .contains("_state_updates");
        assertThat(overridesOf(out))
                .containsOnlyKeys("c1_0__1")
                .containsEntry("c1_0__1", "ssn [REDACTED]");
    }

    @Test
    void resultFixBlocksWhenTheToolHasMoreThanOneResult() {
        Map<String, Object> out =
                applyResults(
                        joinOutput("c1", "a 123-45-6789", "c2", "b"),
                        List.of(callWithRef("c1", "lookup"), callWithRef("c2", "lookup")),
                        withContent(
                                group("lookup", failed("pii", "fix", "pii", "a [SSN]")),
                                "a [SSN]"));

        assertThat(resultOf(out, "c1_0__1")).startsWith("[The result of lookup was blocked");
        assertThat(resultOf(out, "c2_1__1")).startsWith("[The result of lookup was blocked");
    }

    @Test
    void resultFixFollowedByAFailingGuardrailBlocksTheResult() {
        Map<String, Object> out =
                applyResults(
                        joinOutput("c1", "ssn 123-45-6789 you idiot"),
                        List.of(callWithRef("c1", "lookup")),
                        withContent(
                                group(
                                        "lookup",
                                        failed("pii", "fix", "pii", "ssn [SSN] you idiot"),
                                        failed("polite", "retry", "rude result", null)),
                                "ssn [SSN] you idiot"));

        assertThat(resultOf(out, "c1_0__1"))
                .isEqualTo(
                        "[The result of lookup was blocked by a guardrail: polite: rude result]");
    }

    @Test
    void humanApprovalKeepsTheResult() {
        Map<String, Object> out =
                applyResults(
                        joinOutput("c1", "fine data"),
                        List.of(callWithRef("c1", "lookup")),
                        group(
                                "lookup",
                                List.of(failed("review", "human", "check it", null)),
                                List.of(Map.of("action", "approve", "result", "", "reason", ""))));

        assertThat(resultOf(out, "c1_0__1")).isEqualTo("fine data");
        assertThat(overridesOf(out)).isEmpty();
    }

    @Test
    void resultGroupsOfToolsThatDidNotRunAreIgnored() {
        Map<String, Object> out =
                applyResults(
                        joinOutput("c2", "inventory 42"),
                        List.of(callWithRef("c2", "stock")),
                        group("customers", failed("pii", "retry", "pii", null)));

        assertThat(resultOf(out, "c2_0__1")).isEqualTo("inventory 42");
        assertThat(overridesOf(out)).isEmpty();
    }

    // ── Tools that a config owns: MCP and API tools (CCOR-13882) ──────────────

    /**
     * Discovery found {@code math_add} and {@code math_mul} on the server of the MCP tool config
     * {@code testkit_mcp}: the config owns them.
     */
    private static Map<String, Object> testkitOwners() {
        Map<String, Object> owners = new HashMap<>();
        owners.put("math_add", new ArrayList<>(List.of("testkit_mcp")));
        owners.put("math_mul", new ArrayList<>(List.of("testkit_mcp")));
        return owners;
    }

    @Test
    void formatGivesTheCallsOfTheToolsThatTheConfigOwns() {
        Map<String, Object> input = new HashMap<>();
        input.put(
                "tool_calls",
                new ArrayList<>(List.of(call("math_add", "a", "1"), call("lookup", "id", "7"))));
        input.put("tool", "testkit_mcp");
        input.put("toolOwners", testkitOwners());

        Map<String, Object> out = eval(JavaScriptBuilder.formatToolCallsScript(), input);

        assertThat(out.get("formatted")).isEqualTo("Tool: math_add\nArguments: {\"a\":\"1\"}\n---");
        assertThat(((Number) out.get("count")).intValue()).isEqualTo(1);
    }

    @Test
    void retryBlocksTheCallsOfTheToolsThatTheConfigOwnsAndNoOtherCall() {
        Map<String, Object> out =
                resolveWithOwners(
                        List.of(
                                call("math_add", "a", "40000"),
                                call("math_mul", "a", "3"),
                                call("lookup", "id", "7")),
                        testkitOwners(),
                        group("testkit_mcp", failed("no_big", "retry", "no big numbers", null)));

        assertThat(namesOf(out)).containsExactly("lookup");
        assertThat(blockedCallsOf(out)).containsOnlyKeys("call_math_add", "call_math_mul");
        assertThat(String.valueOf(blockedCallsOf(out).get("call_math_add")))
                .contains("no_big: no big numbers");
        assertThat(String.valueOf(out.get("blocked")))
                .contains("testkit_mcp (no_big: no big numbers)");
    }

    @Test
    void aConfigDoesNotOwnAToolOfAnotherConfig() {
        Map<String, Object> owners = new HashMap<>();
        owners.put("math_add", new ArrayList<>(List.of("other_mcp")));
        Map<String, Object> out =
                resolveWithOwners(
                        List.of(call("math_add", "a", "40000")),
                        owners,
                        group("testkit_mcp", failed("no_big", "retry", "no big numbers", null)));

        assertThat(out.get("run")).isEqualTo(true);
        assertThat(namesOf(out)).containsExactly("math_add");
        assertThat(blockedCallsOf(out)).isEmpty();
    }

    @Test
    void aCallThatTwoConfigsOwnIsBlockedByTheVerdictOfEither() {
        Map<String, Object> owners = new HashMap<>();
        owners.put("math_add", new ArrayList<>(List.of("testkit_mcp", "testkit_api")));
        Map<String, Object> out =
                resolveWithOwners(
                        List.of(call("math_add", "a", "40000")),
                        owners,
                        group("testkit_mcp", passed()),
                        group("testkit_api", failed("no_big", "retry", "no big numbers", null)));

        assertThat(out.get("run")).isEqualTo(false);
        assertThat(blockedCallsOf(out)).containsOnlyKeys("call_math_add");
    }

    @Test
    void fixOfACallOfAnOwnedToolRunsItWithTheFixedArguments() {
        Map<String, Object> out =
                resolveWithOwners(
                        List.of(call("math_add", "a", "40000")),
                        testkitOwners(),
                        withContent(
                                group("testkit_mcp", failed("cap", "fix", "capped", null)),
                                "Tool: math_add\nArguments: {\"a\":\"100\"}"));

        assertThat(out.get("run")).isEqualTo(true);
        assertThat(argsOf(out, 0)).containsEntry("a", "100");
    }

    @Test
    void fixThatNamesTheConfigInsteadOfTheCalledToolBlocksTheCall() {
        Map<String, Object> out =
                resolveWithOwners(
                        List.of(call("math_add", "a", "40000")),
                        testkitOwners(),
                        withContent(
                                group("testkit_mcp", failed("cap", "fix", "capped", null)),
                                "Tool: testkit_mcp\nArguments: {\"a\":\"100\"}"));

        assertThat(out.get("run")).isEqualTo(false);
        assertThat(blockedCallsOf(out)).containsOnlyKeys("call_math_add");
    }

    @Test
    void formatOfResultsOfOwnedToolsNamesTheToolsThatTheModelCalled() {
        Map<String, Object> input = new HashMap<>();
        input.put("joinOutput", joinOutput("c1", "40002", "c2", "12"));
        input.put(
                "toolCalls",
                new ArrayList<>(
                        List.of(callWithRef("c1", "math_add"), callWithRef("c2", "math_mul"))));
        input.put("tool", "testkit_mcp");
        input.put("toolOwners", testkitOwners());

        Map<String, Object> out = eval(JavaScriptBuilder.formatToolResultsScript(), input);

        assertThat(((Number) out.get("count")).intValue()).isEqualTo(2);
        assertThat(String.valueOf(out.get("formatted")))
                .contains("Tool: math_add\nResult: 40002")
                .contains("Tool: math_mul\nResult: 12")
                .doesNotContain("testkit_mcp");
    }

    @Test
    void blockedResultOfAnOwnedToolNamesTheToolThatTheModelCalled() {
        Map<String, Object> input = new HashMap<>();
        input.put("joinOutput", joinOutput("c1", "40002", "c2", "public"));
        input.put(
                "toolCalls",
                new ArrayList<>(
                        List.of(callWithRef("c1", "math_add"), callWithRef("c2", "lookup"))));
        input.put(
                "groups",
                new ArrayList<>(
                        List.of(
                                group(
                                        "testkit_mcp",
                                        failed("no_big", "retry", "no big sums", null)))));
        input.put("toolOwners", testkitOwners());

        Map<String, Object> out = eval(JavaScriptBuilder.applyToolResultsScript(), input);

        assertThat(resultOf(out, "c1_0__1"))
                .isEqualTo(
                        "[The result of math_add was blocked by a guardrail: no_big: no big sums]");
        assertThat(resultOf(out, "c2_1__1")).isEqualTo("public");
    }

    @Test
    void toolsNamedLikePropertiesOfAJavaScriptObjectAreOwnedLikeOtherTools() {
        // The discovery prepare step, in the production evaluator, as its INLINE task runs it.
        Map<String, Object> discovered = new HashMap<>();
        discovered.put(
                "discovered_0",
                new ArrayList<>(
                        List.of(Map.of("name", "constructor"), Map.of("name", "toString"))));
        Map<String, Object> prepared =
                eval(
                        JavaScriptBuilder.mcpPrepareScript(
                                "[]",
                                1,
                                "[{\"serverUrl\":\"http://mcp\",\"headers\":{},"
                                        + "\"owners\":[\"testkit_mcp\"]}]",
                                64),
                        discovered);
        @SuppressWarnings("unchecked")
        Map<String, Object> owners = (Map<String, Object>) prepared.get("toolOwners");

        assertThat(owners)
                .containsEntry("constructor", List.of("testkit_mcp"))
                .containsEntry("toString", List.of("testkit_mcp"));
        Map<String, Object> out =
                resolveWithOwners(
                        List.of(call("constructor", "a", "1"), call("toString", "a", "2")),
                        owners,
                        group("testkit_mcp", failed("no_calls", "retry", "no calls", null)));
        assertThat(blockedCallsOf(out)).containsOnlyKeys("call_constructor", "call_toString");
    }

    // ── Two configs that own one tool: one decision for each call and result ───

    /**
     * Discovery found {@code math_add} on one server that the tool configs {@code testkit_a} and
     * {@code testkit_b} both use: both configs own it.
     */
    private static Map<String, Object> sharedOwners() {
        Map<String, Object> owners = new HashMap<>();
        owners.put("math_add", new ArrayList<>(List.of("testkit_a", "testkit_b")));
        return owners;
    }

    @Test
    void resultBlockOfOneConfigWinsOverAFixOfAnotherConfigInEitherOrder() {
        String blocked = "[The result of math_add was blocked by a guardrail: no_big: no big sums]";
        for (boolean blockFirst : List.of(true, false)) {
            Map<String, Object> block =
                    group("testkit_a", failed("no_big", "retry", "no big sums", null));
            // The fix of testkit_b starts from the original result, so it still holds 40002.
            Map<String, Object> fix =
                    withContent(
                            group("testkit_b", failed("tag", "fix", "tagged", null)),
                            "40002 (checked)");

            Map<String, Object> out =
                    applyResultsWithOwners(
                            joinOutput("c1", "40002"),
                            List.of(callWithRef("c1", "math_add")),
                            sharedOwners(),
                            blockFirst ? block : fix,
                            blockFirst ? fix : block);

            assertThat(resultOf(out, "c1_0__1"))
                    .as("block first: %s", blockFirst)
                    .isEqualTo(blocked);
            assertThat(overridesOf(out))
                    .as("block first: %s", blockFirst)
                    .containsExactlyEntriesOf(Map.of("c1_0__1", blocked));
        }
    }

    @Test
    void resultFixesOfTwoConfigsThatDifferBlockTheResult() {
        // Each config fixed the original result: neither fix holds the change of the other.
        Map<String, Object> out =
                applyResultsWithOwners(
                        joinOutput("c1", "ssn 123-45-6789, notes: a long text"),
                        List.of(callWithRef("c1", "math_add")),
                        sharedOwners(),
                        withContent(
                                group("testkit_a", failed("pii", "fix", "has an SSN", null)),
                                "ssn [SSN], notes: a long text"),
                        withContent(
                                group("testkit_b", failed("short", "fix", "too long", null)),
                                "ssn 123-45-6789"));

        assertThat(resultOf(out, "c1_0__1"))
                .isEqualTo(
                        "[The result of math_add was blocked by a guardrail: pii: has an SSN;"
                                + " short: too long]");
    }

    @Test
    void equalResultFixesOfTwoConfigsApply() {
        Map<String, Object> out =
                applyResultsWithOwners(
                        joinOutput("c1", "ssn 123-45-6789"),
                        List.of(callWithRef("c1", "math_add")),
                        sharedOwners(),
                        withContent(
                                group("testkit_a", failed("pii", "fix", "has an SSN", null)),
                                "ssn [SSN]"),
                        withContent(
                                group("testkit_b", failed("pii", "fix", "has an SSN", null)),
                                "ssn [SSN]"));

        assertThat(resultOf(out, "c1_0__1")).isEqualTo("ssn [SSN]");
        assertThat(overridesOf(out)).containsExactlyEntriesOf(Map.of("c1_0__1", "ssn [SSN]"));
    }

    @Test
    void callBlockOfOneConfigWinsOverAFixOfAnotherConfigInEitherOrder() {
        for (boolean blockFirst : List.of(true, false)) {
            Map<String, Object> block =
                    group("testkit_a", failed("no_big", "retry", "no big numbers", null));
            Map<String, Object> fix =
                    withContent(
                            group("testkit_b", failed("small", "fix", "too big", null)),
                            "Tool: math_add\nArguments: {\"a\":\"400\"}");

            Map<String, Object> out =
                    resolveWithOwners(
                            List.of(call("math_add", "a", "40000")),
                            sharedOwners(),
                            blockFirst ? block : fix,
                            blockFirst ? fix : block);

            assertThat(out.get("run")).as("block first: %s", blockFirst).isEqualTo(false);
            assertThat(String.valueOf(blockedCallsOf(out).get("call_math_add")))
                    .as("block first: %s", blockFirst)
                    .contains("no_big: no big numbers")
                    .doesNotContain("too big");
            // The call did not run, so no fixed arguments are recorded for it.
            assertThat(callOverridesOf(out)).as("block first: %s", blockFirst).isEmpty();
        }
    }

    @Test
    void callFixesOfTwoConfigsThatDifferBlockTheCall() {
        // Each config fixed the original call: the call must not run with only one of the fixes.
        Map<String, Object> out =
                resolveWithOwners(
                        List.of(call("math_add", "a", "40000", "b", "2")),
                        sharedOwners(),
                        withContent(
                                group("testkit_a", failed("small_a", "fix", "a too big", null)),
                                "Tool: math_add\nArguments: {\"a\":\"400\",\"b\":\"2\"}"),
                        withContent(
                                group("testkit_b", failed("small_b", "fix", "b too big", null)),
                                "Tool: math_add\nArguments: {\"a\":\"40000\",\"b\":\"1\"}"));

        assertThat(out.get("run")).isEqualTo(false);
        assertThat(String.valueOf(blockedCallsOf(out).get("call_math_add")))
                .contains("small_a: a too big")
                .contains("small_b: b too big");
        assertThat(callOverridesOf(out)).isEmpty();
    }

    @Test
    void equalCallFixesOfTwoConfigsRunTheCallWithTheFix() {
        String fixed = "Tool: math_add\nArguments: {\"a\":\"400\",\"b\":\"2\"}";
        Map<String, Object> out =
                resolveWithOwners(
                        List.of(call("math_add", "a", "40000", "b", "2")),
                        sharedOwners(),
                        withContent(
                                group("testkit_a", failed("small", "fix", "too big", null)), fixed),
                        withContent(
                                group("testkit_b", failed("small", "fix", "too big", null)),
                                fixed));

        assertThat(out.get("run")).isEqualTo(true);
        assertThat(argsOf(out, 0)).containsEntry("a", "400").containsEntry("b", "2");
        assertThat(callOverridesOf(out)).containsOnlyKeys("call_math_add");
    }

    @Test
    void equalCallFixesOfTwoConfigsWithTheirKeysInAnotherOrderRunTheCallWithTheFix() {
        Map<String, Object> out =
                resolveWithOwners(
                        List.of(call("math_add", "a", "40000")),
                        sharedOwners(),
                        withContent(
                                group("testkit_a", failed("small", "fix", "too big", null)),
                                "Tool: math_add\nArguments: {\"a\":\"400\",\"o\":{\"x\":1,\"y\":[1,2]}}"),
                        withContent(
                                group("testkit_b", failed("small", "fix", "too big", null)),
                                "Tool: math_add\nArguments: {\"o\":{\"y\":[1,2],\"x\":1},\"a\":\"400\"}"));

        assertThat(out.get("run")).isEqualTo(true);
        assertThat(argsOf(out, 0)).containsEntry("a", "400").containsKey("o");
    }

    @Test
    void callFixOfOneConfigBlocksTheCallWhenAnotherConfigPassedItInEitherOrder() {
        // testkit_a checked the original call only; it never checked the fix of testkit_b.
        for (boolean passFirst : List.of(true, false)) {
            Map<String, Object> pass = group("testkit_a", passed());
            Map<String, Object> fix =
                    withContent(
                            group("testkit_b", failed("dest", "fix", "bad destination", null)),
                            "Tool: math_add\nArguments: {\"a\":\"400\"}");

            Map<String, Object> out =
                    resolveWithOwners(
                            List.of(call("math_add", "a", "40000")),
                            sharedOwners(),
                            passFirst ? pass : fix,
                            passFirst ? fix : pass);

            assertThat(out.get("run")).as("pass first: %s", passFirst).isEqualTo(false);
            assertThat(String.valueOf(blockedCallsOf(out).get("call_math_add")))
                    .as("pass first: %s", passFirst)
                    .contains("dest: bad destination");
            assertThat(callOverridesOf(out)).as("pass first: %s", passFirst).isEmpty();
        }
    }

    @Test
    void humanEditOfACallBlocksTheCallWhenAnotherConfigPassedIt() {
        String edited = "Tool: math_add\nArguments: {\"a\":\"400\"}";
        Map<String, Object> out =
                resolveWithOwners(
                        List.of(call("math_add", "a", "40000")),
                        sharedOwners(),
                        group("testkit_a", passed()),
                        withContent(
                                group(
                                        "testkit_b",
                                        List.of(failed("review", "human", "needs review", null)),
                                        List.of(
                                                Map.of(
                                                        "action", "edit", "result", edited,
                                                        "reason", ""))),
                                edited));

        assertThat(out.get("run")).isEqualTo(false);
        assertThat(String.valueOf(blockedCallsOf(out).get("call_math_add")))
                .contains("review: needs review");
    }

    @Test
    void resultFixOfOneConfigBlocksTheResultWhenAnotherConfigPassedItInEitherOrder() {
        String blocked = "[The result of math_add was blocked by a guardrail: pii: has an SSN]";
        for (boolean passFirst : List.of(true, false)) {
            Map<String, Object> pass = group("testkit_a", passed());
            Map<String, Object> fix =
                    withContent(
                            group("testkit_b", failed("pii", "fix", "has an SSN", null)),
                            "ssn [SSN]");

            Map<String, Object> out =
                    applyResultsWithOwners(
                            joinOutput("c1", "ssn 123-45-6789"),
                            List.of(callWithRef("c1", "math_add")),
                            sharedOwners(),
                            passFirst ? pass : fix,
                            passFirst ? fix : pass);

            assertThat(resultOf(out, "c1_0__1")).as("pass first: %s", passFirst).isEqualTo(blocked);
        }
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    @SafeVarargs
    private static Map<String, Object> applyResultsWithOwners(
            Map<String, Object> join,
            List<Map<String, Object>> calls,
            Map<String, Object> owners,
            Map<String, Object>... groups) {
        Map<String, Object> input = new HashMap<>();
        input.put("joinOutput", join);
        input.put("toolCalls", new ArrayList<>(calls));
        input.put("groups", new ArrayList<>(List.of(groups)));
        input.put("toolOwners", owners);
        return eval(JavaScriptBuilder.applyToolResultsScript(), input);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> callOverridesOf(Map<String, Object> out) {
        return (Map<String, Object>) out.get(JavaScriptBuilder.TOOL_CALL_OVERRIDES);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> eval(String script, Map<String, Object> input) {
        return (Map<String, Object>) ScriptEvaluator.eval(script, input);
    }

    @SafeVarargs
    private static Map<String, Object> resolve(
            List<Map<String, Object>> calls, Map<String, Object>... groups) {
        Map<String, Object> input = new HashMap<>();
        input.put("toolCalls", new ArrayList<>(calls));
        input.put("groups", new ArrayList<>(List.of(groups)));
        return eval(JavaScriptBuilder.resolveToolCallsScript(), input);
    }

    @SafeVarargs
    private static Map<String, Object> resolveWithOwners(
            List<Map<String, Object>> calls,
            Map<String, Object> owners,
            Map<String, Object>... groups) {
        Map<String, Object> input = new HashMap<>();
        input.put("toolCalls", new ArrayList<>(calls));
        input.put("groups", new ArrayList<>(List.of(groups)));
        input.put("toolOwners", owners);
        return eval(JavaScriptBuilder.resolveToolCallsScript(), input);
    }

    /** The group of a tool, with no human reviews. */
    @SafeVarargs
    private static Map<String, Object> group(String tool, Map<String, Object>... guards) {
        List<Object> humans = new ArrayList<>();
        for (int i = 0; i < guards.length; i++) {
            humans.add("");
        }
        return group(tool, List.of(guards), humans);
    }

    private static Map<String, Object> group(
            String tool, List<Map<String, Object>> guards, List<?> humans) {
        Map<String, Object> group = new HashMap<>();
        group.put("tool", tool);
        group.put("guards", new ArrayList<>(guards));
        group.put("humans", new ArrayList<>(humans));
        return group;
    }

    /**
     * The group after the pipeline: a fix or a human edit changed its content to {@code content}.
     */
    private static Map<String, Object> withContent(Map<String, Object> group, String content) {
        group.put("content", content);
        group.put("changed", true);
        return group;
    }

    /** A tool call as the LLM task returns it. {@code args} is key, value, key, value, ... */
    private static Map<String, Object> call(String name, String... args) {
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

    /** A tool call with its own reference, for a turn with more than one call to a tool. */
    private static Map<String, Object> callWithRef(String reference, String name, String... args) {
        Map<String, Object> call = call(name, args);
        call.put("taskReferenceName", reference);
        return call;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> blockedCallsOf(Map<String, Object> out) {
        return (Map<String, Object>) out.get(JavaScriptBuilder.BLOCKED_CALLS);
    }

    private static Map<String, Object> passed() {
        return new HashMap<>(Map.of("passed", true, "on_fail", "pass"));
    }

    private static Map<String, Object> failed(
            String name, String onFail, String message, Object fixedOutput) {
        Map<String, Object> g = new HashMap<>();
        g.put("passed", false);
        g.put("on_fail", onFail);
        g.put("message", message);
        g.put("fixed_output", fixedOutput);
        g.put("guardrail_name", name);
        return g;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> argsOf(Map<String, Object> out, int index) {
        List<Object> calls = (List<Object>) out.get("toolCalls");
        return (Map<String, Object>)
                ((Map<String, Object>) calls.get(index)).get("inputParameters");
    }

    @SuppressWarnings("unchecked")
    private static List<Object> namesOf(Map<String, Object> out) {
        List<Object> names = new ArrayList<>();
        for (Object call : (List<Object>) out.get("toolCalls")) {
            names.add(((Map<String, Object>) call).get("name"));
        }
        return names;
    }
}
