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
package org.conductoross.conductor.ai.agentspan.runtime.service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

import org.conductoross.conductor.ai.agent.AgentEventStream;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailTaskTypes;
import org.conductoross.conductor.common.metadata.agent.AgentSSEEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Exercises listener-to-stream delivery using the concrete buffered stream registry. It verifies
 * SDK-visible events rather than interactions with an internal collaborator.
 */
class AgentEventListenerTest {

    private static final String AGENT_TOOL_NAME_KEY = "_agent_tool_name";

    @Test
    void scheduledLlmAndCompletedToolPublishOrderedEventsToTheRealStream() {
        AgentStreamRegistry registry = new AgentStreamRegistry();
        AgentEventListener listener = listener(registry);
        AgentEventStream stream = registry.openStream("wf-events", null);

        TaskModel llm = task("wf-events", "LLM_CHAT_COMPLETE", "agent_llm");
        listener.onTaskScheduled(llm);
        TaskModel tool = workerTask("wf-events", "get_weather", "call_abc123_0");
        tool.setInputData(Map.of("method", "get_weather", "city", "NYC"));
        tool.setOutputData(Map.of("result", "72F and sunny"));
        listener.onTaskCompleted(tool);

        AgentSSEEvent thinking = next(stream);
        AgentSSEEvent toolCall = next(stream);
        AgentSSEEvent toolResult = next(stream);
        assertThat(thinking.getType()).isEqualTo("thinking");
        assertThat(thinking.getContent()).isEqualTo("agent_llm");
        assertThat(toolCall.getType()).isEqualTo("tool_call");
        assertThat(toolCall.getToolName()).isEqualTo("get_weather");
        assertThat(toolResult.getType()).isEqualTo("tool_result");
        assertThat(toolResult.getResult()).isEqualTo("72F and sunny");
        stream.close();
    }

    @Test
    void handoffAliasForwardsChildEventsAndRootCompletionClosesTheRealStream() {
        AgentStreamRegistry registry = new AgentStreamRegistry();
        AgentEventListener listener = listener(registry);
        AgentEventStream parentStream = registry.openStream("parent", null);

        WorkflowModel child = workflow("child", "support_wf");
        child.setParentWorkflowId("parent");
        listener.onWorkflowStartedIfEnabled(child);
        TaskModel childTool = workerTask("child", "child_lookup", "child_lookup_0");
        childTool.setOutputData(Map.of("result", "found"));
        listener.onTaskCompleted(childTool);

        AgentSSEEvent handoff = next(parentStream);
        AgentSSEEvent toolCall = next(parentStream);
        AgentSSEEvent toolResult = next(parentStream);
        assertThat(handoff.getType()).isEqualTo("handoff");
        assertThat(handoff.getTarget()).isEqualTo("support");
        assertThat(toolCall.getExecutionId()).isEqualTo("child");
        assertThat(toolResult.getExecutionId()).isEqualTo("child");

        WorkflowModel root = workflow("parent", "parent_agent");
        root.setOutput(Map.of("result", "complete"));
        listener.onWorkflowCompletedIfEnabled(root);
        AgentSSEEvent done = next(parentStream);
        assertThat(done.getType()).isEqualTo("done");
        assertThat(done.getOutput()).isEqualTo(Map.of("result", "complete"));
        assertNoEvent(parentStream);
    }

    @Test
    void guardrailFailuresAndTaskFailuresReachTheSdkStream() {
        AgentStreamRegistry registry = new AgentStreamRegistry();
        AgentEventListener listener = listener(registry);
        AgentEventStream stream = registry.openStream("wf-errors", null);

        TaskModel guardrail = task("wf-errors", "INLINE", "safety_guardrail");
        guardrail.setOutputData(Map.of("passed", false, "message", "Unsafe content"));
        listener.onTaskCompleted(guardrail);
        TaskModel failed = workerTask("wf-errors", "lookup", "lookup_0");
        failed.setReasonForIncompletion("Connection timeout");
        listener.onTaskFailed(failed);

        AgentSSEEvent guardrailEvent = next(stream);
        AgentSSEEvent failure = next(stream);
        assertThat(guardrailEvent.getType()).isEqualTo("guardrail_fail");
        assertThat(guardrailEvent.getContent()).isEqualTo("Unsafe content");
        assertThat(failure.getType()).isEqualTo("error");
        assertThat(failure.getContent()).isEqualTo("Connection timeout");
        stream.close();
    }

