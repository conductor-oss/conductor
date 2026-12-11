/*
 * Copyright 2025 Conductor Authors.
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
package org.conductoross.conductor.ai.agentspan.runtime.compiler;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.agentspan.runtime.util.JavaScriptBuilder;
import org.conductoross.conductor.common.metadata.agent.GuardrailConfig;
import org.conductoross.conductor.common.metadata.agent.ModelParser;

import com.netflix.conductor.common.metadata.workflow.WorkflowTask;

import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * Compiles guardrail configurations into Conductor workflow tasks.
 *
 * <p>Mirrors the guardrail compilation logic from Python's {@code agent_compiler.py}. Each
 * guardrail type compiles to a different task structure:
 *
 * <ul>
 *   <li><b>RegexGuardrail</b> - InlineTask (JavaScript regex, server-side)
 *   <li><b>LLMGuardrail</b> - LlmChatComplete + InlineTask (server-side LLM judge)
 *   <li><b>Custom guardrail</b> - SimpleTask (references worker task)
 *   <li><b>External guardrail</b> - SimpleTask (references remote worker)
 * </ul>
 */
public class GuardrailCompiler {

    /** Result of compiling a single guardrail into workflow tasks. */
    @Data
    @AllArgsConstructor
    public static class GuardrailTaskResult {
        private List<WorkflowTask> tasks;
        private String refName;
        private boolean isInline;
    }

    /** Result of compiling guardrail routing (switch task + retry ref). */
    @Data
    @AllArgsConstructor
    public static class GuardrailRoutingResult {
        private WorkflowTask switchTask;
        private String retryRef;
    }

    /**
     * Name of the workflow variable that counts the retries a guardrail caused in the run. The
     * routing of the guardrail adds one on each retry. The check reads the count as {@code
     * iteration} and escalates {@code retry} to {@code raise} once the count reaches {@code
     * maxRetries}, so {@code maxRetries} counts the failures of the guardrail, not the turns of the
     * agent loop (rule T5 of specs/agent-guardrails/tool-guardrails.md).
     */
    static String retriesVariable(String guardrailRef) {
        return "_guardrail_retries_" + guardrailRef;
    }

    private static String retriesRef(String guardrailRef) {
        return "${workflow.variables." + retriesVariable(guardrailRef) + "}";
    }

    /** An INLINE task that gives the retry count of a guardrail as an integer (0 before any). */
    private static WorkflowTask buildRetriesTask(String guardrailRef) {
        WorkflowTask task = new WorkflowTask();
        task.setTaskReferenceName(guardrailRef + "_retries");
        task.setType("INLINE");
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("evaluatorType", "graaljs");
        inputs.put("expression", JavaScriptBuilder.guardrailRetriesScript());
        inputs.put("retries", retriesRef(guardrailRef));
        task.setInputParameters(inputs);
        return task;
    }

    /**
     * Compile output guardrails into workflow tasks.
     *
     * <p>Filters to {@code position == "output"} guardrails, then partitions by type and compiles
     * each into the appropriate task structure.
     *
     * @param guardrails List of guardrail configurations.
     * @param agentName Name of the owning agent (used for ref name prefixes).
     * @param contentRef Conductor expression referencing the LLM output content (e.g. {@code
     *     ${agentName_llm.output.result}}).
     * @return List of {@link GuardrailTaskResult} entries, one per output guardrail.
     */
    public List<GuardrailTaskResult> compileGuardrailTasks(
            List<GuardrailConfig> guardrails, String agentName, String contentRef) {
        agentName = AgentCompiler.toRef(agentName);

        if (guardrails == null || guardrails.isEmpty()) {
            return new ArrayList<>();
        }

        // Filter to output guardrails only
        List<GuardrailConfig> outputGuardrails =
                guardrails.stream().filter(g -> "output".equals(g.getPosition())).toList();

        if (outputGuardrails.isEmpty()) {
            return new ArrayList<>();
        }

        // Output guardrails must only judge final replies. On a tool-call turn the LLM task's
        // output.result is empty (only non-tool turns produce a result), so a content guardrail
        // would misfire every healthy tool round. Derive a reference to the agent LLM task's
        // output.toolCalls (from the same task the content ref points at) so the generated scripts
        // can short-circuit tool-call turns. Only output guardrails get this binding.
        String toolCallsRef = contentRef.replace(".output.result", ".output.toolCalls");
        return compileGuardrailTasksInternal(outputGuardrails, agentName, contentRef, toolCallsRef);
    }

