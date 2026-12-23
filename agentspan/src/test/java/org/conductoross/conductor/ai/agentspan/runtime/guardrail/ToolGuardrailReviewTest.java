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
import java.util.Map;

import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Location;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.TurnOutputs;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The steps after the human review of a tool guardrail read the answer of the reviewer by
 * reference, and store no copy of an edit (CCOR-13900). These tests check what the steps read and
 * what they store.
 */
class ToolGuardrailReviewTest {

    private static final String REVIEW = "agent_guardrail_human_tg_db";
    private static final String NORMALIZER = REVIEW + "_normalizer";
    private static final String PROCESS = REVIEW + "_process";
    private static final String EDITED = "Tool: db\nArguments: {\"q\":\"SELECT 1\"}\n---";

    private final WorkflowModel workflow = new WorkflowModel();

    @Test
    void editInTheFormIsReadInTheAnswer() {
        addTask(REVIEW, 0, Map.of("approved", false, "edited_output", EDITED));
        TurnOutputs turn = TurnOutputs.of(workflow, 0);

        assertThat(ToolGuardrailReview.computeValidation(REVIEW, turn))
                .isEqualTo(Map.of("needs_normalize", false));
        Map<String, Object> action = ToolGuardrailReview.computeAction(REVIEW, NORMALIZER, turn);

        assertThat(action)
                .isEqualTo(
                        Map.of(
                                "action",
                                "edit",
                                ToolGuardrailReview.EDIT,
                                Map.of("task", REVIEW, "path", "edited_output")));
        addTask(PROCESS, 0, Map.of("result", action));
        assertThat(ToolGuardrailReview.readReview(new Location(PROCESS, "result"), turn))
                .isEqualTo(Map.of("action", "edit", "result", EDITED));
    }

    @Test
    void editInFreeTextIsReadInTheOutputOfTheNormalizer() {
        addTask(REVIEW, 0, Map.of("result", "Use SELECT 1 instead"));
        addTask(
                NORMALIZER,
                0,
                Map.of("result", Map.of("approved", false, "edited_output", EDITED)));
        TurnOutputs turn = TurnOutputs.of(workflow, 0);

        assertThat(ToolGuardrailReview.computeValidation(REVIEW, turn))
                .isEqualTo(Map.of("needs_normalize", true));
        assertThat(ToolGuardrailReview.computeAnswerTextForMappedTask(REVIEW, workflow, NORMALIZER))
                .isEqualTo("Use SELECT 1 instead");
        Map<String, Object> action = ToolGuardrailReview.computeAction(REVIEW, NORMALIZER, turn);

        assertThat(action.get(ToolGuardrailReview.EDIT))
                .isEqualTo(Map.of("task", NORMALIZER, "path", "result.edited_output"));
        assertThat(String.valueOf(action)).doesNotContain("SELECT 1");
        addTask(PROCESS, 0, Map.of("result", action));
        assertThat(ToolGuardrailReview.readReview(new Location(PROCESS, "result"), turn))
                .isEqualTo(Map.of("action", "edit", "result", EDITED));
    }

    @Test
    void approvalAndRejectionStoreTheActionAndTheReason() {
        addTask("approved", 0, Map.of("approved", true, "edited_output", EDITED));
        addTask("rejected", 0, Map.of("approved", false, "reason", "Not this table."));
        addTask("unclear", 0, Map.of("result", "hmm"));
        addTask("unclear_normalizer", 0, Map.of("result", Map.of("approved", false)));
        TurnOutputs turn = TurnOutputs.of(workflow, 0);

        assertThat(ToolGuardrailReview.computeAction("approved", "none", turn))
                .isEqualTo(Map.of("action", "approve"));
        assertThat(ToolGuardrailReview.computeAction("rejected", "none", turn))
                .isEqualTo(Map.of("action", "reject", "reason", "Not this table."));
        assertThat(ToolGuardrailReview.computeAction("unclear", "unclear_normalizer", turn))
                .isEqualTo(Map.of("action", "reject", "reason", "Rejected by human reviewer"));
    }

    @Test
    void stepsReadTheAnswerOfTheirOwnTurn() {
        addTask(REVIEW + "__1", 1, Map.of("approved", false, "edited_output", "TURN 1"));
        addTask(REVIEW + "__2", 2, Map.of("approved", true));
        TaskModel validate = buildStep(2, Map.of(ToolGuardrailReview.REVIEW, REVIEW));
        TaskModel process =
                buildStep(
                        2,
                        Map.of(
                                ToolGuardrailReview.REVIEW,
                                REVIEW,
                                ToolGuardrailReview.NORMALIZER,
                                NORMALIZER));

        new ToolGuardrailReviewValidateTask().execute(workflow, validate, null);
        new ToolGuardrailReviewProcessTask().execute(workflow, process, null);

        assertThat(validate.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(validate.getOutputData())
                .isEqualTo(Map.of("result", Map.of("needs_normalize", false)));
        assertThat(process.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        assertThat(process.getOutputData())
                .isEqualTo(Map.of("result", Map.of("action", "approve")));
    }

    private TaskModel buildStep(int iteration, Map<String, Object> input) {
        TaskModel task = new TaskModel();
        task.setIteration(iteration);
        task.setInputData(new HashMap<>(input));
        return task;
    }

    private void addTask(String ref, int iteration, Map<String, Object> output) {
        TaskModel task = new TaskModel();
        task.setReferenceTaskName(ref);
        task.setIteration(iteration);
        task.setOutputData(new HashMap<>(output));
        workflow.getTasks().add(task);
    }
}