    @Test
    void mcpAndHumanToolCompletionsAreReportedUnderTheirDeclaredToolNames() {
        AgentStreamRegistry registry = new AgentStreamRegistry();
        AgentEventListener listener = listener(registry);
        AgentEventStream stream = registry.openStream("wf-tools", null);

        listener.onTaskCompleted(mcpToolCall("wf-tools"));

        TaskModel human = task("wf-tools", "HUMAN", "ask_question_0");
        human.setTaskDefName("ask_question");
        human.setInputData(Map.of(AGENT_TOOL_NAME_KEY, "ask_question"));
        human.setOutputData(Map.of("result", "yes"));
        listener.onTaskCompleted(human);

        assertThat(next(stream).getToolName()).isEqualTo("math_add");
        assertThat(next(stream).getToolName()).isEqualTo("math_add");
        assertThat(next(stream).getToolName()).isEqualTo("ask_question");
        assertThat(next(stream).getToolName()).isEqualTo("ask_question");
        stream.close();
    }

    /** HTTP tools complete as async system tasks and do not reach this listener yet. */
    @Test
    void httpToolIsNamedByItsToolNameRatherThanItsHttpVerb() {
        AgentStreamRegistry registry = new AgentStreamRegistry();
        AgentEventListener listener = listener(registry);
        AgentEventStream stream = registry.openStream("wf-http", null);

        TaskModel http = task("wf-http", "HTTP", "get_weather_0");
        http.setTaskDefName("get_weather");
        http.setInputData(
                Map.of(
                        "http_request",
                        Map.of("uri", "https://example.test/weather", "method", "GET"),
                        AGENT_TOOL_NAME_KEY,
                        "get_weather"));
        http.setOutputData(Map.of("result", "72F"));
        listener.onTaskCompleted(http);

        AgentSSEEvent toolCall = next(stream);
        assertThat(toolCall.getType()).isEqualTo("tool_call");
        assertThat(toolCall.getToolName()).isEqualTo("get_weather");
        assertThat(next(stream).getToolName()).isEqualTo("get_weather");
        stream.close();
    }

    @Test
    void agentAsToolIsAToolCallWhileAStrategyHandoffIsNot() {
        AgentStreamRegistry registry = new AgentStreamRegistry();
        AgentEventListener listener = listener(registry);
        AgentEventStream stream = registry.openStream("wf-sub", null);

        TaskModel handoff = task("wf-sub", "SUB_WORKFLOW", "support_handoff_billing");
        handoff.setTaskDefName("billing_wf");
        handoff.setOutputData(Map.of("result", "handled"));
        listener.onTaskCompleted(handoff);

        TaskModel agentTool = task("wf-sub", "SUB_WORKFLOW", "research_0");
        agentTool.setTaskDefName("research_agent_wf");
        agentTool.setInputData(Map.of(AGENT_TOOL_NAME_KEY, "research", "prompt", "hi"));
        agentTool.setOutputData(Map.of("result", "done"));
        listener.onTaskCompleted(agentTool);

        // The handoff emitted nothing, so the first event on the stream is the agent tool's.
        AgentSSEEvent toolCall = next(stream);
        assertThat(toolCall.getType()).isEqualTo("tool_call");
        assertThat(toolCall.getToolName()).isEqualTo("research");
        assertThat(next(stream).getType()).isEqualTo("tool_result");
        stream.close();
    }

    @Test
    void theTokenCheckIsNotReportedAsAToolCall() {
        AgentStreamRegistry registry = new AgentStreamRegistry();
        AgentEventListener listener = listener(registry);
        AgentEventStream stream = registry.openStream("wf-check", null);

        TaskModel check =
                task("wf-check", AgentTokenCheckTask.TASK_TYPE, "agent_loop_token_stop_when");
        check.setTaskDefName("agent_loop_token_stop_when");
        check.setOutputData(Map.of("stop", false));
        listener.onTaskCompleted(check);

        TaskModel tool = task("wf-check", "SIMPLE", "call_1");
        tool.setTaskDefName("calc");
        tool.setInputData(Map.of(AGENT_TOOL_NAME_KEY, "calc"));
        tool.setOutputData(Map.of("result", 2));
        listener.onTaskCompleted(tool);

        // The check emitted nothing, so the first event on the stream is the tool's.
        AgentSSEEvent toolCall = next(stream);
        assertThat(toolCall.getType()).isEqualTo("tool_call");
        assertThat(toolCall.getToolName()).isEqualTo("calc");
        stream.close();
    }

