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
package org.conductoross.conductor.ai.agentspan.runtime;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.conductoross.conductor.ai.agentspan.runtime.ai.AgentChatCompleteTaskMapper;
import org.conductoross.conductor.ai.agentspan.runtime.compiler.AgentCompiler;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.CheckPoint;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Location;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Pipeline;
import org.conductoross.conductor.ai.agentspan.runtime.util.JavaScriptBuilder;
import org.conductoross.conductor.common.metadata.agent.AgentConfig;
import org.conductoross.conductor.common.metadata.agent.ToolConfig;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.core.exception.TerminateWorkflowException;
import com.netflix.conductor.core.execution.DeciderService;
import com.netflix.conductor.core.execution.mapper.TaskMapper;
import com.netflix.conductor.core.execution.mapper.TaskMapperContext;
import com.netflix.conductor.core.utils.IDGenerator;
import com.netflix.conductor.core.utils.ParametersUtils;
import com.netflix.conductor.dao.MetadataDAO;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * A retried LLM task keeps the input that its mapper built (proposal E2 in
 * specs/agent-guardrails/tool-guardrails.md).
 *
 * <p>A retry copies the failed task and resolves its input parameters again. Before E2 that
 * replaced the conversation and the JSON instruction, which the mapper builds, with the authored
 * template. Now the retry runs the mapper again ({@code TaskMapper#rebuildsInputOnRetry}).
 *
 * <p>The first two tests come from the defect tests of conductor-oss/conductor#1978. Their decider
 * now has the LLM mapper registered, as the server's decider always does.
 */
class RetriedLlmTaskInputTest {

    private static final String LLM_CHAT_COMPLETE = "LLM_CHAT_COMPLETE";

    private final AgentCompiler compiler = new AgentCompiler();
    private final ParametersUtils parametersUtils =
            new ParametersUtils(new ObjectMapperProvider().getObjectMapper());

    /**
     * For JSON output, the mapper adds a user message that asks for JSON (OpenAI's JSON mode
     * requires the word "json" in a user message). The retried call must still have it.
     */
    @Test
    void retriedJsonOutputLlmCallStillAsksForJson() throws Exception {
        WorkflowTask judge = new WorkflowTask();
        judge.setName(LLM_CHAT_COMPLETE);
        judge.setType(LLM_CHAT_COMPLETE);
        judge.setTaskReferenceName("judge");
        judge.setInputParameters(
                new LinkedHashMap<>(
                        Map.of(
                                "llmProvider",
                                "openai",
                                "model",
                                "gpt-4o",
                                "jsonOutput",
                                true,
                                "messages",
                                List.of(
                                        Map.of(
                                                "role",
                                                "system",
                                                "message",
                                                "Decide if the content follows the policy."),
                                        Map.of(
                                                "role",
                                                "user",
                                                "message",
                                                "Content: ${workflow.input.text}")))));
        WorkflowModel workflow = workflow(judge, Map.of("text", "hello"));

        TaskModel first = map(judge, workflow);
        assertThat(userMessages(first))
                .as("first attempt (precondition)")
                .anyMatch(m -> m.toLowerCase().contains("json"));

        TaskModel retried = retryAfterFailure(first, judge, workflow);

        assertThat(userMessages(retried))
                .as("user messages of the retried call")
                .anyMatch(m -> m.toLowerCase().contains("json"));
    }

    /**
     * The mapper builds an agent LLM call's conversation (earlier turns, tool calls and tool
     * results) when it schedules the task. The retried call must keep that conversation.
     */
    @Test
    void retriedAgentLlmCallKeepsTheConversation() throws Exception {
        AgentTurn turn = agentAfterOneToolCall();

        TaskModel turn2 = map(turn.llm, turn.workflow);
        turn2.setIteration(2);
        assertThat(String.valueOf(turn2.getInputData().get("messages")))
                .as("turn 2, first attempt (precondition)")
                .contains("ORDER-42-SHIPPED");

        TaskModel retried = retryAfterFailure(turn2, turn.llm, turn.workflow);

        assertThat(String.valueOf(retried.getInputData().get("messages")))
                .as("messages of the retried turn-2 call")
                .contains("ORDER-42-SHIPPED");
    }

    /**
     * A tool guardrail judge gets the content that it judges from the mapper, not from its input
     * parameters (CCOR-13900). When the mapper cannot work out that content on a retry, the run
     * ends: resolving the parameters instead would give the judge nothing to judge, and it could
     * pass.
     */
    @Test
    void retriedToolGuardrailJudgeWithoutItsContentEndsTheRun() throws Exception {
        WorkflowTask judge = new WorkflowTask();
        judge.setName(LLM_CHAT_COMPLETE);
        judge.setType(LLM_CHAT_COMPLETE);
        judge.setTaskReferenceName("agent_db_tool_output_guardrail_judge");
        judge.setInputParameters(
                new LinkedHashMap<>(
                        Map.of(
                                "llmProvider",
                                "openai",
                                "model",
                                "gpt-4o",
                                "messages",
                                List.of(
                                        Map.of(
                                                "role",
                                                "system",
                                                "message",
                                                "Decide if the call follows the policy.")),
                                JavaScriptBuilder.NO_HISTORY,
                                true,
                                ToolGuardrailContent.JUDGE_CONTENT_SOURCE,
                                new Pipeline(
                                                CheckPoint.CALLS,
                                                "db",
                                                new Location("agent_llm", "toolCalls"),
                                                null,
                                                List.of())
                                        .toInput())));
        WorkflowModel workflow = workflow(judge, Map.of());
        TaskModel llm =
                task(
                        "agent_llm",
                        new WorkflowTask(),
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
        workflow.getTasks().add(llm);

        TaskModel first = map(judge, workflow);
        assertThat(userMessages(first))
                .as("first attempt (precondition)")
                .anyMatch(m -> m.contains("DROP TABLE users"));

        workflow.getTasks().remove(llm);

        assertThatThrownBy(() -> retryAfterFailure(first, judge, workflow))
                .hasCauseInstanceOf(TerminateWorkflowException.class)
                .cause()
                .hasMessageContaining("db");
    }

    /** The failed attempt is in the workflow when the retry is mapped. It is not a turn. */
    @Test
    void theFailedAttemptIsNotATurnOfTheRetriedCall() throws Exception {
        AgentTurn turn = agentAfterOneToolCall();

        TaskModel turn2 = map(turn.llm, turn.workflow);
        turn2.setIteration(2);
        // The provider returned some text before the call failed.
        turn2.setOutputData(new HashMap<>(Map.of("result", "HALF-WRITTEN ANSWER")));

        TaskModel retried = retryAfterFailure(turn2, turn.llm, turn.workflow);

        assertThat(String.valueOf(retried.getInputData().get("messages")))
                .as("messages of the retried turn-2 call")
                .contains("ORDER-42-SHIPPED")
                .doesNotContain("HALF-WRITTEN ANSWER");
    }

    // ── Agent and workflow builders ──────────────────────────────────────────

    private record AgentTurn(WorkflowTask llm, WorkflowModel workflow) {}

    /** An agent whose first LLM turn called the db tool, and the tool returned a result. */
    private AgentTurn agentAfterOneToolCall() {
        WorkflowDef wf =
                compiler.compile(
                        AgentConfig.builder()
                                .name("agent")
                                .model("openai/gpt-4o")
                                .tools(
                                        List.of(
                                                ToolConfig.builder()
                                                        .name("db")
                                                        .description("Query the database")
                                                        .inputSchema(Map.of("type", "object"))
                                                        .toolType("worker")
                                                        .build()))
                                .build());
        WorkflowTask loop =
                wf.collectTasks().stream()
                        .filter(t -> "DO_WHILE".equals(t.getType()))
                        .findFirst()
                        .orElseThrow();
        WorkflowTask llm =
                loop.getLoopOver().stream()
                        .filter(t -> LLM_CHAT_COMPLETE.equals(t.getType()))
                        .findFirst()
                        .orElseThrow();

        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(wf);
        workflow.setWorkflowId("wf");
        workflow.setInput(new HashMap<>(Map.of("prompt", "Look up order 42")));

        TaskModel llm1 =
                task(
                        llm.getTaskReferenceName(),
                        llm,
                        Map.of(
                                "toolCalls",
                                List.of(
                                        Map.of(
                                                "name", "db",
                                                "taskReferenceName", "call_1",
                                                "type", "SIMPLE",
                                                "inputParameters", Map.of("q", "order 42")))));
        llm1.setIteration(1);
        llm1.setTaskType(LLM_CHAT_COMPLETE);
        WorkflowTask toolTask = new WorkflowTask();
        toolTask.setTaskReferenceName("call_1_0");
        toolTask.setType("SIMPLE");
        TaskModel tool = task("call_1_0__1", toolTask, Map.of("result", "ORDER-42-SHIPPED"));
        tool.setTaskType("SIMPLE");
        tool.setTaskDefName("db");
        workflow.setTasks(new ArrayList<>(List.of(llm1, tool)));
        return new AgentTurn(llm, workflow);
    }

    private static TaskModel task(String ref, WorkflowTask wt, Map<String, Object> output) {
        TaskModel t = new TaskModel();
        t.setTaskId(ref + "_id");
        t.setReferenceTaskName(ref);
        t.setWorkflowTask(wt);
        t.setStatus(TaskModel.Status.COMPLETED);
        t.setOutputData(new HashMap<>(output));
        return t;
    }

    private static WorkflowModel workflow(WorkflowTask only, Map<String, Object> input) {
        WorkflowDef def = new WorkflowDef();
        def.setName("wf");
        def.setTasks(List.of(only));
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(def);
        workflow.setWorkflowId("wf");
        workflow.setInput(new HashMap<>(input));
        workflow.setTasks(new ArrayList<>());
        return workflow;
    }

    // ── Scheduling and retry through the real server code ───────────────────

    /** Schedule {@code wt} the way the decider does: resolve its input, then run the mapper. */
    private TaskModel map(WorkflowTask wt, WorkflowModel workflow) {
        String taskId = new IDGenerator().generate();
        TaskDef taskDef = new TaskDef();
        Map<String, Object> input =
                parametersUtils.getTaskInputV2(wt.getInputParameters(), workflow, taskId, taskDef);
        TaskMapperContext context =
                TaskMapperContext.newBuilder()
                        .withWorkflowModel(workflow)
                        .withTaskDefinition(taskDef)
                        .withWorkflowTask(wt)
                        .withTaskInput(input)
                        .withTaskId(taskId)
                        .build();
        return new AgentChatCompleteTaskMapper(Optional.empty()).getMappedTasks(context).get(0);
    }

    /**
     * Fail {@code task} and let the real {@link DeciderService} retry schedule the next attempt.
     */
    private TaskModel retryAfterFailure(TaskModel task, WorkflowTask wt, WorkflowModel workflow)
            throws Exception {
        task.setStatus(TaskModel.Status.FAILED);
        task.setReasonForIncompletion("provider error");
        workflow.getTasks().add(task);

        Map<String, TaskMapper> mappers = new HashMap<>();
        mappers.put(LLM_CHAT_COMPLETE, new AgentChatCompleteTaskMapper(Optional.empty()));
        DeciderService decider =
                new DeciderService(
                        new IDGenerator(),
                        parametersUtils,
                        mock(MetadataDAO.class),
                        null,
                        null,
                        null,
                        mappers,
                        new HashMap<>(),
                        Duration.ofMinutes(60));
        TaskDef taskDef = new TaskDef();
        taskDef.setRetryCount(3);
        taskDef.setRetryDelaySeconds(0);
        Method retry =
                DeciderService.class.getDeclaredMethod(
                        "retry",
                        TaskDef.class,
                        WorkflowTask.class,
                        TaskModel.class,
                        WorkflowModel.class);
        retry.setAccessible(true);
        try {
            @SuppressWarnings("unchecked")
            Optional<TaskModel> rescheduled =
                    (Optional<TaskModel>) retry.invoke(decider, taskDef, wt, task, workflow);
            return rescheduled.orElseThrow();
        } catch (InvocationTargetException e) {
            throw new AssertionError("retry failed", e.getCause());
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> userMessages(TaskModel task) {
        Object messages = task.getInputData().get("messages");
        List<String> out = new ArrayList<>();
        for (Object m : (Collection<Object>) messages) {
            String text = String.valueOf(m);
            if (m instanceof Map<?, ?> map) {
                if (!"user".equals(String.valueOf(map.get("role")))) continue;
                text = String.valueOf(map.get("message"));
            } else if (!text.contains("role=user")) {
                continue;
            }
            out.add(text);
        }
        return out;
    }
}
