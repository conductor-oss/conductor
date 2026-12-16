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

import com.netflix.conductor.core.exception.ConflictException;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

/**
 * {@code cancel_workflow}: terminates a started workflow that has not ended, then gives its status
 * result. A workflow that has already ended is not changed.
 */
public class AgentWorkflowCancelTask extends StartedWorkflowTask {

    public static final String TASK_TYPE = "AGENT_WORKFLOW_CANCEL";

    public AgentWorkflowCancelTask(StartedWorkflowScope scope) {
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
        if (AutoRetry.isRetried(started.getStatus())) {
            // Already ended, so there is nothing to terminate; the stop keeps it from a retry.
            AutoRetry.stop(task, workflowId);
        } else if (!started.getStatus().isTerminal()) {
            try {
                executor.terminateWorkflow(
                        workflowId, "Cancelled by agent workflow " + workflow.getWorkflowId());
            } catch (ConflictException e) {
                // The workflow ended between the read and the terminate: report how it ended.
            }
            started = read(task, workflowId, executor);
            if (started == null) {
                return;
            }
        }
        complete(task, StartedWorkflowResults.status(started));
    }
}
