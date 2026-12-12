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
package org.conductoross.conductor.ai.a2a;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import org.conductoross.conductor.ai.a2a.A2AService.SendResult;
import org.conductoross.conductor.ai.a2a.model.A2AMessage;
import org.conductoross.conductor.ai.a2a.model.A2ATask;
import org.conductoross.conductor.ai.a2a.model.AgentCapabilities;
import org.conductoross.conductor.ai.a2a.model.AgentCard;
import org.conductoross.conductor.ai.a2a.model.AgentExtension;
import org.conductoross.conductor.ai.a2a.model.Artifact;
import org.conductoross.conductor.ai.a2a.model.Part;
import org.conductoross.conductor.ai.a2a.model.TaskState;
import org.conductoross.conductor.ai.a2a.model.TaskStatus;
import org.conductoross.conductor.ai.model.A2ACallResult;
import org.conductoross.conductor.ai.tasks.worker.A2AWorkers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskResult;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.sdk.workflow.executor.task.NonRetryableException;

import static org.conductoross.conductor.ai.a2a.A2AWorkerTestSupport.invoke;
import static org.conductoross.conductor.ai.a2a.A2AWorkerTestSupport.invokeOutput;
import static org.conductoross.conductor.ai.a2a.A2AWorkerTestSupport.task;
import static org.conductoross.conductor.ai.a2a.A2AWorkerTestSupport.unusedAgentClient;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class A2AAgentWorkerTest {

    private A2AService service;
    private A2AWorkers workers;

    @BeforeEach
    void setUp() {
        service = mock(A2AService.class);
        workers = new A2AWorkers(service, List.of(unusedAgentClient()));
    }

    private A2ATask agentTask(String state, String artifactText) {
        A2ATask agentTask = new A2ATask();
        agentTask.setId("agent-task-1");
        agentTask.setContextId("ctx-1");
        TaskStatus status = new TaskStatus();
        status.setState(state);
        agentTask.setStatus(status);
        if (artifactText != null) {
            Artifact artifact = new Artifact();
            artifact.setArtifactId("a1");
            artifact.setParts(List.of(textPart(artifactText)));
            agentTask.setArtifacts(List.of(artifact));
        }
        return agentTask;
    }

    private Part textPart(String text) {
        Part part = new Part();
        part.setKind("text");
        part.setText(text);
        return part;
    }

    @Test
    void directMessageReplyCompletes() {
        A2AMessage reply = new A2AMessage();
        reply.setContextId("ctx-1");
        reply.setParts(List.of(textPart("hello")));
        when(service.sendMessage(anyString(), any(), any(), any()))
                .thenReturn(SendResult.ofMessage(reply));

        Task task = task(Map.of("agentUrl", "http://agent", "text", "hi"));
        TaskResult result = invoke(workers, task);

        assertEquals(TaskResult.Status.COMPLETED, result.getStatus());
        assertEquals("message", result.getOutputData().get("state"));
        assertEquals("hello", result.getOutputData().get("text"));
    }

    @Test
    void resolvedAgentCardEndpointIsUsedForExecution() {
        A2AMessage reply = new A2AMessage();
        reply.setParts(List.of(textPart("planned")));
        when(service.sendMessage(anyString(), any(), any(), any()))
                .thenReturn(SendResult.ofMessage(reply));

        Task task =
                task(
                        Map.of(
                                "agentUrl",
                                "https://agent.example/.well-known/agent-card.json\n",
                                "text",
                                "plan this"));
        WorkflowTask workflowTask = new WorkflowTask();
        workflowTask.setMetadata(
                Map.of(
                        "agent",
                        Map.of(
                                "agentType",
                                "a2a",
                                "a2a",
                                Map.of(
                                        "agentCard",
                                        Map.of("url", "https://rpc.agent.example/a2a")))));
        task.setWorkflowTask(workflowTask);

        TaskResult result = invoke(workers, task);

        assertEquals(TaskResult.Status.COMPLETED, result.getStatus());
        verify(service).sendMessage(eq("https://rpc.agent.example/a2a"), any(), any(), any());
    }

    @Test
    void agentCardUrlIsDiscoveredWhenSnapshotIsUnavailable() {
        A2AMessage reply = new A2AMessage();
        reply.setParts(List.of(textPart("planned")));
        AgentCard card = new AgentCard();
        card.setUrl("https://rpc.agent.example/a2a\n");
        when(service.getAgentCard(eq("https://agent.example/.well-known/agent-card.json"), any()))
                .thenReturn(card);
        when(service.sendMessage(anyString(), any(), any(), any()))
                .thenReturn(SendResult.ofMessage(reply));

        TaskResult result =
                invoke(
                        workers,
                        task(
                                Map.of(
                                        "agentUrl",
                                        " https://agent.example/.well-known/agent-card.json\n",
                                        "text",
                                        "plan this")));

        assertEquals(TaskResult.Status.COMPLETED, result.getStatus());
        verify(service).sendMessage(eq("https://rpc.agent.example/a2a"), any(), any(), any());
    }

    @Test
    void terminalTaskCompletesWithArtifactText() {
        when(service.sendMessage(anyString(), any(), any(), any()))
                .thenReturn(SendResult.ofTask(agentTask(TaskState.COMPLETED, "42")));

        Task task = task(Map.of("agentUrl", "http://agent", "text", "convert"));
        A2ACallResult result = invokeOutput(workers, task);

        assertEquals(Task.Status.COMPLETED, task.getStatus());
        assertEquals(TaskState.COMPLETED, result.getState());
        assertEquals("42", result.getText());
        assertEquals("agent-task-1", result.getTaskId());
        assertEquals("ctx-1", result.getContextId());
        assertEquals("a1", result.getArtifacts().get(0).getArtifactId());
        assertEquals(TaskState.COMPLETED, result.getTask().getStatus().getState());
    }

    @Test
    void workingTaskReturnsInProgressWithConfiguredCallback() {
        when(service.sendMessage(anyString(), any(), any(), any()))
                .thenReturn(SendResult.ofTask(agentTask(TaskState.WORKING, null)));

        TaskResult result =
                invoke(
                        workers,
                        task(
                                Map.of(
                                        "agentUrl",
                                        "http://agent",
                                        "text",
                                        "convert",
                                        "pollIntervalSeconds",
                                        7)));

        assertEquals(TaskResult.Status.IN_PROGRESS, result.getStatus());
        assertEquals(7, result.getCallbackAfterSeconds());
        assertEquals("agent-task-1", result.getOutputData().get("taskId"));
        assertEquals("ctx-1", result.getOutputData().get("contextId"));
    }

    @Test
    void progressIsVisibleInOutputAcrossPolls() {
        A2ATask remote = agentTask(TaskState.WORKING, null);
        A2AMessage message = new A2AMessage();
        message.setParts(List.of(textPart("Reading files")));
        remote.getStatus().setMessage(message);
        when(service.sendMessage(anyString(), any(), any(), any()))
                .thenReturn(SendResult.ofTask(remote));
        when(service.getTask(anyString(), eq("agent-task-1"), any(), any())).thenReturn(remote);
        Task task = task(Map.of("agentUrl", "http://agent", "text", "review"));

        assertEquals(0, invoke(workers, task).getLogs().size());
        assertEquals("Reading files", invokeOutput(workers, task).getProgress());
        assertEquals(0, invoke(workers, task).getLogs().size());
        message.setParts(List.of(textPart("Running tests")));
        assertEquals("Running tests", invokeOutput(workers, task).getProgress());

        when(service.getTask(anyString(), eq("agent-task-1"), any(), any()))
                .thenReturn(agentTask(TaskState.COMPLETED, "done"));
        assertEquals("done", invokeOutput(workers, task).getText());
    }

    @Test
    void resumesFromTheSavedCursorAndDrainsTerminalPages() {
        AgentCard card = new AgentCard();
        AgentCapabilities capabilities = new AgentCapabilities();
        AgentExtension extension = new AgentExtension();
        extension.setUri(A2AWorkers.TURN_HISTORY);
        capabilities.setExtensions(List.of(extension));
        card.setCapabilities(capabilities);
        when(service.getAgentCard(anyString(), any())).thenReturn(card);
        A2ATask started = turnPage(TaskState.WORKING, 1, 1, false);
        when(service.sendMessage(anyString(), any(), any(), any()))
                .thenReturn(SendResult.ofTask(started));
        Task task = task(Map.of("agentUrl", "http://agent", "traceMode", "turns", "text", "test"));
        assertEquals(1L, invokeOutput(workers, task).getTraceCursor());

        when(service.getTask(
                        anyString(),
                        eq("agent-task-1"),
                        any(),
                        any(),
                        eq(Map.of(A2AWorkers.TURN_HISTORY, Map.of("after", 1L)))))
                .thenThrow(new A2AException("temporary disconnect"))
                .thenReturn(turnPage(TaskState.COMPLETED, 2, 11, true));
        assertEquals(1L, invokeOutput(workers, task).getTraceCursor());
        TaskResult backlog = invoke(workers, task);
        assertEquals(TaskResult.Status.IN_PROGRESS, backlog.getStatus());
        assertEquals(0, backlog.getLogs().size());
        assertEquals(11, ((List<?>) backlog.getOutputData().get("turnEvents")).size());
        assertEquals(11L, backlog.getOutputData().get("traceCursor"));

        when(service.getTask(
                        anyString(),
                        eq("agent-task-1"),
                        any(),
                        any(),
                        eq(Map.of(A2AWorkers.TURN_HISTORY, Map.of("after", 11L)))))
                .thenReturn(turnPage(TaskState.COMPLETED, 12, 12, false));
        TaskResult last = invoke(workers, task);
        assertEquals(TaskResult.Status.COMPLETED, last.getStatus());
        assertEquals(0, last.getLogs().size());
        assertEquals(12, ((List<?>) last.getOutputData().get("turnEvents")).size());
        assertEquals(12L, last.getOutputData().get("traceCursor"));
        assertEquals("done", last.getOutputData().get("text"));
    }

    @Test
    void rejectsAGapWithoutChangingTurnOutputOrAdvancingTheCursor() {
        Task task = task(Map.of("agentUrl", "http://agent", "traceMode", "turns"));
        task.getOutputData().put("taskId", "agent-task-1");
        task.getOutputData().put("traceCursor", 3L);
        when(service.getTask(anyString(), anyString(), any(), any(), any()))
                .thenReturn(turnPage(TaskState.COMPLETED, 5, 6, false));
        TaskResult result = invoke(workers, task);
        assertEquals(TaskResult.Status.FAILED_WITH_TERMINAL_ERROR, result.getStatus());
        assertEquals(3L, result.getOutputData().get("traceCursor"));
        assertEquals(0, result.getLogs().size());
    }

    @Test
    void publishesConversationDuringPollingAndRetainsItOnTerminalOutput() {
        A2ATask first = agentTask(TaskState.WORKING, null);
        A2AMessage prompt = new A2AMessage();
        prompt.setMessageId("prompt");
        prompt.setRole("user");
        prompt.setParts(List.of(textPart("Build a CLI")));
        first.setHistory(List.of(prompt));
        A2ATask second = agentTask(TaskState.WORKING, null);
        A2AMessage reply = new A2AMessage();
        reply.setMessageId("reply");
        reply.setRole("agent");
        reply.setParts(List.of(textPart("Built the CLI")));
        second.setHistory(List.of(reply));
        when(service.sendMessage(anyString(), any(), any(), any()))
                .thenReturn(SendResult.ofTask(first));
        when(service.getTask(anyString(), eq("agent-task-1"), any(), any()))
                .thenReturn(second, second, agentTask(TaskState.COMPLETED, "done"));
        Task task = task(Map.of("agentUrl", "http://agent", "text", "test"));
        assertEquals(List.of(prompt), invokeOutput(workers, task).getTask().getHistory());
        for (int i = 0; i < 3; i++) {
            assertEquals(
                    List.of(prompt, reply), invokeOutput(workers, task).getTask().getHistory());
        }
    }

    @Test
    void groupsInterleavedEventsBySourceTurnAcrossOutputUpdates() {
        Task task = task(Map.of("agentUrl", "http://agent", "traceMode", "turns"));
        task.getOutputData().put("taskId", "agent-task-1");
        A2ATask started = agentTask(TaskState.WORKING, null);
        A2ATask done = agentTask(TaskState.COMPLETED, "artifact");
        String timestamp = "2026-01-01T00:00:00Z";
        started.setMetadata(
                Map.of(
                        A2AWorkers.TURN_HISTORY,
                        Map.of(
                                "hasMore",
                                false,
                                "events",
                                List.of(
                                        Map.of(
                                                "turnId",
                                                "a",
                                                "sequence",
                                                1,
                                                "timestamp",
                                                timestamp,
                                                "kind",
                                                "prompt",
                                                "text",
                                                "Hello"),
                                        Map.of(
                                                "turnId",
                                                "b",
                                                "sequence",
                                                2,
                                                "timestamp",
                                                timestamp,
                                                "kind",
                                                "prompt",
                                                "text",
                                                "Build")))));
        done.setMetadata(
                Map.of(
                        A2AWorkers.TURN_HISTORY,
                        Map.of(
                                "hasMore",
                                false,
                                "events",
                                List.of(
                                        Map.of(
                                                "turnId",
                                                "a",
                                                "sequence",
                                                3,
                                                "timestamp",
                                                timestamp,
                                                "kind",
                                                "reply",
                                                "text",
                                                "Done")))));
        when(service.getTask(anyString(), anyString(), any(), any(), any()))
                .thenReturn(started, done);
        assertEquals(2, invokeOutput(workers, task).getTurns().size());
        var result = invokeOutput(workers, task);
        assertEquals("artifact", result.getText());
        assertEquals("a", result.getTurns().get(0).get("turnId"));
        assertEquals(2, ((List<?>) result.getTurns().get(0).get("events")).size());
        assertEquals("b", result.getTurns().get(1).get("turnId"));
        assertEquals(1, ((List<?>) result.getTurns().get(1).get("events")).size());
    }

    private A2ATask turnPage(String state, int first, int last, boolean more) {
        A2ATask task = agentTask(state, "done");
        var events =
                IntStream.rangeClosed(first, last)
                        .mapToObj(
                                seq ->
                                        Map.of(
                                                "sequence",
                                                seq,
                                                "text",
                                                "Read file",
                                                "timestamp",
                                                "2026-01-01T00:00:00Z"))
                        .toList();
        task.setMetadata(
                Map.of(A2AWorkers.TURN_HISTORY, Map.of("events", events, "hasMore", more)));
        return task;
    }

    @Test
    void subsequentInvocationPollsUntilComplete() {
        Task task = task(Map.of("agentUrl", "http://agent"));
        task.getOutputData().put("taskId", "agent-task-1");
        when(service.getTask(anyString(), eq("agent-task-1"), any(), any()))
                .thenReturn(agentTask(TaskState.COMPLETED, "done"));

        TaskResult result = invoke(workers, task);

        assertEquals(TaskResult.Status.COMPLETED, result.getStatus());
        assertEquals("done", result.getOutputData().get("text"));
    }

    @Test
    void subsequentInvocationKeepsPollingWhileWorking() {
        Task task = task(Map.of("agentUrl", "http://agent"));
        task.getOutputData().put("taskId", "agent-task-1");
        when(service.getTask(anyString(), eq("agent-task-1"), any(), any()))
                .thenReturn(agentTask(TaskState.WORKING, null));

        TaskResult result = invoke(workers, task);

        assertEquals(TaskResult.Status.IN_PROGRESS, result.getStatus());
    }

    @Test
    void inputRequiredCompletesAndSurfacesQuestion() {
        A2ATask agentTask = agentTask(TaskState.INPUT_REQUIRED, null);
        A2AMessage question = new A2AMessage();
        question.setParts(List.of(textPart("Which currency?")));
        agentTask.getStatus().setMessage(question);
        when(service.sendMessage(anyString(), any(), any(), any()))
                .thenReturn(SendResult.ofTask(agentTask));

        TaskResult result =
                invoke(workers, task(Map.of("agentUrl", "http://agent", "text", "convert")));

        assertEquals(TaskResult.Status.COMPLETED, result.getStatus());
        assertEquals(TaskState.INPUT_REQUIRED, result.getOutputData().get("state"));
        assertEquals("Which currency?", result.getOutputData().get("text"));
        assertEquals("agent-task-1", result.getOutputData().get("taskId"));
        assertEquals("ctx-1", result.getOutputData().get("contextId"));
    }

    @Test
    void turnsModeWithStreamingIsRejectedTerminally() {
        Task task =
                task(
                        Map.of(
                                "agentUrl", "http://agent",
                                "text", "hi",
                                "traceMode", "turns",
                                "streaming", true));
        TaskResult result = invoke(workers, task);
        assertEquals(TaskResult.Status.FAILED_WITH_TERMINAL_ERROR, result.getStatus());
    }

    @Test
    void turnsModeWithPushNotificationIsRejectedTerminally() {
        Task task =
                task(
                        Map.of(
                                "agentUrl", "http://agent",
                                "text", "hi",
                                "traceMode", "turns",
                                "pushNotification", true));
        TaskResult result = invoke(workers, task);
        assertEquals(TaskResult.Status.FAILED_WITH_TERMINAL_ERROR, result.getStatus());
    }

    @Test
    void missingAgentUrlFailsTerminally() {
        TaskResult result = invoke(workers, task(Map.of("text", "hi")));

        assertEquals(TaskResult.Status.FAILED_WITH_TERMINAL_ERROR, result.getStatus());
    }

    @Test
    void nonRetryableErrorFailsTerminally() {
        when(service.sendMessage(anyString(), any(), any(), any()))
                .thenThrow(new NonRetryableException("method not found"));

        TaskResult result = invoke(workers, task(Map.of("agentUrl", "http://agent", "text", "hi")));

        assertEquals(TaskResult.Status.FAILED_WITH_TERMINAL_ERROR, result.getStatus());
    }

    @Test
    void retryableErrorFails() {
        when(service.sendMessage(anyString(), any(), any(), any()))
                .thenThrow(new A2AException("transient"));

        TaskResult result = invoke(workers, task(Map.of("agentUrl", "http://agent", "text", "hi")));

        assertEquals(TaskResult.Status.FAILED, result.getStatus());
    }

    @Test
    void cancellationPropagatesToRemote() {
        Task task = task(Map.of("agentUrl", "http://agent"));
        task.getOutputData().put("taskId", "agent-task-1");
        when(service.cancelTask(anyString(), eq("agent-task-1"), any()))
                .thenReturn(agentTask(TaskState.CANCELED, null));

        workers.cancel(task, "workflow canceled");

        verify(service).cancelTask(eq("http://agent"), eq("agent-task-1"), any());
    }

    @Test
    void streamingUsesStreamAndCompletes() {
        when(service.streamMessage(anyString(), any(), any(), any(), anyLong()))
                .thenReturn(SendResult.ofTask(agentTask(TaskState.COMPLETED, "streamed")));

        TaskResult result =
                invoke(
                        workers,
                        task(
                                Map.of(
                                        "agentUrl",
                                        "http://agent",
                                        "text",
                                        "convert",
                                        "streaming",
                                        true)));

        assertEquals(TaskResult.Status.COMPLETED, result.getStatus());
        assertEquals("streamed", result.getOutputData().get("text"));
        verify(service).streamMessage(anyString(), any(), any(), any(), anyLong());
    }
}
