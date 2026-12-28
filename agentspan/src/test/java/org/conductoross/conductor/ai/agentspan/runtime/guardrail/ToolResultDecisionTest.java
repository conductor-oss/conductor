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
package org.conductoross.conductor.ai.agentspan.runtime.guardrail;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Check;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.CheckPoint;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Location;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Pipeline;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolResultDecision.Input;
import org.conductoross.conductor.ai.agentspan.runtime.util.JavaScriptBuilder;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.core.exception.TerminateWorkflowException;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The results of a turn after the result guardrails, worked out from the data of the turn, and the
 * tasks that read them: the decision task and the state merge. The rules of the apply script are
 * tested with the script itself in {@code ToolGuardrailScriptTest}; these tests check what is read
 * and what is stored.
 */
class ToolResultDecisionTest {

    private static final Location CALLS = new Location("agent_llm", "toolCalls");
    private static final Location RESULTS = new Location("agent_join", "");

    private final WorkflowModel workflow = new WorkflowModel();

    @Test
    void passingGuardrailKeepsTheResult() {
        turnWithResult("row 1", Map.of("passed", true));

        Map<String, Object> applied = ToolResultDecision.apply(input(), this::outputOf);

        assertThat(applied.get("joinOutput"))
                .isEqualTo(Map.of("call_1_0", Map.of("result", "row 1")));
        assertThat((Map<?, ?>) applied.get(JavaScriptBuilder.TOOL_RESULT_OVERRIDES)).isEmpty();
    }

    /** A tool that ran this turn without a verdict of its result guardrail ends the run. */
    @Test
    void toolThatRanWithoutAVerdictEndsTheRun() {
        turnWithResult("row 1", Map.of("passed", true));
        workflow.getTasks().removeIf(task -> "g0".equals(task.getReferenceTaskName()));

        assertThatThrownBy(() -> ToolResultDecision.apply(input(), this::outputOf))
                .isInstanceOf(TerminateWorkflowException.class)
                .hasMessageContaining("db");
    }

    /** T8: a tool that did not run this turn has no verdict in this turn, and needs none. */
    @Test
    void toolThatDidNotRunNeedsNoVerdict() {
        addTask(
                "agent_llm",
                Map.of(
                        "toolCalls",
                        List.of(Map.of("taskReferenceName", "call_2", "name", "mail"))));
        addTask("agent_join", Map.of("call_2_0", Map.of("result", "sent")));

        Map<String, Object> applied = ToolResultDecision.apply(input(), this::outputOf);

        assertThat((Map<?, ?>) applied.get(JavaScriptBuilder.TOOL_RESULT_OVERRIDES)).isEmpty();
    }

    @Test
    void fixReplacesTheResult() {
        turnWithResult(
                "ssn 123-45-6789",
                Map.of("passed", false, "on_fail", "fix", "fixed_output", "ssn [REDACTED]"));

        Map<String, Object> applied = ToolResultDecision.apply(input(), this::outputOf);

        assertThat(applied.get("joinOutput"))
                .isEqualTo(Map.of("call_1_0", Map.of("result", "ssn [REDACTED]")));
        assertThat(applied.get(JavaScriptBuilder.TOOL_RESULT_OVERRIDES))
                .isEqualTo(Map.of("call_1_0", "ssn [REDACTED]"));
    }

    // ── The tasks ──────────────────────────────────────────────────────────────

    @Test
    void decisionTaskKeepsOnlyTheReplacedResults() {
        turnWithResult("row 1", Map.of("passed", true));
        TaskModel task = buildTask("agent_apply_tool_results", Map.of());

        new ToolResultDecisionTask().execute(workflow, task, null);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        Map<?, ?> result = (Map<?, ?>) task.getOutputData().get("result");
        assertThat(result.containsKey("joinOutput")).isFalse();
        assertThat(String.valueOf(task.getOutputData())).doesNotContain("row 1");
    }

    @Test
    void stateMergeReadsTheResultsAfterTheGuardrails() {
        turnWithResult(
                "ssn 123-45-6789",
                Map.of("passed", false, "on_fail", "fix", "fixed_output", "ssn [REDACTED]"));
        TaskModel task =
                buildTask(
                        "agent_merge_state",
                        Map.of(
                                ToolStateMergeTask.EXPRESSION,
                                JavaScriptBuilder.stateMergeScript(),
                                "currentState",
                                Map.of()));

        new ToolStateMergeTask().execute(workflow, task, null);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        String result = String.valueOf(task.getOutputData().get("result"));
        assertThat(result).contains("ssn [REDACTED]").doesNotContain("123-45-6789");
    }

    @Test
    void decisionTaskNamesAFixedResultAndItsTextIsWorkedOutAgain() {
        turnWithResult(
                "ssn 123-45-6789",
                Map.of("passed", false, "on_fail", "fix", "fixed_output", "ssn [REDACTED]"));
        TaskModel task = buildTask("agent_apply_tool_results", Map.of());

        new ToolResultDecisionTask().execute(workflow, task, null);

        Map<?, ?> result = (Map<?, ?>) task.getOutputData().get("result");
        assertThat(result.get(ToolResultDecisionTask.REPLACED_RESULTS))
                .isEqualTo(List.of("call_1_0"));
        assertThat(String.valueOf(task.getOutputData())).doesNotContain("REDACTED");
        assertThat(ToolResultDecisionTask.computeReplacedResults(workflow, task))
                .isEqualTo(Map.of("call_1_0", "ssn [REDACTED]"));
    }

    // ── The summary of the decision (CCOR-13900) ───────────────────────────────

