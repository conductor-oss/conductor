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

import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Location;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.TurnOutputs;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The steps after the human review of a tool guardrail read the answer of the reviewer by
 * reference, and store no copy of an edit (CCOR-13900). They find the review and the normalizer by
 * the ids of their tasks, which the engine resolves when it schedules each step. These tests check
 * what the steps read and what they store.
 */
class ToolGuardrailReviewTest {

    private static final String REVIEW = "agent_guardrail_human_tg_db";
    private static final String NORMALIZER = REVIEW + "_normalizer";
    private static final String PROCESS = REVIEW + "_process";
    private static final String EDITED = "Tool: db\nArguments: {\"q\":\"SELECT 1\"}\n---";

    private final WorkflowModel workflow = new WorkflowModel();

    @Test
    void editInTheFormIsReadInTheAnswer() {
        Location review =
                ran("review-1", REVIEW, Map.of("approved", false, "edited_output", EDITED));
        Location normalizer = new Location(NORMALIZER, "");
        TurnOutputs turn = ToolGuardrailReview.readTurn(workflow, review, normalizer);

        assertThat(ToolGuardrailReview.computeValidation(review, turn))
                .isEqualTo(Map.of("needs_normalize", false));
        Map<String, Object> action = ToolGuardrailReview.computeAction(review, normalizer, turn);

        assertThat(action)
                .isEqualTo(
                        Map.of(
                                "action",
                                "edit",
                                ToolGuardrailReview.EDIT,
                                Map.of("task", REVIEW, "path", "edited_output", "id", "review-1")));
        Location process = ran("process-1", PROCESS, Map.of("result", action));
        assertThat(ToolGuardrailReview.readReview(atResult(process), readerTurn(review, process)))
                .isEqualTo(Map.of("action", "edit", "result", EDITED));
    }

    @Test
    void editInFreeTextIsReadInTheOutputOfTheNormalizer() {
        Location review = ran("review-1", REVIEW, Map.of("result", "Use SELECT 1 instead"));
        Location normalizer =
                ran(
                        "normalizer-1",
                        NORMALIZER,
                        Map.of("result", Map.of("approved", false, "edited_output", EDITED)));
        TurnOutputs turn = ToolGuardrailReview.readTurn(workflow, review, normalizer);

        assertThat(ToolGuardrailReview.computeValidation(review, turn))
                .isEqualTo(Map.of("needs_normalize", true));
        assertThat(ToolGuardrailReview.computeAnswerTextForMappedTask(resolved(review), workflow))
                .isEqualTo("Use SELECT 1 instead");
        Map<String, Object> action = ToolGuardrailReview.computeAction(review, normalizer, turn);

        assertThat(action.get(ToolGuardrailReview.EDIT))
                .isEqualTo(
                        Map.of(
                                "task",
                                NORMALIZER,
                                "path",
                                "result.edited_output",
                                "id",
                                "normalizer-1"));
        assertThat(String.valueOf(action)).doesNotContain("SELECT 1");
        Location process = ran("process-1", PROCESS, Map.of("result", action));
        assertThat(ToolGuardrailReview.readReview(atResult(process), readerTurn(review, process)))
                .isEqualTo(Map.of("action", "edit", "result", EDITED));
    }

