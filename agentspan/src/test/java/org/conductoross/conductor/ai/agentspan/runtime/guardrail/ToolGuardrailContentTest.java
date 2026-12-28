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
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Content;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Location;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Pipeline;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.TurnOutputs;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.core.exception.TerminateWorkflowException;
import com.netflix.conductor.core.utils.ParametersUtils;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.computeCheckedContent;
import static org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.computeContentBefore;

/**
 * The content that each tool guardrail checks, read from the outputs of the turn. The expected
 * texts are what the format and carry tasks of the compiled workflow give.
 */
class ToolGuardrailContentTest {

    private static final String LLM = "agent_llm";
    private static final String JOIN = "agent_join";
    private static final Location CALLS = new Location(LLM, "toolCalls");
    private static final Location RESULTS = new Location(JOIN, "");

    private static final String SELECT_1_CALL = "Tool: db\nArguments: {\"q\":\"SELECT 1\"}\n---";
    private static final String SELECT_2_CALL = "Tool: db\nArguments: {\"q\":\"SELECT 2\"}\n---";

    private final Map<String, Map<String, Object>> turn = new HashMap<>();

    private static final ParametersUtils PARAMETERS =
            new ParametersUtils(new ObjectMapperProvider().getObjectMapper());

    // ── The first guardrail ────────────────────────────────────────────────────

    @Test
    void firstCallGuardrailChecksTheCallsOfItsToolOnly() {
        turn.put(LLM, Map.of("toolCalls", List.of(dbCall("SELECT 1"), mailCall())));

        Content content = computeContentBefore(callPipeline("db"), 0, turn::get);

        assertThat(content).isEqualTo(new Content(SELECT_1_CALL, false));
    }

    @Test
    void firstResultGuardrailChecksTheResultOfItsToolOnly() {
        turn.put(LLM, Map.of("toolCalls", List.of(dbCall("SELECT 1"), mailCall())));
        turn.put(
                JOIN,
                Map.of(
                        "call_1_0",
                        Map.of("result", "row 1"),
                        "call_2_0",
                        Map.of("result", "sent")));

        Content content = computeContentBefore(resultPipeline("db"), 0, turn::get);

        assertThat(content).isEqualTo(new Content("row 1", false));
    }

    // ── The guardrails after it ────────────────────────────────────────────────

    @Test
    void guardrailAfterAPassingGuardrailChecksTheSameContent() {
        turn.put(LLM, Map.of("toolCalls", List.of(dbCall("SELECT 1"))));
        turn.put("g0", Map.of("result", passed()));

        Content content =
                computeContentBefore(callPipeline("db", check("g0"), check("g1")), 1, turn::get);

        assertThat(content).isEqualTo(new Content(SELECT_1_CALL, false));
    }

    @Test
    void guardrailAfterAFixChecksTheFixAndSoDoesTheEnd() {
        turn.put(LLM, Map.of("toolCalls", List.of(dbCall("SELECT 1"))));
        turn.put("g0", Map.of("result", fix(SELECT_2_CALL)));
        turn.put("g1", Map.of("result", passed()));
        Pipeline pipeline = callPipeline("db", check("g0"), check("g1"));

        assertThat(computeContentBefore(pipeline, 1, turn::get))
                .isEqualTo(new Content(SELECT_2_CALL, true));
        assertThat(computeContentBefore(pipeline, 2, turn::get))
                .isEqualTo(new Content(SELECT_2_CALL, true));
    }

    @Test
    void guardrailAfterAFixOfAResultChecksTheFixedResult() {
        turn.put(LLM, Map.of("toolCalls", List.of(dbCall("SELECT 1"))));
        turn.put(JOIN, Map.of("call_1_0", Map.of("result", "ssn 123-45-6789")));
        turn.put("g0", Map.of("result", fix("ssn [REDACTED]")));

        Content content =
                computeContentBefore(resultPipeline("db", check("g0"), check("g1")), 1, turn::get);

        assertThat(content).isEqualTo(new Content("ssn [REDACTED]", true));
    }

    @Test
    void guardrailAfterAHumanEditChecksTheEditedContent() {
        turn.put(LLM, Map.of("toolCalls", List.of(dbCall("SELECT 1"))));
        turn.put("g0", Map.of("result", Map.of("passed", false, "on_fail", "human")));
        turn.put("g0_review", Map.of("result", Map.of("action", "edit", "result", "edited")));
        Check reviewed =
                new Check(new Location("g0", "result"), new Location("g0_review", "result"));

        Content content =
                computeContentBefore(callPipeline("db", reviewed, check("g1")), 1, turn::get);

        assertThat(content).isEqualTo(new Content("edited", true));
    }

