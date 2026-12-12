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
package org.conductoross.conductor.ai.agentspan.runtime.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.netflix.conductor.common.run.AggregateTokenUsage;
import com.netflix.conductor.common.run.Workflow;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.service.WorkflowService;

/**
 * Computes an execution's token usage from the tasks Conductor already stores, with {@link
 * AgentExecutionTokenUsageAggregator}. Each call reads the root (unless the caller has it in
 * memory) and the sub-workflows that are still running; finished sub-workflows come from the
 * aggregator's cache.
 */
@Component
public class TreeWalkTokenUsageSource implements TokenUsageSource {

    private static final Logger log = LoggerFactory.getLogger(TreeWalkTokenUsageSource.class);

    private final WorkflowService workflowService;
    private final AgentExecutionTokenUsageAggregator aggregator;

    public TreeWalkTokenUsageSource(
            WorkflowService workflowService, AgentExecutionTokenUsageAggregator aggregator) {
        this.workflowService = workflowService;
        this.aggregator = aggregator;
    }

    @Override
    public AggregateTokenUsage get(String rootWorkflowId) {
        Workflow root;
        try {
            root = workflowService.getExecutionStatus(rootWorkflowId, true);
        } catch (RuntimeException e) {
            log.warn("Unable to read execution {} for its token usage", rootWorkflowId, e);
            return new AggregateTokenUsage();
        }
        return root == null ? new AggregateTokenUsage() : aggregator.aggregate(root);
    }

    @Override
    public AggregateTokenUsage get(WorkflowModel root) {
        return aggregator.aggregate(root);
    }
}
