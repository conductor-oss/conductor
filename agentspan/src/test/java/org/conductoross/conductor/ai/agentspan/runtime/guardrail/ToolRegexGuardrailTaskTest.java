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
import org.junit.jupiter.api.Test;

import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The regex guardrail task of a tool: it checks the content it reads from the turn, and its output
 * is the verdict only.
 */
class ToolRegexGuardrailTaskTest {

    private static final String LLM = "agent_llm";
    private static final String JOIN = "agent_join";
    private static final Location CALLS = new Location(LLM, "toolCalls");

    private final ToolRegexGuardrailTask regexTask = new ToolRegexGuardrailTask();
    private final WorkflowModel workflow = new WorkflowModel();

    @Test
    void callWithoutAMatchPassesAndTheOutputIsTheVerdictOnly() {
        addTask(LLM + "__1", 1, Map.of("toolCalls", List.of(dbCall("SELECT 1"))));
        TaskModel task = buildRegexTask(1, callPipeline(), 0);

        regexTask.execute(workflow, task, null);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(readVerdict(task)).containsEntry("passed", true);
        assertThat(task.getOutputData()).containsOnlyKeys("result");
        assertThat(String.valueOf(task.getOutputData())).doesNotContain("SELECT 1");
    }

    @Test
    void callThatMatchesFailsWithTheOnFailOfTheGuardrail() {
        addTask(
                LLM + "__1",
                1,
                Map.of(
                        "toolCalls",
                        List.of(dbCall("DROP TABLE users" + " and more".repeat(20) + " FARAWAY"))));
        TaskModel task = buildRegexTask(1, callPipeline(), 0);

        regexTask.execute(workflow, task, null);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(readVerdict(task))
                .containsEntry("passed", false)
                .containsEntry("on_fail", "retry")
                .containsEntry("message", "No drops.");
        // Of the content, the verdict stores only the excerpt that says where it matched (review
        // doc change 2): the match masked, and the text around it up to its context, no farther.
        assertThat(String.valueOf(task.getOutputData()))
                .contains("[match: 10 chars] users and more")
                .doesNotContain("DROP TABLE")
                .doesNotContain("FARAWAY");
    }

    /**
     * A regex guardrail that cannot find the calls it checks ends the run: it does not pass content
     * it never saw (CCOR-13900). Here no model output is there, so the engine resolves no id.
     */
    @Test
    void guardrailThatFindsNoCallsEndsTheRun() {
        TaskModel task = buildRegexTask(1, callPipeline(), 0);

        regexTask.execute(workflow, task, null);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.FAILED_WITH_TERMINAL_ERROR);
        assertThat(task.getReasonForIncompletion())
                .contains("db")
                .contains("found no calls")
                .contains(LLM + ".toolCalls");
    }

    @Test
    void retryBecomesRaiseOnceTheGuardrailUsedItsRetries() {
        addTask(LLM + "__1", 1, Map.of("toolCalls", List.of(dbCall("DROP TABLE users"))));
        TaskModel task = buildRegexTask(1, callPipeline(), 2);

        regexTask.execute(workflow, task, null);

        assertThat(readVerdict(task)).containsEntry("on_fail", "raise");
    }

    @Test
    void checksTheContentAsTheGuardrailsBeforeItLeftIt() {
        // g0 fixed the call: the match is gone, so the regex passes (rule T3).
        addTask(LLM + "__1", 1, Map.of("toolCalls", List.of(dbCall("DROP TABLE users"))));
        addTask(
                "g0__1",
                1,
                Map.of(
                        "result",
                        Map.of(
                                "passed",
                                false,
                                "on_fail",
                                "fix",
                                "fixed_output",
                                "Tool: db\nArguments: {\"q\":\"SELECT 1\"}\n---")));
        Pipeline afterFix = callPipeline().withCheck(new Check(new Location("g0", "result"), null));
        TaskModel task = buildRegexTask(1, afterFix, 0);

        regexTask.execute(workflow, task, null);

        assertThat(readVerdict(task)).containsEntry("passed", true);
    }

    @Test
    void checksTheResultOfItsTool() {
        addTask(LLM + "__1", 1, Map.of("toolCalls", List.of(dbCall("SELECT 1"))));
        addTask(JOIN + "__1", 1, Map.of("call_1_0", Map.of("result", "DROP TABLE users")));
        Pipeline results =
                new Pipeline(CheckPoint.RESULTS, "db", CALLS, new Location(JOIN, ""), List.of());
        TaskModel task = buildRegexTask(1, results, 0);

        regexTask.execute(workflow, task, null);

        assertThat(readVerdict(task)).containsEntry("passed", false);
    }

    @Test
    void patternThatIsNotARegexFailsTheTaskForGood() {
        addTask(LLM + "__1", 1, Map.of("toolCalls", List.of(dbCall("SELECT 1"))));
        TaskModel task = buildRegexTask(1, callPipeline(), 0);
        task.getInputData().put(ToolRegexGuardrailTask.PATTERNS, List.of("("));

        regexTask.execute(workflow, task, null);

        // As the INLINE task: a retry would fail the same way.
        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.FAILED_WITH_TERMINAL_ERROR);
        assertThat(task.getReasonForIncompletion()).isNotBlank();
    }

    // ── Builders ───────────────────────────────────────────────────────────────

    private static Pipeline callPipeline() {
        return new Pipeline(CheckPoint.CALLS, "db", CALLS, null, List.of());
    }

    /**
     * A regex task in turn {@code iteration} that blocks "DROP TABLE" and retries up to 2 times.
     */
    /** A regex task of turn {@code iteration}, with its input as the engine resolves it now. */
    private TaskModel buildRegexTask(int iteration, Pipeline pipeline, int retries) {
        Map<String, Object> input = new HashMap<>();
        input.put(ToolRegexGuardrailTask.PIPELINE, pipeline.toInput());
        input.put(ToolRegexGuardrailTask.PATTERNS, List.of("DROP TABLE"));
        input.put(ToolRegexGuardrailTask.MODE, "block");
        input.put(ToolRegexGuardrailTask.ON_FAIL, "retry");
        input.put(ToolRegexGuardrailTask.MESSAGE, "No drops.");
        input.put(ToolRegexGuardrailTask.MAX_RETRIES, 2);
        input.put(ToolRegexGuardrailTask.GUARDRAIL_NAME, "no_drops");
        input.put(ToolRegexGuardrailTask.ITERATION, retries);
        TaskModel task = new TaskModel();
        task.setReferenceTaskName("agent_db_tool_regex_guardrail_no_drops__" + iteration);
        task.setIteration(iteration);
        task.setInputData(ResolvedInputs.resolve(input, workflow));
        return task;
    }

    private void addTask(String ref, int iteration, Map<String, Object> output) {
        TaskModel task = new TaskModel();
        task.setReferenceTaskName(ref);
        task.setIteration(iteration);
        task.setOutputData(new HashMap<>(output));
        workflow.getTasks().add(task);
    }

    private static Map<String, Object> dbCall(String query) {
        return Map.of(
                "taskReferenceName", "call_1", "name", "db", "inputParameters", Map.of("q", query));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readVerdict(TaskModel task) {
        return (Map<String, Object>) task.getOutputData().get("result");
    }
}
