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
package com.netflix.conductor.test.integration.agent;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.awaitility.Awaitility;
import org.conductoross.conductor.ai.agentspan.runtime.service.AgentService;
import org.conductoross.conductor.common.metadata.agent.AgentConfig;
import org.conductoross.conductor.common.metadata.agent.AgentStartRequest;
import org.conductoross.conductor.common.metadata.agent.ToolConfig;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import com.netflix.conductor.ConductorTestApp;
import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskResult;
import com.netflix.conductor.common.run.Workflow;
import com.netflix.conductor.core.execution.AsyncSystemTaskExecutor;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.core.execution.tasks.SystemTaskRegistry;
import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask;
import com.netflix.conductor.dao.QueueDAO;
import com.netflix.conductor.service.ExecutionService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A retried agent LLM call, checked on the real engine. The model called a tool, the tool ran, and
 * the next LLM call failed with a provider error. The engine retries that call, and the retry must
 * still give the model its tool call and the tool result. Without them, the model can call the tool
 * again, and the tool's side effects run twice.
 *
 * <p>The test scripts the model's turns and serves the tool task itself, through the server's own
 * services. It needs no provider key, only Redis.
 */
@Tag("agentspan-deterministic-e2e")
@SpringBootTest(classes = ConductorTestApp.class)
@TestPropertySource(
        locations = "classpath:application-integrationtest.properties",
        properties = {
            "conductor.db.type=redis_standalone",
            "conductor.queue.type=redis_standalone",
            "conductor.app.sweeperThreadCount=1",
            "conductor.app.sweeper.sweepBatchSize=10",
            "conductor.app.sweeper.queuePopTimeout=10",
            "conductor.integrations.ai.enabled=true"
        })
class AgentLlmRetryEndToEndTest {

    private static final String MODEL = "openai/gpt-4o-mini";
    private static final String WORKER_ID = "llm-retry-test";
    private static final String TOOL_RESULT = "ORDER-42-SHIPPED";

    @SuppressWarnings("resource")
    private static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:6.2-alpine"))
                    .withExposedPorts(6379);

    static {
        REDIS.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("conductor.redis.availability-zone", () -> "us-east-1c");
        registry.add("conductor.redis.data-center-region", () -> "us-east-1");
        registry.add("conductor.redis.workflow-namespace-prefix", () -> "llm-retry");
        registry.add("conductor.redis.queue-namespace-prefix", () -> "llm-retry");
        registry.add(
                "conductor.redis.hosts",
                () -> "localhost:" + REDIS.getFirstMappedPort() + ":us-east-1c");
        registry.add(
                "conductor.redis-lock.serverAddress",
                () -> "redis://localhost:" + REDIS.getFirstMappedPort());
    }

    @Autowired private AgentService agentService;
    @Autowired private WorkflowExecutor workflowExecutor;
    @Autowired private ExecutionService executionService;
    @Autowired private QueueDAO queueDAO;
    @Autowired private AsyncSystemTaskExecutor asyncSystemTaskExecutor;

    @Autowired
    @Qualifier(SystemTaskRegistry.ASYNC_SYSTEM_TASKS_QUALIFIER)
    private Set<WorkflowSystemTask> asyncSystemTasks;

    @Test
    void retriedLlmCallStillGetsTheToolCallAndItsResult() {
        String tool = makeName("orders");
        Workers workers = new Workers().add(tool, Map.of("result", TOOL_RESULT));
        String run = startAgent(tool, "Look up order 42");

        completeScriptedLlm(
                runToNextLlmCall(run, workers),
                Map.of(
                        "finishReason",
                        "TOOL_CALLS",
                        "result",
                        "",
                        "toolCalls",
                        List.of(
                                Map.of(
                                        "taskReferenceName",
                                        "call_1",
                                        "name",
                                        tool,
                                        "type",
                                        "SIMPLE",
                                        "inputParameters",
                                        Map.of("id", "42")))));
        Task first = runToNextLlmCall(run, workers);
        assertNotNull(first, "the model must get the tool result: " + statusOf(run));
        assertTrue(
                readMessages(first).contains(TOOL_RESULT),
                "precondition: the first attempt has the tool result: " + readMessages(first));

        failScriptedLlm(first, "the provider timed out");
        Task retried = runToNextLlmCall(run, workers);

        assertNotNull(retried, "the engine must retry the LLM call: " + statusOf(run));
        assertNotEquals(first.getTaskId(), retried.getTaskId(), "expected a new attempt");
        String messages = readMessages(retried);
        assertTrue(
                messages.contains(TOOL_RESULT),
                "the retried call lost the tool result: " + messages);
        assertTrue(messages.contains(tool), "the retried call lost the tool call: " + messages);
        assertEquals(1, workers.runsOf(tool), "the tool may run only once");
    }

    // ── Engine driver ──────────────────────────────────────────────────────────

