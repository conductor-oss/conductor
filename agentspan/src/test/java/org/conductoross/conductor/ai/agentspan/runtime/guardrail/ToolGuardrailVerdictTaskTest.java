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

import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Check;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.CheckPoint;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Content;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Location;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Pipeline;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The verdict of a custom guardrail of a tool: stored without the fix, which the tasks that apply
 * it read in the worker output.
 */
class ToolGuardrailVerdictTaskTest {

    private static final String WORKER = "agent_db_tool_output_guardrail_pii_worker";
    private static final String VERDICT = "agent_db_tool_output_guardrail_pii";
    private static final String FIXED_CALL = "Tool: db\nArguments: {\"q\":\"SELECT 1\"}\n---";

    private final WorkflowModel workflow = new WorkflowModel();

    @Test
    void verdictIsStoredWithoutTheFix() {
        addTask(WORKER, Map.of("passed", false, "on_fail", "fix", "fixed_output", FIXED_CALL));
        TaskModel task = buildVerdictTask();

        new ToolGuardrailVerdictTask().execute(workflow, task, null);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        Map<?, ?> verdict = (Map<?, ?>) task.getOutputData().get("result");
        assertThat(verdict.get("passed")).isEqualTo(false);
        assertThat(verdict.get("on_fail")).isEqualTo("fix");
        assertThat(verdict.containsKey("fixed_output")).isFalse();
        assertThat(String.valueOf(task.getOutputData())).doesNotContain("SELECT 1");
    }

    @Test
    void nextGuardrailChecksTheFixInTheWorkerOutput() {
        addTask(
                "agent_llm",
                Map.of(
                        "toolCalls",
                        List.of(
                                Map.of(
                                        "taskReferenceName",
                                        "call_1",
                                        "name",
                                        "db",
                                        "inputParameters",
                                        Map.of("q", "DROP TABLE users")))));
        addTask(WORKER, Map.of("passed", false, "on_fail", "fix", "fixed_output", FIXED_CALL));
        TaskModel verdictTask = buildVerdictTask();
        new ToolGuardrailVerdictTask().execute(workflow, verdictTask, null);
        workflow.getTasks().add(verdictTask);
        Pipeline afterPii =
                new Pipeline(
                        CheckPoint.CALLS,
                        "db",
                        new Location("agent_llm", "toolCalls"),
                        null,
                        List.of(
                                new Check(
                                        new Location(VERDICT, "result"),
                                        null,
                                        new Location(WORKER, ""))));

        Content content =
                ToolGuardrailContent.computeContentBefore(
                        afterPii, 1, ToolGuardrailContent.TurnOutputs.of(workflow, 0));

        assertThat(content).isEqualTo(new Content(FIXED_CALL, true));
    }

    private TaskModel buildVerdictTask() {
        Map<String, Object> input = new HashMap<>();
        input.put(ToolGuardrailVerdictTask.WORKER, WORKER);
        input.put(ToolGuardrailVerdictTask.GUARDRAIL_NAME, "pii");
        input.put(ToolGuardrailVerdictTask.DEFAULT_ON_FAIL, "fix");
        input.put(ToolGuardrailVerdictTask.ITERATION, 0);
        input.put(ToolGuardrailVerdictTask.MAX_RETRIES, 3);
        TaskModel task = new TaskModel();
        task.setReferenceTaskName(VERDICT);
        task.setInputData(input);
        return task;
    }

    private void addTask(String ref, Map<String, Object> output) {
        TaskModel task = new TaskModel();
        task.setReferenceTaskName(ref);
        task.setOutputData(new HashMap<>(output));
        workflow.getTasks().add(task);
    }
}
