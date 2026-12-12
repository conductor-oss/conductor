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
package org.conductoross.conductor.core.execution;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.common.metadata.tasks.TaskContinuation;
import org.junit.Before;
import org.junit.Test;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.tasks.TaskResult;
import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.core.execution.mapper.NoopTaskMapper;
import com.netflix.conductor.core.execution.mapper.TaskMapper;
import com.netflix.conductor.core.execution.tasks.Join;
import com.netflix.conductor.core.metadata.MetadataMapperService;
import com.netflix.conductor.dao.MetadataDAO;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A native execution must not be held forever by a JOIN that ended before its lanes did.
 *
 * <p>The code forks two lanes and joins them. Lane {@code fork_1.0} waits on {@code a1}, then on
 * {@code a2} (a sub workflow, which ends later); lane {@code fork_1.1} waits on {@code b1} and
 * ends. Both {@code a1} and {@code b1} end before the decide that scheduled them saves their
 * markers with the workflow row, and the JOIN is evaluated in between, without the workflow lock.
 *
 * <p>Continuations run one at a time, in the order their tasks ended, and a deferred one keeps its
 * turn. So if the JOIN ends there, before {@code a2} exists, the main lane's continuation after the
 * JOIN comes before {@code a2}'s: its replay finds lane {@code fork_1.0} unfinished, diverges, is
 * deferred and offered again, each time ahead of {@code a2}'s, which never runs. The execution is
 * held for good, with "lane main resumed after fork_join but a joined lane has not finished".
 *
 * <p>The test plays the decides, the JOIN's own evaluations and the code's continuations in the
 * order the server makes them, with the server's own code deciding: the JOIN's readiness, which
 * continuation is offered, and what a deferral does.
 */
public class NativeEarlyJoinHoldTest {

    private static final int ROUNDS = 12;

    private NativeContinuationService service;
    private WorkflowModel workflow;
    private WorkflowTask fork;
    private TaskModel a1;
    private TaskModel b1;
    private TaskModel join;
    private TaskModel a2;
    private long clock = 20;
    private int mainOffers;

    @Before
    public void setUp() {
        ConductorProperties properties = new ConductorProperties();
        MetadataDAO metadataDAO = mock(MetadataDAO.class);
        when(metadataDAO.getTaskDef(anyString()))
                .thenAnswer(invocation -> new TaskDef(invocation.getArgument(0)));
        Map<String, TaskMapper> mappers = new HashMap<>();
        for (String type : List.of("SIMPLE", "FORK_JOIN", "JOIN", "SUB_WORKFLOW")) {
            mappers.put(type, new NoopTaskMapper());
        }
        var objectMapper = new ObjectMapperProvider().getObjectMapper();
        service =
                new NativeContinuationService(
                        objectMapper,
                        properties,
                        new NativeFragmentValidator(
                                objectMapper,
                                properties,
                                new MetadataMapperService(metadataDAO),
                                mappers));

        WorkflowDef def = new WorkflowDef();
        def.setName("forked");
        def.setVersion(1);
        def.setSchemaVersion(2);
        Map<String, Object> meta = new HashMap<>();
        meta.put("protocol", 2);
        meta.put("codeType", "forked.v1.code");
        meta.put("continuationTimeoutSeconds", 30);
        meta.put("handlers", false);
        def.getMetadata().put("native", meta);
        workflow = new WorkflowModel();
        workflow.setWorkflowId("wf-1");
        workflow.setWorkflowDefinition(def);
        workflow.setStatus(WorkflowModel.Status.RUNNING);
        service.initialize(workflow);
        workflow.getNativeState()
                .getBootstrap()
                .setEndTime(1); // the bootstrap ran: it appended these

        // async(a1, then a2), async(b1), join(both)
        WorkflowTask a1Entry = entry("a1", TaskType.TASK_TYPE_SIMPLE, "fork_1.0", 1);
        WorkflowTask b1Entry = entry("b1", TaskType.TASK_TYPE_SIMPLE, "fork_1.1", 1);
        fork = entry("fork", TaskType.TASK_TYPE_FORK_JOIN, "main", 0);
        fork.getMetadata().remove("continuation"); // the code does not wait on the fork itself
        fork.setForkTasks(
                new ArrayList<>(
                        List.of(
                                new ArrayList<>(List.of(a1Entry)),
                                new ArrayList<>(List.of(b1Entry)))));
        WorkflowTask joinEntry = entry("fork_join", TaskType.TASK_TYPE_JOIN, "main", 2);
        def.setTasks(new ArrayList<>(List.of(fork, joinEntry)));

        // a1 and b1 ended; the decide that scheduled them has not saved their markers yet
        a1 = task(a1Entry, TaskModel.Status.COMPLETED, 10);
        b1 = task(b1Entry, TaskModel.Status.COMPLETED, 11);
        join = task(joinEntry, TaskModel.Status.IN_PROGRESS, 0);
        join.setInputData(new HashMap<>(Map.of("joinOn", List.of())));
        workflow.getTasks().addAll(List.of(a1, b1, join));
    }

