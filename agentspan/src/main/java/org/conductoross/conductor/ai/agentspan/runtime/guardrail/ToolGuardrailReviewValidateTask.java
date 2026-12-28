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

import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Location;
import org.conductoross.conductor.ai.agentspan.runtime.util.JavaScriptBuilder;
import org.springframework.stereotype.Component;

import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

/**
 * The validate step of the human review of a tool guardrail (CCOR-13900). It reads the answer of
 * the reviewer by reference, runs {@link JavaScriptBuilder#humanValidateScript()} on it in memory,
 * and stores only {@code needs_normalize}: whether the answer goes to the normalizer. See {@link
 * ToolGuardrailReview}.
 */
@Component(ToolGuardrailReviewValidateTask.TASK_TYPE)
public class ToolGuardrailReviewValidateTask extends InlineByReferenceTask {

    public static final String TASK_TYPE = "AGENT_TOOL_GUARDRAIL_REVIEW_VALIDATE";

    public ToolGuardrailReviewValidateTask() {
        super(TASK_TYPE);
    }

    @Override
    protected Object computeResult(WorkflowModel workflow, TaskModel task) {
        Location review = Location.fromInput(task.getInputData().get(ToolGuardrailReview.REVIEW));
        return ToolGuardrailReview.computeValidation(
                review, ToolGuardrailReview.readTurn(workflow, review, null));
    }
}
