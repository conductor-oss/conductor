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
package org.conductoross.conductor.ai.agentspan.runtime.guardrail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.netflix.conductor.core.exception.TerminateWorkflowException;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

/**
 * A system task of the tool guardrails that replaces an INLINE task, and reads by reference the
 * data that the INLINE task got as input (CCOR-13900). It works as that INLINE task: it runs in the
 * decide loop, its output is under {@code result}, and an error fails it as it fails an INLINE
 * task.
 */
public abstract class InlineByReferenceTask extends WorkflowSystemTask {

    private static final Logger LOGGER = LoggerFactory.getLogger(InlineByReferenceTask.class);

    protected InlineByReferenceTask(String taskType) {
        super(taskType);
    }

    /** The value of {@code output.result}. */
    protected abstract Object computeResult(WorkflowModel workflow, TaskModel task);

    @Override
    public boolean execute(
            WorkflowModel workflow, TaskModel task, WorkflowExecutor workflowExecutor) {
        try {
            task.addOutput("result", computeResult(workflow, task));
            task.setStatus(TaskModel.Status.COMPLETED);
        } catch (Exception e) {
            // As the INLINE task: a script that fails gives the same error on a retry.
            String errorMessage = e.getCause() != null ? e.getCause().getMessage() : e.getMessage();
            LOGGER.error(
                    "{} task {} failed in workflow {}",
                    getTaskType(),
                    task.getTaskId(),
                    workflow.getWorkflowId(),
                    e);
            task.setStatus(
                    e instanceof TerminateWorkflowException
                            ? TaskModel.Status.FAILED_WITH_TERMINAL_ERROR
                            : TaskModel.Status.FAILED);
            task.setReasonForIncompletion(errorMessage);
            task.addOutput("error", errorMessage);
        }
        return true;
    }
}
