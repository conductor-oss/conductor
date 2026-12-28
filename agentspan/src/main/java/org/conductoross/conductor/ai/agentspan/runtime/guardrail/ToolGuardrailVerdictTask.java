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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Location;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.TurnOutputs;
import org.conductoross.conductor.ai.agentspan.runtime.util.JavaScriptBuilder;
import org.springframework.stereotype.Component;

import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

/**
 * The verdict of a custom guardrail of a tool (CCOR-13900). It normalizes the output of the
 * guardrail worker as the INLINE task of {@link JavaScriptBuilder#customGuardrailNormalizeScript()}
 * did, but it reads that output by reference, and its own output is the verdict without the fix.
 * The fix stays in the worker output, its one copy; the tasks that apply it read it there (see
 * {@link ToolGuardrailContent.Check#fix()}).
 */
@Component(ToolGuardrailVerdictTask.TASK_TYPE)
public class ToolGuardrailVerdictTask extends InlineByReferenceTask {

    public static final String TASK_TYPE = "AGENT_TOOL_GUARDRAIL_VERDICT";

    /** Input: where the output of the guardrail worker task is ({@link Location#toInput()}). */
    public static final String WORKER = "worker";

    /** Input: the name of the guardrail. */
    public static final String GUARDRAIL_NAME = "guardrail_name";

    /** Input: what happens when the worker gives no {@code on_fail}. */
    public static final String DEFAULT_ON_FAIL = "default_on_fail";

    /** Input: the number of retries that this guardrail caused in the run. */
    public static final String ITERATION = "iteration";

    /** Input: the retries after which a {@code retry} becomes a {@code raise}. */
    public static final String MAX_RETRIES = "max_retries";

    public ToolGuardrailVerdictTask() {
        super(TASK_TYPE);
    }

    @Override
    protected Object computeResult(WorkflowModel workflow, TaskModel task) {
        Map<String, Object> input = task.getInputData();
        Map<String, Object> scriptInput = new HashMap<>();
        Location worker = Location.fromInput(input.get(WORKER));
        scriptInput.put(
                "worker_output",
                ToolGuardrailContent.readValue(
                        worker, TurnOutputs.of(workflow, worker, List.of(worker))));
        scriptInput.put("guardrail_name", input.get(GUARDRAIL_NAME));
        scriptInput.put("default_on_fail", input.get(DEFAULT_ON_FAIL));
        scriptInput.put("iteration", input.get(ITERATION));
        scriptInput.put("max_retries", input.get(MAX_RETRIES));
        Map<?, ?> verdict =
                (Map<?, ?>)
                        ToolGuardrailContent.evaluate(ToolGuardrailContent.NORMALIZE, scriptInput);
        Map<String, Object> withoutFix = new LinkedHashMap<>();
        verdict.forEach((key, value) -> withoutFix.put(String.valueOf(key), value));
        withoutFix.remove("fixed_output");
        return withoutFix;
    }
}
