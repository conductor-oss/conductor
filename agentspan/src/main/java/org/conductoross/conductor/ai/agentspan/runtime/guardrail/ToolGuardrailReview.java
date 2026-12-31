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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Location;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.TurnOutputs;
import org.conductoross.conductor.ai.agentspan.runtime.util.JavaScriptBuilder;

import com.netflix.conductor.model.WorkflowModel;

import tools.jackson.databind.ObjectMapper;

/**
 * The answer of a reviewer to the human review of a tool guardrail, read by reference (CCOR-13900).
 *
 * <p>After the review, a validate step parses the answer, an LLM normalizer turns an answer in free
 * text into the fields of the form, and a process step works out the action: approve, edit or
 * reject. As INLINE tasks, the validate and process steps got the answer as input, and stored the
 * edited text again in their outputs. For a tool guardrail, {@link ToolGuardrailReviewValidateTask}
 * and {@link ToolGuardrailReviewProcessTask} read the answer and the output of the normalizer where
 * they are, and run the scripts of the INLINE tasks in memory: {@link
 * JavaScriptBuilder#humanValidateScript()} and {@link JavaScriptBuilder#humanProcessScript()}. They
 * store no text of the answer. The edited text stays in the answer, or in the output of the
 * normalizer: one copy in each form. The process step stores where it is ({@link #EDIT}), and
 * {@link #readReview} reads it there.
 */
public final class ToolGuardrailReview {

    /**
     * Input of the validate and process steps, and of the normalizer ({@link #ANSWER_SOURCE}): the
     * review, as a {@link Location} with the id of its task ({@link Location#toInput()}).
     */
    public static final String REVIEW = "review";

    /** Input of the process step: the normalizer, as a {@link Location} with its id. */
    public static final String NORMALIZER = "normalizer";

    /**
     * Input key of the normalizer: the review whose answer it normalizes, as a {@link Location}
     * with its id. The LLM task mapper adds the text of the answer as the user message.
     */
    public static final String ANSWER_SOURCE = "_guardrail_review_answer_source";

    /**
     * Output key under {@code result} of the process step, for the action {@code edit}: where the
     * edited text is, as a {@link Location} (a map of {@code task}, {@code path} and {@code id}).
     */
    public static final String EDIT = "edit";

    private static final String VALIDATE = JavaScriptBuilder.humanValidateScript();
    private static final String PROCESS = JavaScriptBuilder.humanProcessScript();
    private static final String NEEDS_NORMALIZE = "needs_normalize";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ToolGuardrailReview() {}

    /**
     * The outputs that the steps after a review read: the answer of {@code review} and the output
     * of {@code normalizer} (may be {@code null}), by the ids of their tasks. The normalizer counts
     * only when it ran after the review, so the steps never read its answer of an earlier turn.
     */
    static TurnOutputs readTurn(WorkflowModel workflow, Location review, Location normalizer) {
        List<Location> locations = new ArrayList<>();
        locations.add(review);
        if (normalizer != null) {
            locations.add(normalizer);
        }
        return TurnOutputs.of(workflow, review, locations);
    }

    /**
     * Whether the answer of {@code review} in the turn needs the normalizer: the output of the
     * validate step.
     */
    static Map<String, Object> computeValidation(Location review, TurnOutputs turn) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(
                NEEDS_NORMALIZE,
                needsNormalize(validate(ToolGuardrailContent.readValue(review, turn))));
        return result;
    }

    /**
     * The action of the reviewer: the output of the process step. The output of the INLINE process
     * step, with {@link #EDIT} in place of the edited text.
     */
    static Map<String, Object> computeAction(
            Location review, Location normalizer, TurnOutputs turn) {
        Map<String, Object> validated = validate(ToolGuardrailContent.readValue(review, turn));
        boolean normalized = needsNormalize(validated);
        Location editedText =
                normalized
                        ? new Location(normalizer.task(), "result.edited_output", normalizer.id())
                        : new Location(review.task(), "edited_output", review.id());
        Map<String, Object> input = new HashMap<>();
        input.put("validated", validated);
        input.put(
                "normalized",
                normalized
                        ? ToolGuardrailContent.readValue(
                                new Location(normalizer.task(), "result", normalizer.id()), turn)
                        : null);
        Map<?, ?> processed = (Map<?, ?>) ToolGuardrailContent.evaluate(PROCESS, input);

        Map<String, Object> action = new LinkedHashMap<>();
        action.put("action", processed.get("action"));
        if (processed.get("reason") != null) {
            action.put("reason", processed.get("reason"));
        }
        if ("edit".equals(processed.get("action"))) {
            action.put(EDIT, MAPPER.convertValue(editedText, Map.class));
        }
        return action;
    }

    /**
     * The text of the answer that the normalizer of a review gets: the {@code raw_text} that the
     * validate script makes of the answer. {@code answerSource} is the review in the resolved input
     * of the normalizer, with the id of its task.
     */
    public static String computeAnswerTextForMappedTask(
            Object answerSource, WorkflowModel workflow) {
        Location review = Location.fromInput(answerSource);
        Object answer = ToolGuardrailContent.readValue(review, readTurn(workflow, review, null));
        Object text = validate(answer).get("raw_text");
        return text == null ? "" : String.valueOf(text);
    }

    /**
     * The review of a guardrail as the decision and carry scripts read it: the output of the
     * process step at {@code review}, with the edited text under {@code result}, read where {@link
     * #EDIT} points. Without {@link #EDIT}, the value at {@code review} as it is.
     */
    static Object readReview(Location review, TurnOutputs turn) {
        Object stored = ToolGuardrailContent.readValue(review, turn);
        if (!(stored instanceof Map<?, ?> action) || !(action.get(EDIT) instanceof Map<?, ?> at)) {
            return stored;
        }
        Map<String, Object> withText = new HashMap<>();
        action.forEach(
                (key, value) -> {
                    if (!EDIT.equals(key)) {
                        withText.put(String.valueOf(key), value);
                    }
                });
        withText.put(
                "result",
                ToolGuardrailContent.readValue(MAPPER.convertValue(at, Location.class), turn));
        return withText;
    }

    /**
     * Where the reviewer's edit is: the location to which {@link #EDIT} points in the output of the
     * process step at {@code review}, or {@code null} when that output has no edit.
     */
    static Location readEdit(Location review, TurnOutputs turn) {
        Object stored = ToolGuardrailContent.readValue(review, turn);
        if (!(stored instanceof Map<?, ?> action) || !(action.get(EDIT) instanceof Map<?, ?> at)) {
            return null;
        }
        return MAPPER.convertValue(at, Location.class);
    }

    private static Map<String, Object> validate(Object answer) {
        Map<String, Object> input = new HashMap<>();
        input.put("human_output", answer);
        Map<String, Object> validated = new HashMap<>();
        ((Map<?, ?>) ToolGuardrailContent.evaluate(VALIDATE, input))
                .forEach((key, value) -> validated.put(String.valueOf(key), value));
        return validated;
    }

    private static boolean needsNormalize(Map<String, Object> validated) {
        return Boolean.TRUE.equals(validated.get(NEEDS_NORMALIZE));
    }
}
