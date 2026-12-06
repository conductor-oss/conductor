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
package com.netflix.conductor.rest.controllers;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.netflix.conductor.common.metadata.workflow.SkipTaskRequest;
import com.netflix.conductor.service.WorkflowService;
import com.netflix.conductor.service.WorkflowTestService;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP-level coverage for the skip-task endpoint. A direct Java call to the controller does not
 * exercise Spring's argument resolution, which is where the JSON body used to be silently ignored.
 */
public class WorkflowResourceSkipTaskBindingTest {

    private static final String URL = "/api/workflow/wf1/skiptask/B";

    private WorkflowService workflowService;
    private MockMvc mockMvc;

    @Before
    public void before() {
        workflowService = mock(WorkflowService.class);
        WorkflowResource resource =
                new WorkflowResource(workflowService, mock(WorkflowTestService.class));
        mockMvc =
                MockMvcBuilders.standaloneSetup(resource)
                        .setControllerAdvice(new ApplicationExceptionMapper())
                        .build();
    }

    @Test
    public void bindsFlatTaskInputAndTaskOutputFromJsonBody() throws Exception {
        performWithBody(
                        """
                {"taskInput":{"origin":"body"},"taskOutput":{"origin":"body","status":"done"}}
                """)
                .andExpect(status().isOk());

        SkipTaskRequest request = singleCapturedRequest();
        assertEquals(Map.of("origin", "body"), request.getTaskInput());
        assertEquals(Map.of("origin", "body", "status", "done"), request.getTaskOutput());
    }

    @Test
    public void preservesNestedMapsListsAndScalarValuesFromJsonBody() throws Exception {
        performWithBody(
                        """
                {
                  "taskInput": {
                    "origin": "body",
                    "nested": {"level": 2, "flag": true, "items": ["a", "b"], "nothing": null}
                  },
                  "taskOutput": {
                    "outputs": {"operator_so": {"artifact_id": "F2"}},
                    "count": 42,
                    "enabled": false,
                    "values": [1, "two", true, null]
                  }
                }
                """)
                .andExpect(status().isOk());

        SkipTaskRequest request = singleCapturedRequest();
        assertEquals("body", request.getTaskInput().get("origin"));
        Map<?, ?> nested = (Map<?, ?>) request.getTaskInput().get("nested");
        assertEquals(2, nested.get("level"));
        assertEquals(Boolean.TRUE, nested.get("flag"));
        assertEquals(List.of("a", "b"), nested.get("items"));
        assertTrue(nested.containsKey("nothing"));
        assertNull(nested.get("nothing"));

        Map<?, ?> outputs = (Map<?, ?>) request.getTaskOutput().get("outputs");
        Map<?, ?> operatorSo = (Map<?, ?>) outputs.get("operator_so");
        assertEquals("F2", operatorSo.get("artifact_id"));
        assertEquals(42, request.getTaskOutput().get("count"));
        assertEquals(Boolean.FALSE, request.getTaskOutput().get("enabled"));
        assertEquals(Arrays.asList(1, "two", true, null), request.getTaskOutput().get("values"));
    }

    @Test
    public void bindsTaskInputOnlyFromJsonBody() throws Exception {
        performWithBody(
                        """
                {"taskInput":{"only":"input"}}
                """)
                .andExpect(status().isOk());

        SkipTaskRequest request = singleCapturedRequest();
        assertEquals(Map.of("only", "input"), request.getTaskInput());
        assertNull(request.getTaskOutput());
    }

    @Test
    public void bindsTaskOutputOnlyFromJsonBody() throws Exception {
        performWithBody(
                        """
                {"taskOutput":{"only":"output"}}
                """)
                .andExpect(status().isOk());

        SkipTaskRequest request = singleCapturedRequest();
        assertNull(request.getTaskInput());
        assertEquals(Map.of("only", "output"), request.getTaskOutput());
    }

    @Test
    public void absentBodyStillSkipsTask() throws Exception {
        mockMvc.perform(MockMvcRequestBuilders.put(URL)).andExpect(status().isOk());

        verify(workflowService).skipTaskFromWorkflow(eq("wf1"), eq("B"), isNull());
    }

    @Test
    public void emptyJsonContentTypeBodyIsOptional() throws Exception {
        mockMvc.perform(MockMvcRequestBuilders.put(URL).contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk());

        verify(workflowService).skipTaskFromWorkflow(eq("wf1"), eq("B"), isNull());
    }

    @Test
    public void emptyJsonObjectSkipsTaskWithEmptyRequest() throws Exception {
        performWithBody("{}").andExpect(status().isOk());

        SkipTaskRequest request = singleCapturedRequest();
        assertNotNull(request);
        assertNull(request.getTaskInput());
        assertNull(request.getTaskOutput());
    }

    @Test
    public void explicitlyEmptyInputAndOutputMapsArePreserved() throws Exception {
        performWithBody(
                        """
                {"taskInput":{},"taskOutput":{}}
                """)
                .andExpect(status().isOk());

        SkipTaskRequest request = singleCapturedRequest();
        assertNotNull(request.getTaskInput());
        assertNotNull(request.getTaskOutput());
        assertTrue(request.getTaskInput().isEmpty());
        assertTrue(request.getTaskOutput().isEmpty());
    }

    @Test
    public void malformedJsonIsRejectedWithoutSkippingTask() throws Exception {
        mockMvc.perform(
                        MockMvcRequestBuilders.put(URL)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"taskInput\": {\"origin\": \"body\""))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(workflowService);
    }

    @Test
    public void jsonBodyTakesPrecedenceOverQueryParameters() throws Exception {
        // Query/form parameters were bound only because the argument was an implicit model
        // attribute. The documented contract is the JSON body, so it wins when both are present.
        mockMvc.perform(
                        MockMvcRequestBuilders.put(URL)
                                .param("taskInput.origin", "query")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"taskInput\":{\"origin\":\"body\"}}"))
                .andExpect(status().isOk());

        assertEquals(Map.of("origin", "body"), singleCapturedRequest().getTaskInput());
    }

    @Test
    public void queryParametersAloneAreNotBoundToTheRequest() throws Exception {
        mockMvc.perform(MockMvcRequestBuilders.put(URL).param("taskInput.origin", "query"))
                .andExpect(status().isOk());

        verify(workflowService).skipTaskFromWorkflow(eq("wf1"), eq("B"), isNull());
    }

    private ResultActions performWithBody(String body) throws Exception {
        return mockMvc.perform(
                MockMvcRequestBuilders.put(URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body));
    }

    private SkipTaskRequest singleCapturedRequest() {
        ArgumentCaptor<SkipTaskRequest> captor = ArgumentCaptor.forClass(SkipTaskRequest.class);
        verify(workflowService).skipTaskFromWorkflow(eq("wf1"), eq("B"), captor.capture());
        return captor.getValue();
    }
}
