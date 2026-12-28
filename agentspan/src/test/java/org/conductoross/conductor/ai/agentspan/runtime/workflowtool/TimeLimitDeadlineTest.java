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

import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.agentspan.runtime.util.ExecutionLimits;
import org.conductoross.conductor.ai.agentspan.runtime.util.RootWorkflowResolver;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.run.Workflow;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.service.WorkflowService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TimeLimitDeadlineTest {

    private final RootWorkflowResolver resolver = mock(RootWorkflowResolver.class);
    private final WorkflowService workflowService = mock(WorkflowService.class);
    private final TimeLimitDeadline deadline = new TimeLimitDeadline(resolver, workflowService);

    private static WorkflowDef defWithMaxSeconds(Integer maxSeconds) {
        WorkflowDef def = new WorkflowDef();
        if (maxSeconds != null) {
            def.setMetadata(
                    Map.of(
                            ExecutionLimits.METADATA_KEY,
                            new ExecutionLimits(null, null, null, maxSeconds).toMap()));
        }
        return def;
    }

    private static WorkflowModel agent(String id, String parentId, Integer maxSeconds, long start) {
        WorkflowModel agent = new WorkflowModel();
        agent.setWorkflowId(id);
        agent.setParentWorkflowId(parentId);
        agent.setWorkflowDefinition(defWithMaxSeconds(maxSeconds));
        agent.setCreateTime(start);
        return agent;
    }

    @Test
    void rootAgentDeadlineIsItsStartPlusItsTimeLimit() {
        WorkflowModel agent = agent("root-1", null, 300, 1_000_000L);
        when(resolver.rootOf("root-1", null)).thenReturn("root-1");

        assertThat(deadline.of(agent)).isEqualTo(1_000_000L + 300_000L);
    }

    @Test
    void noTimeLimitMeansNoDeadline() {
        WorkflowModel agent = agent("root-1", null, null, 1_000_000L);
        when(resolver.rootOf("root-1", null)).thenReturn("root-1");

        assertThat(deadline.of(agent)).isNull();
    }

    @Test
    void subAgentUsesTheRootStartAndTheSmallerTimeLimit() {
        WorkflowModel agent = agent("sub-1", "root-1", 600, 2_000_000L);
        when(resolver.rootOf("sub-1", "root-1")).thenReturn("root-1");
        Workflow root = new Workflow();
        root.setWorkflowId("root-1");
        root.setCreateTime(1_000_000L);
        Task first = new Task();
        first.setStartTime(1_500_000L);
        root.setTasks(List.of(first));
        root.setWorkflowDefinition(defWithMaxSeconds(120));
        when(workflowService.getExecutionStatus("root-1", true)).thenReturn(root);

        assertThat(deadline.of(agent)).isEqualTo(1_500_000L + 120_000L);
    }

    @Test
    void failedReadMeansNoDeadline() {
        WorkflowModel agent = agent("sub-1", "root-1", 600, 2_000_000L);
        when(resolver.rootOf("sub-1", "root-1")).thenReturn("root-1");
        when(workflowService.getExecutionStatus("root-1", true))
                .thenThrow(new RuntimeException("down"));

        assertThat(deadline.of(agent)).isNull();
    }

    @Test
    void rememberWritesTheDeadlineAndPassedReadsIt() {
        WorkflowModel agent = agent("root-1", null, 1, System.currentTimeMillis() - 5_000);
        when(resolver.rootOf("root-1", null)).thenReturn("root-1");
        TaskModel task = new TaskModel();

        deadline.remember(agent, task);

        assertThat(task.getOutputData()).containsKey(TimeLimitDeadline.OUTPUT_KEY);
        assertThat(TimeLimitDeadline.passed(task)).isTrue();
        assertThat(TimeLimitDeadline.passed(new TaskModel())).isFalse();
    }
}