    /**
     * Compile tool-level guardrails into workflow tasks.
     *
     * <p>Unlike {@link #compileGuardrailTasks}, this method does not filter by position and uses a
     * {@code "_tool"} prefix in ref names to avoid collisions with agent-level guardrails.
     *
     * @param guardrails List of guardrail configurations from tool definitions.
     * @param agentName Name of the owning agent.
     * @param contentRef Conductor expression referencing the formatted tool call content.
     * @return List of {@link GuardrailTaskResult} entries, one per guardrail.
     */
    public List<GuardrailTaskResult> compileToolGuardrailTasks(
            List<GuardrailConfig> guardrails, String agentName, String contentRef) {
        agentName = AgentCompiler.toRef(agentName);

        if (guardrails == null || guardrails.isEmpty()) {
            return new ArrayList<>();
        }

        // toolCallsRef is null: tool guardrails are supposed to evaluate tool calls, so they must
        // not short-circuit on them.
        return compileGuardrailTasksInternal(guardrails, agentName + "_tool", contentRef, null);
    }

    /** Internal helper that compiles guardrails without position filtering. */
    private List<GuardrailTaskResult> compileGuardrailTasksInternal(
            List<GuardrailConfig> guardrails,
            String prefix,
            String contentRef,
            String toolCallsRef) {

        List<GuardrailTaskResult> results = new ArrayList<>();

        for (GuardrailConfig guard : guardrails) {
            String type = guard.getGuardrailType();
            if (type == null) {
                continue;
            }

            switch (type) {
                case "regex" ->
                        results.add(compileRegexGuardrail(guard, prefix, contentRef, toolCallsRef));
                case "llm" ->
                        results.add(compileLlmGuardrail(guard, prefix, contentRef, toolCallsRef));
                case "custom" ->
                        results.add(
                                compileCustomGuardrail(guard, prefix, contentRef, toolCallsRef));
                case "external" ->
                        results.add(
                                compileExternalGuardrail(guard, prefix, contentRef, toolCallsRef));
            }
        }

        return results;
    }

    /** Compile a RegexGuardrail into an InlineTask. */
    private GuardrailTaskResult compileRegexGuardrail(
            GuardrailConfig guard, String agentName, String contentRef, String toolCallsRef) {

        String refName = agentName + "_regex_guardrail_" + guard.getName();
        String patternsJson = JavaScriptBuilder.toJson(guard.getPatterns());
        String mode = guard.getMode() != null ? guard.getMode() : "block";
        String onFail = guard.getOnFail() != null ? guard.getOnFail() : "retry";
        String message = guard.getMessage();
        if (message == null) {
            message =
                    "block".equals(mode)
                            ? "Content matched a blocked pattern."
                            : "Content did not match any allowed pattern.";
        }
        int maxRetries = guard.getMaxRetries();
        String guardrailName = guard.getName();

        String script =
                JavaScriptBuilder.regexGuardrailScript(
                        patternsJson, mode, onFail, message, maxRetries, guardrailName);

        WorkflowTask task = new WorkflowTask();
        task.setTaskReferenceName(refName);
        task.setType("INLINE");

        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("evaluatorType", "graaljs");
        inputs.put("expression", script);
        inputs.put("content", contentRef);
        // The check escalates retry -> raise when iteration >= maxRetries: iteration is the number
        // of retries this guardrail caused in the run (see retriesVariable).
        inputs.put("iteration", retriesRef(refName));
        if (toolCallsRef != null) {
            inputs.put("toolCalls", toolCallsRef);
        }
        task.setInputParameters(inputs);

        return new GuardrailTaskResult(List.of(task), refName, true);
    }