    @Test
    void approvalAndRejectionStoreTheActionAndTheReason() {
        Location approved =
                ran("approved-1", "approved", Map.of("approved", true, "edited_output", EDITED));
        Location rejected =
                ran(
                        "rejected-1",
                        "rejected",
                        Map.of("approved", false, "reason", "Not this table."));
        Location unclear = ran("unclear-1", "unclear", Map.of("result", "hmm"));
        Location unclearNormalizer =
                ran(
                        "unclear-normalizer-1",
                        "unclear_normalizer",
                        Map.of("result", Map.of("approved", false)));
        Location none = new Location("none", "");

        assertThat(
                        ToolGuardrailReview.computeAction(
                                approved,
                                none,
                                ToolGuardrailReview.readTurn(workflow, approved, none)))
                .isEqualTo(Map.of("action", "approve"));
        assertThat(
                        ToolGuardrailReview.computeAction(
                                rejected,
                                none,
                                ToolGuardrailReview.readTurn(workflow, rejected, none)))
                .isEqualTo(Map.of("action", "reject", "reason", "Not this table."));
        assertThat(
                        ToolGuardrailReview.computeAction(
                                unclear,
                                unclearNormalizer,
                                ToolGuardrailReview.readTurn(workflow, unclear, unclearNormalizer)))
                .isEqualTo(Map.of("action", "reject", "reason", "Rejected by human reviewer"));
    }

    /**
     * The steps read the review whose id the engine resolved for them: here the review of turn 2,
     * not the edit of turn 1.
     */
    @Test
    void stepsReadTheReviewThatTheEngineResolvedForThem() {
        ran("review-1", REVIEW + "__1", Map.of("approved", false, "edited_output", "TURN 1"));
        Location review = ran("review-2", REVIEW + "__2", Map.of("approved", true));
        TaskModel validate = buildStep(Map.of(ToolGuardrailReview.REVIEW, resolved(review)));
        TaskModel process =
                buildStep(
                        Map.of(
                                ToolGuardrailReview.REVIEW,
                                resolved(review),
                                ToolGuardrailReview.NORMALIZER,
                                Map.of("task", NORMALIZER, "path", "")));

        new ToolGuardrailReviewValidateTask().execute(workflow, validate, null);
        new ToolGuardrailReviewProcessTask().execute(workflow, process, null);

        assertThat(validate.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(validate.getOutputData())
                .isEqualTo(Map.of("result", Map.of("needs_normalize", false)));
        assertThat(process.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(process.getOutputData())
                .isEqualTo(Map.of("result", Map.of("action", "approve")));
    }

    /**
     * The engine resolves the id of the normalizer to the normalizer that ran last. When that one
     * ran before the review, it normalized the answer of an earlier review: the steps do not read
     * it.
     */
    @Test
    void normalizerThatRanBeforeTheReviewIsNotRead() {
        Location earlier =
                ran("normalizer-1", NORMALIZER, Map.of("result", Map.of("approved", true)));
        Location review = ran("review-2", REVIEW, Map.of("result", "No, do not run it"));

        TurnOutputs turn = ToolGuardrailReview.readTurn(workflow, review, earlier);

        assertThat(turn.outputOf(NORMALIZER, "normalizer-1")).isNull();
        assertThat(turn.outputOf(REVIEW, "review-2")).isNotNull();
    }

    // ── Builders ───────────────────────────────────────────────────────────────

    /** Adds a task that ran, after the tasks of the workflow; returns its location, with its id. */
    private Location ran(String id, String ref, Map<String, Object> output) {
        TaskModel task = new TaskModel();
        task.setTaskId(id);
        task.setReferenceTaskName(ref);
        task.setSeq(workflow.getTasks().size() + 1);
        task.setOutputData(new HashMap<>(output));
        workflow.getTasks().add(task);
        return new Location(ref, "", id);
    }

    /** {@code location} as a resolved task input holds it. */
    private static Map<String, Object> resolved(Location location) {
        return Map.of("task", location.task(), "path", location.path(), "id", location.id());
    }

    private static Location atResult(Location process) {
        return new Location(process.task(), "result", process.id());
    }

    /** The outputs that a decision of the turn reads, from the review on. */
    private TurnOutputs readerTurn(Location review, Location process) {
        return TurnOutputs.of(workflow, review, List.of(review, process));
    }

    private static TaskModel buildStep(Map<String, Object> input) {
        TaskModel task = new TaskModel();
        task.setInputData(new HashMap<>(input));
        return task;
    }
}
