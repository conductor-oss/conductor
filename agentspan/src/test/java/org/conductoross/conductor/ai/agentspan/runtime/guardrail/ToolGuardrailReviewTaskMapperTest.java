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

import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.CheckPoint;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Location;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Pipeline;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.core.execution.mapper.HumanTaskMapper;
import com.netflix.conductor.core.execution.mapper.TaskMapperContext;
import com.netflix.conductor.core.utils.ParametersUtils;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.assertj.core.api.Assertions.assertThat;

/** The human review of a tool guardrail: a HUMAN task that shows the content of the turn. */
class ToolGuardrailReviewTaskMapperTest {

    private static final String REVIEW_REF = "agent_db_guardrail_human_tg_db";

    @Test
    void reviewIsAHumanTaskThatShowsTheContentOfTheCurrentTurn() {
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put(
                ToolGuardrailReviewTaskMapper.PIPELINE,
                new Pipeline(
                                CheckPoint.CALLS,
                                "db",
                                new Location("agent_llm", "toolCalls"),
                                null,
                                List.of())
                        .toInput());
        inputs.put("guardrail_message", "Needs a review.");
        WorkflowTask review = new WorkflowTask();
        review.setName(REVIEW_REF);
        review.setTaskReferenceName(REVIEW_REF);
        review.setType(ToolGuardrailReviewTaskMapper.TASK_TYPE);
        review.setInputParameters(inputs);

        WorkflowTask loopTask = new WorkflowTask();
        loopTask.setType("DO_WHILE");
        loopTask.setTaskReferenceName("agent_loop");
        loopTask.setLoopOver(List.of(review));
        TaskModel loop = new TaskModel();
        loop.setTaskType("DO_WHILE");
        loop.setReferenceTaskName("agent_loop");
        loop.setWorkflowTask(loopTask);
        loop.setIteration(2);
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(new WorkflowDef());
        workflow.getTasks().add(loop);
        workflow.getTasks().add(llmTurn(1, "SELECT 1"));
        workflow.getTasks().add(llmTurn(2, "SELECT 2"));

        ParametersUtils parametersUtils =
                new ParametersUtils(new ObjectMapperProvider().getObjectMapper());
        TaskMapperContext context =
                TaskMapperContext.newBuilder()
                        .withWorkflowModel(workflow)
                        .withWorkflowTask(review)
                        .withTaskInput(new HashMap<>())
                        .withTaskId("task-1")
                        .build();
        TaskModel task =
                new ToolGuardrailReviewTaskMapper(parametersUtils).getMappedTasks(context).get(0);

        assertThat(task.getTaskType()).isEqualTo("HUMAN");
        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.IN_PROGRESS);
        assertThat(task.getInputData())
                .containsEntry(
                        ToolGuardrailReviewTaskMapper.REVIEWED,
                        "Tool: db\nArguments: {\"q\":\"SELECT 2\"}\n---")
                .containsEntry("guardrail_message", "Needs a review.")
                .doesNotContainKey(ToolGuardrailReviewTaskMapper.PIPELINE);
        // Everything but the input is as HumanTaskMapper maps the task: the mapper delegates to it.
        assertThat(task)
                .usingRecursiveComparison()
                .ignoringFields("inputData", "inputPayload", "scheduledTime", "startTime")
                .isEqualTo(new HumanTaskMapper(parametersUtils).getMappedTasks(context).get(0));
    }

    private static TaskModel llmTurn(int iteration, String query) {
        TaskModel llm = new TaskModel();
        llm.setReferenceTaskName("agent_llm__" + iteration);
        llm.setIteration(iteration);
        llm.setTaskId("llm-" + iteration);
        llm.setSeq(iteration + 1);
        llm.setOutputData(
                new HashMap<>(
                        Map.of(
                                "toolCalls",
                                List.of(
                                        Map.of(
                                                "taskReferenceName",
                                                "call_1",
                                                "name",
                                                "db",
                                                "inputParameters",
                                                Map.of("q", query))))));
        return llm;
    }
}