    @Test
    void theWorkflowToolEndOfRunTasksAreNotReportedAsToolCalls() {
        AgentStreamRegistry registry = new AgentStreamRegistry();
        AgentEventListener listener = listener(registry);
        AgentEventStream stream = registry.openStream("wf-end", null);

        TaskModel check = task("wf-end", "AGENT_WORKFLOW_END_CHECK", "agent_workflow_end_check");
        check.setOutputData(Map.of("passed", true, "should_continue", true));
        listener.onTaskCompleted(check);
        TaskModel wait = task("wf-end", "AGENT_WORKFLOW_END_WAIT", "agent_workflow_end_wait");
        wait.setOutputData(Map.of("startedWorkflows", List.of()));
        listener.onTaskCompleted(wait);

        assertNoEvent(stream);
        stream.close();
    }

    /**
     * The system tasks of a tool guardrail block are the agent's own machinery, not tool calls
     * (CCOR-13900). Their types are not Conductor's own, so without the exclusion the listener took
     * each one for a tool.
     */
    @ParameterizedTest
    @MethodSource("toolGuardrailTaskTypes")
    void theTasksOfAToolGuardrailBlockAreNotReportedAsToolCalls(String taskType) {
        AgentStreamRegistry registry = new AgentStreamRegistry();
        AgentEventListener listener = listener(registry);
        AgentEventStream stream = registry.openStream("wf-guard", null);

        TaskModel task = task("wf-guard", taskType, "agent_db_tool_guardrail_step__1");
        task.setTaskDefName(taskType);
        task.setOutputData(Map.of("result", Map.of("passed", false, "message", "no SQL")));
        listener.onTaskCompleted(task);

        assertNoEvent(stream);
        stream.close();
    }

    static Stream<String> toolGuardrailTaskTypes() {
        return ToolGuardrailTaskTypes.SYSTEM_TASK_TYPES.stream().sorted();
    }

    @Test
    void theDynamicForkOfAToolTurnIsNotReportedAsAToolCall() {
        AgentStreamRegistry registry = new AgentStreamRegistry();
        AgentEventListener listener = listener(registry);
        AgentEventStream stream = registry.openStream("wf-fork", null);

        TaskModel fork = task("wf-fork", "FORK", "agent_fork__1");
        listener.onTaskScheduled(fork);
        fork.setStatus(TaskModel.Status.COMPLETED);
        listener.onTaskCompleted(fork);

        assertNoEvent(stream);
        stream.close();
    }

    @Test
    void aWorkflowToolCallAndEachCompanionCallAreOneToolCallAndOneResult() {
        AgentStreamRegistry registry = new AgentStreamRegistry();
        AgentEventListener listener = listener(registry);
        AgentEventStream stream = registry.openStream("wf-tools", null);

        TaskModel call = task("wf-tools", "AGENT_WORKFLOW_TOOL", "call_abc");
        call.setTaskDefName("agent_workflow_tool");
        call.setInputData(
                Map.of(
                        AGENT_TOOL_NAME_KEY,
                        "start_server",
                        "workflowName",
                        "start_server",
                        "workflowInput",
                        Map.of("region", "us-east-1")));
        call.setOutputData(Map.of("workflowId", "started-1", "status", "RUNNING"));
        listener.onTaskCompleted(call);

        AgentSSEEvent callEvent = next(stream);
        assertThat(callEvent.getType()).isEqualTo("tool_call");
        assertThat(callEvent.getToolName()).isEqualTo("start_server");
        AgentSSEEvent callResult = next(stream);
        assertThat(callResult.getType()).isEqualTo("tool_result");
        assertThat(callResult.getToolName()).isEqualTo("start_server");

        for (String companion :
                List.of(
                        "get_workflow_status",
                        "wait_for_workflow",
                        "cancel_workflow",
                        "retry_workflow")) {
            String type =
                    switch (companion) {
                        case "get_workflow_status" -> "AGENT_WORKFLOW_STATUS";
                        case "wait_for_workflow" -> "AGENT_WORKFLOW_WAIT";
                        case "cancel_workflow" -> "AGENT_WORKFLOW_CANCEL";
                        default -> "AGENT_WORKFLOW_RETRY";
                    };
            TaskModel companionTask = task("wf-tools", type, companion + "_ref");
            companionTask.setTaskDefName(type.toLowerCase());
            companionTask.setInputData(
                    Map.of(AGENT_TOOL_NAME_KEY, companion, "workflowId", "started-1"));
            companionTask.setOutputData(Map.of("workflowId", "started-1", "status", "RUNNING"));
            listener.onTaskCompleted(companionTask);

            AgentSSEEvent event = next(stream);
            assertThat(event.getType()).isEqualTo("tool_call");
            assertThat(event.getToolName()).isEqualTo(companion);
            assertThat(next(stream).getType()).isEqualTo("tool_result");
        }
        assertNoEvent(stream);
        stream.close();
    }