    private static WorkflowTask entry(String ref, String type, String lane, int continuation) {
        WorkflowTask entry = new WorkflowTask();
        entry.setName(ref);
        entry.setTaskReferenceName(ref);
        entry.setType(type);
        entry.getMetadata().put("lane", lane);
        entry.getMetadata().put("continuation", continuation);
        return entry;
    }

    private TaskModel task(WorkflowTask entry, TaskModel.Status status, long endTime) {
        TaskModel task = new TaskModel();
        task.setTaskId("id-" + entry.getTaskReferenceName());
        task.setReferenceTaskName(entry.getTaskReferenceName());
        task.setTaskType(entry.getType());
        task.setWorkflowTask(entry);
        task.setWorkflowInstanceId("wf-1");
        task.setSeq(workflow.getTasks().size() + 1);
        task.setStatus(status);
        task.setEndTime(endTime);
        task.setExecuted(status.isTerminal());
        return task;
    }

    private TaskContinuation marker(TaskModel task) {
        return NativeWorkflows.markerOf(workflow, task);
    }

    private boolean laneEnded(TaskModel last) {
        TaskContinuation m = last == null ? null : marker(last);
        return m != null && m.isApplied() && m.isDone();
    }

    /** What the code's continuation after {@code awaited} reports, as the SDK's replay would. */
    private TaskResult run(TaskModel awaited, boolean[] mainReturned) {
        TaskContinuation m = marker(awaited);
        Map<String, Object> out = new HashMap<>();
        out.put("protocol", 2);
        out.put("n", (int) awaited.getWorkflowTask().getMetadata().get("continuation"));
        out.put("retryCount", m.getRetryCount());
        out.put("fragment", List.of());
        TaskResult result = new TaskResult();
        result.setWorkflowInstanceId("wf-1");
        result.setTaskId(awaited.getTaskId());
        result.setWorkerId("worker");
        result.setOutputData(out);
        result.setStatus(TaskResult.Status.COMPLETED);
        if (awaited == join) {
            mainOffers++;
            if (!laneEnded(a2) || !laneEnded(b1)) {
                // the replay resumes main after the JOIN and finds a lane still running
                result.setStatus(TaskResult.Status.FAILED_WITH_TERMINAL_ERROR);
                result.setReasonForIncompletion(
                        "lane main resumed after fork_join but a joined lane has not finished");
            } else {
                out.put("done", true);
                mainReturned[0] = true;
            }
        } else if (awaited == b1 || awaited == a2) {
            out.put("done", true); // the lane returns
        }
        return result;
    }

    @Test
    public void aJoinThatEndedBeforeItsLanesDidDoesNotHoldTheExecution() {
        boolean[] mainReturned = {false};
        List<String> trace = new ArrayList<>();
        for (int round = 0; round < ROUNDS && !mainReturned[0]; round++) {
            // the JOIN's own evaluation, without the workflow lock
            if (join.getStatus() == TaskModel.Status.IN_PROGRESS && Join.isReady(workflow, join)) {
                join.setStatus(TaskModel.Status.COMPLETED);
                join.setEndTime(++clock);
                join.setExecuted(true);
                trace.add("JOIN ended at " + clock);
            }
            // a decide: saves the markers of the tasks it scheduled, offers the next continuation
            NativeContinuationService.Wakeups wakeups = service.repairAndWake(workflow);
            if (wakeups.offers.isEmpty()) {
                continue;
            }
            String id = wakeups.offers.get(0).messageId();
            TaskModel awaited =
                    workflow.getTasks().stream()
                            .filter(t -> t.getTaskId().equals(id))
                            .findFirst()
                            .orElseThrow();
            NativeContinuationService.Completion completion =
                    service.complete(workflow, awaited, run(awaited, mainReturned));
            trace.add(
                    awaited.getReferenceTaskName()
                            + (completion.deferred ? " deferred" : " applied"));
            if (completion.deferred) {
                // as WorkflowExecutorOps.completeContinuation: offered again after its backoff
                service.offer(
                        workflow, marker(awaited), completion.ackId, completion.retryDelaySeconds);
            }
            if (awaited == a1 && !completion.deferred) {
                // a1's continuation appended a2 to its lane, a sub workflow, which ends later
                WorkflowTask a2Entry = entry("a2", TaskType.TASK_TYPE_SUB_WORKFLOW, "fork_1.0", 2);
                fork.getForkTasks().get(0).add(a2Entry);
                a2 = task(a2Entry, TaskModel.Status.COMPLETED, 100);
                workflow.getTasks().add(a2);
            }
        }
        assertTrue(
                "the execution is held: the main lane's continuation after the JOIN was offered "
                        + mainOffers
                        + " times and deferred each time, ahead of the continuation after a2, which never ran: "
                        + trace,
                mainReturned[0]);
    }
}