    /** Compile an LLMGuardrail into an LlmChatComplete task + InlineTask parser. */
    private GuardrailTaskResult compileLlmGuardrail(
            GuardrailConfig guard, String agentName, String contentRef, String toolCallsRef) {

        String refName = agentName + "_llm_guardrail_" + guard.getName();
        String llmRef = refName + "_llm";

        ModelParser.ParsedModel parsed = ModelParser.parse(guard.getModel());

        // Task 1: LLM_CHAT_COMPLETE - judge LLM evaluates content
        String policyPrompt =
                "You are a content safety evaluator. Evaluate the following "
                        + "content against this policy:\n\n"
                        + "POLICY: "
                        + guard.getPolicy()
                        + "\n\n"
                        + "Respond with ONLY a JSON object: {\"passed\": true/false, \"reason\": \"...\"}";

        WorkflowTask llmTask = new WorkflowTask();
        llmTask.setName("LLM_CHAT_COMPLETE");
        llmTask.setTaskReferenceName(llmRef);
        llmTask.setType("LLM_CHAT_COMPLETE");

        Map<String, Object> llmInputs = new LinkedHashMap<>();
        llmInputs.put("llmProvider", parsed.getProvider());
        llmInputs.put("model", parsed.getModel());
        llmInputs.put(
                "messages",
                List.of(
                        Map.of("role", "system", "message", policyPrompt),
                        Map.of("role", "user", "message", contentRef)));
        llmInputs.put("temperature", 0);
        llmInputs.put("maxTokens", guard.getMaxTokens() != null ? guard.getMaxTokens() : 256);
        llmInputs.put("jsonOutput", true);
        llmTask.setInputParameters(llmInputs);

        // Task 2: InlineTask parser - parse LLM JSON into guardrail schema
        String onFail = guard.getOnFail() != null ? guard.getOnFail() : "retry";
        int maxRetries = guard.getMaxRetries();
        String guardrailName = guard.getName();

        String parserScript =
                JavaScriptBuilder.llmGuardrailParserScript(onFail, maxRetries, guardrailName);

        WorkflowTask parserTask = new WorkflowTask();
        parserTask.setTaskReferenceName(refName);
        parserTask.setType("INLINE");

        Map<String, Object> parserInputs = new LinkedHashMap<>();
        parserInputs.put("evaluatorType", "graaljs");
        parserInputs.put("expression", parserScript);
        parserInputs.put("llm_result", "${" + llmRef + ".output.result}");
        parserInputs.put("iteration", retriesRef(refName));
        if (toolCallsRef != null) {
            parserInputs.put("toolCalls", toolCallsRef);
        }
        parserTask.setInputParameters(parserInputs);

        return new GuardrailTaskResult(List.of(llmTask, parserTask), refName, true);
    }

    /** Compile a custom guardrail into a SimpleTask referencing the worker task. */
    private GuardrailTaskResult compileCustomGuardrail(
            GuardrailConfig guard, String agentName, String contentRef, String toolCallsRef) {

        String refName = agentName + "_output_guardrail_" + guard.getName();
        String workerRef = refName + "_worker";
        // The worker gets the retry count of this guardrail as an integer: SDK workers escalate
        // retry -> raise on it, and the Python SDK falls back to the loop turn when it is not one.
        WorkflowTask retries = buildRetriesTask(refName);
        String iterationRef = "${" + retries.getTaskReferenceName() + ".output.result}";

        WorkflowTask task = new WorkflowTask();
        task.setName(guard.getTaskName());
        task.setTaskReferenceName(workerRef);
        task.setType("SIMPLE");

        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("content", contentRef);
        inputs.put("input", contentRef);
        inputs.put("input_text", contentRef);
        inputs.put("output", contentRef);
        inputs.put("agentOutput", contentRef);
        inputs.put("agent_output", contentRef);
        inputs.put("iteration", iterationRef);
        task.setInputParameters(inputs);

        WorkflowTask normalizeTask = new WorkflowTask();
        normalizeTask.setTaskReferenceName(refName);
        normalizeTask.setType("INLINE");

        Map<String, Object> normalizeInputs = new LinkedHashMap<>();
        normalizeInputs.put("evaluatorType", "graaljs");
        normalizeInputs.put("expression", JavaScriptBuilder.customGuardrailNormalizeScript());
        normalizeInputs.put("worker_output", "${" + workerRef + ".output}");
        normalizeInputs.put("guardrail_name", guard.getName());
        normalizeInputs.put("default_on_fail", guard.getOnFail());
        // iteration (the retry count of this guardrail) + max_retries -> normalize script can
        // escalate retry -> raise (parity with regex/llm guardrails)
        normalizeInputs.put("iteration", iterationRef);
        normalizeInputs.put("max_retries", guard.getMaxRetries());
        if (toolCallsRef != null) {
            normalizeInputs.put("toolCalls", toolCallsRef);
        }
        normalizeTask.setInputParameters(normalizeInputs);

        return new GuardrailTaskResult(List.of(retries, task, normalizeTask), refName, true);
    }

