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

import java.util.Map;

import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.run.Workflow;
import com.netflix.conductor.service.WorkflowService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RootWorkflowResolverTest {

    private final WorkflowService workflowService = mock(WorkflowService.class);
    private final RootWorkflowResolver resolver = new RootWorkflowResolver(workflowService);

    RootWorkflowResolverTest() {
        Map<String, Workflow> executions =
                Map.of(
                        "root", workflow("root", null),
                        "child", workflow("child", "root"),
                        "grandchild", workflow("grandchild", "child"),
                        "loop_a", workflow("loop_a", "loop_b"),
                        "loop_b", workflow("loop_b", "loop_a"));
        when(workflowService.getExecutionStatus(anyString(), eq(false)))
                .thenAnswer(invocation -> executions.get(invocation.getArgument(0)));
    }

    @Test
    void rootIsItsOwnRootWithoutAnyRead() {
        assertThat(resolver.rootOf("root", null)).isEqualTo("root");
        verifyNoInteractions(workflowService);
    }

    @Test
    void childFindsTheRoot() {
        assertThat(resolver.rootOf("child", "root")).isEqualTo("root");
    }

    @Test
    void grandchildFindsTheRoot() {
        assertThat(resolver.rootOf("grandchild", "child")).isEqualTo("root");
    }

    @Test
    void rootIsCachedPerWorkflow() {
        resolver.rootOf("grandchild", "child");
        resolver.rootOf("grandchild", "child");

        verify(workflowService, times(1)).getExecutionStatus("child", false);
    }

    @Test
    void missingParentStopsAtTheLastKnownWorkflow() {
        assertThat(resolver.rootOf("orphan", "gone")).isEqualTo("gone");
    }

    @Test
    void aParentCycleIsNotCachedAsARoot() {
        resolver.rootOf("in_cycle", "loop_a");
        resolver.rootOf("in_cycle", "loop_a");

        // Each call walks the cycle again: the result is not a root, so it is not cached.
        verify(workflowService, times(RootWorkflowResolver.MAX_DEPTH))
                .getExecutionStatus("loop_a", false);
    }

    private static Workflow workflow(String id, String parentId) {
        Workflow workflow = new Workflow();
        workflow.setWorkflowId(id);
        workflow.setParentWorkflowId(parentId);
        return workflow;
    }
}
