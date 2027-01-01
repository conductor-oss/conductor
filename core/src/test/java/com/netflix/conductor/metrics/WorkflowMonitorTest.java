/*
 * Copyright 2022 Conductor Authors.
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
package com.netflix.conductor.metrics;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.test.context.junit4.SpringRunner;

import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.core.dal.ExecutionDAOFacade;
import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask;
import com.netflix.conductor.dao.QueueDAO;
import com.netflix.conductor.service.MetadataService;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@RunWith(SpringRunner.class)
public class WorkflowMonitorTest {

    @Mock private MetadataService metadataService;
    @Mock private QueueDAO queueDAO;
    @Mock private ExecutionDAOFacade executionDAOFacade;

    private WorkflowMonitor workflowMonitor;

    @Before
    public void beforeEach() {
        MockitoAnnotations.openMocks(this);
        workflowMonitor =
                new WorkflowMonitor(metadataService, queueDAO, executionDAOFacade, 1000, Set.of());
    }

    private WorkflowDef makeDef(String name, int version, String ownerApp) {
        WorkflowDef wd = new WorkflowDef();
        wd.setName(name);
        wd.setVersion(version);
        wd.setOwnerApp(ownerApp);
        return wd;
    }

    @Test
    public void testPendingWorkflowDataMap() {
        WorkflowDef test1_1 = makeDef("test1", 1, null);
        WorkflowDef test1_2 = makeDef("test1", 2, "name1");

        WorkflowDef test2_1 = makeDef("test2", 1, "first");
        WorkflowDef test2_2 = makeDef("test2", 2, "mid");
        WorkflowDef test2_3 = makeDef("test2", 3, "last");

        final Map<String, String> mapping =
                workflowMonitor.getPendingWorkflowToOwnerAppMap(
                        List.of(test1_1, test1_2, test2_1, test2_2, test2_3));

        Assert.assertEquals(2, mapping.keySet().size());
        Assert.assertTrue(mapping.containsKey("test1"));
        Assert.assertTrue(mapping.containsKey("test2"));

        Assert.assertEquals("name1", mapping.get("test1"));
        Assert.assertEquals("last", mapping.get("test2"));
    }

    @Test
    public void testReportMetricsContinuesWhenPendingWorkflowCountUnsupported() {
        WorkflowDef wf1 = makeDef("wf1", 1, "app1");
        WorkflowDef wf2 = makeDef("wf2", 1, "app2");
        TaskDef task1 = new TaskDef("task1");
        task1.setConcurrentExecLimit(5);
        task1.setOwnerApp("app1");

        WorkflowSystemTask systemTask = mock(WorkflowSystemTask.class);
        when(systemTask.getTaskType()).thenReturn("HTTP");

        when(metadataService.getWorkflowDefs()).thenReturn(List.of(wf1, wf2));
        when(metadataService.getTaskDefs()).thenReturn(List.of(task1));
        when(executionDAOFacade.getPendingWorkflowCount("wf1"))
                .thenThrow(new UnsupportedOperationException("not implemented"));
        when(executionDAOFacade.getPendingWorkflowCount("wf2")).thenReturn(3L);
        when(queueDAO.getSize("task1")).thenReturn(7);
        when(executionDAOFacade.getInProgressTaskCount("task1")).thenReturn(2L);
        when(queueDAO.getSize("HTTP")).thenReturn(4);
        when(executionDAOFacade.getInProgressTaskCount("HTTP")).thenReturn(1L);

        WorkflowMonitor monitor =
                new WorkflowMonitor(
                        metadataService, queueDAO, executionDAOFacade, 1000, Set.of(systemTask));
        monitor.reportMetrics();

        verify(executionDAOFacade).getPendingWorkflowCount("wf2");
        verify(queueDAO).getSize("task1");
        verify(executionDAOFacade).getInProgressTaskCount("task1");
        verify(queueDAO).getSize("HTTP");
        verify(executionDAOFacade).getInProgressTaskCount("HTTP");
    }

    @Test
    public void testReportMetricsContinuesWhenInProgressTaskCountUnsupported() {
        TaskDef task1 = new TaskDef("task1");
        task1.setConcurrentExecLimit(5);
        TaskDef task2 = new TaskDef("task2");
        task2.setConcurrentExecLimit(5);

        WorkflowSystemTask systemTask = mock(WorkflowSystemTask.class);
        when(systemTask.getTaskType()).thenReturn("HTTP");

        when(metadataService.getWorkflowDefs()).thenReturn(List.of());
        when(metadataService.getTaskDefs()).thenReturn(List.of(task1, task2));
        when(queueDAO.getSize("task1")).thenReturn(3);
        when(queueDAO.getSize("task2")).thenReturn(5);
        when(queueDAO.getSize("HTTP")).thenReturn(2);
        when(executionDAOFacade.getInProgressTaskCount("task1"))
                .thenThrow(new UnsupportedOperationException("not implemented"));
        when(executionDAOFacade.getInProgressTaskCount("task2"))
                .thenThrow(new UnsupportedOperationException("not implemented"));
        when(executionDAOFacade.getInProgressTaskCount("HTTP"))
                .thenThrow(new UnsupportedOperationException("not implemented"));

        WorkflowMonitor monitor =
                new WorkflowMonitor(
                        metadataService, queueDAO, executionDAOFacade, 1000, Set.of(systemTask));
        monitor.reportMetrics();

        verify(queueDAO).getSize("task1");
        verify(queueDAO).getSize("task2");
        verify(queueDAO).getSize("HTTP");
    }
}
