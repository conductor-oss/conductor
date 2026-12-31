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

import java.util.Map;

import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Location;
import org.conductoross.conductor.ai.agentspan.runtime.util.JavaScriptBuilder;
import org.springframework.stereotype.Component;

import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

/**
 * The process step of the human review of a tool guardrail (CCOR-13900). It reads the answer of the
 * reviewer and the output of the normalizer by reference, and runs {@link
 * JavaScriptBuilder#humanProcessScript()} on them in memory. It stores the action and the reason,
 * and for an edit, where the edited text is ({@link ToolGuardrailReview#EDIT}), not the text. See
 * {@link ToolGuardrailReview}.
 */
@Component(ToolGuardrailReviewProcessTask.TASK_TYPE)
public class ToolGuardrailReviewProcessTask extends InlineByReferenceTask {

    public static final String TASK_TYPE = "AGENT_TOOL_GUARDRAIL_REVIEW_PROCESS";

    public ToolGuardrailReviewProcessTask() {
        super(TASK_TYPE);
    }

    @Override
    protected Object computeResult(WorkflowModel workflow, TaskModel task) {
        Map<String, Object> input = task.getInputData();
        Location review = Location.fromInput(input.get(ToolGuardrailReview.REVIEW));
        Location normalizer = Location.fromInput(input.get(ToolGuardrailReview.NORMALIZER));
        return ToolGuardrailReview.computeAction(
                review, normalizer, ToolGuardrailReview.readTurn(workflow, review, normalizer));
    }
}
