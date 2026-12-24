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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.agentspan.runtime.util.JavaScriptBuilder;
import org.conductoross.conductor.ai.agentspan.runtime.workflowtool.AgentWorkflowEndCheckTask;
import org.conductoross.conductor.ai.agentspan.runtime.workflowtool.AgentWorkflowEndWaitTask;
import org.conductoross.conductor.ai.agentspan.runtime.workflowtool.WorkflowToolResolver;
import org.conductoross.conductor.common.metadata.agent.AgentConfig;

import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;

/**
 * The tasks that keep an agent with a workflow tool from ending while a workflow it started still
 * runs: an end-of-run check in the loop, with the same result shape and wiring as an output
 * guardrail, and a wait after the loop. An agent without a workflow tool gets none of them.
 */
final class WorkflowToolEndCompiler {

    /** The loop part: the check, its switch, and the reminder ref for the LLM participants. */
    record EndCheck(List<WorkflowTask> tasks, String checkRef, String reminderRef) {}

    private WorkflowToolEndCompiler() {}

    static boolean applies(AgentConfig config) {
        return config.getTools() != null
                && config.getTools().stream()
                        .anyMatch(
                                tool ->
                                        WorkflowToolResolver.WORKFLOW_TOOL_TYPE.equals(
                                                tool.getToolType()));
    }

    /**
     * Adds the end-of-run check to the loop, wired as an output guardrail with the reminder as a
     * retry message. False when the agent has no workflow tool.
     */
    static boolean addCheck(
            AgentConfig config,
            String llmRef,
            List<WorkflowTask> loopTasks,
            List<String[]> guardrailRefs,
            List<String> retryRefs) {
        if (!applies(config)) {
            return false;
        }
        EndCheck endCheck = buildCheck(config.getName(), llmRef);
        loopTasks.addAll(endCheck.tasks());
        guardrailRefs.add(new String[] {endCheck.checkRef(), "false"});
        retryRefs.add(endCheck.reminderRef());
        return true;
    }

    /**
     * The check reads the LLM turn's tool calls. On {@code retry} the switch runs an INLINE task
     * whose result is the reminder; the LLM reads it as a user message on its next turn.
     */
    static EndCheck buildCheck(String agentName, String llmRef) {
        String prefix = AgentCompiler.toRef(agentName);
        String checkRef = prefix + "_workflow_end_check";
        String reminderRef = prefix + "_workflow_reminder";

        WorkflowTask check = new WorkflowTask();
        check.setName(checkRef);
        check.setTaskReferenceName(checkRef);
        check.setType(AgentWorkflowEndCheckTask.TASK_TYPE);
        Map<String, Object> checkInputs = new LinkedHashMap<>();
        checkInputs.put(
                AgentWorkflowEndCheckTask.TOOL_CALLS_INPUT, "${" + llmRef + ".output.toolCalls}");
        check.setInputParameters(checkInputs);
        check.setTaskDefinition(inlineDef(checkRef));

        WorkflowTask reminder = new WorkflowTask();
        reminder.setType("INLINE");
        reminder.setTaskReferenceName(reminderRef);
        Map<String, Object> reminderInputs = new LinkedHashMap<>();
        reminderInputs.put("evaluatorType", "graaljs");
        reminderInputs.put("expression", JavaScriptBuilder.workflowReminderScript());
        reminderInputs.put("message", "${" + checkRef + ".output.message}");
        reminder.setInputParameters(reminderInputs);

        WorkflowTask pass = new WorkflowTask();
        pass.setType("SET_VARIABLE");
        pass.setTaskReferenceName(prefix + "_workflow_end_pass");
        pass.setInputParameters(Map.of("_workflow_end_passed", true));

        WorkflowTask route = new WorkflowTask();
        route.setType("SWITCH");
        route.setTaskReferenceName(prefix + "_workflow_end_route");
        route.setEvaluatorType("value-param");
        route.setExpression("switchCaseValue");
        route.setInputParameters(Map.of("switchCaseValue", "${" + checkRef + ".output.on_fail}"));
        route.setDecisionCases(Map.of(AgentWorkflowEndCheckTask.RETRY, List.of(reminder)));
        route.setDefaultCase(List.of(pass));

        return new EndCheck(List.of(check, route), checkRef, reminderRef);
    }

    /**
     * The wait after the loop. When the loop has a token check (the agent tree has a limit), the
     * wait reads it, so a loop that ended at the token or time limit terminates the started
     * workflows instead of waiting for them. Without a check there is nothing to read: a reference
     * to a task that is not in the workflow fails validation.
     */
    static WorkflowTask buildWait(String agentName, WorkflowTask loop) {
        String loopRef = loop.getTaskReferenceName();
        String checkRef = TerminationCompiler.tokenCheckRef(loopRef);
        boolean loopHasCheck =
                loop.getLoopOver().stream()
                        .anyMatch(task -> checkRef.equals(task.getTaskReferenceName()));
        String waitRef = waitRef(agentName);
        WorkflowTask wait = new WorkflowTask();
        wait.setName(waitRef);
        wait.setTaskReferenceName(waitRef);
        wait.setType(AgentWorkflowEndWaitTask.TASK_TYPE);
        Map<String, Object> inputs = new LinkedHashMap<>();
        if (loopHasCheck) {
            inputs.put(
                    AgentWorkflowEndWaitTask.LIMIT_STOP_INPUT, "${" + checkRef + ".output.stop}");
        }
        wait.setInputParameters(inputs);
        wait.setTaskDefinition(inlineDef(waitRef));
        return wait;
    }

    /** The agent output entry that lists each started workflow's result. */
    static String startedWorkflowsOutput(String agentName) {
        return "${"
                + waitRef(agentName)
                + ".output."
                + AgentWorkflowEndWaitTask.STARTED_WORKFLOWS_OUTPUT
                + "}";
    }

    private static String waitRef(String agentName) {
        return AgentCompiler.toRef(agentName) + "_workflow_end_wait";
    }

    /** Inline definition: the system tasks need no registered task definition. */
    private static TaskDef inlineDef(String name) {
        TaskDef def = new TaskDef();
        def.setName(name);
        def.setRetryCount(0);
        return def;
    }
}
