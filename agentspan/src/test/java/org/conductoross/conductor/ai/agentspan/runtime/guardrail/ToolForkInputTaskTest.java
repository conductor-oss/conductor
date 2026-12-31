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
import org.junit.jupiter.api.Test;

import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The task that builds the fork input runs its script with the calls that the guardrails let run,
 * worked out by reference, and with its other inputs as the INLINE task got them.
 */
class ToolForkInputTaskTest {

    /** A script that gives back what it got, in place of the enrich script. */
    private static final String ECHO =
            "(function() { return {toolCalls: $.toolCalls, userPrompt: $.userPrompt,"
                    + " decision: $.decision}; })()";

    @Test
    void scriptGetsTheDecidedCallsAndTheOtherInputs() {
        WorkflowModel workflow = new WorkflowModel();
        addTask(
                workflow,
                "agent_llm__1",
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
        addTask(
                workflow,
                "g0__1",
                Map.of(
                        "result",
                        Map.of(
                                "passed",
                                false,
                                "on_fail",
                                "fix",
                                "fixed_output",
                                "Tool: db\nArguments: {\"q\":\"SELECT 1\"}\n---")));
        Pipeline pipeline =
                new Pipeline(
                        CheckPoint.CALLS,
                        "db",
                        new Location("agent_llm", "toolCalls"),
                        null,
                        List.of(new Check(new Location("g0", "result"), null)));
        Map<String, Object> input = new HashMap<>();
        input.put(ToolForkInputTask.EXPRESSION, ECHO);
        input.put(
                ToolForkInputTask.DECISION,
                new Input(new Location("agent_llm", "toolCalls"), List.of(pipeline)).toInput());
        input.put("userPrompt", "Run the query");
        TaskModel task = new TaskModel();
        task.setReferenceTaskName("agent_enrich_tools__1");
        task.setIteration(1);
        task.setInputData(ResolvedInputs.resolve(input, workflow));

        new ToolForkInputTask().execute(workflow, task, null);

        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.COMPLETED);
        Map<?, ?> result = (Map<?, ?>) task.getOutputData().get("result");
        assertThat(result.get("toolCalls"))
                .isEqualTo(
                        List.of(
                                Map.of(
                                        "taskReferenceName",
                                        "call_1",
                                        "name",
                                        "db",
                                        "inputParameters",
                                        Map.of("q", "SELECT 1"))));
        assertThat(result.get("userPrompt")).isEqualTo("Run the query");
        assertThat(result.get("decision")).isNull();
    }

    private static void addTask(WorkflowModel workflow, String ref, Map<String, Object> output) {
        TaskModel task = new TaskModel();
        task.setReferenceTaskName(ref);
        task.setIteration(1);
        task.setOutputData(new HashMap<>(output));
        workflow.getTasks().add(task);
    }
}
