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

import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolCallDecision.Input;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Check;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.CheckPoint;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Location;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Pipeline;
import org.conductoross.conductor.ai.agentspan.runtime.util.JavaScriptBuilder;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.core.exception.TerminateWorkflowException;
import com.netflix.conductor.core.execution.mapper.HumanTaskMapper;
import com.netflix.conductor.core.execution.mapper.TaskMapperContext;
import com.netflix.conductor.core.utils.ParametersUtils;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The decision about the tool calls of a turn, worked out from the data of the turn, and the task
 * that records it. The rules of the decision are tested with the script itself in {@code
 * ToolGuardrailScriptTest}; these tests check what the decision reads and what the task stores.
 */
class ToolCallDecisionTest {

    private static final String LLM = "agent_llm";
    private static final Location CALLS = new Location(LLM, "toolCalls");

    private final WorkflowModel workflow = new WorkflowModel();

    @Test
    void passingGuardrailLetsTheCallsOfTheModelRun() {
        addTask(LLM, Map.of("toolCalls", List.of(dbCall("SELECT 1"), mailCall())));
        addTask("g0", Map.of("result", Map.of("passed", true)));

        Map<String, Object> decision = decide(dbPipeline("g0"));

        assertThat(decision).containsEntry("run", true);
        assertThat(decision.get("toolCalls")).isEqualTo(List.of(dbCall("SELECT 1"), mailCall()));
    }

    @Test
    void fixedCallRunsWithTheArgumentsOfTheFix() {
        addTask(LLM, Map.of("toolCalls", List.of(dbCall("DROP TABLE users"))));
        addTask(
                "g0",
                Map.of(
                        "result",
                        Map.of(
                                "passed",
                                false,
                                "on_fail",
                                "fix",
                                "fixed_output",
                                "Tool: db\nArguments: {\"q\":\"SELECT 1\"}\n---")));

        Map<String, Object> decision = decide(dbPipeline("g0"));

        assertThat(decision.get("toolCalls")).isEqualTo(List.of(dbCall("SELECT 1")));
        assertThat(decision.get(JavaScriptBuilder.TOOL_CALL_OVERRIDES))
                .isEqualTo(Map.of("call_1", Map.of("q", "SELECT 1")));
    }

    @Test
    void blockedCallDoesNotRunAndTheOtherToolStillDoes() {
        addTask(LLM, Map.of("toolCalls", List.of(dbCall("DROP TABLE users"), mailCall())));
        addTask(
                "g0",
                Map.of(
                        "result",
                        Map.of("passed", false, "on_fail", "retry", "message", "No drops.")));

        Map<String, Object> decision = decide(dbPipeline("g0"));

        assertThat(decision.get("toolCalls")).isEqualTo(List.of(mailCall()));
        Map<?, ?> blocked = (Map<?, ?>) decision.get(JavaScriptBuilder.BLOCKED_CALLS);
        assertThat(blocked.size()).isEqualTo(1);
        assertThat(blocked.containsKey("call_1")).isTrue();
    }

    // ── The task ───────────────────────────────────────────────────────────────

    /**
     * The block of a called tool runs all its guardrails, and only a TERMINATE skips the rest. So a
     * called tool without a verdict means that the lookup failed: the run ends, and the call does
     * not run unchecked (CCOR-13900).
     */
    @Test
    void calledToolWithoutAVerdictEndsTheRun() {
        addTask(LLM, Map.of("toolCalls", List.of(dbCall("DROP TABLE users"))));

        assertThatThrownBy(() -> decide(dbPipeline("g0")))
                .isInstanceOf(TerminateWorkflowException.class)
                .hasMessageContaining("db")
                .hasMessageContaining("g0.result");
    }

    /** T8: a tool that this turn does not call has no verdict in this turn, and needs none. */
    @Test
    void toolThatThisTurnDoesNotCallNeedsNoVerdict() {
        addTask(LLM, Map.of("toolCalls", List.of(mailCall())));

        Map<String, Object> decision = decide(dbPipeline("g0"));

        assertThat(decision).containsEntry("run", true);
        assertThat(decision.get("toolCalls")).isEqualTo(List.of(mailCall()));
    }

    @Test
    void taskNamesTheCallsThatRunWithoutTheirArguments() {
        addTask(LLM, Map.of("toolCalls", List.of(dbCall("SELECT 1"), mailCall())));
        addTask("g0", Map.of("result", Map.of("passed", true)));
        TaskModel task = buildDecisionTask();

        new ToolCallDecisionTask().execute(workflow, task, null);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        Map<String, Object> result = readResult(task);
        assertThat(result).containsEntry("run", true).doesNotContainKey("toolCalls");
        assertThat(result.get(ToolCallDecisionTask.CALLS))
                .isEqualTo(
                        List.of(
                                Map.of("taskReferenceName", "call_1", "name", "db"),
                                Map.of("taskReferenceName", "call_2", "name", "mail")));
        assertThat(String.valueOf(task.getOutputData())).doesNotContain("SELECT 1");
    }