    @Test
    void tasksOfAStartedWorkflowDoNotReachTheAgentStream() {
        AgentStreamRegistry registry = new AgentStreamRegistry();
        AgentEventListener listener = listener(registry);
        AgentEventStream stream = registry.openStream("wf-agent", null);

        // A started workflow has no parent, so it registers no alias and emits no handoff.
        WorkflowModel started = workflow("started-1", "start_server");
        listener.onWorkflowStartedIfEnabled(started);
        TaskModel step = workerTask("started-1", "provision", "provision_ref");
        step.setOutputData(Map.of("result", "ok"));
        listener.onTaskCompleted(step);

        assertNoEvent(stream);
        stream.close();
    }

    @Test
    void theMcpDiscoveryTaskIsNotReportedAsAToolCall() {
        AgentStreamRegistry registry = new AgentStreamRegistry();
        AgentEventListener listener = listener(registry);
        AgentEventStream stream = registry.openStream("wf-discovery", null);

        TaskModel discovery = task("wf-discovery", "LIST_MCP_TOOLS", "list_tools_ref");
        discovery.setTaskDefName("LIST_MCP_TOOLS");
        discovery.setInputData(Map.of("mcpServer", "http://mcp"));
        discovery.setOutputData(Map.of("tools", List.of()));
        listener.onTaskCompleted(discovery);

        assertNoEvent(stream);
        stream.close();
    }

    @Test
    void orchestrationTasksAreNotReportedAsToolCalls() {
        AgentStreamRegistry registry = new AgentStreamRegistry();
        AgentEventListener listener = listener(registry);
        AgentEventStream stream = registry.openStream("wf-plumbing", null);

        for (String taskType :
                List.of(
                        "SWITCH",
                        "DO_WHILE",
                        "INLINE",
                        "SET_VARIABLE",
                        "FORK_JOIN_DYNAMIC",
                        "JOIN",
                        "TERMINATE",
                        "LLM_CHAT_COMPLETE",
                        "AGENT")) {
            TaskModel plumbing = task("wf-plumbing", taskType, taskType.toLowerCase() + "_ref");
            plumbing.setTaskDefName(taskType);
            plumbing.setOutputData(Map.of("result", "x"));
            listener.onTaskCompleted(plumbing);
            assertThat(read(stream, 200)).as("%s reported as a tool call", taskType).isNull();
        }
        stream.close();
    }

    @Test
    void aToolWhoseConfigNamesItsOwnTaskTypeIsStillAToolCall() {
        AgentStreamRegistry registry = new AgentStreamRegistry();
        AgentEventListener listener = listener(registry);
        AgentEventStream stream = registry.openStream("wf-media", null);

        // A media tool may carry taskType in its own config, so no static allowlist covers it.
        TaskModel media = task("wf-media", "GENERATE_DIAGRAM", "make_diagram_0");
        media.setTaskDefName("generate_diagram");
        media.setInputData(Map.of("prompt", "a box", AGENT_TOOL_NAME_KEY, "make_diagram"));
        media.setOutputData(Map.of("result", "diagram.png"));
        listener.onTaskCompleted(media);

        AgentSSEEvent toolCall = next(stream);
        assertThat(toolCall.getType()).isEqualTo("tool_call");
        assertThat(toolCall.getToolName()).isEqualTo("make_diagram");
        assertThat(next(stream).getToolName()).isEqualTo("make_diagram");
        stream.close();
    }

    @Test
    void anUnmarkedToolWhoseConfigNamedItsTaskTypeIsStillAToolCall() {
        AgentStreamRegistry registry = new AgentStreamRegistry();
        AgentEventListener listener = listener(registry);
        AgentEventStream stream = registry.openStream("wf-dynamic", null);

        // enrichToolsScriptDynamic sets no _agent_tool_name, so selection is on task type alone.
        TaskModel media = task("wf-dynamic", "GENERATE_DIAGRAM", "make_diagram_0");
        media.setTaskDefName("make_diagram");
        media.setInputData(Map.of("prompt", "a box", "method", "make_diagram"));
        media.setOutputData(Map.of("result", "diagram.png"));
        listener.onTaskCompleted(media);

        AgentSSEEvent toolCall = next(stream);
        assertThat(toolCall.getType()).isEqualTo("tool_call");
        assertThat(toolCall.getToolName()).isEqualTo("make_diagram");
        stream.close();
    }

