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
package com.netflix.conductor.common.workflow;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class WorkflowDefStructureValidationTest {

    private static final String EXCLUSIVE_JOIN_AFTER_FORK_MESSAGE =
            "EXCLUSIVE_JOIN cannot follow FORK_JOIN. Use JOIN to wait for all fork branches, "
                    + "or use SWITCH + EXCLUSIVE_JOIN for conditional branching.";

    private static ValidatorFactory validatorFactory;
    private static Validator validator;

    @BeforeClass
    public static void init() {
        validatorFactory = Validation.buildDefaultValidatorFactory();
        validator = validatorFactory.getValidator();
    }

    @AfterClass
    public static void close() {
        validatorFactory.close();
    }

    @Test
    public void exclusiveJoinAfterForkJoinIsRejected() {
        WorkflowDef workflowDef =
                workflowDef(forkJoin("fork"), task("exclusive", TaskType.TASK_TYPE_EXCLUSIVE_JOIN));

        Set<ConstraintViolation<WorkflowDef>> violations = validator.validate(workflowDef);

        assertEquals(1, violations.size());
        assertEquals(EXCLUSIVE_JOIN_AFTER_FORK_MESSAGE, violations.iterator().next().getMessage());
    }

    @Test
    public void exclusiveJoinAfterNestedForkJoinIsRejected() {
        WorkflowTask fork = forkJoin("nested_fork");
        WorkflowTask exclusive = task("nested_exclusive", TaskType.TASK_TYPE_EXCLUSIVE_JOIN);
        WorkflowTask switchTask = task("switch", TaskType.TASK_TYPE_SWITCH);
        switchTask.setEvaluatorType("value-param");
        switchTask.setExpression("case");
        switchTask.setInputParameters(Map.of("case", "case"));
        switchTask.setDecisionCases(Map.of("case", List.of(fork, exclusive)));

        Set<ConstraintViolation<WorkflowDef>> violations =
                validator.validate(workflowDef(switchTask));

        assertEquals(1, violations.size());
        assertEquals(EXCLUSIVE_JOIN_AFTER_FORK_MESSAGE, violations.iterator().next().getMessage());
    }

    @Test
    public void joinAfterForkJoinIsAccepted() {
        WorkflowDef workflowDef =
                workflowDef(forkJoin("fork"), task("join", TaskType.TASK_TYPE_JOIN));

        Set<ConstraintViolation<WorkflowDef>> violations = validator.validate(workflowDef);

        assertTrue(violations.isEmpty());
    }

    @Test
    public void exclusiveJoinAfterSwitchIsAccepted() {
        WorkflowTask switchTask = task("switch", TaskType.TASK_TYPE_SWITCH);
        switchTask.setEvaluatorType("value-param");
        switchTask.setExpression("case");
        switchTask.setInputParameters(Map.of("case", "case"));
        switchTask.setDecisionCases(
                Map.of("case", List.of(task("case_task", TaskType.TASK_TYPE_SIMPLE))));
        WorkflowTask exclusiveJoin = task("exclusive", TaskType.TASK_TYPE_EXCLUSIVE_JOIN);
        exclusiveJoin.setJoinOn(List.of("case_task"));
        WorkflowDef workflowDef = workflowDef(switchTask, exclusiveJoin);

        Set<ConstraintViolation<WorkflowDef>> violations = validator.validate(workflowDef);

        assertTrue(violations.isEmpty());
    }

    private static WorkflowDef workflowDef(WorkflowTask... tasks) {
        WorkflowDef workflowDef = new WorkflowDef();
        workflowDef.setName("fork_join_structure_test");
        workflowDef.setOwnerEmail("owner@example.com");
        workflowDef.setTasks(List.of(tasks));
        return workflowDef;
    }

    private static WorkflowTask forkJoin(String referenceName) {
        WorkflowTask fork = task(referenceName, TaskType.TASK_TYPE_FORK_JOIN);
        fork.setForkTasks(
                List.of(List.of(task(referenceName + "_branch", TaskType.TASK_TYPE_SIMPLE))));
        return fork;
    }

    private static WorkflowTask task(String referenceName, String type) {
        WorkflowTask task = new WorkflowTask();
        task.setName(referenceName);
        task.setTaskReferenceName(referenceName);
        task.setType(type);
        return task;
    }
}