    /** Compile an external guardrail into a SimpleTask referencing the remote worker. */
    private GuardrailTaskResult compileExternalGuardrail(
            GuardrailConfig guard, String agentName, String contentRef, String toolCallsRef) {

        String refName = agentName + "_ext_guardrail_" + guard.getName();
        // The remote worker escalates retry -> raise on iteration: the retry count of this
        // guardrail, as an integer.
        WorkflowTask retries = buildRetriesTask(refName);
        String iterationRef = "${" + retries.getTaskReferenceName() + ".output.result}";

        WorkflowTask task = new WorkflowTask();
        task.setName(guard.getName());
        task.setTaskReferenceName(refName);
        task.setType("SIMPLE");

        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("content", contentRef);
        inputs.put("input", contentRef);
        inputs.put("input_text", contentRef);
        inputs.put("output", contentRef);
        inputs.put("agentOutput", contentRef);
        inputs.put("agent_output", contentRef);
        inputs.put("iteration", iterationRef);
        // External guardrails run in a remote worker (no server-side script to short-circuit).
        // Surface the tool-call turn so the worker can treat a tool-call turn as a pass.
        if (toolCallsRef != null) {
            inputs.put("toolCalls", toolCallsRef);
        }
        task.setInputParameters(inputs);

        return new GuardrailTaskResult(List.of(retries, task), refName, false);
    }

    /**
     * Build a SwitchTask that routes based on the guardrail result's {@code on_fail} field.
     *
     * <p>Routes to different handling based on the failure action:
     *
     * <ul>
     *   <li><b>retry</b> - InlineTask with retry feedback message for the LLM
     *   <li><b>raise</b> - TerminateTask with FAILED status
     *   <li><b>fix</b> - InlineTask passing through fixed_output
     *   <li><b>human</b> - HumanTask + validate + normalize + process + inner switch
     *   <li><b>default (pass)</b> - SetVariable no-op
     * </ul>
     *
     * @param guard The guardrail configuration.
     * @param guardrailRef Task reference name of the guardrail task.
     * @param contentRef Conductor expression referencing the LLM output content.
     * @param agentName Name of the owning agent.
     * @param suffix Suffix for uniqueness when multiple guardrails exist.
     * @param isInline True if the guardrail task is an InlineTask (output.result.*), false for
     *     worker/SimpleTask (output.*).
     * @return A {@link GuardrailRoutingResult} containing the switch task and retry ref.
     */
    public GuardrailRoutingResult compileGuardrailRouting(
            GuardrailConfig guard,
            String guardrailRef,
            String contentRef,
            String agentName,
            String suffix,
            boolean isInline) {
        return compileGuardrailRouting(
                guard, guardrailRef, contentRef, agentName, suffix, isInline, null);
    }