    @Test
    void verdictThatIsTheWholeOutputOfAWorkerIsRead() {
        // An external guardrail: its worker output is the verdict.
        turn.put(LLM, Map.of("toolCalls", List.of(dbCall("SELECT 1"))));
        turn.put("ext", fix(SELECT_2_CALL));
        Check external = new Check(new Location("ext", ""), null);

        Content content = computeContentBefore(callPipeline("db", external), 1, turn::get);

        assertThat(content).isEqualTo(new Content(SELECT_2_CALL, true));
    }

    @Test
    void guardrailThatDidNotRunChangesNothing() {
        turn.put(LLM, Map.of("toolCalls", List.of(dbCall("SELECT 1"))));

        Content content = computeContentBefore(callPipeline("db", check("g0")), 1, turn::get);

        assertThat(content).isEqualTo(new Content(SELECT_1_CALL, false));
    }

    @Test
    void indexOutsideThePipelineIsRejected() {
        Pipeline pipeline = callPipeline("db", check("g0"));

        assertThatThrownBy(() -> computeContentBefore(pipeline, 2, turn::get))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> computeContentBefore(pipeline, -1, turn::get))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ── Data that is not there: the guardrails fail closed (CCOR-13900) ────────

    /**
     * The block of a tool runs only in a turn that calls the tool. A guardrail that finds no call
     * of its tool read the wrong data, so it ends the run instead of passing content it never saw.
     */
    @Test
    void guardrailThatFindsNoCallOfItsToolEndsTheRun() {
        turn.put(LLM, Map.of("toolCalls", List.of(mailCall())));

        assertThatThrownBy(() -> computeCheckedContent(callPipeline("db"), turn::get))
                .isInstanceOf(TerminateWorkflowException.class)
                .hasMessageContaining("db")
                .hasMessageContaining("no calls of the tool");
    }

    @Test
    void guardrailThatFindsNoOutputOfTheModelEndsTheRun() {
        assertThatThrownBy(() -> computeCheckedContent(callPipeline("db"), turn::get))
                .isInstanceOf(TerminateWorkflowException.class)
                .hasMessageContaining(LLM + ".toolCalls");
    }

    @Test
    void resultGuardrailThatFindsNoJoinOutputEndsTheRun() {
        turn.put(LLM, Map.of("toolCalls", List.of(dbCall("SELECT 1"))));

        assertThatThrownBy(() -> computeCheckedContent(resultPipeline("db"), turn::get))
                .isInstanceOf(TerminateWorkflowException.class)
                .hasMessageContaining(JOIN);
    }

    /**
     * A call that failed without an output leaves no result in the JOIN (Join adds only outputs
     * that are not empty). The result guardrail then has nothing to check, and the run goes on.
     */
    @Test
    void resultGuardrailOfACallThatLeftNoResultChecksNothing() {
        turn.put(LLM, Map.of("toolCalls", List.of(dbCall("SELECT 1"))));
        turn.put(JOIN, Map.of());

        assertThat(computeCheckedContent(resultPipeline("db"), turn::get)).isEmpty();
    }

    /** T8: the decision reads every guarded tool, also one that this turn does not call. */
    @Test
    void decisionReadsAToolThatThisTurnDoesNotCall() {
        turn.put(LLM, Map.of("toolCalls", List.of(mailCall())));

        Map<String, Object> group =
                ToolGuardrailContent.readGroup(callPipeline("db", check("g0")), turn::get);

        assertThat(group).containsEntry("content", "").containsEntry("changed", false);
    }

    @Test
    void decisionThatFindsNoOutputOfTheModelEndsTheRun() {
        assertThatThrownBy(() -> ToolGuardrailContent.readGroup(callPipeline("db"), turn::get))
                .isInstanceOf(TerminateWorkflowException.class);
    }

    // ── The turn ───────────────────────────────────────────────────────────────

    /**
     * A reader finds the tasks of its turn by their ids, which the engine resolves when it
     * schedules the reader (CCOR-13900). g0 did not run in turn 2: the engine resolves its id to
     * the task of turn 1, which ran before the calls of turn 2, so the reader ignores it (T8).
     */
    @Test
    void readerReadsTheTasksOfItsOwnTurnByTheirIds() {
        WorkflowModel workflow = buildWorkflow();
        ran(workflow, "llm-1", LLM + "__1", 1, Map.of("toolCalls", List.of(dbCall("SELECT 1"))));
        ran(workflow, "g0-1", "g0__1", 1, Map.of("result", fix("FIXED IN TURN 1")));
        ran(workflow, "llm-2", LLM + "__2", 2, Map.of("toolCalls", List.of(dbCall("SELECT 2"))));
        Pipeline pipeline = resolve(callPipeline("db", check("g0")), workflow);

        Content content = computeContentBefore(pipeline, 1, TurnOutputs.of(workflow, pipeline));

        assertThat(pipeline.calls().id()).isEqualTo("llm-2");
        assertThat(pipeline.checks().get(0).verdict().id()).isEqualTo("g0-1");
        assertThat(content).isEqualTo(new Content(SELECT_2_CALL, false));
    }

