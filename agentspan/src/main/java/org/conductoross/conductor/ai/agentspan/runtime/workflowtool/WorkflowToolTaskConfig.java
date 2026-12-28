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

import org.conductoross.conductor.ai.agentspan.runtime.util.RootWorkflowResolver;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.service.WorkflowService;

/**
 * The system tasks of agent workflow tools. Off when AI integrations are off, like the agent
 * runtime: the server scans this package directly, so the condition must be on this class. It also
 * keeps {@link StartedWorkflowTerminator}, a workflow status listener, to the contexts where the
 * agentspan composite listener forwards events to it.
 */
@Configuration
@ConditionalOnProperty(
        name = "conductor.integrations.ai.enabled",
        havingValue = "true",
        matchIfMissing = true)
public class WorkflowToolTaskConfig {

    @Bean
    public StartedWorkflowScope startedWorkflowScope(
            @Lazy RootWorkflowResolver rootWorkflowResolver,
            @Lazy WorkflowService workflowService) {
        return new StartedWorkflowScope(rootWorkflowResolver, workflowService);
    }

    @Bean
    public TimeLimitDeadline timeLimitDeadline(
            @Lazy RootWorkflowResolver rootWorkflowResolver,
            @Lazy WorkflowService workflowService) {
        return new TimeLimitDeadline(rootWorkflowResolver, workflowService);
    }

    @Bean(AgentWorkflowToolTask.TASK_TYPE)
    public AgentWorkflowToolTask agentWorkflowToolTask(
            TimeLimitDeadline timeLimitDeadline, StartedWorkflowScope startedWorkflowScope) {
        return new AgentWorkflowToolTask(timeLimitDeadline, startedWorkflowScope);
    }

    @Bean(AgentWorkflowWaitTask.TASK_TYPE)
    public AgentWorkflowWaitTask agentWorkflowWaitTask(
            StartedWorkflowScope startedWorkflowScope, TimeLimitDeadline timeLimitDeadline) {
        return new AgentWorkflowWaitTask(startedWorkflowScope, timeLimitDeadline);
    }

    @Bean
    public StartedWorkflowTerminator startedWorkflowTerminator(
            @Lazy WorkflowExecutor workflowExecutor) {
        return new StartedWorkflowTerminator(workflowExecutor);
    }

    @Bean(AgentWorkflowEndCheckTask.TASK_TYPE)
    public AgentWorkflowEndCheckTask agentWorkflowEndCheckTask() {
        return new AgentWorkflowEndCheckTask();
    }

    @Bean(AgentWorkflowEndWaitTask.TASK_TYPE)
    public AgentWorkflowEndWaitTask agentWorkflowEndWaitTask(
            TimeLimitDeadline timeLimitDeadline, StartedWorkflowScope startedWorkflowScope) {
        return new AgentWorkflowEndWaitTask(timeLimitDeadline, startedWorkflowScope);
    }

    @Bean(AgentWorkflowStatusTask.TASK_TYPE)
    public AgentWorkflowStatusTask agentWorkflowStatusTask(
            StartedWorkflowScope startedWorkflowScope) {
        return new AgentWorkflowStatusTask(startedWorkflowScope);
    }

    @Bean(AgentWorkflowCancelTask.TASK_TYPE)
    public AgentWorkflowCancelTask agentWorkflowCancelTask(
            StartedWorkflowScope startedWorkflowScope) {
        return new AgentWorkflowCancelTask(startedWorkflowScope);
    }

    @Bean(AgentWorkflowRetryTask.TASK_TYPE)
    public AgentWorkflowRetryTask agentWorkflowRetryTask(
            StartedWorkflowScope startedWorkflowScope) {
        return new AgentWorkflowRetryTask(startedWorkflowScope);
    }
}
