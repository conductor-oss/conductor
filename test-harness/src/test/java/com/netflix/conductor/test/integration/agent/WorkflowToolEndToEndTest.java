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

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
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
import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.tasks.TaskResult;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.common.run.Workflow;
import com.netflix.conductor.core.execution.AsyncSystemTaskExecutor;
import com.netflix.conductor.core.execution.StartWorkflowInput;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.core.execution.tasks.SystemTaskRegistry;
import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask;
import com.netflix.conductor.dao.QueueDAO;
import com.netflix.conductor.service.ExecutionService;
import com.netflix.conductor.service.MetadataService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Workflow tools against real persistence (Redis): the call task starts the workflow, a failed
 * workflow is retried from its failed task, and terminating the agent terminates the workflow it
 * started. The workflow tool system tasks run directly in a plain workflow, so no LLM is needed.
 */
@SpringBootTest(classes = ConductorTestApp.class)
@Tag("agentspan-deterministic-e2e")
@TestPropertySource(
        locations = "classpath:application-integrationtest.properties",
        properties = {
            "conductor.db.type=redis_standalone",
            "conductor.queue.type=redis_standalone",
            "conductor.app.sweeperThreadCount=1",
            "conductor.app.sweeper.sweepBatchSize=10",
            "conductor.integrations.ai.enabled=true"
        })
class WorkflowToolEndToEndTest {