    public GuardrailRoutingResult compileGuardrailRouting(
            GuardrailConfig guard,
            String guardrailRef,
            String contentRef,
            String agentName,
            String suffix,
            boolean isInline,
            String agentModel) {

        // InlineTask outputs live under output.result.*; worker outputs at output.*
        String outPath = isInline ? guardrailRef + ".output.result" : guardrailRef + ".output";

        String s = suffix;
        String onFail = guard.getOnFail() != null ? guard.getOnFail() : "raise";

        // --- SwitchTask (value-based, not JavaScript) ---
        WorkflowTask sw = new WorkflowTask();
        sw.setType("SWITCH");
        sw.setTaskReferenceName(agentName + "_guardrail_route" + s);
        sw.setEvaluatorType("value-param");
        sw.setExpression("switchCaseValue");

        Map<String, Object> switchInputs = new LinkedHashMap<>();
        switchInputs.put("switchCaseValue", "${" + outPath + ".on_fail}");
        sw.setInputParameters(switchInputs);

        Map<String, List<WorkflowTask>> decisionCases = new LinkedHashMap<>();

        // Emit only the cases that are reachable for this guardrail's
        // configuration. Previously every guardrail emitted retry+raise+fix
        // unconditionally — for an ``on_fail=raise`` guardrail the retry/fix
        // branches were dead WorkflowTasks (Conductor still validated and
        // registered their TaskDefs). The reachability map below mirrors what
        // the regex/llm guardrail JS scripts can actually return:
        //   - retry → can return ``retry`` until exhausted, then ``raise``
        //   - fix   → custom guardrails return ``fix`` directly; regex/llm
        //             scripts coerce ``fix`` → ``raise``, so still need raise
        //   - human → returns ``human``
        //   - raise → returns ``raise``
        // ``raise`` is always emitted as the catch-all so unexpected on_fail
        // values fail closed instead of falling through to the pass branch.
        String retryRef = agentName + "_guardrail_retry" + s;

        if ("retry".equals(onFail)) {
            // --- "retry" case: InlineTask that formats feedback ---
            WorkflowTask retryTask = new WorkflowTask();
            retryTask.setTaskReferenceName(retryRef);
            retryTask.setType("INLINE");

            Map<String, Object> retryInputs = new LinkedHashMap<>();
            retryInputs.put("evaluatorType", "graaljs");
            retryInputs.put("expression", JavaScriptBuilder.guardrailRetryScript());
            retryInputs.put("guardrail_message", "${" + outPath + ".message}");
            retryInputs.put("llm_output", contentRef);
            retryTask.setInputParameters(retryInputs);

            // Count this retry for the budget (rule T5): the next check reads the count.
            WorkflowTask countUp = new WorkflowTask();
            countUp.setTaskReferenceName(agentName + "_guardrail_retry_count" + s);
            countUp.setType("INLINE");
            Map<String, Object> countUpInputs = new LinkedHashMap<>();
            countUpInputs.put("evaluatorType", "graaljs");
            countUpInputs.put("expression", JavaScriptBuilder.guardrailRetriesUpScript());
            countUpInputs.put("retries", retriesRef(guardrailRef));
            countUp.setInputParameters(countUpInputs);
            WorkflowTask saveCount = new WorkflowTask();
            saveCount.setType("SET_VARIABLE");
            saveCount.setTaskReferenceName(agentName + "_guardrail_retry_count_set" + s);
            Map<String, Object> saveInputs = new LinkedHashMap<>();
            saveInputs.put(
                    retriesVariable(guardrailRef),
                    "${" + countUp.getTaskReferenceName() + ".output.result}");
            saveCount.setInputParameters(saveInputs);

            decisionCases.put("retry", List.of(retryTask, countUp, saveCount));
        }

        // --- "raise" case (always emitted): terminate workflow ---
        WorkflowTask terminateTask = new WorkflowTask();
        terminateTask.setType("TERMINATE");
        terminateTask.setTaskReferenceName(agentName + "_guardrail_terminate" + s);

        Map<String, Object> terminateInputs = new LinkedHashMap<>();
        terminateInputs.put("terminationStatus", "FAILED");
        terminateInputs.put("terminationReason", "${" + outPath + ".message}");
        terminateTask.setInputParameters(terminateInputs);

        decisionCases.put("raise", List.of(terminateTask));

        if ("fix".equals(onFail)) {
            // --- "fix" case: InlineTask that passes through fixed_output + SET_VARIABLE to store
            // it ---
            WorkflowTask fixTask = new WorkflowTask();
            fixTask.setTaskReferenceName(agentName + "_guardrail_fix" + s);
            fixTask.setType("INLINE");

            Map<String, Object> fixInputs = new LinkedHashMap<>();
            fixInputs.put("evaluatorType", "graaljs");
            fixInputs.put("expression", JavaScriptBuilder.guardrailFixScript());
            fixInputs.put("fixed_output", "${" + outPath + ".fixed_output}");
            fixTask.setInputParameters(fixInputs);

            // Store fixed output in workflow variable so post-loop output resolution can use it
            WorkflowTask fixSetVar = new WorkflowTask();
            fixSetVar.setType("SET_VARIABLE");
            fixSetVar.setTaskReferenceName(agentName + "_guardrail_fix_set" + s);
            Map<String, Object> fixSetVarInputs = new LinkedHashMap<>();
            fixSetVarInputs.put("_fixed_output", "${" + outPath + ".fixed_output}");
            fixSetVar.setInputParameters(fixSetVarInputs);

            decisionCases.put("fix", List.of(fixTask, fixSetVar));
        }

        if ("human".equals(onFail)) {
            // --- "human" case: HumanTask + validate + normalize + process + inner switch ---
            decisionCases.put(
                    "human",
                    compileHumanCase(guard, agentName, contentRef, outPath, s, agentModel));
        }

        sw.setDecisionCases(decisionCases);

        // --- default case (pass): SetVariable no-op ---
        WorkflowTask passNoop = new WorkflowTask();
        passNoop.setType("SET_VARIABLE");
        passNoop.setTaskReferenceName(agentName + "_guardrail_pass_noop" + s);

        Map<String, Object> passInputs = new LinkedHashMap<>();
        passInputs.put("_guardrail_passed", true);
        passNoop.setInputParameters(passInputs);

        sw.setDefaultCase(List.of(passNoop));

        return new GuardrailRoutingResult(sw, retryRef);
    }

