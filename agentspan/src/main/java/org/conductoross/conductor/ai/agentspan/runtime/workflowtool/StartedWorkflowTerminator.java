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

import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.core.listener.WorkflowStatusListener;
import com.netflix.conductor.model.WorkflowModel;

/**
 * Terminates the workflows that an agent started when the agent is stopped from outside: a user or
 * API terminate, a guardrail failure, a failure of the agent, or its {@code timeoutSeconds}. Core
 * reports each of these as a terminated workflow, whatever the final status. The agentspan
 * composite listener fans the event out to this listener for every workflow; a workflow that
 * started no workflows has nothing to terminate.
 */
public class StartedWorkflowTerminator implements WorkflowStatusListener {

    private final WorkflowExecutor workflowExecutor;

    public StartedWorkflowTerminator(WorkflowExecutor workflowExecutor) {
        this.workflowExecutor = workflowExecutor;
    }

    @Override
    public void onWorkflowCompleted(WorkflowModel workflow) {}

    @Override
    public void onWorkflowTerminated(WorkflowModel workflow) {
        terminateStarted(workflow);
    }

    // The agentspan composite listener calls the *IfEnabled variants; like AgentEventListener,
    // this listener acts on every workflow, not only those with workflowStatusListenerEnabled.

    @Override
    public void onWorkflowCompletedIfEnabled(WorkflowModel workflow) {}

    @Override
    public void onWorkflowTerminatedIfEnabled(WorkflowModel workflow) {
        terminateStarted(workflow);
    }

    private void terminateStarted(WorkflowModel agent) {
        if (!StartedWorkflows.hasCalls(agent)) {
            return;
        }
        StartedWorkflows.terminateRunning(
                agent,
                workflowExecutor,
                "Agent workflow "
                        + agent.getWorkflowId()
                        + " ended as "
                        + agent.getStatus()
                        + (agent.getReasonForIncompletion() == null
                                ? ""
                                : ": " + agent.getReasonForIncompletion()));
    }
}
