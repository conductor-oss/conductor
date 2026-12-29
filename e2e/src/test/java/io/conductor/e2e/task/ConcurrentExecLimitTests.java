/*
 * Copyright 2022 Conductor Authors.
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
package io.conductor.e2e.task;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.commons.compress.utils.IOUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.client.exception.ConductorClientException;
import com.netflix.conductor.client.http.MetadataClient;
import com.netflix.conductor.client.http.TaskClient;
import com.netflix.conductor.client.http.WorkflowClient;
import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.tasks.TaskResult;
import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.common.metadata.workflow.StartWorkflowRequest;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.common.run.SearchResult;
import com.netflix.conductor.common.run.Workflow;
import com.netflix.conductor.common.run.WorkflowSummary;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.conductor.e2e.util.ApiUtil;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

@Slf4j
public class ConcurrentExecLimitTests {

    static WorkflowClient workflowClient;
    static TaskClient taskClient;
    static MetadataClient metadataClient;

    static ObjectMapper objectMapper;

    @BeforeAll
    public static void init() {
        workflowClient = ApiUtil.WORKFLOW_CLIENT;
        metadataClient = ApiUtil.METADATA_CLIENT;
        taskClient = ApiUtil.TASK_CLIENT;
        objectMapper = new ObjectMapperProvider().getObjectMapper();
    }

    private void terminateExistingRunningWorkflows(String workflowName) {
        // clean up first
        SearchResult<WorkflowSummary> found =
                workflowClient.search(
                        "workflowType IN (" + workflowName + ") AND status IN (RUNNING)");
        System.out.println(
                "Found " + found.getResults().size() + " running workflows to be cleaned up");
        found.getResults()
                .forEach(
                        workflowSummary -> {
                            try {
                                System.out.println(
                                        "[ConcurrentExecLimit] Going to terminate "
                                                + workflowSummary.getWorkflowId()
                                                + " with status "
                                                + workflowSummary.getStatus());
                                workflowClient.terminateWorkflow(
                                        workflowSummary.getWorkflowId(),
                                        "terminate - ConcurrentExecLimit test");
                            } catch (Exception e) {
                                if (!(e instanceof ConductorClientException)) {
                                    throw e;
                                }
                            }
                        });
    }

    @SneakyThrows
    protected static String getResourceAsString(String classpathResource) {
        InputStream stream =
                ConcurrentExecLimitTests.class
                        .getClassLoader()
                        .getResourceAsStream(classpathResource);
        byte[] data = IOUtils.toByteArray(stream);
        return new String(data);
    }

    @Test
    @DisplayName("Check concurrent exec limit test")
    public void testTerminateForDataInconsistency() {
        String workflowName = "exec_limit_check";
        String taskName = "exec_limit";

        terminateExistingRunningWorkflows(workflowName);

        try {
            WorkflowDef workflowDef =
                    objectMapper.readValue(
                            getResourceAsString("exec_limit_workflow.json"), WorkflowDef.class);
            metadataClient.updateWorkflowDefs(java.util.List.of(workflowDef));
            TaskDef tasKDef = new TaskDef(taskName);
            tasKDef.setOwnerEmail("test@conductor.io");
            tasKDef.setConcurrentExecLimit(2);
            metadataClient.registerTaskDefs(List.of(tasKDef));
        } catch (IOException e) {
            log.error("Failed to read and register workflow", e);
        }

        StartWorkflowRequest startWorkflowRequest = new StartWorkflowRequest();
        startWorkflowRequest.setName(workflowName);
        startWorkflowRequest.setVersion(1);

        String workflowId = workflowClient.startWorkflow(startWorkflowRequest);
        workflowClient.getWorkflow(workflowId, true);

        // With default taskExecutionPostponeDuration=60s, the 6-task fork needs up to ~180s to
        // complete.
        // To speed up, set conductor.app.taskExecutionPostponeDuration=10s in server config.
        await().atMost(180, TimeUnit.SECONDS)
                .pollInterval(500, TimeUnit.MILLISECONDS)
                .untilAsserted(
                        () -> {
                            try {
                                List<Task> task =
                                        taskClient.batchPollTasksByTaskType(
                                                taskName, "worker", 10, 1000);
                                if (task != null) {
                                    System.out.println("Got " + task.size() + " tasks...");
                                    assertTrue(task.size() <= 2);
                                    task.forEach(
                                            task1 -> {
                                                taskClient.updateTaskSync(
                                                        workflowId,
                                                        task1.getReferenceTaskName(),
                                                        TaskResult.Status.COMPLETED,
                                                        Map.of("updatedBy", "e2e"));
                                            });
                                }
                                assertEquals(
                                        Workflow.WorkflowStatus.COMPLETED,
                                        workflowClient.getWorkflow(workflowId, false).getStatus());
                            } catch (Exception e) {
                                if (!(e instanceof ConductorClientException)) {
                                    throw e;
                                }
                            }
                        });
    }

    /**
     * Reproduces the bug fixed by PR conductor-oss/conductor#1105.
     *
     * <p>Sequence:
     *
     * <ol>
     *   <li>Register a task with {@code concurrentExecLimit=1}; workflow forks two tasks of that
     *       type.
     *   <li>Poll once → get task A. A goes IN_PROGRESS and occupies the only slot.
     *   <li>Poll again → empty (B fails {@code exceedsInProgressLimit} and gets postponed for
     *       {@code conductor.app.taskExecutionPostponeDuration} seconds — 60s by default).
     *   <li>Complete A; the slot is now free.
     *   <li>Poll for B and measure the wait.
     * </ol>
     *
     * <p>Post-fix: B is pollable within a couple seconds because terminal completion of A peeks the
     * queue and resets B's offset to {@code now}. Pre-fix: B remains postponed for ~the postpone
     * duration.
     */
    @Test
    @DisplayName("Postponed task should be released when concurrencyLimit slot frees")
    public void testPostponedTaskReleasedOnSlotFree() throws Exception {
        String workflowName = "concurrency_wakeup_check";
        String taskName = "concurrency_wakeup";

        terminateExistingRunningWorkflows(workflowName);

        TaskDef taskDef = new TaskDef(taskName);
        taskDef.setOwnerEmail("test@conductor.io");
        taskDef.setRetryCount(0);
        taskDef.setConcurrentExecLimit(1);
        metadataClient.registerTaskDefs(List.of(taskDef));

        WorkflowTask branchA = new WorkflowTask();
        branchA.setName(taskName);
        branchA.setTaskReferenceName(taskName + "_a");
        branchA.setWorkflowTaskType(TaskType.SIMPLE);

        WorkflowTask branchB = new WorkflowTask();
        branchB.setName(taskName);
        branchB.setTaskReferenceName(taskName + "_b");
        branchB.setWorkflowTaskType(TaskType.SIMPLE);

        WorkflowTask forkTask = new WorkflowTask();
        forkTask.setName("fork");
        forkTask.setTaskReferenceName("fork_ref");
        forkTask.setWorkflowTaskType(TaskType.FORK_JOIN);
        List<List<WorkflowTask>> forkBranches = new ArrayList<>();
        forkBranches.add(List.of(branchA));
        forkBranches.add(List.of(branchB));
        forkTask.setForkTasks(forkBranches);

        WorkflowTask joinTask = new WorkflowTask();
        joinTask.setName("join");
        joinTask.setTaskReferenceName("join_ref");
        joinTask.setWorkflowTaskType(TaskType.JOIN);
        joinTask.setJoinOn(List.of(taskName + "_a", taskName + "_b"));

        WorkflowDef workflowDef = new WorkflowDef();
        workflowDef.setName(workflowName);
        workflowDef.setOwnerEmail("test@conductor.io");
        workflowDef.setVersion(1);
        workflowDef.setTimeoutPolicy(WorkflowDef.TimeoutPolicy.ALERT_ONLY);
        workflowDef.setTimeoutSeconds(0);
        workflowDef.setTasks(List.of(forkTask, joinTask));
        // updateWorkflowDefs overwrites; registerWorkflowDef would 409 on re-runs.
        metadataClient.updateWorkflowDefs(List.of(workflowDef));

        StartWorkflowRequest start = new StartWorkflowRequest();
        start.setName(workflowName);
        start.setVersion(1);
        String workflowId = workflowClient.startWorkflow(start);
        log.info("Started workflow {} for concurrency wakeup test", workflowId);

        // Step 1: poll first task - should get exactly one because concurrentExecLimit=1.
        List<Task> first = pollUntilNonEmpty(taskName, 10);
        assertEquals(
                1,
                first.size(),
                "Expected exactly one task on first poll due to concurrentExecLimit=1");
        Task taskA = first.get(0);

        // Step 2: poll again - should be empty because B fails exceedsInProgressLimit and gets
        // postponed. Drain stragglers for a short window to ensure the postpone is firmly placed.
        long postponePlacedDeadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < postponePlacedDeadline) {
            List<Task> drain = taskClient.batchPollTasksByTaskType(taskName, "worker", 10, 500);
            if (drain != null && !drain.isEmpty()) {
                fail("Did not expect a second task while A is in progress: " + drain);
            }
        }

        // Step 3: complete A. This frees the slot and (post-fix) releases B's postpone.
        long completedAt = System.currentTimeMillis();
        taskClient.updateTaskSync(
                workflowId,
                taskA.getReferenceTaskName(),
                TaskResult.Status.COMPLETED,
                Map.of("updatedBy", "e2e"));
        log.info("Completed task A at t={}, now polling for B...", completedAt);

        // Step 4: B should now be pollable quickly. Allow 5s; pre-fix the bug forces ~60s.
        Task taskB = null;
        long deadline = completedAt + TimeUnit.SECONDS.toMillis(5);
        while (System.currentTimeMillis() < deadline) {
            List<Task> polled = taskClient.batchPollTasksByTaskType(taskName, "worker", 1, 500);
            if (polled != null && !polled.isEmpty()) {
                taskB = polled.get(0);
                break;
            }
        }
        long waitedMs = System.currentTimeMillis() - completedAt;
        log.info(
                "Polled for B for {} ms; got task={}",
                waitedMs,
                taskB != null ? taskB.getTaskId() : "<none>");
        assertNotNull(
                taskB,
                "Task B should be pollable within 5s of A completing, but no task was returned (waited "
                        + waitedMs
                        + " ms). This indicates the postpone offset was not reset when the "
                        + "concurrencyLimit slot was freed.");

        // Cleanup: complete B and let the workflow finish.
        taskClient.updateTaskSync(
                workflowId,
                taskB.getReferenceTaskName(),
                TaskResult.Status.COMPLETED,
                Map.of("updatedBy", "e2e"));
        await().atMost(20, TimeUnit.SECONDS)
                .pollInterval(500, TimeUnit.MILLISECONDS)
                .untilAsserted(
                        () ->
                                assertEquals(
                                        Workflow.WorkflowStatus.COMPLETED,
                                        workflowClient.getWorkflow(workflowId, false).getStatus()));
    }

    private List<Task> pollUntilNonEmpty(String taskName, int timeoutSecs) {
        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(timeoutSecs);
        while (System.currentTimeMillis() < deadline) {
            List<Task> polled = taskClient.batchPollTasksByTaskType(taskName, "worker", 1, 500);
            if (polled != null && !polled.isEmpty()) {
                return polled;
            }
        }
        return List.of();
    }

    /**
     * Verifies that failing an in-progress task frees its concurrency slot for both its immediate
     * retry and the competing fork branch.
     *
     * <p>The task definition permits one in-progress task and one immediate retry. The test
     * deliberately does not assume whether the limit admits the retry or the competing branch first
     * after failure. Instead, it proves that each admitted task is available within five seconds of
     * the preceding terminal update, identifies the retry through its lineage, and completes every
     * new task instance exactly once.
     */
    @Test
    @DisplayName("A failed task retry should release and recover its concurrency slot")
    public void testFailedTaskRetryReleasesAndRecoversConcurrencySlot() {
        String uniqueId = UUID.randomUUID().toString().replace("-", "");
        String taskName = "concurrency_recovery_task_" + uniqueId;
        String workflowName = "concurrency_recovery_workflow_" + uniqueId;
        String workflowId = null;

        try {
            TaskDef taskDef = new TaskDef(taskName);
            taskDef.setOwnerEmail("test@conductor.io");
            taskDef.setConcurrentExecLimit(1);
            taskDef.setRetryCount(1);
            taskDef.setRetryDelaySeconds(0);
            metadataClient.registerTaskDefs(List.of(taskDef));

            WorkflowTask branchA = new WorkflowTask();
            branchA.setName(taskName);
            branchA.setTaskReferenceName("retry_branch_a");
            branchA.setWorkflowTaskType(TaskType.SIMPLE);

            WorkflowTask branchB = new WorkflowTask();
            branchB.setName(taskName);
            branchB.setTaskReferenceName("retry_branch_b");
            branchB.setWorkflowTaskType(TaskType.SIMPLE);

            WorkflowTask forkTask = new WorkflowTask();
            forkTask.setName("fork");
            forkTask.setTaskReferenceName("retry_fork");
            forkTask.setWorkflowTaskType(TaskType.FORK_JOIN);
            forkTask.setForkTasks(List.of(List.of(branchA), List.of(branchB)));

            WorkflowTask joinTask = new WorkflowTask();
            joinTask.setName("join");
            joinTask.setTaskReferenceName("retry_join");
            joinTask.setWorkflowTaskType(TaskType.JOIN);
            joinTask.setJoinOn(
                    List.of(branchA.getTaskReferenceName(), branchB.getTaskReferenceName()));

            WorkflowDef workflowDef = new WorkflowDef();
            workflowDef.setName(workflowName);
            workflowDef.setOwnerEmail("test@conductor.io");
            workflowDef.setVersion(1);
            workflowDef.setTimeoutPolicy(WorkflowDef.TimeoutPolicy.ALERT_ONLY);
            workflowDef.setTimeoutSeconds(0);
            workflowDef.setTasks(List.of(forkTask, joinTask));
            // updateWorkflowDefs makes this UUID-scoped definition safe if a test retry reuses it.
            metadataClient.updateWorkflowDefs(List.of(workflowDef));

            StartWorkflowRequest start = new StartWorkflowRequest();
            start.setName(workflowName);
            start.setVersion(1);
            workflowId = workflowClient.startWorkflow(start);
            log.info("Started workflow {} for concurrency retry recovery test", workflowId);

            Task taskA = pollTaskWithin(taskName, System.currentTimeMillis(), 5);
            assertNotNull(taskA, "The first task must be pollable before the slot can be held");
            String competingReference =
                    taskA.getReferenceTaskName().equals(branchA.getTaskReferenceName())
                            ? branchB.getTaskReferenceName()
                            : branchA.getTaskReferenceName();

            // The other fork branch has been scheduled, but A owns the sole in-progress slot.
            // This poll is the control: it must not lease the competing branch while A is held.
            List<Task> blocked = taskClient.batchPollTasksByTaskType(taskName, "worker", 1, 1_000);
            assertTrue(
                    blocked == null || blocked.isEmpty(),
                    "The competing task must remain unavailable while A holds the only slot: "
                            + blocked);

            taskClient.updateTaskSync(
                    workflowId,
                    taskA.getReferenceTaskName(),
                    TaskResult.Status.FAILED,
                    Map.of("updatedBy", "e2e", "reason", "exercise retry slot recovery"));

            // Exactly two task instances remain to finish the fork: the failed task's retry and
            // the other branch. Each terminal completion must promptly wake the task admitted by
            // the limit, regardless of which one is admitted first.
            Set<String> completedTaskIds = new HashSet<>();
            Set<String> completedReferences = new HashSet<>();
            Task retry = null;
            long releasedAt = System.currentTimeMillis();
            for (int i = 0; i < 2; i++) {
                Task admitted = pollTaskWithin(taskName, releasedAt, 5);
                long waitedMs = System.currentTimeMillis() - releasedAt;
                assertNotNull(
                        admitted,
                        "The task admitted after slot release must be pollable within 5 seconds"
                                + " (waited "
                                + waitedMs
                                + " ms)");
                assertTrue(
                        waitedMs <= TimeUnit.SECONDS.toMillis(5),
                        "The task admitted after slot release exceeded the 5 second bound: "
                                + waitedMs
                                + " ms");
                assertTrue(
                        completedTaskIds.add(admitted.getTaskId()),
                        "Each admitted task instance must be completed once: "
                                + admitted.getTaskId());
                completedReferences.add(admitted.getReferenceTaskName());

                if (admitted.getReferenceTaskName().equals(taskA.getReferenceTaskName())) {
                    assertEquals(1, admitted.getRetryCount(), "A's next instance must be retry 1");
                    assertEquals(
                            taskA.getTaskId(),
                            admitted.getRetriedTaskId(),
                            "The retry must identify A as its retried task");
                    retry = admitted;
                } else {
                    assertEquals(
                            competingReference,
                            admitted.getReferenceTaskName(),
                            "Only the competing fork branch may be admitted alongside A's retry");
                }

                releasedAt = System.currentTimeMillis();
                taskClient.updateTaskSync(
                        workflowId,
                        admitted.getReferenceTaskName(),
                        TaskResult.Status.COMPLETED,
                        Map.of("updatedBy", "e2e"));
            }

            assertNotNull(retry, "The failed task must be retried exactly once");
            assertEquals(2, completedTaskIds.size(), "Retry and competing branch must be distinct");
            assertEquals(
                    Set.of(taskA.getReferenceTaskName(), competingReference),
                    completedReferences,
                    "The retry and competing branch must both complete");
            String completedWorkflowId = workflowId;
            await().atMost(20, TimeUnit.SECONDS)
                    .pollInterval(500, TimeUnit.MILLISECONDS)
                    .untilAsserted(
                            () ->
                                    assertEquals(
                                            Workflow.WorkflowStatus.COMPLETED,
                                            workflowClient
                                                    .getWorkflow(completedWorkflowId, false)
                                                    .getStatus()));
        } finally {
            cleanupRecoveryWorkflow(workflowId, workflowName, taskName);
        }
    }

    private Task pollTaskWithin(String taskName, long startTimeMs, int timeoutSeconds) {
        long deadline = startTimeMs + TimeUnit.SECONDS.toMillis(timeoutSeconds);
        while (System.currentTimeMillis() < deadline) {
            List<Task> polled = taskClient.batchPollTasksByTaskType(taskName, "worker", 1, 100);
            if (polled != null && !polled.isEmpty()) {
                return polled.get(0);
            }
        }
        return null;
    }

    private void cleanupRecoveryWorkflow(String workflowId, String workflowName, String taskName) {
        try {
            if (workflowId != null) {
                Workflow workflow = workflowClient.getWorkflow(workflowId, false);
                if (!workflow.getStatus().isTerminal()) {
                    workflowClient.terminateWorkflow(
                            workflowId, "concurrency retry recovery e2e cleanup");
                }
                workflowClient.deleteWorkflow(workflowId, false);
            }
        } finally {
            try {
                metadataClient.unregisterWorkflowDef(workflowName, 1);
            } finally {
                metadataClient.unregisterTaskDef(taskName);
            }
        }
    }

    /**
     * Reproduces the bug fixed by PR conductor-oss/conductor#2004.
     *
     * <p>A {@code concurrentExecLimit=1} task is forked into 6 branches by a single {@code
     * FORK_JOIN}, so all 6 branch tasks are scheduled at the same instant and tie on arrival time.
     * The limit admits only the earliest-arrived task (ties broken by a fixed order), but pre-fix a
     * freed slot woke the head of the queue regardless of admissibility: the woken branch was
     * usually refused and re-postponed, while the branch the limit actually admitted sat out its
     * own postpone. With a limit of one, that serialized the run to one branch per {@code
     * conductor.app.taskExecutionPostponeDuration} instead of back-to-back.
     *
     * <p>Post-fix: completing a branch frees the slot and wakes exactly the branch(es) the limit
     * admits, so the next branch is pollable within a couple seconds every time. Pre-fix, each step
     * pays the postpone duration, so completing all 6 branches takes several times longer.
     */
    @Test
    @DisplayName("Freed concurrency slot should wake the next admitted task across forked tasks")
    public void testFreedSlotWakesNextAdmittedTaskAcrossForkedTasks() throws Exception {
        String workflowName = "concurrency_fanout_check";
        String taskName = "concurrency_fanout";
        int branchCount = 6;

        terminateExistingRunningWorkflows(workflowName);

        TaskDef taskDef = new TaskDef(taskName);
        taskDef.setOwnerEmail("test@conductor.io");
        taskDef.setRetryCount(0);
        taskDef.setConcurrentExecLimit(1);
        metadataClient.registerTaskDefs(List.of(taskDef));

        List<List<WorkflowTask>> forkBranches = new ArrayList<>();
        List<String> branchRefs = new ArrayList<>();
        for (int i = 0; i < branchCount; i++) {
            String ref = "ref_" + i;
            WorkflowTask branch = new WorkflowTask();
            branch.setName(taskName);
            branch.setTaskReferenceName(ref);
            branch.setWorkflowTaskType(TaskType.SIMPLE);
            forkBranches.add(List.of(branch));
            branchRefs.add(ref);
        }

        WorkflowTask forkTask = new WorkflowTask();
        forkTask.setName("fork");
        forkTask.setTaskReferenceName("fork_ref");
        forkTask.setWorkflowTaskType(TaskType.FORK_JOIN);
        forkTask.setForkTasks(forkBranches);

        WorkflowTask joinTask = new WorkflowTask();
        joinTask.setName("join");
        joinTask.setTaskReferenceName("join_ref");
        joinTask.setWorkflowTaskType(TaskType.JOIN);
        joinTask.setJoinOn(branchRefs);

        WorkflowDef workflowDef = new WorkflowDef();
        workflowDef.setName(workflowName);
        workflowDef.setOwnerEmail("test@conductor.io");
        workflowDef.setVersion(1);
        workflowDef.setTimeoutPolicy(WorkflowDef.TimeoutPolicy.ALERT_ONLY);
        workflowDef.setTimeoutSeconds(0);
        workflowDef.setTasks(List.of(forkTask, joinTask));
        // updateWorkflowDefs overwrites; registerWorkflowDef would 409 on re-runs.
        metadataClient.updateWorkflowDefs(List.of(workflowDef));

        StartWorkflowRequest start = new StartWorkflowRequest();
        start.setName(workflowName);
        start.setVersion(1);
        String workflowId = workflowClient.startWorkflow(start);
        log.info(
                "Started workflow {} for concurrency fanout wakeup test with {} branches",
                workflowId,
                branchCount);

        // Poll-complete loop: at most one task is pollable at a time (concurrentExecLimit=1).
        // After completing a task, the next admitted branch must become pollable within a tight
        // per-step bound; pre-fix it instead waits out the postpone duration.
        int completed = 0;
        while (completed < branchCount) {
            long stepStart = System.currentTimeMillis();
            long stepDeadline = stepStart + TimeUnit.SECONDS.toMillis(5);
            Task task = null;
            while (System.currentTimeMillis() < stepDeadline) {
                List<Task> polled = taskClient.batchPollTasksByTaskType(taskName, "worker", 1, 500);
                if (polled != null && !polled.isEmpty()) {
                    task = polled.get(0);
                    break;
                }
            }
            long waitedMs = System.currentTimeMillis() - stepStart;
            assertNotNull(
                    task,
                    "Branch "
                            + (completed + 1)
                            + " of "
                            + branchCount
                            + " should be pollable within 5s of the previous branch completing"
                            + " (waited "
                            + waitedMs
                            + " ms). This indicates the freed concurrency slot did not wake the"
                            + " task the limit admits.");
            log.info(
                    "Polled branch {} ({} of {}) after waiting {} ms",
                    task.getReferenceTaskName(),
                    completed + 1,
                    branchCount,
                    waitedMs);
            taskClient.updateTaskSync(
                    workflowId,
                    task.getReferenceTaskName(),
                    TaskResult.Status.COMPLETED,
                    Map.of("updatedBy", "e2e"));
            completed++;
        }

        // Total bound comfortably below 6x the 10s postpone duration configured for this e2e
        // server; pre-fix the one-branch-per-postpone serialization cannot finish under it.
        await().atMost(45, TimeUnit.SECONDS)
                .pollInterval(500, TimeUnit.MILLISECONDS)
                .untilAsserted(
                        () ->
                                assertEquals(
                                        Workflow.WorkflowStatus.COMPLETED,
                                        workflowClient.getWorkflow(workflowId, false).getStatus()));
    }
}