    private static final String CALL = "AGENT_WORKFLOW_TOOL";
    private static final String WAIT = "AGENT_WORKFLOW_WAIT";
    private static final String STEP = "wt_e2e_step";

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
        registry.add("conductor.redis.workflow-namespace-prefix", () -> "workflow-tool-e2e");
        registry.add("conductor.redis.queue-namespace-prefix", () -> "workflow-tool-e2e");
        registry.add(
                "conductor.redis.hosts",
                () -> "localhost:" + REDIS.getFirstMappedPort() + ":us-east-1c");
        registry.add(
                "conductor.redis-lock.serverAddress",
                () -> "redis://localhost:" + REDIS.getFirstMappedPort());
    }

    @Autowired private MetadataService metadataService;
    @Autowired private WorkflowExecutor workflowExecutor;
    @Autowired private ExecutionService executionService;
    @Autowired private QueueDAO queueDAO;
    @Autowired private AsyncSystemTaskExecutor asyncSystemTaskExecutor;

    @Autowired
    @Qualifier(SystemTaskRegistry.ASYNC_SYSTEM_TASKS_QUALIFIER)
    private java.util.Set<WorkflowSystemTask> asyncSystemTasks;

    @Test
    void aFailedStartedWorkflowIsRetriedFromItsFailedTaskAndTheWaitGetsItsResult() {
        String child = registerChild();
        String parent = registerParent(child, 1);
        String parentId = start(parent);

        String childId = awaitStartedWorkflow(parentId);
        // The child's first step is scheduled when the child is decided, not when it starts.
        await(() -> stepCount(childId) == 1, parentId, childId);
        completeStep(childId, TaskResult.Status.FAILED);
        await(() -> stepCount(childId) == 2, parentId, childId);
        completeStep(childId, TaskResult.Status.COMPLETED);
        await(() -> isTerminal(parentId), parentId, childId);

        Workflow parentRun = executionService.getExecutionStatus(parentId, true);
        assertEquals(Workflow.WorkflowStatus.COMPLETED, parentRun.getStatus());
        Map<String, Object> waitOutput = lastTask(parentRun, WAIT).getOutputData();
        assertEquals("COMPLETED", waitOutput.get("status"));
        assertEquals(Map.of("done", true), waitOutput.get("output"));
        assertEquals(Map.of(childId, 1), waitOutput.get("autoRetries"));

        // The retry continued the same workflow from its failed task.
        Workflow childRun = executionService.getExecutionStatus(childId, true);
        assertEquals(Workflow.WorkflowStatus.COMPLETED, childRun.getStatus());
        List<Task.Status> steps =
                childRun.getTasks().stream()
                        .filter(task -> STEP.equals(task.getTaskType()))
                        .map(Task::getStatus)
                        .toList();
        assertEquals(List.of(Task.Status.FAILED, Task.Status.COMPLETED), steps);
    }

    @Test
    void terminatingTheAgentTerminatesTheWorkflowItStarted() {
        String child = registerChild();
        String parent = registerParent(child, 0);
        String parentId = start(parent);
        String childId = awaitStartedWorkflow(parentId);

        workflowExecutor.terminateWorkflow(parentId, "stopped by the test");

        Awaitility.await()
                .atMost(30, TimeUnit.SECONDS)
                .pollInterval(250, TimeUnit.MILLISECONDS)
                .until(() -> isTerminal(childId));
        Workflow childRun = executionService.getExecutionStatus(childId, true);
        assertEquals(Workflow.WorkflowStatus.TERMINATED, childRun.getStatus());
        assertEquals(
                "Agent workflow " + parentId + " ended as TERMINATED: stopped by the test",
                childRun.getReasonForIncompletion());
    }

    // ── engine helpers ─────────────────────────────────────────────────────

    /** Runs the parent until its call task returned the started workflow's handle. */
    private String awaitStartedWorkflow(String parentId) {
        await(
                () -> {
                    Task call = lastTask(executionService.getExecutionStatus(parentId, true), CALL);
                    return call != null && call.getStatus() == Task.Status.COMPLETED;
                },
                parentId,
                null);
        Task call = lastTask(executionService.getExecutionStatus(parentId, true), CALL);
        String childId = (String) call.getOutputData().get("workflowId");
        assertNotNull(childId, "the call task returns the started workflow id");
        assertEquals("RUNNING", call.getOutputData().get("status"));
        return childId;
    }

    /**
     * Decides both workflows and runs the workflow tool tasks that are due, until the check holds.
     */
    private void await(
            java.util.concurrent.Callable<Boolean> check, String parentId, String childId) {
        Awaitility.await()
                .atMost(90, TimeUnit.SECONDS)
                .pollInterval(250, TimeUnit.MILLISECONDS)
                .until(
                        () -> {
                            workflowExecutor.decide(parentId);
                            if (childId != null) {
                                workflowExecutor.decide(childId);
                            }
                            drainQueue(CALL);
                            drainQueue(WAIT);
                            return check.call();
                        });
    }

    private void drainQueue(String taskType) {
        WorkflowSystemTask task = systemTask(taskType);
        queueDAO.pop(taskType, 5, 0)
                .forEach(taskId -> asyncSystemTaskExecutor.execute(task, taskId));
    }

    private WorkflowSystemTask systemTask(String taskType) {
        return asyncSystemTasks.stream()
                .filter(task -> taskType.equals(task.getTaskType()))
                .findFirst()
                .orElseThrow(
                        () ->
                                new IllegalStateException(
                                        taskType + " system task is not registered"));
    }

    /** Completes the child's scheduled step the way a worker would. */
    private void completeStep(String childId, TaskResult.Status status) {
        Task step = lastTask(executionService.getExecutionStatus(childId, true), STEP);
        assertNotNull(step, "the child has a step to complete");
        TaskResult result = new TaskResult();
        result.setTaskId(step.getTaskId());
        result.setWorkflowInstanceId(childId);
        result.setStatus(status);
        result.setOutputData(Map.of("done", status == TaskResult.Status.COMPLETED));
        workflowExecutor.updateTask(result);
    }

    private long stepCount(String childId) {
        return executionService.getExecutionStatus(childId, true).getTasks().stream()
                .filter(task -> STEP.equals(task.getTaskType()))
                .count();
    }

    private boolean isTerminal(String workflowId) {
        Workflow workflow = executionService.getExecutionStatus(workflowId, false);
        return workflow != null && workflow.getStatus().isTerminal();
    }

    private static Task lastTask(Workflow workflow, String taskType) {
        if (workflow == null || workflow.getTasks() == null) {
            return null;
        }
        return workflow.getTasks().stream()
                .filter(task -> taskType.equals(task.getTaskType()))
                .reduce((first, second) -> second)
                .orElse(null);
    }

    private String start(String name) {
        StartWorkflowInput input = new StartWorkflowInput();
        input.setName(name);
        input.setVersion(1);
        input.setWorkflowInput(Map.of());
        return workflowExecutor.startWorkflow(input);
    }

    // ── registration ────────────────────────────────────────────────────────

    /** A workflow with one worker step, completed by the test. */
    private String registerChild() {
        TaskDef stepDef = new TaskDef(STEP);
        stepDef.setRetryCount(0);
        stepDef.setTimeoutSeconds(300);
        stepDef.setResponseTimeoutSeconds(300);
        metadataService.registerTaskDef(List.of(stepDef));

        WorkflowTask step = new WorkflowTask();
        step.setName(STEP);
        step.setTaskReferenceName("step");
        step.setType("SIMPLE");

        WorkflowDef def = new WorkflowDef();
        def.setName(uniqueName("wt_e2e_child"));
        def.setVersion(1);
        def.setSchemaVersion(2);
        def.setOwnerEmail("e2e@example.com");
        def.setTasks(List.of(step));
        def.setOutputParameters(Map.of("done", "${step.output.done}"));
        metadataService.registerWorkflowDef(def);
        return def.getName();
    }

    /** A plain workflow that runs a workflow tool call, then waits for the started workflow. */
    private String registerParent(String child, int autoRetryCount) {
        WorkflowTask call = new WorkflowTask();
        call.setName("agent_workflow_tool");
        call.setTaskReferenceName("call");
        call.setType(CALL);
        call.setInputParameters(
                Map.of(
                        "workflowName",
                        child,
                        "version",
                        1,
                        "workflowInput",
                        Map.of(),
                        "syncWaitSeconds",
                        0,
                        "autoRetryCount",
                        autoRetryCount,
                        "autoRetryDelaySeconds",
                        0));
        call.setTaskDefinition(inlineDef("agent_workflow_tool"));

        WorkflowTask wait = new WorkflowTask();
        wait.setName("agent_workflow_wait");
        wait.setTaskReferenceName("wait");
        wait.setType(WAIT);
        wait.setInputParameters(
                Map.of("workflowId", "${call.output.workflowId}", "timeoutSeconds", 120));
        wait.setTaskDefinition(inlineDef("agent_workflow_wait"));

        WorkflowDef def = new WorkflowDef();
        def.setName(uniqueName("wt_e2e_parent"));
        def.setVersion(1);
        def.setSchemaVersion(2);
        def.setOwnerEmail("e2e@example.com");
        def.setTasks(List.of(call, wait));
        metadataService.registerWorkflowDef(def);
        return def.getName();
    }

    private static TaskDef inlineDef(String name) {
        TaskDef def = new TaskDef(name);
        def.setRetryCount(0);
        return def;
    }

    private static String uniqueName(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().replace('-', '_');
    }
}
