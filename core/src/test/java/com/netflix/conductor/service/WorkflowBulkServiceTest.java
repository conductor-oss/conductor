/*
 * Copyright 2020 Conductor Authors.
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
package com.netflix.conductor.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.junit4.SpringRunner;

import com.netflix.conductor.common.model.BulkResponse;
import com.netflix.conductor.core.exception.ConflictException;
import com.netflix.conductor.core.execution.WorkflowExecutor;

import jakarta.validation.ConstraintViolationException;

import static com.netflix.conductor.TestUtils.getConstraintViolationMessages;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

@SuppressWarnings("SpringJavaAutowiredMembersInspection")
@RunWith(SpringRunner.class)
@EnableAutoConfiguration
public class WorkflowBulkServiceTest {

    @TestConfiguration
    static class TestWorkflowBulkConfiguration {

        @Bean
        WorkflowExecutor workflowExecutor() {
            return mock(WorkflowExecutor.class);
        }

        @Bean
        WorkflowService workflowService() {
            return mock(WorkflowService.class);
        }

        @Bean
        public WorkflowBulkService workflowBulkService(
                WorkflowExecutor workflowExecutor, WorkflowService workflowService) {
            return new WorkflowBulkServiceImpl(workflowExecutor, workflowService);
        }
    }

    @Autowired private WorkflowExecutor workflowExecutor;

    @Autowired private WorkflowBulkService workflowBulkService;

    @Autowired private WorkflowService workflowService;

    @Test(expected = ConstraintViolationException.class)
    public void testPauseWorkflowNull() {
        try {
            workflowBulkService.pauseWorkflow(null);
        } catch (ConstraintViolationException ex) {
            assertEquals(1, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("WorkflowIds list cannot be null."));
            throw ex;
        }
    }

    @Test(expected = ConstraintViolationException.class)
    public void testPauseWorkflowWithInvalidListSize() {
        try {
            List<String> list = new ArrayList<>(1001);
            for (int i = 0; i < 1002; i++) {
                list.add("test");
            }
            workflowBulkService.pauseWorkflow(list);
        } catch (ConstraintViolationException ex) {
            assertEquals(1, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(
                    messages.contains(
                            "Cannot process more than 1000 workflows. Please use multiple requests."));
            throw ex;
        }
    }

    @Test(expected = ConstraintViolationException.class)
    public void testResumeWorkflowNull() {
        try {
            workflowBulkService.resumeWorkflow(null);
        } catch (ConstraintViolationException ex) {
            assertEquals(1, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("WorkflowIds list cannot be null."));
            throw ex;
        }
    }

    @Test(expected = ConstraintViolationException.class)
    public void testRestartWorkflowNull() {
        try {
            workflowBulkService.restart(null, false);
        } catch (ConstraintViolationException ex) {
            assertEquals(1, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("WorkflowIds list cannot be null."));
            throw ex;
        }
    }

    @Test(expected = ConstraintViolationException.class)
    public void testRetryWorkflowNull() {
        try {
            workflowBulkService.retry(null);
        } catch (ConstraintViolationException ex) {
            assertEquals(1, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("WorkflowIds list cannot be null."));
            throw ex;
        }
    }

    @Test
    public void testRetryWorkflowSuccessful() {
        // When
        workflowBulkService.retry(Collections.singletonList("anyId"));
        // Then
        verify(workflowExecutor).retry("anyId", false);
    }

    @Test(expected = ConstraintViolationException.class)
    public void testTerminateNull() {
        try {
            workflowBulkService.terminate(null, null);
        } catch (ConstraintViolationException ex) {
            assertEquals(1, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("WorkflowIds list cannot be null."));
            throw ex;
        }
    }

    @Test(expected = ConstraintViolationException.class)
    public void testDeleteWorkflowNull() {
        try {
            workflowBulkService.deleteWorkflow(null, false);
        } catch (ConstraintViolationException ex) {
            assertEquals(1, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("WorkflowIds list cannot be null."));
            throw ex;
        }
    }

    @Test(expected = ConstraintViolationException.class)
    public void testTerminateRemoveNull() {
        try {
            workflowBulkService.terminateRemove(null, null, false);
        } catch (ConstraintViolationException ex) {
            assertEquals(1, ex.getConstraintViolations().size());
            Set<String> messages = getConstraintViolationMessages(ex.getConstraintViolations());
            assertTrue(messages.contains("WorkflowIds list cannot be null."));
            throw ex;
        }
    }

    @Test
    public void testTerminateRemoveOfAnEndedWorkflowOnlyRemovesIt() {
        // terminate refuses a workflow that already ended (409): it is still removed, and the
        // response names it once, as removed
        String workflowId = "ended-workflow";
        doThrow(new ConflictException("Workflow is already FAILED"))
                .when(workflowExecutor)
                .terminateWorkflow(workflowId, "cleanup");

        BulkResponse<String> response =
                workflowBulkService.terminateRemove(List.of(workflowId), "cleanup", false);

        verify(workflowService).deleteWorkflow(workflowId, false);
        assertEquals(List.of(workflowId), response.getBulkSuccessfulResults());
        assertTrue(response.getBulkErrorResults().isEmpty());
    }
}