    @Test
    void frameworkPassthroughWrappersStayOffTheStream() {
        AgentStreamRegistry registry = new AgentStreamRegistry();
        AgentEventListener listener = listener(registry);
        AgentEventStream stream = registry.openStream("wf-fw", null);

        TaskModel wrapper = workerTask("wf-fw", "get_weather", "_fw_get_weather_0");
        wrapper.setInputData(Map.of(AGENT_TOOL_NAME_KEY, "get_weather"));
        wrapper.setOutputData(Map.of("result", "72F"));
        listener.onTaskCompleted(wrapper);

        assertNoEvent(stream);
        stream.close();
    }

    /** Next event. The generous bound only stops a missing event hanging the suite. */
    @Test
    void webSearchTokensReachTheTokenMetrics() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        AgentEventListener listener = new AgentEventListener(new AgentStreamRegistry(), meters);
        TaskModel search = task("wf-search", "WEB_SEARCH", "search_call");
        search.setInputData(Map.of("model", "gpt-4o", "llmProvider", "openai"));
        search.setOutputData(
                Map.of("promptTokens", 3000, "completionTokens", 150, "tokenUsed", 3150));
        WorkflowModel workflow = workflow("wf-search", "researcher");
        workflow.setTasks(List.of(search));

        listener.onWorkflowCompletedIfEnabled(workflow);

        assertThat(
                        meters.get("agentspan.ai.requests")
                                .tag("task_type", "web_search")
                                .counter()
                                .count())
                .isEqualTo(1.0);
        assertThat(
                        meters.get("agentspan.ai.tokens")
                                .tag("task_type", "web_search")
                                .tag("token_type", "total")
                                .counter()
                                .count())
                .isEqualTo(3150.0);
    }

    private static AgentSSEEvent next(AgentEventStream stream) {
        return read(stream, 5000);
    }

    /**
     * Asserts the stream carries no further event. Events are queued synchronously by the listener,
     * so a short bound is enough: anything coming has already arrived.
     */
    private static void assertNoEvent(AgentEventStream stream) {
        assertThat(read(stream, 200)).isNull();
    }

    private static AgentSSEEvent read(AgentEventStream stream, long timeoutMillis) {
        ExecutorService reader = Executors.newSingleThreadExecutor();
        try {
            return reader.submit(stream::nextEvent).get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        } catch (ExecutionException e) {
            throw new AssertionError(e.getCause());
        } finally {
            reader.shutdownNow();
        }
    }

    private static TaskModel mcpToolCall(String workflowId) {
        TaskModel mcp = task(workflowId, "CALL_MCP_TOOL", "math_call_0");
        mcp.setTaskDefName("call_mcp_tool");
        mcp.setInputData(Map.of("mcpServer", "http://mcp", "method", "math_add"));
        mcp.setOutputData(Map.of("result", 5));
        return mcp;
    }

    private static AgentEventListener listener(AgentStreamRegistry registry) {
        return new AgentEventListener(registry, new SimpleMeterRegistry());
    }

    /** A worker tool: {@code SimpleTaskMapper} sets the executed task's type to its own name. */
    private static TaskModel workerTask(String workflowId, String name, String reference) {
        TaskModel task = task(workflowId, name, reference);
        task.setTaskDefName(name);
        return task;
    }

    /**
     * A scheduled task with a {@code TaskDef} present, as {@code MetadataMapperService} leaves
     * every named task.
     */
    private static TaskModel task(String workflowId, String type, String reference) {
        TaskModel task = new TaskModel();
        task.setWorkflowInstanceId(workflowId);
        task.setTaskType(type);
        task.setReferenceTaskName(reference);
        WorkflowTask workflowTask = new WorkflowTask();
        workflowTask.setName(type);
        workflowTask.setType(type);
        workflowTask.setTaskReferenceName(reference);
        workflowTask.setTaskDefinition(new TaskDef(type));
        task.setWorkflowTask(workflowTask);
        return task;
    }

    private static WorkflowModel workflow(String workflowId, String name) {
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowId(workflowId);
        var definition = new com.netflix.conductor.common.metadata.workflow.WorkflowDef();
        definition.setName(name);
        workflow.setWorkflowDefinition(definition);
        return workflow;
    }
}
