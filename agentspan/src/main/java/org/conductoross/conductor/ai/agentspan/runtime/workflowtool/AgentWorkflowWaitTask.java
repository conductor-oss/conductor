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
package org.conductoross.conductor.ai.agentspan.runtime.workflowtool;

import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

/**
 * {@code wait_for_workflow}: waits until a started workflow ends or {@code timeoutSeconds} passes
 * (default {@value #DEFAULT_TIMEOUT_SECONDS}, no cap), then gives its status result. The wait also
 * stops at the execution's time limit. Between checks no thread waits and no LLM runs.
 */
public class AgentWorkflowWaitTask extends StartedWorkflowTask {

    public static final String TASK_TYPE = "AGENT_WORKFLOW_WAIT";

    public static final String TIMEOUT_INPUT = "timeoutSeconds";

    static final long DEFAULT_TIMEOUT_SECONDS = 300;
    static final long CHECK_INTERVAL_SECONDS = 5;

    private static final Logger log = LoggerFactory.getLogger(AgentWorkflowWaitTask.class);

    private final TimeLimitDeadline timeLimitDeadline;

    public AgentWorkflowWaitTask(StartedWorkflowScope scope, TimeLimitDeadline timeLimitDeadline) {
        super(TASK_TYPE, scope);
        this.timeLimitDeadline = timeLimitDeadline;
    }

    @Override
    void run(WorkflowModel workflow, TaskModel task, WorkflowExecutor executor) {
        if (scopedWorkflowId(workflow, task) == null) {
            return;
        }
        timeLimitDeadline.remember(workflow, task);
        task.setStatus(TaskModel.Status.IN_PROGRESS);
        check(workflow, task, executor);
    }

    @Override
    public boolean execute(WorkflowModel workflow, TaskModel task, WorkflowExecutor executor) {
        check(workflow, task, executor);
        return true;
    }

    @Override
    public Optional<Long> getEvaluationOffset(TaskModel taskModel, long maxOffset) {
        return Optional.of(CHECK_INTERVAL_SECONDS);
    }

    private void check(WorkflowModel agent, TaskModel task, WorkflowExecutor executor) {
        String workflowId = workflowId(task);
        if (workflowId == null) {
            return;
        }
        WorkflowModel started;
        try {
            started = read(task, workflowId, executor);
        } catch (RuntimeException e) {
            // A failed read does not end the wait; the next run reads again.
            log.warn(
                    "Could not read workflow {} started by agent workflow {}; reading again",
                    workflowId,
                    agent.getWorkflowId(),
                    e);
            failWhenWaitOver(task, workflowId, timeoutSeconds(task), e);
            return;
        }
        if (started == null) {
            return;
        }
        started = AutoRetry.apply(agent, task, started, executor, scope);
        completeWhenDone(task, started, timeoutSeconds(task));
    }

    static long timeoutSeconds(TaskModel task) {
        return nonNegativeInput(task, TIMEOUT_INPUT, DEFAULT_TIMEOUT_SECONDS);
    }
}