    /** Deploys and starts an agent with one worker tool. Returns the execution id. */
    private String startAgent(String tool, String prompt) {
        String name = makeName("agent");
        ToolConfig toolConfig =
                ToolConfig.builder()
                        .name(tool)
                        .description("Test tool " + tool)
                        .toolType("worker")
                        .build();
        agentService.deploy(
                AgentStartRequest.builder()
                        .agentConfig(
                                AgentConfig.builder()
                                        .name(name)
                                        .model(MODEL)
                                        .tools(List.of(toolConfig))
                                        .guardrails(List.of())
                                        .maxTurns(10)
                                        .build())
                        .build());
        return agentService
                .start(AgentStartRequest.builder().name(name).prompt(prompt).build())
                .getExecutionId();
    }

    /**
     * Runs the engine and serves the tool tasks until the agent schedules its next LLM call.
     * Returns that task, or null when the run ends first.
     */
    private Task runToNextLlmCall(String workflowId, Workers workers) {
        AtomicReference<Task> next = new AtomicReference<>();
        Awaitility.await()
                .atMost(30, TimeUnit.SECONDS)
                .pollInterval(100, TimeUnit.MILLISECONDS)
                .until(
                        () -> {
                            drainAsyncSystemTasksExceptLlm();
                            serveWorkerTasks(workers);
                            workflowExecutor.decide(workflowId);
                            Workflow workflow =
                                    executionService.getExecutionStatus(workflowId, true);
                            if (workflow == null || workflow.getTasks() == null) {
                                return false;
                            }
                            Optional<Task> scheduled =
                                    workflow.getTasks().stream()
                                            .filter(
                                                    t ->
                                                            "LLM_CHAT_COMPLETE"
                                                                    .equals(t.getTaskType()))
                                            .filter(t -> t.getStatus() == Task.Status.SCHEDULED)
                                            .reduce((first, second) -> second);
                            if (scheduled.isPresent()) {
                                next.set(scheduled.get());
                                return true;
                            }
                            return workflow.getStatus().isTerminal();
                        });
        return next.get();
    }

    private void completeScriptedLlm(Task llm, Map<String, Object> output) {
        assertNotNull(llm, "expected a scheduled LLM call");
        TaskResult result = new TaskResult();
        result.setTaskId(llm.getTaskId());
        result.setWorkflowInstanceId(llm.getWorkflowInstanceId());
        result.setStatus(TaskResult.Status.COMPLETED);
        result.setOutputData(output);
        workflowExecutor.updateTask(result);
    }

    /** Fails an LLM call as a provider error would: the engine retries it. */
    private void failScriptedLlm(Task llm, String reason) {
        TaskResult result = new TaskResult();
        result.setTaskId(llm.getTaskId());
        result.setWorkflowInstanceId(llm.getWorkflowInstanceId());
        result.setStatus(TaskResult.Status.FAILED);
        result.setReasonForIncompletion(reason);
        workflowExecutor.updateTask(result);
    }

    /** Polls and completes the tool tasks, server side, as a worker would. */
    private void serveWorkerTasks(Workers workers) {
        for (String taskType : workers.taskTypes()) {
            for (Task task : executionService.poll(taskType, WORKER_ID, 10, 0)) {
                TaskResult result = new TaskResult(task);
                result.setStatus(TaskResult.Status.COMPLETED);
                result.setOutputData(workers.run(taskType));
                workflowExecutor.updateTask(result);
            }
        }
    }

    private void drainAsyncSystemTasksExceptLlm() {
        for (WorkflowSystemTask task : asyncSystemTasks) {
            if ("LLM_CHAT_COMPLETE".equals(task.getTaskType())) {
                continue;
            }
            for (String taskId : queueDAO.pop(task.getTaskType(), 5, 0)) {
                asyncSystemTaskExecutor.execute(task, taskId);
            }
        }
    }

    private Workflow.WorkflowStatus statusOf(String workflowId) {
        return executionService.getExecutionStatus(workflowId, false).getStatus();
    }

    private static String makeName(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().replace('-', '_');
    }

    /** The messages that the scheduled LLM call will send to the model. */
    private static String readMessages(Task llm) {
        return String.valueOf(llm.getInputData().get("messages"));
    }

    /** The tool tasks the test serves, each with a fixed output, and how often each one ran. */
    private static final class Workers {

        private final Map<String, Map<String, Object>> outputs = new LinkedHashMap<>();
        private final Map<String, List<Boolean>> runs = new ConcurrentHashMap<>();

        Workers add(String taskType, Map<String, Object> output) {
            outputs.put(taskType, output);
            runs.put(taskType, new CopyOnWriteArrayList<>());
            return this;
        }

        Set<String> taskTypes() {
            return outputs.keySet();
        }

        Map<String, Object> run(String taskType) {
            runs.get(taskType).add(Boolean.TRUE);
            return outputs.get(taskType);
        }

        int runsOf(String taskType) {
            return runs.get(taskType).size();
        }
    }
}
