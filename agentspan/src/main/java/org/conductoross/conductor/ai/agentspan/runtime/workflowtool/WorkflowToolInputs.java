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

/**
 * The inputs of a workflow tool call, built from its tool config. The agent compiler and the plan
 * compiler both use these, so a workflow tool starts its workflow the same way on each path.
 */
public final class WorkflowToolInputs {

    /** Tool config keys of a {@code workflow} tool that set the automatic retry. */
    public static final String RETRY_COUNT_CONFIG = "retryCount";

    public static final String RETRY_DELAY_CONFIG = "retryDelaySeconds";

    private WorkflowToolInputs() {}

    /**
     * The inputs of a workflow tool call from its tool config: the workflow, its pinned version,
     * and the optional sync wait and automatic retry settings. The caller adds {@code
     * workflowInput}.
     */
    public static Map<String, Object> callInputs(Map<String, Object> cfg) {
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put(
                AgentWorkflowToolTask.WORKFLOW_NAME_INPUT,
                cfg.get(WorkflowToolResolver.WORKFLOW_NAME));
        inputs.put(AgentWorkflowToolTask.VERSION_INPUT, cfg.get(WorkflowToolResolver.VERSION));
        putIfPresent(
                inputs,
                AgentWorkflowToolTask.SYNC_WAIT_INPUT,
                cfg.get(AgentWorkflowToolTask.SYNC_WAIT_INPUT));
        putIfPresent(inputs, AutoRetry.RETRY_COUNT_INPUT, cfg.get(RETRY_COUNT_CONFIG));
        putIfPresent(inputs, AutoRetry.RETRY_DELAY_INPUT, cfg.get(RETRY_DELAY_CONFIG));
        return inputs;
    }

    private static void putIfPresent(Map<String, Object> inputs, String key, Object value) {
        if (value != null) {
            inputs.put(key, value);
        }
    }
}