    @Test
    void approvalShowsTheCallsThatRunWithTheirFixedArguments() {
        addTask(LLM, Map.of("toolCalls", List.of(dbCall("DROP TABLE users"), mailCall())));
        addTask(
                "g0",
                Map.of(
                        "result",
                        Map.of(
                                "passed",
                                false,
                                "on_fail",
                                "fix",
                                "fixed_output",
                                "Tool: db\nArguments: {\"q\":\"SELECT 1\"}\n---")));
        workflow.setWorkflowDefinition(new WorkflowDef());
        Map<String, Object> inputs = new HashMap<>();
        inputs.put(
                ToolCallApprovalTaskMapper.DECISION,
                new Input(CALLS, List.of(dbPipeline("g0"))).toInput());
        WorkflowTask approval = new WorkflowTask();
        approval.setName("agent_approval_human");
        approval.setTaskReferenceName("agent_approval_human");
        approval.setType(ToolCallApprovalTaskMapper.TASK_TYPE);
        approval.setInputParameters(inputs);

        ParametersUtils parametersUtils =
                new ParametersUtils(new ObjectMapperProvider().getObjectMapper());
        TaskMapperContext context =
                TaskMapperContext.newBuilder()
                        .withWorkflowModel(workflow)
                        .withWorkflowTask(approval)
                        .withTaskInput(new HashMap<>())
                        .withTaskId("task-1")
                        .build();
        TaskModel task =
                new ToolCallApprovalTaskMapper(parametersUtils).getMappedTasks(context).get(0);

        assertThat(task.getTaskType()).isEqualTo("HUMAN");
        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.IN_PROGRESS);
        assertThat(task.getInputData())
                .containsEntry(
                        ToolCallApprovalTaskMapper.TOOL_CALLS,
                        List.of(dbCall("SELECT 1"), mailCall()))
                .doesNotContainKey(ToolCallApprovalTaskMapper.DECISION);
        // Everything but the input is as HumanTaskMapper maps the task: the mapper delegates to it.
        assertThat(task)
                .usingRecursiveComparison()
                .ignoringFields("inputData", "inputPayload", "scheduledTime", "startTime")
                .isEqualTo(new HumanTaskMapper(parametersUtils).getMappedTasks(context).get(0));
    }

    @Test
    void taskNamesAFixedCallAndTheArgumentsAreWorkedOutAgain() {
        addTask(LLM, Map.of("toolCalls", List.of(dbCall("DROP TABLE users"))));
        addTask(
                "g0",
                Map.of(
                        "result",
                        Map.of(
                                "passed",
                                false,
                                "on_fail",
                                "fix",
                                "fixed_output",
                                "Tool: db\nArguments: {\"q\":\"SELECT 1\"}\n---")));
        TaskModel task = buildDecisionTask();

        new ToolCallDecisionTask().execute(workflow, task, null);

        Map<String, Object> result = readResult(task);
        assertThat(result.get(ToolCallDecisionTask.FIXED_CALLS)).isEqualTo(List.of("call_1"));
        assertThat(result).doesNotContainKey(JavaScriptBuilder.TOOL_CALL_OVERRIDES);
        assertThat(String.valueOf(task.getOutputData())).doesNotContain("SELECT 1");
        assertThat(ToolCallDecisionTask.computeFixedCalls(workflow, task))
                .isEqualTo(Map.of("call_1", Map.of("q", "SELECT 1")));
    }

    // ── Builders ───────────────────────────────────────────────────────────────

    private Map<String, Object> decide(Pipeline pipeline) {
        return ToolCallDecision.decide(new Input(CALLS, List.of(pipeline)), workflowOutputs());
    }

    private ToolGuardrailContent.TurnOutputs workflowOutputs() {
        return ref -> {
            TaskModel task = workflow.getTaskByRefName(ref);
            return task == null ? null : task.getOutputData();
        };
    }

    private TaskModel buildDecisionTask() {
        Map<String, Object> input = new HashMap<>();
        input.put(
                ToolCallDecisionTask.DECISION,
                new Input(CALLS, List.of(dbPipeline("g0"))).toInput());
        TaskModel task = new TaskModel();
        task.setReferenceTaskName("agent_resolve_tool_calls");
        task.setInputData(ResolvedInputs.resolve(input, workflow));
        return task;
    }

    private static Pipeline dbPipeline(String verdictTask) {
        return new Pipeline(
                CheckPoint.CALLS,
                "db",
                CALLS,
                null,
                List.of(new Check(new Location(verdictTask, "result"), null)));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readResult(TaskModel task) {
        return (Map<String, Object>) task.getOutputData().get("result");
    }

    /** Adds a task that ran, after the tasks of the workflow, with an id (see ResolvedInputs). */
    private void addTask(String ref, Map<String, Object> output) {
        TaskModel task = new TaskModel();
        task.setTaskId(ref + "-id");
        task.setSeq(workflow.getTasks().size() + 1);
        task.setReferenceTaskName(ref);
        task.setOutputData(new HashMap<>(output));
        workflow.getTasks().add(task);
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
}
