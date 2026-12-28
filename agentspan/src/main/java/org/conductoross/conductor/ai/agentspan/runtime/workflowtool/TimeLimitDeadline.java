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

import org.conductoross.conductor.ai.agentspan.runtime.util.ExecutionClock;
import org.conductoross.conductor.ai.agentspan.runtime.util.ExecutionLimits;
import org.conductoross.conductor.ai.agentspan.runtime.util.RootWorkflowResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.netflix.conductor.common.run.Workflow;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.service.WorkflowService;

/**
 * When the execution's time limit is reached: the root's start plus the smallest {@code time_limit}
 * of the root and the agent, as the per-turn limit check counts it. Workflow tool waits stop at
 * this time, so a long wait does not run past the limit; the next turn's check then stops the
 * agent.
 */
public class TimeLimitDeadline {

    static final String OUTPUT_KEY = "timeLimitDeadline";

    private static final Logger log = LoggerFactory.getLogger(TimeLimitDeadline.class);

    private final RootWorkflowResolver rootWorkflowResolver;
    private final WorkflowService workflowService;

    public TimeLimitDeadline(
            RootWorkflowResolver rootWorkflowResolver, WorkflowService workflowService) {
        this.rootWorkflowResolver = rootWorkflowResolver;
        this.workflowService = workflowService;
    }

    /** The deadline in epoch milliseconds, or null when there is no time limit. */
    public Long of(WorkflowModel agent) {
        try {
            String rootId =
                    rootWorkflowResolver.rootOf(agent.getWorkflowId(), agent.getParentWorkflowId());
            Integer own = maxSeconds(ExecutionClock.limitsOf(agent.getWorkflowDefinition()));
            if (rootId.equals(agent.getWorkflowId())) {
                return own == null ? null : ExecutionClock.startOf(agent) + own * 1000L;
            }
            Workflow root = workflowService.getExecutionStatus(rootId, true);
            Integer fromRoot =
                    root == null
                            ? null
                            : maxSeconds(ExecutionClock.limitsOf(root.getWorkflowDefinition()));
            Integer max = smaller(own, fromRoot);
            if (max == null) {
                return null;
            }
            long start =
                    root == null ? ExecutionClock.startOf(agent) : ExecutionClock.startOf(root);
            return start + max * 1000L;
        } catch (RuntimeException e) {
            // A failed read does not stop the wait; the per-turn check still applies the limit.
            log.warn("Could not read the time limit of workflow {}", agent.getWorkflowId(), e);
            return null;
        }
    }

    /** Writes the agent's deadline to the task output while the task runs. */
    public void remember(WorkflowModel agent, TaskModel task) {
        Long deadline = of(agent);
        if (deadline != null) {
            task.addOutput(OUTPUT_KEY, deadline);
        }
    }

    /** Whether the deadline that {@link #remember} wrote has passed. */
    public static boolean passed(TaskModel task) {
        return task.getOutputData().get(OUTPUT_KEY) instanceof Number deadline
                && System.currentTimeMillis() >= deadline.longValue();
    }

    /** The smaller of two limits; a null limit is no limit. */
    private static Integer smaller(Integer a, Integer b) {
        if (a == null) {
            return b;
        }
        return b == null ? a : Math.min(a, b);
    }

    private static Integer maxSeconds(ExecutionLimits limits) {
        return limits == null ? null : limits.maxSeconds();
    }
}
