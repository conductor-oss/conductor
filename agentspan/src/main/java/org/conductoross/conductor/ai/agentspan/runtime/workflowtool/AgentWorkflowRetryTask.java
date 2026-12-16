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

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;
import java.util.stream.Collectors;

import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

/**
 * {@code retry_workflow}: runs a started workflow that ended as {@code FAILED}, {@code TIMED_OUT}
 * or {@code TERMINATED} again with the Conductor workflow retry: the same workflow id runs from the
 * failed task, and completed tasks are not run again. A running or completed workflow gets an error
 * result and is not changed.
 */
public class AgentWorkflowRetryTask extends StartedWorkflowTask {

    public static final String TASK_TYPE = "AGENT_WORKFLOW_RETRY";

    static final Set<WorkflowModel.Status> RETRYABLE =
            Collections.unmodifiableSet(
                    EnumSet.of(
                            WorkflowModel.Status.FAILED,
                            WorkflowModel.Status.TIMED_OUT,
                            WorkflowModel.Status.TERMINATED));

    /** The retryable statuses as the tool description and the error name them. */
    static final String RETRYABLE_NAMES =
            RETRYABLE.stream().map(Enum::name).collect(Collectors.joining(", "));

    public AgentWorkflowRetryTask(StartedWorkflowScope scope) {
        super(TASK_TYPE, scope);
    }

    @Override
    void run(WorkflowModel workflow, TaskModel task, WorkflowExecutor executor) {
        String workflowId = scopedWorkflowId(workflow, task);
        if (workflowId == null) {
            return;
        }
        WorkflowModel started = read(task, workflowId, executor);
        if (started == null) {
            return;
        }
        if (!RETRYABLE.contains(started.getStatus())) {
            complete(
                    task,
                    StartedWorkflowResults.error(
                            workflowId,
                            "The workflow is "
                                    + started.getStatus()
                                    + "; only a workflow that ended as one of "
                                    + RETRYABLE_NAMES
                                    + " can be retried"));
            return;
        }
        try {
            executor.retry(workflowId, false);
        } catch (RuntimeException e) {
            complete(
                    task,
                    StartedWorkflowResults.error(
                            workflowId, "Could not retry the workflow: " + e.getMessage()));
            return;
        }
        started = read(task, workflowId, executor);
        if (started != null) {
            complete(task, StartedWorkflowResults.status(started));
        }
    }
}
