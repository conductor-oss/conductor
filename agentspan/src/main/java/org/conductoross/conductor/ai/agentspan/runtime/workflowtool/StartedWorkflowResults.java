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

import java.util.LinkedHashMap;
import java.util.Map;

import com.netflix.conductor.model.WorkflowModel;

/**
 * The tool results that workflow tools give the LLM. The call, status and wait tools all return the
 * status result, so the LLM sees one shape.
 */
public final class StartedWorkflowResults {

    public static final String WORKFLOW_ID = "workflowId";
    public static final String STATUS = "status";
    public static final String OUTPUT = "output";
    public static final String REASON = "reasonForIncompletion";
    public static final String ERROR = "error";

    private StartedWorkflowResults() {}

    /**
     * {@code {workflowId, status}}; with {@code output} when the workflow completed, and with
     * {@code reasonForIncompletion} when it ended in another terminal status.
     */
    public static Map<String, Object> status(WorkflowModel workflow) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(WORKFLOW_ID, workflow.getWorkflowId());
        result.put(STATUS, workflow.getStatus().name());
        if (workflow.getStatus() == WorkflowModel.Status.COMPLETED) {
            result.put(OUTPUT, workflow.getOutput());
        } else if (workflow.getStatus().isTerminal()) {
            result.put(REASON, workflow.getReasonForIncompletion());
        }
        return result;
    }

    /** The workflow that a workflow tool call task started, or null for any other task. */
    public static String startedWorkflowId(String taskType, Map<String, Object> output) {
        return AgentWorkflowToolTask.TASK_TYPE.equals(taskType)
                        && output != null
                        && output.get(WORKFLOW_ID) instanceof String id
                ? id
                : null;
    }

    /** An error result: the tool call completes, and the LLM reads the message. */
    public static Map<String, Object> error(String workflowId, String message) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (workflowId != null) {
            result.put(WORKFLOW_ID, workflowId);
        }
        result.put(ERROR, message);
        return result;
    }
}