    @Test
    void summaryKeepsAResultThatPassed() {
        turnWithResult("row 1", Map.of("passed", true));

        assertThat(apply().get(ToolGuardrailContent.DECISIONS))
                .isEqualTo(List.of(Map.of("ref", "call_1_0", "tool", "db", "outcome", "kept")));
    }

    @Test
    void summaryNamesTheGuardrailThatFixedAResult() {
        turnWithResult(
                "ssn 123-45-6789",
                Map.of("passed", false, "on_fail", "fix", "fixed_output", "ssn [REDACTED]"));

        Map<String, Object> applied = apply();

        assertThat(applied.get(ToolGuardrailContent.DECISIONS))
                .isEqualTo(
                        List.of(
                                Map.of(
                                        "ref",
                                        "call_1_0",
                                        "tool",
                                        "db",
                                        "outcome",
                                        "fixed",
                                        "by",
                                        List.of(Map.of("guardrail", "redact", "task", "g0")))));
        assertThat(String.valueOf(applied.get(ToolGuardrailContent.DECISIONS)))
                .doesNotContain("123-45-6789")
                .doesNotContain("REDACTED");
    }

    @Test
    void summaryNamesTheGuardrailThatBlockedAResult() {
        turnWithResult(
                "ssn 123-45-6789",
                Map.of(
                        "passed",
                        false,
                        "on_fail",
                        "retry",
                        "message",
                        "No SSN.",
                        "guardrail_name",
                        "redact"));

        assertThat(apply().get(ToolGuardrailContent.DECISIONS))
                .isEqualTo(
                        List.of(
                                Map.of(
                                        "ref",
                                        "call_1_0",
                                        "tool",
                                        "db",
                                        "outcome",
                                        "blocked",
                                        "by",
                                        List.of(Map.of("guardrail", "redact", "task", "g0")))));
    }

    /**
     * A call that ran but has no result in the JOIN output: it failed, or it returned nothing. The
     * summary shows it after the results (CCOR-13881 is to tell the two apart).
     */
    @Test
    void summaryShowsACallThatGaveNoResult() {
        addTask("agent_llm", Map.of("toolCalls", List.of(dbCall("call_1"), dbCall("call_2"))));
        addTask("agent_join", Map.of("call_1_0", Map.of("result", "row 1")));
        addTask("g0", Map.of("result", Map.of("passed", true)));

        assertThat(apply().get(ToolGuardrailContent.DECISIONS))
                .isEqualTo(
                        List.of(
                                Map.of("ref", "call_1_0", "tool", "db", "outcome", "kept"),
                                Map.of("ref", "call_2", "tool", "db", "outcome", "no_result")));
    }

    @Test
    void summaryShowsTheOnlyCallOfAToolThatGaveNoResult() {
        addTask("agent_llm", Map.of("toolCalls", List.of(dbCall("call_1"))));
        addTask("agent_join", Map.of());
        addTask("g0", Map.of("result", Map.of("passed", true)));

        assertThat(apply().get(ToolGuardrailContent.DECISIONS))
                .isEqualTo(List.of(Map.of("ref", "call_1", "tool", "db", "outcome", "no_result")));
    }

    @Test
    void decisionTaskStoresTheSummary() {
        turnWithResult("row 1", Map.of("passed", true));
        TaskModel task = buildTask("agent_apply_tool_results", Map.of());

        new ToolResultDecisionTask().execute(workflow, task, null);

        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) task.getOutputData().get("result");
        assertThat(result.get(ToolGuardrailContent.DECISIONS))
                .isEqualTo(List.of(Map.of("ref", "call_1_0", "tool", "db", "outcome", "kept")));
    }

    private Map<String, Object> apply() {
        return ToolResultDecision.apply(input(), this::outputOf);
    }

    // ── Builders ───────────────────────────────────────────────────────────────

    /** A turn whose model called db once, and whose result guardrail of db gave {@code verdict}. */
    private void turnWithResult(String result, Map<String, Object> verdict) {
        addTask(
                "agent_llm",
                Map.of(
                        "toolCalls",
                        List.of(
                                Map.of(
                                        "taskReferenceName",
                                        "call_1",
                                        "name",
                                        "db",
                                        "inputParameters",
                                        Map.of("q", "SELECT 1")))));
        addTask("agent_join", Map.of("call_1_0", Map.of("result", result)));
        addTask("g0", Map.of("result", verdict));
    }

    private static Map<String, Object> dbCall(String ref) {
        return Map.of("taskReferenceName", ref, "name", "db", "inputParameters", Map.of());
    }

    private static Input input() {
        return new Input(
                CALLS,
                RESULTS,
                List.of(
                        new Pipeline(
                                CheckPoint.RESULTS,
                                "db",
                                CALLS,
                                RESULTS,
                                List.of(
                                        new Check(
                                                new Location("g0", "result"),
                                                null,
                                                null,
                                                "redact")))));
    }

    private TaskModel buildTask(String ref, Map<String, Object> inputs) {
        Map<String, Object> input = new HashMap<>(inputs);
        input.put(ToolResultDecisionTask.DECISION, input().toInput());
        TaskModel task = new TaskModel();
        task.setReferenceTaskName(ref);
        task.setInputData(ResolvedInputs.resolve(input, workflow));
        return task;
    }

    private Map<String, Object> outputOf(String ref) {
        TaskModel task = workflow.getTaskByRefName(ref);
        return task == null ? null : task.getOutputData();
    }

    private void addTask(String ref, Map<String, Object> output) {
        TaskModel task = new TaskModel();
        task.setReferenceTaskName(ref);
        task.setOutputData(new HashMap<>(output));
        workflow.getTasks().add(task);
    }
}
