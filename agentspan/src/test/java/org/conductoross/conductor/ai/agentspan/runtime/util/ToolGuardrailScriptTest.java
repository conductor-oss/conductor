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
                        group(
                                "proc",
                                failed(
                                        "cleaner",
                                        "fix",
                                        "fixed",
                                        "Tool: proc\nArguments: {\"data\":\"SAFE\"}\n---")));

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
                        group(
                                "mail",
                                failed(
                                        "pii",
                                        "fix",
                                        "pii",
                                        "Tool: mail\nArguments: {\"body\":\"ssn [SSN]\"}\n---")),
                        group("db", passed()));

        assertThat(out.get("run")).isEqualTo(true);
        assertThat(argsOf(out, 0)).containsEntry("body", "ssn [SSN]");
        assertThat(argsOf(out, 1)).containsEntry("q", "SELECT 1");
    }

    @Test
    void twoFixesBlockTheCallsBecauseTheyCanUndoEachOther() {
        String original = "Tool: send\nArguments: {\"body\":\"ssn 123-45-6789 you idiot\"}\n---";
        Map<String, Object> out =
                resolve(
                        List.of(call("send", "body", "ssn 123-45-6789 you idiot")),
                        group(
                                "send",
                                failed(
                                        "pii",
                                        "fix",
                                        "pii",
                                        original.replace("123-45-6789", "[SSN]")),
                                failed(
                                        "polite",
                                        "fix",
                                        "rude",
                                        original.replace("idiot", "[CENSORED]"))));

        assertThat(out.get("run")).isEqualTo(false);
        assertThat(String.valueOf(out.get("blocked"))).contains("pii").contains("polite");
    }

    @Test
    void fixBlocksWhenTheToolHasMoreThanOneCall() {
        String fixed =
                "Tool: transfer\nArguments: {\"to\":\"bob\"}\n---\n"
                        + "Tool: transfer\nArguments: {\"to\":\"alice\"}\n---";
        Map<String, Object> out =
                resolve(
                        List.of(call("transfer", "to", "alice"), call("transfer", "to", "bob")),
                        group("transfer", failed("cleaner", "fix", "fixed", fixed)));

        assertThat(out.get("run")).isEqualTo(false);
    }

    @Test
    void fixBlocksWhenItNamesAnotherTool() {
        Map<String, Object> out =
                resolve(
                        List.of(call("transfer", "to", "alice")),
                        group(
                                "transfer",
                                failed(
                                        "cleaner",
                                        "fix",
                                        "fixed",
                                        "Tool: delete_user\nArguments: {\"to\":\"alice\"}\n---")));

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
                            group("db", failed("cleaner", "fix", "fixed", fixed)));

            assertThat(out.get("run")).as("fixed text: %s", fixed).isEqualTo(false);
        }
    }

    @Test
    void fixAndRetryBlockTheCalls() {
        Map<String, Object> out =
                resolve(
                        List.of(call("db", "q", "SELECT 1")),
                        group(
                                "db",
                                failed("cleaner", "fix", "fixed", DB_CALL),
                                failed("no_sql", "retry", "no SQL", null)));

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
    void humanEditBlocksTheCalls() {
        Map<String, Object> out =
                resolve(
                        List.of(call("db", "q", "DROP TABLE x")),
                        group(
                                "db",
                                List.of(failed("review", "human", "needs review", null)),
                                List.of(
                                        Map.of(
                                                "action", "edit", "result", DB_CALL, "reason",
                                                ""))));

        assertThat(out.get("run")).isEqualTo(false);
        assertThat(String.valueOf(out.get("blocked"))).contains("review: needs review");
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

    // ── blockedToolCallsScript ─────────────────────────────────────────────────

    @Test
    void blockedMessageListsEachBlockedTool() {
        Map<String, Object> input = new HashMap<>();
        input.put(
                "blocked",
                new ArrayList<>(List.of("db (no_sql: no SQL.)", "mail (pii: personal data)")));

        Map<String, Object> out = eval(JavaScriptBuilder.blockedToolCallsScript(), input);

        assertThat(String.valueOf(out.get("result")))
                .startsWith("[A guardrail blocked your calls to these tools, so they did not run: ")
                .contains("db (no_sql: no SQL.); mail (pii: personal data).")
                .endsWith("or answer without them.]");
    }

    // ── helpers ────────────────────────────────────────────────────────────────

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
