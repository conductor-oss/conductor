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

import com.netflix.conductor.common.run.AggregateTokenUsage;
import com.netflix.conductor.model.WorkflowModel;

/** The token usage of an agent execution so far: the root workflow and all its sub-workflows. */
public interface TokenUsageSource {

    /**
     * @param rootWorkflowId the id of the execution's root workflow
     * @return the token usage of every LLM task in the execution so far; zero when the root is not
     *     found
     */
    AggregateTokenUsage get(String rootWorkflowId);

    /**
     * @param root the execution's root workflow, already in memory; its own tasks are not read
     *     again
     * @return the token usage of every LLM task in the execution so far
     */
    AggregateTokenUsage get(WorkflowModel root);
}