    @Test
    void guardrailThatRanInTheTurnIsRead() {
        WorkflowModel workflow = buildWorkflow();
        ran(workflow, "llm-1", LLM + "__1", 1, Map.of("toolCalls", List.of(dbCall("SELECT 1"))));
        ran(workflow, "g0-1", "g0__1", 1, Map.of("result", fix(SELECT_2_CALL)));
        Pipeline pipeline = resolve(callPipeline("db", check("g0")), workflow);

        Content content = computeContentBefore(pipeline, 1, TurnOutputs.of(workflow, pipeline));

        assertThat(content).isEqualTo(new Content(SELECT_2_CALL, true));
    }

    /**
     * The readers find a task by its id only, so they do not depend on how the engine names the
     * tasks of a loop. Here no task name has the {@code __N} of a loop iteration.
     */
    @Test
    void readerDoesNotDependOnTheNamesOfTheTasksOfALoop() {
        WorkflowModel workflow = buildWorkflow();
        ran(workflow, "llm-7", "renamed llm", 7, Map.of("toolCalls", List.of(dbCall("SELECT 1"))));
        ran(workflow, "g0-7", "renamed g0", 7, Map.of("result", fix(SELECT_2_CALL)));
        Pipeline pipeline =
                new Pipeline(
                        CheckPoint.CALLS,
                        "db",
                        new Location(LLM, "toolCalls", "llm-7"),
                        null,
                        List.of(new Check(new Location("g0", "result", "g0-7"), null)));

        assertThat(computeCheckedContent(pipeline, TurnOutputs.of(workflow, pipeline)))
                .isEqualTo(SELECT_2_CALL);
    }

    /**
     * A loop that runs again (an outer loop around the agent loop) repeats the iterations, and so
     * the names, of its tasks. g0 ran in the first pass only: the reader of the second pass ignores
     * it, because it ran before the calls of the second pass. A lookup by name ({@code g0__1})
     * would read it.
     */
    @Test
    void readerIgnoresATaskOfAnEarlierPassWithTheSameName() {
        WorkflowModel workflow = buildWorkflow();
        ran(workflow, "llm-a", LLM + "__1", 1, Map.of("toolCalls", List.of(dbCall("SELECT 1"))));
        ran(workflow, "g0-a", "g0__1", 1, Map.of("result", fix("FIXED IN THE FIRST PASS")));
        ran(workflow, "llm-b", LLM + "__1", 1, Map.of("toolCalls", List.of(dbCall("SELECT 2"))));
        Pipeline pipeline = resolve(callPipeline("db", check("g0")), workflow);

        Content content = computeContentBefore(pipeline, 1, TurnOutputs.of(workflow, pipeline));

        assertThat(pipeline.calls().id()).isEqualTo("llm-b");
        assertThat(content).isEqualTo(new Content(SELECT_2_CALL, false));
    }

    /**
     * {@code keepLastN} on a loop deletes the tasks of its earlier iterations. The readers of the
     * current turn read only tasks of that turn, by id, so they still work.
     */
    @Test
    void readerOfTheTurnWorksWhenTheTasksOfEarlierTurnsAreDeleted() {
        WorkflowModel workflow = buildWorkflow();
        ran(workflow, "llm-1", LLM + "__1", 1, Map.of("toolCalls", List.of(dbCall("SELECT 1"))));
        ran(workflow, "g0-1", "g0__1", 1, Map.of("result", fix("FIXED IN TURN 1")));
        ran(workflow, "llm-2", LLM + "__2", 2, Map.of("toolCalls", List.of(dbCall("DROP"))));
        ran(workflow, "g0-2", "g0__2", 2, Map.of("result", fix(SELECT_2_CALL)));
        workflow.getTasks().removeIf(task -> task.getIteration() == 1);
        Pipeline pipeline = resolve(callPipeline("db", check("g0")), workflow);

        Content content = computeContentBefore(pipeline, 1, TurnOutputs.of(workflow, pipeline));

        assertThat(content).isEqualTo(new Content(SELECT_2_CALL, true));
    }

