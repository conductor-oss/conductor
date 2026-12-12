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
package org.conductoross.conductor.core.execution;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.core.execution.mapper.NoopTaskMapper;
import com.netflix.conductor.core.execution.mapper.TaskMapper;
import com.netflix.conductor.core.metadata.MetadataMapperService;
import com.netflix.conductor.dao.MetadataDAO;
import com.netflix.conductor.metrics.Monitors;
import com.netflix.conductor.model.WorkflowModel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

class NativeFragmentValidatorTest {

    private static final String WORKFLOW_NAME = "near_limit_validator_test";

    private ConductorProperties properties;
    private NativeFragmentValidator validator;
    private WorkflowModel workflow;
    private int refCounter;

    @BeforeEach
    void setUp() {
        properties = new ConductorProperties();
        properties.getNativeWorkflow().setMaxDefinitionTasks(10);
        Map<String, TaskMapper> mappers = new HashMap<>();
        mappers.put("SIMPLE", new NoopTaskMapper());
        validator =
                new NativeFragmentValidator(
                        new ObjectMapperProvider().getObjectMapper(),
                        properties,
                        new MetadataMapperService(mock(MetadataDAO.class)),
                        mappers);
        WorkflowDef definition = new WorkflowDef();
        definition.setName(WORKFLOW_NAME);
        workflow = new WorkflowModel();
        workflow.setWorkflowId("wf-near-limit");
        workflow.setWorkflowDefinition(definition);
    }

    @Test
    void warnsOnceWhenTheDefinitionCrossesEightyPercentOfTheLimit() {
        double before = nearLimitCount();

        append(5); // 5 of 10: below the threshold of 8
        assertEquals(before, nearLimitCount());

        append(4); // 9 of 10: crosses it
        assertEquals(before + 1, nearLimitCount());

        append(1); // 10 of 10: already past it
        assertEquals(before + 1, nearLimitCount());
    }

    @Test
    void warnsAtTheConfiguredPercentage() {
        properties.getNativeWorkflow().setDefinitionTasksWarnPercent(50);
        double before = nearLimitCount();

        append(4); // 4 of 10: below the threshold of 5
        assertEquals(before, nearLimitCount());

        append(1); // 5 of 10: reaches it
        assertEquals(before + 1, nearLimitCount());
    }

    @Test
    void zeroTurnsTheWarningOff() {
        properties.getNativeWorkflow().setDefinitionTasksWarnPercent(0);
        double before = nearLimitCount();

        append(10);
        assertEquals(before, nearLimitCount());
    }

    @Test
    void aThresholdThatRoundsToZeroWarnsOnTheFirstTask() {
        properties.getNativeWorkflow().setMaxDefinitionTasks(1);
        double before = nearLimitCount();

        append(1); // 80% of 1 rounds to 0; the threshold is one task
        assertEquals(before + 1, nearLimitCount());
    }

    private void append(int count) {
        List<WorkflowTask> fragment = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            WorkflowTask task = new WorkflowTask();
            task.setName("t");
            task.setTaskReferenceName("t" + refCounter++);
            task.setType("SIMPLE");
            task.getMetadata().put("lane", "main");
            fragment.add(task);
        }
        WorkflowDef definition = workflow.getWorkflowDefinition();
        NativeFragmentValidator.DefinitionSize size =
                validator.validateFragment(
                        definition,
                        fragment,
                        NativeFragmentValidator.runs(fragment, null),
                        null,
                        null);
        definition.getTasks().addAll(fragment);
        validator.warnIfNearLimit(workflow, size);
    }

    private static double nearLimitCount() {
        return Monitors.getCounter("native_definition_near_limit", "workflowName", WORKFLOW_NAME)
                .count();
    }
}
