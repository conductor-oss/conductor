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
import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.core.exception.TerminateWorkflowException;
import com.netflix.conductor.core.execution.mapper.SimpleTaskMapper;
import com.netflix.conductor.core.execution.mapper.TaskMapperContext;
import com.netflix.conductor.core.utils.ParametersUtils;
import com.netflix.conductor.dao.MetadataDAO;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The mapper of a tool guardrail worker: the worker gets the content of the current turn under each
 * input name, and the task the definition that a SIMPLE task gets.
 */
class ToolGuardrailWorkerTaskMapperTest {

    private static final String WORKER_REF = "agent_db_tool_output_guardrail_pii_worker";
    private static final String TURN_2_CALL = "Tool: db\nArguments: {\"q\":\"SELECT 2\"}\n---";

    private final MetadataDAO metadataDAO = mock(MetadataDAO.class);
    private final ToolGuardrailWorkerTaskMapper mapper =
            new ToolGuardrailWorkerTaskMapper(
                    new ParametersUtils(new ObjectMapperProvider().getObjectMapper()), metadataDAO);

    @Test
    void workerGetsTheContentOfTheCurrentTurnUnderEachInputName() {
        WorkflowTask worker = buildWorker();

        TaskModel task = mapper.getMappedTasks(buildContext(worker)).get(0);

        assertThat(task.getTaskType()).isEqualTo("pii_worker");
        assertThat(task.getStatus()).isEqualTo(TaskModel.Status.SCHEDULED);
        Map<String, Object> input = task.getInputData();
        for (String name : ToolGuardrailWorkerTaskMapper.CONTENT_INPUTS) {
            assertThat(input).containsEntry(name, TURN_2_CALL);
        }
        assertThat(input)
                .containsEntry("iteration", 1)
                .doesNotContainKey(ToolGuardrailWorkerTaskMapper.PIPELINE);
    }

    @Test
    void workerWithoutARegisteredDefinitionGetsTheDefaultsOfASimpleTask() {
        WorkflowTask worker = buildWorker();
        // What Conductor gives a task that is not SIMPLE and has no registered definition.
        TaskDef adHoc = new TaskDef("pii_worker");
        adHoc.setRetryCount(0);
        adHoc.setResponseTimeoutSeconds(0);
        worker.setTaskDefinition(adHoc);

        TaskModel task = mapper.getMappedTasks(buildContext(worker)).get(0);

        TaskDef defaults = new TaskDef();
        TaskDef definition = task.getTaskDefinition().orElseThrow();
        assertThat(definition.getRetryCount()).isEqualTo(defaults.getRetryCount());
        assertThat(definition.getRetryDelaySeconds()).isEqualTo(defaults.getRetryDelaySeconds());
        assertThat(definition.getResponseTimeoutSeconds())
                .isEqualTo(defaults.getResponseTimeoutSeconds());
        assertThat(task.getResponseTimeoutSeconds())
                .isEqualTo(defaults.getResponseTimeoutSeconds());
    }

    @Test
    void workerWithARegisteredDefinitionGetsIt() {
        TaskDef registered = new TaskDef("pii_worker");
        registered.setRetryCount(7);
        registered.setResponseTimeoutSeconds(42);
        when(metadataDAO.getTaskDef("pii_worker")).thenReturn(registered);

        TaskModel task = mapper.getMappedTasks(buildContext(buildWorker())).get(0);

        assertThat(task.getTaskDefinition().orElseThrow().getRetryCount()).isEqualTo(7);
        assertThat(task.getResponseTimeoutSeconds()).isEqualTo(42);
    }

    /**
     * A worker whose content cannot be found ends the run instead of checking nothing (CCOR-13900).
     * Here no model output is there, so the engine resolves no id for the calls.
     */
    @Test
    void workerThatFindsNoCallsEndsTheRun() {
        TaskMapperContext context = buildContext(buildWorker());
        context.getWorkflowModel()
                .getTasks()
                .removeIf(t -> t.getReferenceTaskName().startsWith("agent_llm"));

        assertThatThrownBy(() -> mapper.getMappedTasks(context))
                .isInstanceOf(TerminateWorkflowException.class)
                .hasMessageContaining("found no calls");
    }

    /**
     * Everything but the input is as SimpleTaskMapper maps the task: the mapper delegates to it.
     */
    @Test
    void workerTaskIsTheSimpleTaskOfCoreWithTheContentAsInput() {
        TaskMapperContext context = buildContext(buildWorker());

        TaskModel task = mapper.getMappedTasks(context).get(0);

        assertThat(task)
                .usingRecursiveComparison()
                .ignoringFields("inputData", "inputPayload", "scheduledTime")
                .isEqualTo(
                        new SimpleTaskMapper(
                                        new ParametersUtils(
                                                new ObjectMapperProvider().getObjectMapper()))
                                .getMappedTasks(context)
                                .get(0));
    }

    @Test
    void retryBuildsTheContentAgain() {
        assertThat(mapper.rebuildsInputOnRetry()).isTrue();
    }

    // ── Builders ───────────────────────────────────────────────────────────────

    private static WorkflowTask buildWorker() {
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put(
                ToolGuardrailWorkerTaskMapper.PIPELINE,
                new Pipeline(
                                CheckPoint.CALLS,
                                "db",
                                new Location("agent_llm", "toolCalls"),
                                null,
                                List.of())
                        .toInput());
        inputs.put("iteration", 1);
        WorkflowTask worker = new WorkflowTask();
        worker.setName("pii_worker");
        worker.setTaskReferenceName(WORKER_REF);
        worker.setType(ToolGuardrailWorkerTaskMapper.TASK_TYPE);
        worker.setInputParameters(inputs);
        return worker;
    }

    /** A run in turn 2 of its agent loop, which holds the worker. */
    private static TaskMapperContext buildContext(WorkflowTask worker) {
        WorkflowTask loopTask = new WorkflowTask();
        loopTask.setType("DO_WHILE");
        loopTask.setTaskReferenceName("agent_loop");
        loopTask.setLoopOver(List.of(worker));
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
        return TaskMapperContext.newBuilder()
                .withWorkflowModel(workflow)
                .withWorkflowTask(worker)
                .withTaskDefinition(worker.getTaskDefinition())
                .withTaskInput(new HashMap<>())
                .withRetryCount(0)
                .withTaskId("task-1")
                .build();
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
