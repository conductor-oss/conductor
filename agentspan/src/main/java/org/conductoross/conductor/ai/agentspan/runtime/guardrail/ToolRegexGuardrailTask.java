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

import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Content;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Pipeline;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.TurnOutputs;
import org.conductoross.conductor.ai.agentspan.runtime.util.JavaScriptBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.netflix.conductor.core.exception.TerminateWorkflowException;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.core.execution.evaluators.GraalJSEvaluator;
import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

/**
 * A regex guardrail of a tool (CCOR-13900). It makes the check of the INLINE task that a regex
 * guardrail compiles to ({@link JavaScriptBuilder#regexGuardrailScript}), but it reads the content
 * it checks where the turn stored it (see {@link ToolGuardrailContent}), instead of getting a copy
 * of it as input. Its output is the verdict only, under {@code result} as the output of the INLINE
 * task, so the routing and the tasks after it read the verdict as before.
 */
@Component(ToolRegexGuardrailTask.TASK_TYPE)
public class ToolRegexGuardrailTask extends WorkflowSystemTask {

    public static final String TASK_TYPE = "AGENT_TOOL_REGEX_GUARDRAIL";

    /**
     * Input: where the content comes from, and the guardrails of the tool that check it before this
     * one (see {@link Pipeline#toInput()}).
     */
    public static final String PIPELINE = "pipeline";

    /** Input: the patterns of the guardrail. */
    public static final String PATTERNS = "patterns";

    /** Input: {@code block} or {@code allow}. */
    public static final String MODE = "mode";

    /** Input: what happens when the check fails. */
    public static final String ON_FAIL = "on_fail";

    /** Input: the message of a failed check. */
    public static final String MESSAGE = "message";

    /** Input: the retries after which a {@code retry} becomes a {@code raise}. */
    public static final String MAX_RETRIES = "max_retries";

    /** Input: the name of the guardrail. */
    public static final String GUARDRAIL_NAME = "guardrail_name";

    /** Input: the number of retries that this guardrail caused in the run. */
    public static final String ITERATION = "iteration";

    private static final Logger LOGGER = LoggerFactory.getLogger(ToolRegexGuardrailTask.class);

    private static final GraalJSEvaluator EVALUATOR = new GraalJSEvaluator();

    public ToolRegexGuardrailTask() {
        super(TASK_TYPE);
    }

    @Override
    public boolean execute(
            WorkflowModel workflow, TaskModel task, WorkflowExecutor workflowExecutor) {
        Map<String, Object> input = task.getInputData();
        try {
            Pipeline pipeline = Pipeline.fromInput(input.get(PIPELINE));
            Content content =
                    ToolGuardrailContent.computeContentBefore(
                            pipeline, pipeline.checks().size(), TurnOutputs.of(workflow, task));
            Map<String, Object> checkInput = new HashMap<>();
            checkInput.put("content", content.text());
            checkInput.put("iteration", input.get(ITERATION));
            task.addOutput("result", EVALUATOR.evaluate(buildScript(input), checkInput));
            task.setStatus(TaskModel.Status.COMPLETED);
        } catch (Exception e) {
            // As the INLINE task: a script that fails gives the same error on a retry.
            String errorMessage = e.getCause() != null ? e.getCause().getMessage() : e.getMessage();
            LOGGER.error(
                    "Regex guardrail task {} failed in workflow {}",
                    task.getTaskId(),
                    workflow.getWorkflowId(),
                    e);
            task.setStatus(
                    e instanceof TerminateWorkflowException
                            ? TaskModel.Status.FAILED_WITH_TERMINAL_ERROR
                            : TaskModel.Status.FAILED);
            task.setReasonForIncompletion(errorMessage);
            task.addOutput("error", errorMessage);
        }
        return true;
    }

    private static String buildScript(Map<String, Object> input) {
        return JavaScriptBuilder.regexGuardrailScript(
                JavaScriptBuilder.toJson(input.get(PATTERNS)),
                (String) input.get(MODE),
                (String) input.get(ON_FAIL),
                (String) input.get(MESSAGE),
                ((Number) input.get(MAX_RETRIES)).intValue(),
                (String) input.get(GUARDRAIL_NAME));
    }
}