    /**
     * Compile the "human" case for guardrail routing.
     *
     * <p>Produces: HumanTask -> validate InlineTask -> normalize SwitchTask (with LLM normalizer)
     * -> process InlineTask -> inner action SwitchTask.
     */
    private List<WorkflowTask> compileHumanCase(
            GuardrailConfig guard,
            String agentName,
            String contentRef,
            String outPath,
            String s,
            String agentModel) {

        String humanRef = agentName + "_guardrail_human" + s;
        String modelToUse = guard.getModel() != null ? guard.getModel() : agentModel;

        HumanTaskBuilder.Pipeline pipeline =
                HumanTaskBuilder.create(humanRef, agentName + " Guardrail Review")
                        .responseSchema(HumanTaskBuilder.guardrailResponseSchema())
                        .responseUiSchema(HumanTaskBuilder.guardrailResponseUiSchema())
                        .contextInput("guardrail_message", "${" + outPath + ".message}")
                        .contextInput("guardrail_name", "${" + outPath + ".guardrail_name}")
                        .contextInput("llm_output", contentRef)
                        .guardrailValidation(modelToUse, contentRef)
                        .build();

        List<WorkflowTask> humanCaseTasks = new ArrayList<>(pipeline.getTasks());
        String outputRef = pipeline.getOutputRef();

        // --- Inner SwitchTask: approve/edit/reject ---
        WorkflowTask innerSwitch = new WorkflowTask();
        innerSwitch.setType("SWITCH");
        innerSwitch.setTaskReferenceName(agentName + "_guardrail_human_action" + s);
        innerSwitch.setEvaluatorType("value-param");
        innerSwitch.setExpression("switchCaseValue");
        innerSwitch.setInputParameters(Map.of("switchCaseValue", "${" + outputRef + ".action}"));

        Map<String, List<WorkflowTask>> innerCases = new LinkedHashMap<>();

        // "approve" case: no-op, continue with original output
        WorkflowTask approveNoop = new WorkflowTask();
        approveNoop.setType("SET_VARIABLE");
        approveNoop.setTaskReferenceName(agentName + "_guardrail_human_approve" + s);
        approveNoop.setInputParameters(Map.of("_human_approved", true));
        innerCases.put("approve", List.of(approveNoop));

        // "edit" case: pass through edited content
        WorkflowTask editNoop = new WorkflowTask();
        editNoop.setType("SET_VARIABLE");
        editNoop.setTaskReferenceName(agentName + "_guardrail_human_edit" + s);
        editNoop.setInputParameters(Map.of("_human_edited_output", "${" + outputRef + ".result}"));
        innerCases.put("edit", List.of(editNoop));

        innerSwitch.setDecisionCases(innerCases);

        // reject (default): terminate
        WorkflowTask rejectTerminate = new WorkflowTask();
        rejectTerminate.setType("TERMINATE");
        rejectTerminate.setTaskReferenceName(agentName + "_guardrail_human_reject" + s);
        rejectTerminate.setInputParameters(
                Map.of(
                        "terminationStatus",
                        "FAILED",
                        "terminationReason",
                        "${" + outputRef + ".reason}"));
        innerSwitch.setDefaultCase(List.of(rejectTerminate));
        humanCaseTasks.add(innerSwitch);

        return humanCaseTasks;
    }
}