    @Test
    void taskOutsideALoopIsReadByItsId() {
        WorkflowModel workflow = buildWorkflow();
        ran(workflow, "llm", LLM, 0, Map.of("toolCalls", List.of(dbCall("SELECT 1"))));
        ran(workflow, "g0", "g0", 0, Map.of("result", fix(SELECT_2_CALL)));
        Pipeline pipeline = resolve(callPipeline("db", check("g0")), workflow);

        Content content = computeContentBefore(pipeline, 1, TurnOutputs.of(workflow, pipeline));

        assertThat(content).isEqualTo(new Content(SELECT_2_CALL, true));
    }

    // ── The task input ─────────────────────────────────────────────────────────

    @Test
    void outputExpressionGivesTheTaskAndThePath() {
        assertThat(Location.parseOutputExpression("${agent_llm.output.toolCalls}"))
                .isEqualTo(new Location("agent_llm", "toolCalls"));
        assertThat(Location.parseOutputExpression("${agent_resolve.output.result.toolCalls}"))
                .isEqualTo(new Location("agent_resolve", "result.toolCalls"));
        assertThat(Location.parseOutputExpression("${agent_join.output}"))
                .isEqualTo(new Location("agent_join", ""));
    }

    @Test
    void expressionThatIsNotATaskOutputIsRejected() {
        assertThatThrownBy(() -> Location.parseOutputExpression("${workflow.variables.x}"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Location.parseOutputExpression("agent_llm.output.toolCalls"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * A pipeline in a task input names each task with an expression for its id, and for nothing
     * else: an expression for the data of a task would make Conductor copy the data.
     */
    @Test
    void pipelineInATaskInputHasAnExpressionForTheIdOfEachTaskOnly() {
        Pipeline pipeline =
                resultPipeline(
                        "db",
                        check("g0"),
                        new Check(new Location("g1", ""), new Location("g1_review", "result")));

        Map<String, Object> input = pipeline.toInput();

        assertThat(String.valueOf(input))
                .contains(
                        "${agent_llm.taskId}",
                        "${agent_join.taskId}",
                        "${g0.taskId}",
                        "${g1.taskId}",
                        "${g1_review.taskId}")
                .doesNotContain(".output");
        assertThat(Pipeline.fromInput(input)).isEqualTo(pipeline.withIdExpressions());
    }

    // ── Builders ───────────────────────────────────────────────────────────────

    private static Pipeline callPipeline(String tool, Check... checks) {
        return new Pipeline(CheckPoint.CALLS, tool, CALLS, null, List.of(checks));
    }

    private static Pipeline resultPipeline(String tool, Check... checks) {
        return new Pipeline(CheckPoint.RESULTS, tool, CALLS, RESULTS, List.of(checks));
    }

    /** A guardrail whose verdict is the {@code result} of an INLINE task. */
    private static Check check(String verdictTask) {
        return new Check(new Location(verdictTask, "result"), null);
    }

    private static Map<String, Object> dbCall(String query) {
        return Map.of(
                "taskReferenceName", "call_1", "name", "db", "inputParameters", Map.of("q", query));
    }

    private static Map<String, Object> mailCall() {
        return Map.of(
                "taskReferenceName",
                "call_2",
                "name",
                "mail",
                "inputParameters",
                Map.of("to", "a@b.c"));
    }

    private static Map<String, Object> passed() {
        return Map.of("passed", true);
    }

    private static Map<String, Object> fix(String fixedOutput) {
        return Map.of("passed", false, "on_fail", "fix", "fixed_output", fixedOutput);
    }

    private static WorkflowModel buildWorkflow() {
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(new WorkflowDef());
        return workflow;
    }

    /** Adds a task that ran, after the tasks of {@code workflow}. */
    private static void ran(
            WorkflowModel workflow,
            String id,
            String ref,
            int iteration,
            Map<String, Object> output) {
        TaskModel task = task(ref, iteration, output);
        task.setTaskId(id);
        task.setSeq(workflow.getTasks().size() + 1);
        workflow.getTasks().add(task);
    }

    /** {@code pipeline} as a reader that the engine schedules now gets it: its ids resolved. */
    private static Pipeline resolve(Pipeline pipeline, WorkflowModel workflow) {
        Map<String, Object> input =
                PARAMETERS.getTaskInputV2(
                        new HashMap<>(Map.of("pipeline", pipeline.toInput())),
                        workflow,
                        "reader",
                        null);
        return Pipeline.fromInput(input.get("pipeline"));
    }

    private static TaskModel task(String ref, int iteration, Map<String, Object> output) {
        TaskModel task = new TaskModel();
        task.setReferenceTaskName(ref);
        task.setIteration(iteration);
        task.setOutputData(new HashMap<>(output));
        return task;
    }
}
