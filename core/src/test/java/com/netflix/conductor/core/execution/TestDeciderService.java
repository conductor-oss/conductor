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
package com.netflix.conductor.core.execution;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.conductoross.conductor.common.metadata.tasks.TaskContinuation;
import org.conductoross.conductor.common.run.NativeState;
import org.conductoross.conductor.core.execution.NativeWorkflows;
import org.conductoross.conductor.core.execution.WorkflowDriversFixture;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.ExpectedException;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit4.SpringRunner;

import com.netflix.conductor.common.config.TestObjectMapperConfiguration;
import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.tasks.TaskDef.TimeoutPolicy;
import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.common.metadata.workflow.SubWorkflowParams;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.common.utils.TaskUtils;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.core.dal.ExecutionDAOFacade;
import com.netflix.conductor.core.exception.TerminateWorkflowException;
import com.netflix.conductor.core.execution.DeciderService.DeciderOutcome;
import com.netflix.conductor.core.execution.mapper.TaskMapper;
import com.netflix.conductor.core.execution.mapper.TaskMapperContext;
import com.netflix.conductor.core.execution.tasks.SubWorkflow;
import com.netflix.conductor.core.execution.tasks.SystemTaskRegistry;
import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask;
import com.netflix.conductor.core.utils.ExternalPayloadStorageUtils;
import com.netflix.conductor.core.utils.IDGenerator;
import com.netflix.conductor.core.utils.ParametersUtils;
import com.netflix.conductor.dao.MetadataDAO;
import com.netflix.conductor.dao.QueueDAO;
import com.netflix.conductor.metrics.Monitors;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import tools.jackson.databind.ObjectMapper;

import static com.netflix.conductor.common.metadata.tasks.TaskType.*;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ContextConfiguration(
        classes = {TestObjectMapperConfiguration.class, TestDeciderService.TestConfiguration.class})
@RunWith(SpringRunner.class)
public class TestDeciderService {

    @Configuration
    @ComponentScan(basePackageClasses = TaskMapper.class) // loads all TaskMapper beans
    public static class TestConfiguration {

        @Bean(TASK_TYPE_SUB_WORKFLOW)
        public SubWorkflow subWorkflow(ObjectMapper objectMapper, IDGenerator idGenerator) {
            return new SubWorkflow(objectMapper, idGenerator);
        }

        @Bean("asyncCompleteSystemTask")
        public WorkflowSystemTaskStub asyncCompleteSystemTask() {
            return new WorkflowSystemTaskStub("asyncCompleteSystemTask") {
                @Override
                public boolean isAsyncComplete(TaskModel task) {
                    return true;
                }
            };
        }

        @Bean
        public SystemTaskRegistry systemTaskRegistry(Set<WorkflowSystemTask> tasks) {
            return new SystemTaskRegistry(tasks);
        }

        @Bean
        public MetadataDAO mockMetadataDAO() {
            return mock(MetadataDAO.class);
        }

        @Bean
        public Map<String, TaskMapper> taskMapperMap(Collection<TaskMapper> taskMappers) {
            return taskMappers.stream()
                    .collect(Collectors.toMap(TaskMapper::getTaskType, Function.identity()));
        }

        @Bean
        public ParametersUtils parametersUtils(ObjectMapper mapper) {
            return new ParametersUtils(mapper);
        }

        @Bean
        public IDGenerator idGenerator() {
            return new IDGenerator();
        }
    }

    private DeciderService deciderService;

    private ExternalPayloadStorageUtils externalPayloadStorageUtils;
    private static MeterRegistry registry;

    @Autowired private ObjectMapper objectMapper;

    @Autowired private SystemTaskRegistry systemTaskRegistry;

    @Autowired
    @Qualifier("taskMapperMap")
    private Map<String, TaskMapper> taskMappers;

    @Autowired private ParametersUtils parametersUtils;

    @Autowired private MetadataDAO metadataDAO;

    @Rule public ExpectedException exception = ExpectedException.none();

    @BeforeClass
    public static void init() {
        registry = new SimpleMeterRegistry();
    }

    @Before
    public void setup() {
        externalPayloadStorageUtils = mock(ExternalPayloadStorageUtils.class);

        WorkflowDef workflowDef = new WorkflowDef();
        workflowDef.setName("TestDeciderService");
        workflowDef.setVersion(1);
        TaskDef taskDef = new TaskDef();
        when(metadataDAO.getTaskDef(any())).thenReturn(taskDef);
        when(metadataDAO.getLatestWorkflowDef(any())).thenReturn(Optional.of(workflowDef));

        deciderService =
                new DeciderService(
                        new IDGenerator(),
                        parametersUtils,
                        metadataDAO,
                        externalPayloadStorageUtils,
                        systemTaskRegistry,
                        WorkflowDriversFixture.drivers(
                                parametersUtils,
                                externalPayloadStorageUtils,
                                WorkflowDriversFixture.nativeContinuationService(
                                        objectMapper,
                                        new ConductorProperties(),
                                        metadataDAO,
                                        taskMappers),
                                metadataDAO,
                                mock(ExecutionDAOFacade.class),
                                mock(QueueDAO.class),
                                systemTaskRegistry),
                        taskMappers,
                        new HashMap<>(),
                        Duration.ofMinutes(60));
    }

    @Test
    public void testGetTaskInputV2() {
        WorkflowModel workflow = createDefaultWorkflow();

        workflow.getWorkflowDefinition().setSchemaVersion(2);

        Map<String, Object> inputParams = new HashMap<>();
        inputParams.put("workflowInputParam", "${workflow.input.requestId}");
        inputParams.put("taskOutputParam", "${task2.output.location}");
        inputParams.put("taskOutputParam2", "${task2.output.locationBad}");
        inputParams.put("taskOutputParam3", "${task3.output.location}");
        inputParams.put("constParam", "Some String value");
        inputParams.put("nullValue", null);
        inputParams.put("task2Status", "${task2.status}");
        inputParams.put("channelMap", "${workflow.input.channelMapping}");
        Map<String, Object> taskInput =
                parametersUtils.getTaskInput(inputParams, workflow, null, null);

        assertNotNull(taskInput);
        assertTrue(taskInput.containsKey("workflowInputParam"));
        assertTrue(taskInput.containsKey("taskOutputParam"));
        assertTrue(taskInput.containsKey("taskOutputParam2"));
        assertTrue(taskInput.containsKey("taskOutputParam3"));
        assertNull(taskInput.get("taskOutputParam2"));

        assertNotNull(taskInput.get("channelMap"));
        assertEquals(5, taskInput.get("channelMap"));

        assertEquals("request id 001", taskInput.get("workflowInputParam"));
        assertEquals("http://location", taskInput.get("taskOutputParam"));
        assertNull(taskInput.get("taskOutputParam3"));
        assertNull(taskInput.get("nullValue"));
        assertEquals(
                workflow.getTasks().get(0).getStatus().name(),
                taskInput.get("task2Status")); // task2 and task3 are the tasks respectively
    }

    @Test
    public void testGetTaskInputV2Partial() {
        WorkflowModel workflow = createDefaultWorkflow();
        System.setProperty("EC2_INSTANCE", "i-123abcdef990");
        workflow.getWorkflowDefinition().setSchemaVersion(2);

        Map<String, Object> inputParams = new HashMap<>();
        inputParams.put("workflowInputParam", "${workflow.input.requestId}");
        inputParams.put("workfowOutputParam", "${workflow.output.name}");
        inputParams.put("taskOutputParam", "${task2.output.location}");
        inputParams.put("taskOutputParam2", "${task2.output.locationBad}");
        inputParams.put("taskOutputParam3", "${task3.output.location}");
        inputParams.put("constParam", "Some String value   &");
        inputParams.put("partial", "${task2.output.location}/something?host=${EC2_INSTANCE}");
        inputParams.put("jsonPathExtracted", "${workflow.output.names[*].year}");
        inputParams.put("secondName", "${workflow.output.names[1].name}");
        inputParams.put(
                "concatenatedName",
                "The Band is: ${workflow.output.names[1].name}-\t${EC2_INSTANCE}");

        TaskDef taskDef = new TaskDef();
        taskDef.getInputTemplate().put("opname", "${workflow.output.name}");
        List<Object> listParams = new LinkedList<>();
        List<Object> listParams2 = new LinkedList<>();
        listParams2.add("${workflow.input.requestId}-10-${EC2_INSTANCE}");
        listParams.add(listParams2);
        Map<String, Object> map = new HashMap<>();
        map.put("name", "${workflow.output.names[0].name}");
        map.put("hasAwards", "${workflow.input.hasAwards}");
        listParams.add(map);
        taskDef.getInputTemplate().put("listValues", listParams);

        Map<String, Object> taskInput =
                parametersUtils.getTaskInput(inputParams, workflow, taskDef, null);

        assertNotNull(taskInput);
        assertTrue(taskInput.containsKey("workflowInputParam"));
        assertTrue(taskInput.containsKey("taskOutputParam"));
        assertTrue(taskInput.containsKey("taskOutputParam2"));
        assertTrue(taskInput.containsKey("taskOutputParam3"));
        assertNull(taskInput.get("taskOutputParam2"));
        assertNotNull(taskInput.get("jsonPathExtracted"));
        assertTrue(taskInput.get("jsonPathExtracted") instanceof List);
        assertNotNull(taskInput.get("secondName"));
        assertTrue(taskInput.get("secondName") instanceof String);
        assertEquals("The Doors", taskInput.get("secondName"));
        assertEquals("The Band is: The Doors-\ti-123abcdef990", taskInput.get("concatenatedName"));

        assertEquals("request id 001", taskInput.get("workflowInputParam"));
        assertEquals("http://location", taskInput.get("taskOutputParam"));
        assertNull(taskInput.get("taskOutputParam3"));
        assertNotNull(taskInput.get("partial"));
        assertEquals("http://location/something?host=i-123abcdef990", taskInput.get("partial"));
    }

    @SuppressWarnings("unchecked")
    @Test
    public void testGetTaskInput() {
        Map<String, Object> ip = new HashMap<>();
        ip.put("workflowInputParam", "${workflow.input.requestId}");
        ip.put("taskOutputParam", "${task2.output.location}");
        List<Map<String, Object>> json = new LinkedList<>();
        Map<String, Object> m1 = new HashMap<>();
        m1.put("name", "person name");
        m1.put("city", "New York");
        m1.put("phone", 2120001234);
        m1.put("status", "${task2.output.isPersonActive}");

        Map<String, Object> m2 = new HashMap<>();
        m2.put("employer", "City Of New York");
        m2.put("color", "purple");
        m2.put("requestId", "${workflow.input.requestId}");

        json.add(m1);
        json.add(m2);
        ip.put("complexJson", json);

        WorkflowDef def = new WorkflowDef();
        def.setName("testGetTaskInput");
        def.setSchemaVersion(2);

        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(def);
        workflow.getInput().put("requestId", "request id 001");
        TaskModel task = new TaskModel();
        task.setReferenceTaskName("task2");
        task.addOutput("location", "http://location");
        task.addOutput("isPersonActive", true);
        workflow.getTasks().add(task);
        Map<String, Object> taskInput = parametersUtils.getTaskInput(ip, workflow, null, null);

        assertNotNull(taskInput);
        assertTrue(taskInput.containsKey("workflowInputParam"));
        assertTrue(taskInput.containsKey("taskOutputParam"));
        assertEquals("request id 001", taskInput.get("workflowInputParam"));
        assertEquals("http://location", taskInput.get("taskOutputParam"));
        assertNotNull(taskInput.get("complexJson"));
        assertTrue(taskInput.get("complexJson") instanceof List);

        List<Map<String, Object>> resolvedInput =
                (List<Map<String, Object>>) taskInput.get("complexJson");
        assertEquals(2, resolvedInput.size());
    }

    @Test
    public void testGetTaskInputV1() {
        Map<String, Object> ip = new HashMap<>();
        ip.put("workflowInputParam", "workflow.input.requestId");
        ip.put("taskOutputParam", "task2.output.location");

        WorkflowDef def = new WorkflowDef();
        def.setSchemaVersion(1);

        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(def);

        workflow.getInput().put("requestId", "request id 001");
        TaskModel task = new TaskModel();
        task.setReferenceTaskName("task2");
        task.addOutput("location", "http://location");
        task.addOutput("isPersonActive", true);
        workflow.getTasks().add(task);
        Map<String, Object> taskInput = parametersUtils.getTaskInput(ip, workflow, null, null);

        assertNotNull(taskInput);
        assertTrue(taskInput.containsKey("workflowInputParam"));
        assertTrue(taskInput.containsKey("taskOutputParam"));
        assertEquals("request id 001", taskInput.get("workflowInputParam"));
        assertEquals("http://location", taskInput.get("taskOutputParam"));
    }

    @Test
    public void testGetTaskInputV2WithInputTemplate() {
        TaskDef def = new TaskDef();
        Map<String, Object> inputTemplate = new HashMap<>();
        inputTemplate.put("url", "https://some_url:7004");
        inputTemplate.put("default_url", "https://default_url:7004");
        inputTemplate.put("someKey", "someValue");

        def.getInputTemplate().putAll(inputTemplate);

        Map<String, Object> workflowInput = new HashMap<>();
        workflowInput.put("some_new_url", "https://some_new_url:7004");
        workflowInput.put("workflow_input_url", "https://workflow_input_url:7004");
        workflowInput.put("some_other_key", "some_other_value");

        WorkflowDef workflowDef = new WorkflowDef();
        workflowDef.setName("testGetTaskInputV2WithInputTemplate");
        workflowDef.setVersion(1);

        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(workflowDef);
        workflow.setInput(workflowInput);

        WorkflowTask workflowTask = new WorkflowTask();
        workflowTask.getInputParameters().put("url", "${workflow.input.some_new_url}");
        workflowTask
                .getInputParameters()
                .put("workflow_input_url", "${workflow.input.workflow_input_url}");
        workflowTask.getInputParameters().put("someKey", "${workflow.input.someKey}");
        workflowTask.getInputParameters().put("someOtherKey", "${workflow.input.some_other_key}");
        workflowTask
                .getInputParameters()
                .put("someNowhereToBeFoundKey", "${workflow.input.some_ne_key}");

        Map<String, Object> taskInput =
                parametersUtils.getTaskInputV2(
                        workflowTask.getInputParameters(), workflow, null, def);
        assertTrue(taskInput.containsKey("url"));
        assertTrue(taskInput.containsKey("default_url"));
        assertEquals(taskInput.get("url"), "https://some_new_url:7004");
        assertEquals(taskInput.get("default_url"), "https://default_url:7004");
        assertEquals(taskInput.get("workflow_input_url"), "https://workflow_input_url:7004");
        assertEquals("some_other_value", taskInput.get("someOtherKey"));
        assertEquals("someValue", taskInput.get("someKey"));
        assertNull(taskInput.get("someNowhereToBeFoundKey"));
    }

    @Test
    public void testGetNextTask() {

        WorkflowDef def = createNestedWorkflow();
        WorkflowTask firstTask = def.getTasks().get(0);
        assertNotNull(firstTask);
        assertEquals("fork1", firstTask.getTaskReferenceName());
        WorkflowTask nextAfterFirst = def.getNextTask(firstTask.getTaskReferenceName());
        assertNotNull(nextAfterFirst);
        assertEquals("join1", nextAfterFirst.getTaskReferenceName());

        WorkflowTask fork2 = def.getTaskByRefName("fork2");
        assertNotNull(fork2);
        assertEquals("fork2", fork2.getTaskReferenceName());

        WorkflowTask taskAfterFork2 = def.getNextTask("fork2");
        assertNotNull(taskAfterFork2);
        assertEquals("join2", taskAfterFork2.getTaskReferenceName());

        WorkflowTask t2 = def.getTaskByRefName("t2");
        assertNotNull(t2);
        assertEquals("t2", t2.getTaskReferenceName());

        WorkflowTask taskAfterT2 = def.getNextTask("t2");
        assertNotNull(taskAfterT2);
        assertEquals("t4", taskAfterT2.getTaskReferenceName());

        WorkflowTask taskAfterT3 = def.getNextTask("t3");
        assertNotNull(taskAfterT3);
        assertEquals(DECISION.name(), taskAfterT3.getType());
        assertEquals("d1", taskAfterT3.getTaskReferenceName());

        WorkflowTask taskAfterT4 = def.getNextTask("t4");
        assertNotNull(taskAfterT4);
        assertEquals("join2", taskAfterT4.getTaskReferenceName());

        WorkflowTask taskAfterT6 = def.getNextTask("t6");
        assertNotNull(taskAfterT6);
        assertEquals("t9", taskAfterT6.getTaskReferenceName());

        WorkflowTask taskAfterJoin2 = def.getNextTask("join2");
        assertNotNull(taskAfterJoin2);
        assertEquals("join1", taskAfterJoin2.getTaskReferenceName());

        WorkflowTask taskAfterJoin1 = def.getNextTask("join1");
        assertNotNull(taskAfterJoin1);
        assertEquals("t5", taskAfterJoin1.getTaskReferenceName());

        WorkflowTask taskAfterSubWF = def.getNextTask("sw1");
        assertNotNull(taskAfterSubWF);
        assertEquals("join1", taskAfterSubWF.getTaskReferenceName());

        WorkflowTask taskAfterT9 = def.getNextTask("t9");
        assertNotNull(taskAfterT9);
        assertEquals("join2", taskAfterT9.getTaskReferenceName());
    }

    @Test
    public void testCaseStatement() {

        WorkflowDef def = createConditionalWF();

        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(def);
        workflow.setCreateTime(0L);
        workflow.setWorkflowId("a");
        workflow.setCorrelationId("b");
        workflow.setStatus(WorkflowModel.Status.RUNNING);

        DeciderOutcome outcome = deciderService.decide(workflow);
        List<TaskModel> scheduledTasks = outcome.tasksToBeScheduled;
        assertNotNull(scheduledTasks);
        assertEquals(2, scheduledTasks.size());
        assertEquals(TaskModel.Status.IN_PROGRESS, scheduledTasks.get(0).getStatus());
        assertEquals(TaskModel.Status.SCHEDULED, scheduledTasks.get(1).getStatus());
    }

    @Test
    public void testGetTaskByRef() {
        WorkflowModel workflow = new WorkflowModel();
        TaskModel t1 = new TaskModel();
        t1.setReferenceTaskName("ref");
        t1.setSeq(0);
        t1.setStatus(TaskModel.Status.TIMED_OUT);

        TaskModel t2 = new TaskModel();
        t2.setReferenceTaskName("ref");
        t2.setSeq(1);
        t2.setStatus(TaskModel.Status.FAILED);

        TaskModel t3 = new TaskModel();
        t3.setReferenceTaskName("ref");
        t3.setSeq(2);
        t3.setStatus(TaskModel.Status.COMPLETED);

        workflow.getTasks().add(t1);
        workflow.getTasks().add(t2);
        workflow.getTasks().add(t3);

        TaskModel task = workflow.getTaskByRefName("ref");
        assertNotNull(task);
        assertEquals(TaskModel.Status.COMPLETED, task.getStatus());
        assertEquals(t3.getSeq(), task.getSeq());
    }

    @Test
    public void testTaskTimeout() {
        Counter counter =
                registry.counter("task_timeout", "class", "WorkflowMonitor", "taskType", "test");
        double counterCount = counter.count();

        TaskDef taskType = new TaskDef();
        taskType.setName("test");
        taskType.setTimeoutPolicy(TimeoutPolicy.RETRY);
        taskType.setTimeoutSeconds(1);

        TaskModel task = new TaskModel();
        task.setTaskType(taskType.getName());
        task.setStartTime(System.currentTimeMillis() - 2_000); // 2 seconds ago!
        task.setStatus(TaskModel.Status.IN_PROGRESS);
        deciderService.checkTaskTimeout(taskType, task);

        // Task should be marked as timed out
        assertEquals(TaskModel.Status.TIMED_OUT, task.getStatus());
        assertNotNull(task.getReasonForIncompletion());

        taskType.setTimeoutPolicy(TimeoutPolicy.ALERT_ONLY);
        task.setStatus(TaskModel.Status.IN_PROGRESS);
        task.setReasonForIncompletion(null);
        deciderService.checkTaskTimeout(taskType, task);

        // Nothing will happen
        assertEquals(TaskModel.Status.IN_PROGRESS, task.getStatus());
        assertNull(task.getReasonForIncompletion());

        boolean exception = false;
        taskType.setTimeoutPolicy(TimeoutPolicy.TIME_OUT_WF);
        task.setStatus(TaskModel.Status.IN_PROGRESS);
        task.setReasonForIncompletion(null);

        try {
            deciderService.checkTaskTimeout(taskType, task);
        } catch (TerminateWorkflowException tw) {
            exception = true;
        }
        assertTrue(exception);
        assertEquals(TaskModel.Status.TIMED_OUT, task.getStatus());
        assertNotNull(task.getReasonForIncompletion());

        taskType.setTimeoutPolicy(TimeoutPolicy.TIME_OUT_WF);
        task.setStatus(TaskModel.Status.IN_PROGRESS);
        task.setReasonForIncompletion(null);
        deciderService.checkTaskTimeout(null, task); // this will be a no-op

        assertEquals(TaskModel.Status.IN_PROGRESS, task.getStatus());
        assertNull(task.getReasonForIncompletion());
    }

    @Test
    public void testCheckTaskPollTimeout() {
        Counter counter =
                registry.counter("task_timeout", "class", "WorkflowMonitor", "taskType", "test");
        double counterCount = counter.count();

        TaskDef taskType = new TaskDef();
        taskType.setName("test");
        taskType.setTimeoutPolicy(TimeoutPolicy.RETRY);
        taskType.setPollTimeoutSeconds(1);

        TaskModel task = new TaskModel();
        task.setTaskType(taskType.getName());
        task.setScheduledTime(System.currentTimeMillis() - 2_000);
        task.setStatus(TaskModel.Status.SCHEDULED);
        deciderService.checkTaskPollTimeout(taskType, task);

        assertEquals(TaskModel.Status.TIMED_OUT, task.getStatus());
        assertNotNull(task.getReasonForIncompletion());

        task.setScheduledTime(System.currentTimeMillis());
        task.setReasonForIncompletion(null);
        task.setStatus(TaskModel.Status.SCHEDULED);
        deciderService.checkTaskPollTimeout(taskType, task);

        assertEquals(TaskModel.Status.SCHEDULED, task.getStatus());
        assertNull(task.getReasonForIncompletion());
    }

    /** A retry delay is the start delay and the callback at once; the poll window opens once. */
    @Test
    public void aPollTimeoutCountsARetryDelayOnce() {
        TaskDef taskDef = pollTimeoutDef(5);
        long now = System.currentTimeMillis();
        TaskModel task = scheduledTask(now - 26_000, 20);
        task.setCallbackAfterSeconds(20);

        deciderService.checkTaskPollTimeout(taskDef, task);

        assertEquals(TaskModel.Status.TIMED_OUT, task.getStatus());
    }

    @Test
    public void aPollTimeoutWaitsForTheStartDelay() {
        TaskDef taskDef = pollTimeoutDef(5);
        TaskModel task = scheduledTask(System.currentTimeMillis() - 22_000, 20);
        task.setCallbackAfterSeconds(20);

        deciderService.checkTaskPollTimeout(taskDef, task);

        assertEquals(TaskModel.Status.SCHEDULED, task.getStatus());
    }

    /**
     * A worker that reports IN_PROGRESS puts its task back to be polled after its callback; the
     * poll timeout runs from then, not from when the task was first scheduled.
     */
    @Test
    public void aPollTimeoutRunsFromAWorkersCallback() {
        TaskDef taskDef = pollTimeoutDef(10);
        long now = System.currentTimeMillis();
        TaskModel task = scheduledTask(now - 60_000, 0);
        task.setStartTime(now - 55_000);
        task.setUpdateTime(now - 1_000);
        task.setCallbackAfterSeconds(5);

        deciderService.checkTaskPollTimeout(taskDef, task);
        assertEquals(TaskModel.Status.SCHEDULED, task.getStatus());

        task.setUpdateTime(now - 16_000);
        deciderService.checkTaskPollTimeout(taskDef, task);
        assertEquals(TaskModel.Status.TIMED_OUT, task.getStatus());
    }

    /** A worker task starts when polled, after its retry delay: the delay is not added again. */
    @Test
    public void aTaskTimeoutRunsFromAPolledRetrysStart() {
        TaskDef taskDef = new TaskDef("test");
        taskDef.setTimeoutPolicy(TimeoutPolicy.RETRY);
        taskDef.setTimeoutSeconds(10);
        long now = System.currentTimeMillis();
        TaskModel task = scheduledTask(now - 42_000, 30);
        task.setStatus(TaskModel.Status.IN_PROGRESS);
        task.setStartTime(now - 11_000);

        deciderService.checkTaskTimeout(taskDef, task);

        assertEquals(TaskModel.Status.TIMED_OUT, task.getStatus());
    }

    /** A system task started when scheduled does not run before its start delay is over. */
    @Test
    public void aTaskTimeoutWaitsForTheStartDelayOfATaskStartedWhenScheduled() {
        TaskDef taskDef = new TaskDef("test");
        taskDef.setTimeoutPolicy(TimeoutPolicy.RETRY);
        taskDef.setTimeoutSeconds(10);
        long now = System.currentTimeMillis();
        TaskModel task = scheduledTask(now - 35_000, 30);
        task.setStatus(TaskModel.Status.IN_PROGRESS);
        task.setStartTime(now - 35_000);

        deciderService.checkTaskTimeout(taskDef, task);

        assertEquals(TaskModel.Status.IN_PROGRESS, task.getStatus());
    }

    private static TaskDef pollTimeoutDef(int seconds) {
        TaskDef taskDef = new TaskDef("test");
        taskDef.setTimeoutPolicy(TimeoutPolicy.RETRY);
        taskDef.setPollTimeoutSeconds(seconds);
        return taskDef;
    }

    private static TaskModel scheduledTask(long scheduledTime, int startDelaySeconds) {
        TaskModel task = new TaskModel();
        task.setTaskType("test");
        task.setStatus(TaskModel.Status.SCHEDULED);
        task.setScheduledTime(scheduledTime);
        task.setStartDelayInSeconds(startDelaySeconds);
        return task;
    }

    @SuppressWarnings("unchecked")
    @Test
    public void testConcurrentTaskInputCalc() throws InterruptedException {
        TaskDef def = new TaskDef();

        Map<String, Object> inputMap = new HashMap<>();
        inputMap.put("path", "${workflow.input.inputLocation}");
        inputMap.put("type", "${workflow.input.sourceType}");
        inputMap.put("channelMapping", "${workflow.input.channelMapping}");

        List<Map<String, Object>> input = new LinkedList<>();
        input.add(inputMap);

        Map<String, Object> body = new HashMap<>();
        body.put("input", input);

        def.getInputTemplate().putAll(body);

        ExecutorService executorService = Executors.newFixedThreadPool(10);
        final int[] result = new int[10];
        CountDownLatch latch = new CountDownLatch(10);

        for (int i = 0; i < 10; i++) {
            final int x = i;
            executorService.submit(
                    () -> {
                        try {
                            Map<String, Object> workflowInput = new HashMap<>();
                            workflowInput.put("outputLocation", "baggins://outputlocation/" + x);
                            workflowInput.put("inputLocation", "baggins://inputlocation/" + x);
                            workflowInput.put("sourceType", "MuxedSource");
                            workflowInput.put("channelMapping", x);

                            WorkflowDef workflowDef = new WorkflowDef();
                            workflowDef.setName("testConcurrentTaskInputCalc");
                            workflowDef.setVersion(1);

                            WorkflowModel workflow = new WorkflowModel();
                            workflow.setWorkflowDefinition(workflowDef);
                            workflow.setInput(workflowInput);

                            Map<String, Object> taskInput =
                                    parametersUtils.getTaskInputV2(
                                            new HashMap<>(), workflow, null, def);

                            Object reqInputObj = taskInput.get("input");
                            assertNotNull(reqInputObj);
                            assertTrue(reqInputObj instanceof List);
                            List<Map<String, Object>> reqInput =
                                    (List<Map<String, Object>>) reqInputObj;

                            Object cmObj = reqInput.get(0).get("channelMapping");
                            assertNotNull(cmObj);
                            if (!(cmObj instanceof Number)) {
                                result[x] = -1;
                            } else {
                                Number channelMapping = (Number) cmObj;
                                result[x] = channelMapping.intValue();
                            }

                            latch.countDown();
                        } catch (Exception e) {
                            e.printStackTrace();
                        }
                    });
        }
        latch.await(1, TimeUnit.MINUTES);
        if (latch.getCount() > 0) {
            fail(
                    "Executions did not complete in a minute.  Something wrong with the build server?");
        }
        executorService.shutdownNow();
        for (int i = 0; i < result.length; i++) {
            assertEquals(i, result[i]);
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    public void testTaskRetry() {
        WorkflowModel workflow = createDefaultWorkflow();

        workflow.getWorkflowDefinition().setSchemaVersion(2);

        Map<String, Object> inputParams = new HashMap<>();
        inputParams.put("workflowInputParam", "${workflow.input.requestId}");
        inputParams.put("taskOutputParam", "${task2.output.location}");
        inputParams.put("constParam", "Some String value");
        inputParams.put("nullValue", null);
        inputParams.put("task2Status", "${task2.status}");
        inputParams.put("null", null);
        inputParams.put("task_id", "${CPEWF_TASK_ID}");

        Map<String, Object> env = new HashMap<>();
        env.put("env_task_id", "${CPEWF_TASK_ID}");
        inputParams.put("env", env);

        Map<String, Object> taskInput =
                parametersUtils.getTaskInput(inputParams, workflow, null, "t1");
        TaskModel task = new TaskModel();
        task.getInputData().putAll(taskInput);
        task.setStatus(TaskModel.Status.FAILED);
        task.setTaskId("t1");

        TaskDef taskDef = new TaskDef();
        WorkflowTask workflowTask = new WorkflowTask();
        workflowTask.getInputParameters().put("task_id", "${CPEWF_TASK_ID}");
        workflowTask.getInputParameters().put("env", env);

        Optional<TaskModel> task2 = deciderService.retry(taskDef, workflowTask, task, workflow);
        assertEquals("t1", task.getInputData().get("task_id"));
        assertEquals(
                "t1", ((Map<String, Object>) task.getInputData().get("env")).get("env_task_id"));

        assertNotSame(task.getTaskId(), task2.get().getTaskId());
        assertEquals(task2.get().getTaskId(), task2.get().getInputData().get("task_id"));
        assertEquals(
                task2.get().getTaskId(),
                ((Map<String, Object>) task2.get().getInputData().get("env")).get("env_task_id"));

        TaskModel task3 = new TaskModel();
        task3.getInputData().putAll(taskInput);
        task3.setStatus(TaskModel.Status.FAILED_WITH_TERMINAL_ERROR);
        task3.setTaskId("t1");
        when(metadataDAO.getWorkflowDef(anyString(), anyInt()))
                .thenReturn(Optional.of(new WorkflowDef()));
        exception.expect(TerminateWorkflowException.class);
        deciderService.retry(taskDef, workflowTask, task3, workflow);
    }

    @SuppressWarnings("unchecked")
    @Test
    public void testWorkflowTaskRetry() {
        WorkflowModel workflow = createDefaultWorkflow();

        workflow.getWorkflowDefinition().setSchemaVersion(2);

        Map<String, Object> inputParams = new HashMap<>();
        inputParams.put("workflowInputParam", "${workflow.input.requestId}");
        inputParams.put("taskOutputParam", "${task2.output.location}");
        inputParams.put("constParam", "Some String value");
        inputParams.put("nullValue", null);
        inputParams.put("task2Status", "${task2.status}");
        inputParams.put("null", null);
        inputParams.put("task_id", "${CPEWF_TASK_ID}");

        Map<String, Object> env = new HashMap<>();
        env.put("env_task_id", "${CPEWF_TASK_ID}");
        inputParams.put("env", env);

        Map<String, Object> taskInput =
                parametersUtils.getTaskInput(inputParams, workflow, null, "t1");

        // Create a first failed task
        TaskModel task = new TaskModel();
        task.getInputData().putAll(taskInput);
        task.setStatus(TaskModel.Status.FAILED);
        task.setTaskId("t1");

        TaskDef taskDef = new TaskDef();
        assertEquals(3, taskDef.getRetryCount());

        WorkflowTask workflowTask = new WorkflowTask();
        workflowTask.getInputParameters().put("task_id", "${CPEWF_TASK_ID}");
        workflowTask.getInputParameters().put("env", env);
        workflowTask.setRetryCount(1);

        // Retry the failed task and assert that a new one has been created
        Optional<TaskModel> task2 = deciderService.retry(taskDef, workflowTask, task, workflow);
        assertEquals("t1", task.getInputData().get("task_id"));
        assertEquals(
                "t1", ((Map<String, Object>) task.getInputData().get("env")).get("env_task_id"));

        assertNotSame(task.getTaskId(), task2.get().getTaskId());
        assertEquals(task2.get().getTaskId(), task2.get().getInputData().get("task_id"));
        assertEquals(
                task2.get().getTaskId(),
                ((Map<String, Object>) task2.get().getInputData().get("env")).get("env_task_id"));

        // Set the retried task to FAILED, retry it again and assert that the workflow
        // failed
        task2.get().setStatus(TaskModel.Status.FAILED);
        exception.expect(TerminateWorkflowException.class);
        final Optional<TaskModel> task3 =
                deciderService.retry(taskDef, workflowTask, task2.get(), workflow);

        assertFalse(task3.isPresent());
        assertEquals(WorkflowModel.Status.FAILED, workflow.getStatus());
    }

    @Test
    public void testLinearBackoff() {
        WorkflowModel workflow = createDefaultWorkflow();

        TaskModel task = new TaskModel();
        task.setStatus(TaskModel.Status.FAILED);
        task.setTaskId("t1");

        TaskDef taskDef = new TaskDef();
        taskDef.setRetryDelaySeconds(60);
        taskDef.setRetryLogic(TaskDef.RetryLogic.LINEAR_BACKOFF);
        taskDef.setBackoffScaleFactor(2);
        WorkflowTask workflowTask = new WorkflowTask();

        Optional<TaskModel> task2 = deciderService.retry(taskDef, workflowTask, task, workflow);
        assertEquals(120, task2.get().getCallbackAfterSeconds()); // 60*2*1

        Optional<TaskModel> task3 =
                deciderService.retry(taskDef, workflowTask, task2.get(), workflow);
        assertEquals(240, task3.get().getCallbackAfterSeconds()); // 60*2*2

        Optional<TaskModel> task4 =
                deciderService.retry(taskDef, workflowTask, task3.get(), workflow);
        // // 60*2*3
        assertEquals(360, task4.get().getCallbackAfterSeconds()); // 60*2*3

        taskDef.setRetryCount(Integer.MAX_VALUE);
        task4.get().setRetryCount(Integer.MAX_VALUE - 100);
        Optional<TaskModel> task5 =
                deciderService.retry(taskDef, workflowTask, task4.get(), workflow);
        assertEquals(Integer.MAX_VALUE, task5.get().getCallbackAfterSeconds());
    }

    @Test
    public void testExponentialBackoff() {
        WorkflowModel workflow = createDefaultWorkflow();

        TaskModel task = new TaskModel();
        task.setStatus(TaskModel.Status.FAILED);
        task.setTaskId("t1");

        TaskDef taskDef = new TaskDef();
        taskDef.setRetryDelaySeconds(60);
        taskDef.setRetryLogic(TaskDef.RetryLogic.EXPONENTIAL_BACKOFF);
        WorkflowTask workflowTask = new WorkflowTask();

        Optional<TaskModel> task2 = deciderService.retry(taskDef, workflowTask, task, workflow);
        assertEquals(60, task2.get().getCallbackAfterSeconds());

        Optional<TaskModel> task3 =
                deciderService.retry(taskDef, workflowTask, task2.get(), workflow);
        assertEquals(120, task3.get().getCallbackAfterSeconds());

        Optional<TaskModel> task4 =
                deciderService.retry(taskDef, workflowTask, task3.get(), workflow);
        assertEquals(240, task4.get().getCallbackAfterSeconds());

        taskDef.setRetryCount(Integer.MAX_VALUE);
        task4.get().setRetryCount(Integer.MAX_VALUE - 100);
        Optional<TaskModel> task5 =
                deciderService.retry(taskDef, workflowTask, task4.get(), workflow);
        assertEquals(Integer.MAX_VALUE, task5.get().getCallbackAfterSeconds());
    }

    @Test
    public void testExponentialBackoffWithMaxDelayCap() {
        WorkflowModel workflow = createDefaultWorkflow();

        TaskModel task = new TaskModel();
        task.setStatus(TaskModel.Status.FAILED);
        task.setTaskId("t1");

        TaskDef taskDef = new TaskDef();
        taskDef.setRetryCount(10);
        taskDef.setRetryDelaySeconds(60);
        taskDef.setRetryLogic(TaskDef.RetryLogic.EXPONENTIAL_BACKOFF);
        taskDef.setMaxRetryDelaySeconds(200); // cap at 200 s
        WorkflowTask workflowTask = new WorkflowTask();

        // retry 0: 60 * 2^0 = 60 — below cap
        Optional<TaskModel> task2 = deciderService.retry(taskDef, workflowTask, task, workflow);
        assertEquals(60, task2.get().getCallbackAfterSeconds());

        // retry 1: 60 * 2^1 = 120 — below cap
        Optional<TaskModel> task3 =
                deciderService.retry(taskDef, workflowTask, task2.get(), workflow);
        assertEquals(120, task3.get().getCallbackAfterSeconds());

        // retry 2: 60 * 2^2 = 240 — exceeds cap, should be clamped to 200
        Optional<TaskModel> task4 =
                deciderService.retry(taskDef, workflowTask, task3.get(), workflow);
        assertEquals(200, task4.get().getCallbackAfterSeconds());

        // retry 3: 60 * 2^3 = 480 — still capped at 200
        Optional<TaskModel> task5 =
                deciderService.retry(taskDef, workflowTask, task4.get(), workflow);
        assertEquals(200, task5.get().getCallbackAfterSeconds());
    }

    @Test
    public void testLinearBackoffWithMaxDelayCap() {
        WorkflowModel workflow = createDefaultWorkflow();

        TaskModel task = new TaskModel();
        task.setStatus(TaskModel.Status.FAILED);
        task.setTaskId("t1");

        TaskDef taskDef = new TaskDef();
        taskDef.setRetryCount(10);
        taskDef.setRetryDelaySeconds(60);
        taskDef.setRetryLogic(TaskDef.RetryLogic.LINEAR_BACKOFF);
        taskDef.setBackoffScaleFactor(2);
        taskDef.setMaxRetryDelaySeconds(250); // cap at 250 s
        WorkflowTask workflowTask = new WorkflowTask();

        // retry 0: 60 * 2 * 1 = 120 — below cap
        Optional<TaskModel> task2 = deciderService.retry(taskDef, workflowTask, task, workflow);
        assertEquals(120, task2.get().getCallbackAfterSeconds());

        // retry 1: 60 * 2 * 2 = 240 — below cap
        Optional<TaskModel> task3 =
                deciderService.retry(taskDef, workflowTask, task2.get(), workflow);
        assertEquals(240, task3.get().getCallbackAfterSeconds());

        // retry 2: 60 * 2 * 3 = 360 — exceeds cap, should be clamped to 250
        Optional<TaskModel> task4 =
                deciderService.retry(taskDef, workflowTask, task3.get(), workflow);
        assertEquals(250, task4.get().getCallbackAfterSeconds());

        // retry 3: 60 * 2 * 4 = 480 — still capped at 250
        Optional<TaskModel> task5 =
                deciderService.retry(taskDef, workflowTask, task4.get(), workflow);
        assertEquals(250, task5.get().getCallbackAfterSeconds());
    }

    @Test
    public void testJitterAddedToRetryDelay() {
        WorkflowModel workflow = createDefaultWorkflow();

        TaskModel task = new TaskModel();
        task.setStatus(TaskModel.Status.FAILED);
        task.setTaskId("t1");

        TaskDef taskDef = new TaskDef();
        taskDef.setRetryCount(10);
        taskDef.setRetryDelaySeconds(60);
        taskDef.setRetryLogic(TaskDef.RetryLogic.FIXED);
        taskDef.setBackoffJitterMs(5000); // up to 5 000 ms of jitter
        WorkflowTask workflowTask = new WorkflowTask();

        Optional<TaskModel> retried = deciderService.retry(taskDef, workflowTask, task, workflow);

        // callbackAfterSeconds stays at the base delay
        assertEquals(60, retried.get().getCallbackAfterSeconds());
        // callbackAfterMs must be in [60_000, 65_000]
        long callbackMs = retried.get().getCallbackAfterMs();
        assertTrue("callbackAfterMs should be >= base delay ms", callbackMs >= 60_000);
        assertTrue(
                "callbackAfterMs should be <= base delay ms + maxJitterMs", callbackMs <= 65_000);
    }

    @Test
    public void testJitterZeroMeansNoJitter() {
        WorkflowModel workflow = createDefaultWorkflow();

        TaskModel task = new TaskModel();
        task.setStatus(TaskModel.Status.FAILED);
        task.setTaskId("t1");

        TaskDef taskDef = new TaskDef();
        taskDef.setRetryCount(10);
        taskDef.setRetryDelaySeconds(60);
        taskDef.setRetryLogic(TaskDef.RetryLogic.FIXED);
        taskDef.setBackoffJitterMs(0); // no jitter
        WorkflowTask workflowTask = new WorkflowTask();

        Optional<TaskModel> retried = deciderService.retry(taskDef, workflowTask, task, workflow);

        assertEquals(60, retried.get().getCallbackAfterSeconds());
        assertEquals(60_000, retried.get().getCallbackAfterMs());
    }

    @Test
    public void testRetryClearsStaleOutputArtifacts() {
        WorkflowModel workflow = createDefaultWorkflow();

        TaskModel task = new TaskModel();
        task.setStatus(TaskModel.Status.FAILED);
        task.setTaskId("t1");
        task.setUpdateTime(12345L);
        task.setExternalOutputPayloadStoragePath("old-output.json");
        task.getOutputData().put("result", "stale");
        task.getInputData().put("subWorkflowId", "old-subworkflow-id");

        TaskDef taskDef = new TaskDef();
        taskDef.setRetryCount(10);
        taskDef.setRetryDelaySeconds(0);
        taskDef.setRetryLogic(TaskDef.RetryLogic.FIXED);
        WorkflowTask workflowTask = new WorkflowTask();

        Optional<TaskModel> retried = deciderService.retry(taskDef, workflowTask, task, workflow);

        assertEquals(0, retried.get().getUpdateTime());
        assertNull(retried.get().getExternalOutputPayloadStoragePath());
        assertTrue(retried.get().getOutputData().isEmpty());
        assertFalse(retried.get().getInputData().containsKey("subWorkflowId"));
    }

    @Test
    public void testJitterWithExponentialBackoff() {
        WorkflowModel workflow = createDefaultWorkflow();

        TaskModel task = new TaskModel();
        task.setStatus(TaskModel.Status.FAILED);
        task.setTaskId("t1");

        TaskDef taskDef = new TaskDef();
        taskDef.setRetryCount(10);
        taskDef.setRetryDelaySeconds(10);
        taskDef.setRetryLogic(TaskDef.RetryLogic.EXPONENTIAL_BACKOFF);
        taskDef.setBackoffJitterMs(2000); // up to 2 000 ms of jitter
        WorkflowTask workflowTask = new WorkflowTask();

        // retry 0: base = 10 * 2^0 = 10 s → callbackAfterMs in [10_000, 12_000]
        Optional<TaskModel> task2 = deciderService.retry(taskDef, workflowTask, task, workflow);
        assertEquals(10, task2.get().getCallbackAfterSeconds());
        assertTrue(task2.get().getCallbackAfterMs() >= 10_000);
        assertTrue(task2.get().getCallbackAfterMs() <= 12_000);

        // retry 1: base = 10 * 2^1 = 20 s → callbackAfterMs in [20_000, 22_000]
        Optional<TaskModel> task3 =
                deciderService.retry(taskDef, workflowTask, task2.get(), workflow);
        assertEquals(20, task3.get().getCallbackAfterSeconds());
        assertTrue(task3.get().getCallbackAfterMs() >= 20_000);
        assertTrue(task3.get().getCallbackAfterMs() <= 22_000);
    }

    /** Boundary: maxRetryDelaySeconds=0 means cap is disabled — delays grow uncapped. */
    @Test
    public void testMaxRetryDelaySeconds_zeroMeansNoCap() {
        WorkflowModel workflow = createDefaultWorkflow();
        TaskModel task = new TaskModel();
        task.setStatus(TaskModel.Status.FAILED);
        task.setTaskId("t1");

        TaskDef taskDef = new TaskDef();
        taskDef.setRetryCount(10);
        taskDef.setRetryDelaySeconds(10);
        taskDef.setRetryLogic(TaskDef.RetryLogic.EXPONENTIAL_BACKOFF);
        taskDef.setMaxRetryDelaySeconds(0); // disabled
        WorkflowTask workflowTask = new WorkflowTask();

        // retry 0: 10s; retry 1: 20s; retry 2: 40s — all uncapped
        Optional<TaskModel> t1 = deciderService.retry(taskDef, workflowTask, task, workflow);
        assertEquals(10, t1.get().getCallbackAfterSeconds());

        Optional<TaskModel> t2 = deciderService.retry(taskDef, workflowTask, t1.get(), workflow);
        assertEquals(20, t2.get().getCallbackAfterSeconds());

        Optional<TaskModel> t3 = deciderService.retry(taskDef, workflowTask, t2.get(), workflow);
        assertEquals(
                "cap=0 must be treated as disabled: 10*2^2=40s is NOT capped",
                40,
                t3.get().getCallbackAfterSeconds());
    }

    /** Boundary: cap < retryDelaySeconds — cap fires immediately from the first retry. */
    @Test
    public void testMaxRetryDelaySeconds_capLessThanBaseDelay() {
        WorkflowModel workflow = createDefaultWorkflow();
        TaskModel task = new TaskModel();
        task.setStatus(TaskModel.Status.FAILED);
        task.setTaskId("t1");

        TaskDef taskDef = new TaskDef();
        taskDef.setRetryCount(10);
        taskDef.setRetryDelaySeconds(60);
        taskDef.setRetryLogic(TaskDef.RetryLogic.FIXED);
        taskDef.setMaxRetryDelaySeconds(10); // cap < base
        WorkflowTask workflowTask = new WorkflowTask();

        Optional<TaskModel> t1 = deciderService.retry(taskDef, workflowTask, task, workflow);
        assertEquals(
                "FIXED base=60s must be capped to 10s immediately",
                10,
                t1.get().getCallbackAfterSeconds());

        Optional<TaskModel> t2 = deciderService.retry(taskDef, workflowTask, t1.get(), workflow);
        assertEquals(
                "All subsequent retries must also be capped at 10s",
                10,
                t2.get().getCallbackAfterSeconds());
    }

    /** Boundary: jitterMs=1 (minimum non-zero) — callbackAfterMs is base or base+1. */
    @Test
    public void testJitterMs_minimumOneMs() {
        WorkflowModel workflow = createDefaultWorkflow();
        TaskModel task = new TaskModel();
        task.setStatus(TaskModel.Status.FAILED);
        task.setTaskId("t1");

        TaskDef taskDef = new TaskDef();
        taskDef.setRetryCount(10);
        taskDef.setRetryDelaySeconds(30);
        taskDef.setRetryLogic(TaskDef.RetryLogic.FIXED);
        taskDef.setBackoffJitterMs(1);
        WorkflowTask workflowTask = new WorkflowTask();

        Optional<TaskModel> retried = deciderService.retry(taskDef, workflowTask, task, workflow);
        assertEquals(30, retried.get().getCallbackAfterSeconds());
        // callbackAfterMs must be in [30_000, 30_001]
        assertTrue(retried.get().getCallbackAfterMs() >= 30_000);
        assertTrue(
                "With jitter=1ms, callbackAfterMs must be in [30000, 30001]; was "
                        + retried.get().getCallbackAfterMs(),
                retried.get().getCallbackAfterMs() <= 30_001);
    }

    /** Statistical: multiple retries with jitter produce different callbackAfterMs values. */
    @Test
    public void testJitter_producesVariance() {
        WorkflowModel workflow = createDefaultWorkflow();

        TaskDef taskDef = new TaskDef();
        taskDef.setRetryCount(20);
        taskDef.setRetryDelaySeconds(10);
        taskDef.setRetryLogic(TaskDef.RetryLogic.FIXED);
        taskDef.setBackoffJitterMs(2000);
        WorkflowTask workflowTask = new WorkflowTask();

        // Collect callbackAfterMs from 10 independent retry calls
        java.util.Set<Long> distinctMs = new java.util.HashSet<>();
        TaskModel task = new TaskModel();
        task.setStatus(TaskModel.Status.FAILED);
        task.setTaskId("t0");
        task.setRetryCount(0);

        for (int i = 0; i < 10; i++) {
            TaskModel t = new TaskModel();
            t.setStatus(TaskModel.Status.FAILED);
            t.setTaskId("t-" + i);
            t.setRetryCount(0);
            distinctMs.add(
                    deciderService
                            .retry(taskDef, workflowTask, t, workflow)
                            .get()
                            .getCallbackAfterMs());
        }

        // With 2000ms jitter over 10 retries, getting 10 identical values is astronomically
        // unlikely
        assertTrue(
                "jitter must produce variance across multiple retries; all 10 had same callbackAfterMs",
                distinctMs.size() > 1);
    }

    // -------------------------------------------------------------------------
    // totalTimeoutSeconds
    // -------------------------------------------------------------------------

    @Test
    public void testCheckTotalTimeout_notExceeded_noTimeout() {
        WorkflowModel workflow = createDefaultWorkflow();
        TaskModel task = new TaskModel();
        task.setStatus(TaskModel.Status.IN_PROGRESS);
        task.setTaskId("t1");
        task.setTaskDefName("test");
        task.setWorkflowInstanceId(workflow.getWorkflowId());
        task.setFirstScheduledTime(System.currentTimeMillis()); // just now — not exceeded

        TaskDef taskDef = new TaskDef();
        taskDef.setTotalTimeoutSeconds(60);

        // Should be a no-op; task status must remain IN_PROGRESS
        deciderService.checkTotalTimeout(taskDef, task);
        assertEquals(TaskModel.Status.IN_PROGRESS, task.getStatus());
    }

    @Test
    public void testCheckTotalTimeout_exceeded_timesOutTask() {
        WorkflowModel workflow = createDefaultWorkflow();
        TaskModel task = new TaskModel();
        task.setStatus(TaskModel.Status.IN_PROGRESS);
        task.setTaskId("t1");
        task.setTaskDefName("test");
        task.setWorkflowInstanceId(workflow.getWorkflowId());
        // Push firstScheduledTime far into the past so the budget is exhausted
        task.setFirstScheduledTime(System.currentTimeMillis() - 120_000); // 120s ago

        TaskDef taskDef = new TaskDef();
        taskDef.setTotalTimeoutSeconds(60); // budget = 60s, elapsed > 60s
        taskDef.setTimeoutPolicy(TaskDef.TimeoutPolicy.RETRY);

        deciderService.checkTotalTimeout(taskDef, task);
        assertEquals(
                "RETRY policy sets task to TIMED_OUT",
                TaskModel.Status.TIMED_OUT,
                task.getStatus());
    }

    @Test(expected = com.netflix.conductor.core.exception.TerminateWorkflowException.class)
    public void testCheckTotalTimeout_exceeded_timeOutWfPolicy_terminatesWorkflow() {
        WorkflowModel workflow = createDefaultWorkflow();
        TaskModel task = new TaskModel();
        task.setStatus(TaskModel.Status.IN_PROGRESS);
        task.setTaskId("t1");
        task.setTaskDefName("test");
        task.setWorkflowInstanceId(workflow.getWorkflowId());
        task.setFirstScheduledTime(System.currentTimeMillis() - 120_000);

        TaskDef taskDef = new TaskDef();
        taskDef.setTotalTimeoutSeconds(60);
        taskDef.setTimeoutPolicy(TaskDef.TimeoutPolicy.TIME_OUT_WF);

        deciderService.checkTotalTimeout(taskDef, task); // must throw
    }

    @Test
    public void testCheckTotalTimeout_zeroDisabled_noTimeout() {
        WorkflowModel workflow = createDefaultWorkflow();
        TaskModel task = new TaskModel();
        task.setStatus(TaskModel.Status.IN_PROGRESS);
        task.setTaskId("t1");
        task.setTaskDefName("test");
        task.setWorkflowInstanceId(workflow.getWorkflowId());
        task.setFirstScheduledTime(System.currentTimeMillis() - 120_000); // way past any sane limit

        TaskDef taskDef = new TaskDef();
        taskDef.setTotalTimeoutSeconds(0); // disabled

        deciderService.checkTotalTimeout(taskDef, task);
        assertEquals(
                "totalTimeoutSeconds=0 means disabled; status must be unchanged",
                TaskModel.Status.IN_PROGRESS,
                task.getStatus());
    }

    @Test
    public void testCheckTotalTimeout_firstScheduledTimeZero_skipped() {
        // Tasks created before firstScheduledTime was introduced have value 0 —
        // the check must be skipped for backward compatibility.
        WorkflowModel workflow = createDefaultWorkflow();
        TaskModel task = new TaskModel();
        task.setStatus(TaskModel.Status.IN_PROGRESS);
        task.setTaskId("t1");
        task.setTaskDefName("test");
        task.setWorkflowInstanceId(workflow.getWorkflowId());
        task.setFirstScheduledTime(0); // pre-feature task

        TaskDef taskDef = new TaskDef();
        taskDef.setTotalTimeoutSeconds(1); // very tight budget

        deciderService.checkTotalTimeout(taskDef, task);
        assertEquals(
                "firstScheduledTime=0 must be skipped for backward compat",
                TaskModel.Status.IN_PROGRESS,
                task.getStatus());
    }

    @Test(expected = com.netflix.conductor.core.exception.TerminateWorkflowException.class)
    public void testRetry_totalTimeoutExceeded_preventsRetry() {
        WorkflowModel workflow = createDefaultWorkflow();
        TaskModel task = new TaskModel();
        task.setStatus(TaskModel.Status.FAILED);
        task.setTaskId("t1");
        task.setReasonForIncompletion("test failure");
        task.setFirstScheduledTime(System.currentTimeMillis() - 200_000); // 200s ago

        TaskDef taskDef = new TaskDef();
        taskDef.setRetryCount(10); // plenty of retries left
        taskDef.setRetryDelaySeconds(1);
        taskDef.setRetryLogic(TaskDef.RetryLogic.FIXED);
        taskDef.setTotalTimeoutSeconds(60); // budget = 60s, elapsed = 200s → exceeded
        WorkflowTask workflowTask = new WorkflowTask();

        // Must throw TerminateWorkflowException — total timeout exceeded, no retry
        deciderService.retry(taskDef, workflowTask, task, workflow);
    }

    @Test
    public void testRetry_totalTimeoutNotYetExceeded_retriesNormally() {
        WorkflowModel workflow = createDefaultWorkflow();
        TaskModel task = new TaskModel();
        task.setStatus(TaskModel.Status.FAILED);
        task.setTaskId("t1");
        task.setReasonForIncompletion("test failure");
        task.setFirstScheduledTime(System.currentTimeMillis()); // just now — budget not exhausted

        TaskDef taskDef = new TaskDef();
        taskDef.setRetryCount(10);
        taskDef.setRetryDelaySeconds(1);
        taskDef.setRetryLogic(TaskDef.RetryLogic.FIXED);
        taskDef.setTotalTimeoutSeconds(3600); // 1 hour budget — far from exceeded
        WorkflowTask workflowTask = new WorkflowTask();

        Optional<TaskModel> retried = deciderService.retry(taskDef, workflowTask, task, workflow);
        assertTrue("retry must succeed when total budget is not exhausted", retried.isPresent());
        assertEquals(1, retried.get().getRetryCount());
    }

    /** ALERT_ONLY policy: checkTotalTimeout should only log — task must remain unchanged. */
    @Test
    public void testCheckTotalTimeout_alertOnlyPolicy_onlyLogs() {
        WorkflowModel workflow = createDefaultWorkflow();
        TaskModel task = new TaskModel();
        task.setStatus(TaskModel.Status.IN_PROGRESS);
        task.setTaskId("t1");
        task.setTaskDefName("test");
        task.setWorkflowInstanceId(workflow.getWorkflowId());
        task.setFirstScheduledTime(System.currentTimeMillis() - 120_000);

        TaskDef taskDef = new TaskDef();
        taskDef.setTotalTimeoutSeconds(60);
        taskDef.setTimeoutPolicy(TaskDef.TimeoutPolicy.ALERT_ONLY);

        deciderService.checkTotalTimeout(taskDef, task);
        // ALERT_ONLY must NOT change task status — it only logs
        assertEquals(
                "ALERT_ONLY must not change task status",
                TaskModel.Status.IN_PROGRESS,
                task.getStatus());
    }

    private TaskModel failedOverBudget() {
        TaskModel task = new TaskModel();
        task.setStatus(TaskModel.Status.FAILED);
        task.setTaskId("t1");
        task.setTaskType("SIMPLE");
        task.setReasonForIncompletion("worker failure");
        task.setFirstScheduledTime(System.currentTimeMillis() - 200_000);
        return task;
    }

    private TaskDef budgetOf60Seconds(TaskDef.TimeoutPolicy policy) {
        TaskDef taskDef = new TaskDef();
        taskDef.setRetryCount(10);
        taskDef.setRetryDelaySeconds(1);
        taskDef.setRetryLogic(TaskDef.RetryLogic.FIXED);
        taskDef.setTotalTimeoutSeconds(60);
        taskDef.setTimeoutPolicy(policy);
        return taskDef;
    }

    private TaskModel silentAttempt() {
        TaskModel task = new TaskModel();
        task.setStatus(TaskModel.Status.IN_PROGRESS);
        task.setTaskId("t1");
        return task;
    }

    private TaskDef responseTimeoutOf(TaskDef.TimeoutPolicy policy) {
        TaskDef taskDef = new TaskDef();
        taskDef.setResponseTimeoutSeconds(10);
        taskDef.setTimeoutPolicy(policy);
        return taskDef;
    }

    @Test
    public void testResponseTimeout_default_timesOutTheAttemptOnly() {
        TaskModel task = silentAttempt();
        deciderService.timeoutTask(responseTimeoutOf(TaskDef.TimeoutPolicy.TIME_OUT_WF), task);
        assertEquals(TaskModel.Status.TIMED_OUT, task.getStatus());
    }

    @Test
    public void testResponseTimeout_default_ignoresAlertOnly() {
        TaskModel task = silentAttempt();
        deciderService.timeoutTask(responseTimeoutOf(TaskDef.TimeoutPolicy.ALERT_ONLY), task);
        assertEquals(TaskModel.Status.TIMED_OUT, task.getStatus());
    }

    @Test
    public void testResponseTimeout_alertOnly_leavesTheAttemptRunning() {
        deciderService.setResponseTimeoutFollowsTimeoutPolicy(true);
        TaskModel task = silentAttempt();
        deciderService.timeoutTask(responseTimeoutOf(TaskDef.TimeoutPolicy.ALERT_ONLY), task);
        assertEquals(TaskModel.Status.IN_PROGRESS, task.getStatus());
    }

    @Test
    public void testResponseTimeout_retry_timesOutTheAttempt() {
        deciderService.setResponseTimeoutFollowsTimeoutPolicy(true);
        TaskModel task = silentAttempt();
        deciderService.timeoutTask(responseTimeoutOf(TaskDef.TimeoutPolicy.RETRY), task);
        assertEquals(TaskModel.Status.TIMED_OUT, task.getStatus());
    }

    @Test(expected = TerminateWorkflowException.class)
    public void testResponseTimeout_timeOutWf_timesOutTheWorkflow() {
        deciderService.setResponseTimeoutFollowsTimeoutPolicy(true);
        deciderService.timeoutTask(
                responseTimeoutOf(TaskDef.TimeoutPolicy.TIME_OUT_WF), silentAttempt());
    }

    @Test(expected = TerminateWorkflowException.class)
    public void testResponseTimeout_nullPolicy_usesTheDefaultPolicy() {
        deciderService.setResponseTimeoutFollowsTimeoutPolicy(true);
        deciderService.timeoutTask(responseTimeoutOf(null), silentAttempt());
    }

    @Test
    public void testResponseTimeout_doesNotCountAsTaskTimeout() {
        deciderService.setResponseTimeoutFollowsTimeoutPolicy(true);
        TaskModel task = silentAttempt();
        task.setTaskDefName("response_timeout_metric_task");
        deciderService.timeoutTask(responseTimeoutOf(TaskDef.TimeoutPolicy.RETRY), task);
        assertEquals(
                0.0,
                Monitors.getCounter("task_timeout", "taskType", "response_timeout_metric_task")
                        .count(),
                0.001);
    }

    /** The total budget is a hard limit: ALERT_ONLY does not allow a retry after it. */
    @Test
    public void testRetry_totalTimeoutExceeded_alertOnlyPolicy_stillTerminates() {
        try {
            deciderService.retry(
                    budgetOf60Seconds(TaskDef.TimeoutPolicy.ALERT_ONLY),
                    new WorkflowTask(),
                    failedOverBudget(),
                    createDefaultWorkflow());
            fail("expected the workflow to end");
        } catch (TerminateWorkflowException e) {
            assertEquals(WorkflowModel.Status.FAILED, e.getWorkflowStatus());
        }
    }

    /** Under RETRY a spent budget allows no attempt, so an optional task completes with errors. */
    @Test
    public void testRetry_totalTimeoutExceeded_retryPolicy_optionalNotRetried() {
        WorkflowTask workflowTask = new WorkflowTask();
        workflowTask.setOptional(true);
        Optional<TaskModel> retried =
                deciderService.retry(
                        budgetOf60Seconds(TaskDef.TimeoutPolicy.RETRY),
                        workflowTask,
                        failedOverBudget(),
                        createDefaultWorkflow());
        assertFalse(retried.isPresent());
    }

    /** A task that its worker failed stays FAILED over the budget, and the workflow ends FAILED. */
    @Test
    public void testRetry_totalTimeoutExceeded_timeOutWfPolicy_failedTaskFailsWorkflow() {
        WorkflowTask workflowTask = new WorkflowTask();
        workflowTask.setOptional(true);
        TaskModel task = failedOverBudget();
        try {
            deciderService.retry(
                    budgetOf60Seconds(TaskDef.TimeoutPolicy.TIME_OUT_WF),
                    workflowTask,
                    task,
                    createDefaultWorkflow());
            fail("expected the workflow to end");
        } catch (TerminateWorkflowException e) {
            assertEquals(WorkflowModel.Status.FAILED, e.getWorkflowStatus());
            assertEquals(TaskModel.Status.FAILED, task.getStatus());
        }
    }

    @Test(expected = com.netflix.conductor.core.exception.TerminateWorkflowException.class)
    public void testRetry_totalTimeoutZero_doesNotPreventRetry() {
        // totalTimeoutSeconds=0 means disabled — retries must still be allowed (up to retryCount).
        // When retryCount is 0, the task fails terminally as usual (TerminateWorkflowException),
        // but NOT because of total timeout.
        WorkflowModel workflow = createDefaultWorkflow();
        TaskModel task = new TaskModel();
        task.setStatus(TaskModel.Status.FAILED);
        task.setTaskId("t1");
        task.setReasonForIncompletion("failure");
        task.setFirstScheduledTime(System.currentTimeMillis() - 200_000);

        TaskDef taskDef = new TaskDef();
        taskDef.setRetryCount(
                0); // no retries — will throw, but due to retryCount=0, not total timeout
        taskDef.setTotalTimeoutSeconds(0); // disabled
        WorkflowTask workflowTask = new WorkflowTask();

        deciderService.retry(taskDef, workflowTask, task, workflow);
    }

    @Test
    public void testFork() throws IOException {
        InputStream stream = TestDeciderService.class.getResourceAsStream("/test.json");
        WorkflowModel workflow = objectMapper.readValue(stream, WorkflowModel.class);

        DeciderOutcome outcome = deciderService.decide(workflow);
        assertFalse(outcome.isComplete);
        assertEquals(5, outcome.tasksToBeScheduled.size());
        assertEquals(1, outcome.tasksToBeUpdated.size());
    }

    @Test
    public void testDecideSuccessfulWorkflow() {
        WorkflowDef workflowDef = createLinearWorkflow();

        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(workflowDef);
        workflow.setStatus(WorkflowModel.Status.RUNNING);

        TaskModel task1 = new TaskModel();
        task1.setTaskType("junit_task_l1");
        task1.setReferenceTaskName("s1");
        task1.setSeq(1);
        task1.setRetried(false);
        task1.setExecuted(false);
        task1.setStatus(TaskModel.Status.COMPLETED);

        workflow.getTasks().add(task1);

        DeciderOutcome deciderOutcome = deciderService.decide(workflow);
        assertNotNull(deciderOutcome);

        assertFalse(workflow.getTaskByRefName("s1").isRetried());
        assertEquals(1, deciderOutcome.tasksToBeUpdated.size());
        assertEquals("s1", deciderOutcome.tasksToBeUpdated.get(0).getReferenceTaskName());
        assertEquals(1, deciderOutcome.tasksToBeScheduled.size());
        assertEquals("s2", deciderOutcome.tasksToBeScheduled.get(0).getReferenceTaskName());
        assertFalse(deciderOutcome.isComplete);

        TaskModel task2 = new TaskModel();
        task2.setTaskType("junit_task_l2");
        task2.setReferenceTaskName("s2");
        task2.setSeq(2);
        task2.setRetried(false);
        task2.setExecuted(false);
        task2.setStatus(TaskModel.Status.COMPLETED);
        workflow.getTasks().add(task2);

        deciderOutcome = deciderService.decide(workflow);
        assertNotNull(deciderOutcome);
        assertTrue(workflow.getTaskByRefName("s2").isExecuted());
        assertFalse(workflow.getTaskByRefName("s2").isRetried());
        assertEquals(1, deciderOutcome.tasksToBeUpdated.size());
        assertEquals("s2", deciderOutcome.tasksToBeUpdated.get(0).getReferenceTaskName());
        assertEquals(0, deciderOutcome.tasksToBeScheduled.size());
        assertTrue(deciderOutcome.isComplete);
    }

    @Test
    public void testDecideWithLoopTask() {
        WorkflowDef workflowDef = createLinearWorkflow();

        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(workflowDef);
        workflow.setStatus(WorkflowModel.Status.RUNNING);

        TaskModel task1 = new TaskModel();
        task1.setTaskType("junit_task_l1");
        task1.setReferenceTaskName("s1");
        task1.setSeq(1);
        task1.setIteration(1);
        task1.setRetried(false);
        task1.setExecuted(false);
        task1.setStatus(TaskModel.Status.COMPLETED);

        workflow.getTasks().add(task1);

        DeciderOutcome deciderOutcome = deciderService.decide(workflow);
        assertNotNull(deciderOutcome);

        assertFalse(workflow.getTaskByRefName("s1").isRetried());
        assertEquals(1, deciderOutcome.tasksToBeUpdated.size());
        assertEquals("s1", deciderOutcome.tasksToBeUpdated.get(0).getReferenceTaskName());
        assertEquals(1, deciderOutcome.tasksToBeScheduled.size());
        assertEquals("s2__1", deciderOutcome.tasksToBeScheduled.get(0).getReferenceTaskName());
        assertFalse(deciderOutcome.isComplete);
    }

    @Test
    public void testDecideFailedTask() {
        WorkflowDef workflowDef = createLinearWorkflow();

        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(workflowDef);
        workflow.setStatus(WorkflowModel.Status.RUNNING);

        TaskModel task = new TaskModel();
        task.setTaskType("junit_task_l1");
        task.setReferenceTaskName("s1");
        task.setSeq(1);
        task.setRetried(false);
        task.setExecuted(false);
        task.setStatus(TaskModel.Status.FAILED);

        WorkflowTask workflowTask = new WorkflowTask();
        workflowTask.setTaskReferenceName("s1");
        workflowTask.setName("junit_task_l1");
        workflowTask.setTaskDefinition(new TaskDef("junit_task_l1"));
        task.setWorkflowTask(workflowTask);

        workflow.getTasks().add(task);

        DeciderOutcome deciderOutcome = deciderService.decide(workflow);
        assertNotNull(deciderOutcome);
        assertFalse(workflow.getTaskByRefName("s1").isExecuted());
        assertTrue(workflow.getTaskByRefName("s1").isRetried());
        assertEquals(1, deciderOutcome.tasksToBeUpdated.size());
        assertEquals("s1", deciderOutcome.tasksToBeUpdated.get(0).getReferenceTaskName());
        assertEquals(1, deciderOutcome.tasksToBeScheduled.size());
        assertEquals("s1", deciderOutcome.tasksToBeScheduled.get(0).getReferenceTaskName());
        assertFalse(deciderOutcome.isComplete);
    }

    @Test
    public void testDecideDoesNotFailScheduledSubWorkflowTask() {
        WorkflowTask subWorkflowTask = new WorkflowTask();
        subWorkflowTask.setName("child_workflow");
        subWorkflowTask.setTaskReferenceName("sub1");
        subWorkflowTask.setType(SUB_WORKFLOW.name());
        subWorkflowTask.setTaskDefinition(new TaskDef("child_workflow"));
        subWorkflowTask.setSubWorkflowParam(new SubWorkflowParams());

        WorkflowDef workflowDef = new WorkflowDef();
        workflowDef.setName("scheduled_subworkflow_workflow");
        workflowDef.setVersion(1);
        workflowDef.setTasks(Collections.singletonList(subWorkflowTask));

        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(workflowDef);
        workflow.setStatus(WorkflowModel.Status.RUNNING);

        TaskModel task = new TaskModel();
        task.setTaskType(TaskType.TASK_TYPE_SUB_WORKFLOW);
        task.setTaskDefName("child_workflow");
        task.setReferenceTaskName("sub1");
        task.setSeq(1);
        task.setRetried(false);
        task.setExecuted(false);
        task.setStatus(TaskModel.Status.SCHEDULED);
        task.setWorkflowTask(subWorkflowTask);

        workflow.getTasks().add(task);

        DeciderOutcome outcome = deciderService.decide(workflow);

        assertNotNull(outcome);
        assertFalse(outcome.isComplete);
        assertTrue(outcome.tasksToBeUpdated.isEmpty());
        assertEquals(1, outcome.tasksToBeScheduled.size());
        assertEquals("sub1", outcome.tasksToBeScheduled.get(0).getReferenceTaskName());
    }

    @Test
    public void testGetTasksToBeScheduled() {
        WorkflowDef workflowDef = createLinearWorkflow();

        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(workflowDef);
        workflow.setStatus(WorkflowModel.Status.RUNNING);

        WorkflowTask workflowTask1 = new WorkflowTask();
        workflowTask1.setName("s1");
        workflowTask1.setTaskReferenceName("s1");
        workflowTask1.setType(SIMPLE.name());
        workflowTask1.setTaskDefinition(new TaskDef("s1"));

        List<TaskModel> tasksToBeScheduled =
                deciderService.getTasksToBeScheduled(workflow, workflowTask1, 0, null);
        assertNotNull(tasksToBeScheduled);
        assertEquals(1, tasksToBeScheduled.size());
        assertEquals("s1", tasksToBeScheduled.get(0).getReferenceTaskName());

        WorkflowTask workflowTask2 = new WorkflowTask();
        workflowTask2.setName("s2");
        workflowTask2.setTaskReferenceName("s2");
        workflowTask2.setType(SIMPLE.name());
        workflowTask2.setTaskDefinition(new TaskDef("s2"));
        tasksToBeScheduled = deciderService.getTasksToBeScheduled(workflow, workflowTask2, 0, null);
        assertNotNull(tasksToBeScheduled);
        assertEquals(1, tasksToBeScheduled.size());
        assertEquals("s2", tasksToBeScheduled.get(0).getReferenceTaskName());
    }

    @Test
    public void testIsResponseTimedOut() {
        TaskDef taskDef = new TaskDef();
        taskDef.setName("test_rt");
        taskDef.setResponseTimeoutSeconds(10);

        TaskModel task = new TaskModel();
        task.setTaskDefName("test_rt");
        task.setStatus(TaskModel.Status.IN_PROGRESS);
        task.setTaskId("aa");
        task.setTaskType(TaskType.TASK_TYPE_SIMPLE);
        task.setUpdateTime(System.currentTimeMillis() - TimeUnit.SECONDS.toMillis(11));

        assertTrue(deciderService.isResponseTimedOut(taskDef, task));

        // verify that sub workflow tasks are not response timed out
        task.setTaskType(TaskType.TASK_TYPE_SUB_WORKFLOW);
        assertFalse(deciderService.isResponseTimedOut(taskDef, task));

        task.setTaskType("asyncCompleteSystemTask");
        assertFalse(deciderService.isResponseTimedOut(taskDef, task));
    }

    @Test
    public void testFilterNextLoopOverTasks() {

        WorkflowModel workflow = new WorkflowModel();

        TaskModel task1 = new TaskModel();
        task1.setReferenceTaskName("task1");
        task1.setStatus(TaskModel.Status.COMPLETED);
        task1.setTaskId("task1");
        task1.setIteration(1);

        TaskModel task2 = new TaskModel();
        task2.setReferenceTaskName("task2");
        task2.setStatus(TaskModel.Status.SCHEDULED);
        task2.setTaskId("task2");

        TaskModel task3 = new TaskModel();
        task3.setReferenceTaskName("task3__1");
        task3.setStatus(TaskModel.Status.IN_PROGRESS);
        task3.setTaskId("task3__1");

        TaskModel task4 = new TaskModel();
        task4.setReferenceTaskName("task4");
        task4.setStatus(TaskModel.Status.SCHEDULED);
        task4.setTaskId("task4");

        TaskModel task5 = new TaskModel();
        task5.setReferenceTaskName("task5");
        task5.setStatus(TaskModel.Status.COMPLETED);
        task5.setTaskId("task5");

        workflow.getTasks().addAll(Arrays.asList(task1, task2, task3, task4, task5));
        List<TaskModel> tasks =
                deciderService.filterNextLoopOverTasks(
                        Arrays.asList(task2, task3, task4), task1, workflow);
        assertEquals(2, tasks.size());
        tasks.forEach(
                task -> {
                    assertTrue(
                            task.getReferenceTaskName()
                                    .endsWith(TaskUtils.getLoopOverTaskRefNameSuffix(1)));
                    assertEquals(1, task.getIteration());
                });
    }

    @Test
    public void testUpdateWorkflowOutput() {
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(new WorkflowDef());
        deciderService.updateWorkflowOutput(workflow, null);
        assertNotNull(workflow.getOutput());
        assertTrue(workflow.getOutput().isEmpty());
        TaskModel task = new TaskModel();
        Map<String, Object> taskOutput = new HashMap<>();
        taskOutput.put("taskKey", "taskValue");
        task.setOutputData(taskOutput);
        workflow.getTasks().add(task);
        WorkflowDef workflowDef = new WorkflowDef();
        when(metadataDAO.getWorkflowDef(anyString(), anyInt()))
                .thenReturn(Optional.of(workflowDef));
        deciderService.updateWorkflowOutput(workflow, null);
        assertNotNull(workflow.getOutput());
        assertEquals("taskValue", workflow.getOutput().get("taskKey"));
    }

    // when workflow definition has outputParameters defined
    @SuppressWarnings({"unchecked", "rawtypes"})
    @Test
    public void testUpdateWorkflowOutput_WhenDefinitionHasOutputParameters() {
        WorkflowModel workflow = new WorkflowModel();
        WorkflowDef workflowDef = new WorkflowDef();
        workflowDef.setOutputParameters(
                new HashMap() {
                    {
                        put("workflowKey", "workflowValue");
                    }
                });
        workflow.setWorkflowDefinition(workflowDef);
        TaskModel task = new TaskModel();
        task.setReferenceTaskName("test_task");
        task.setOutputData(
                new HashMap() {
                    {
                        put("taskKey", "taskValue");
                    }
                });
        workflow.getTasks().add(task);
        deciderService.updateWorkflowOutput(workflow, null);
        assertNotNull(workflow.getOutput());
        assertEquals("workflowValue", workflow.getOutput().get("workflowKey"));
    }

    @Test
    public void testUpdateWorkflowOutput_WhenWorkflowHasTerminateTask() {
        WorkflowModel workflow = new WorkflowModel();
        TaskModel task = new TaskModel();
        task.setTaskType(TASK_TYPE_TERMINATE);
        task.setStatus(TaskModel.Status.COMPLETED);
        task.setOutputData(
                new HashMap<String, Object>() {
                    {
                        put("taskKey", "taskValue");
                    }
                });
        workflow.getTasks().add(task);
        deciderService.updateWorkflowOutput(workflow, null);
        assertNotNull(workflow.getOutput());
        assertEquals("taskValue", workflow.getOutput().get("taskKey"));
        verify(externalPayloadStorageUtils, never()).downloadPayload(anyString());

        // when terminate task has output in external payload storage
        String externalOutputPayloadStoragePath = "/task/output/terminate.json";
        workflow.getTasks().get(0).setOutputData(null);
        workflow.getTasks()
                .get(0)
                .setExternalOutputPayloadStoragePath(externalOutputPayloadStoragePath);
        when(externalPayloadStorageUtils.downloadPayload(externalOutputPayloadStoragePath))
                .thenReturn(
                        new HashMap() {
                            {
                                put("taskKey", "taskValue");
                            }
                        });
        deciderService.updateWorkflowOutput(workflow, null);
        assertNotNull(workflow.getOutput());
        assertEquals("taskValue", workflow.getOutput().get("taskKey"));
        verify(externalPayloadStorageUtils, times(1)).downloadPayload(anyString());
    }

    @Test
    public void testCheckWorkflowTimeout() {
        Counter counter =
                registry.counter(
                        "workflow_failure",
                        "class",
                        "WorkflowMonitor",
                        "workflowName",
                        "test",
                        "status",
                        "TIMED_OUT",
                        "ownerApp",
                        "junit");
        double counterCount = counter.count();
        assertEquals(0, counter.count(), 0);

        WorkflowDef workflowDef = new WorkflowDef();
        workflowDef.setName("test");
        WorkflowModel workflow = new WorkflowModel();
        workflow.setOwnerApp("junit");
        workflow.setCreateTime(System.currentTimeMillis() - 10_000);
        workflow.setWorkflowId("workflow_id");

        // no-op
        workflow.setWorkflowDefinition(null);
        deciderService.checkWorkflowTimeout(workflow);

        // no-op
        workflow.setWorkflowDefinition(workflowDef);
        deciderService.checkWorkflowTimeout(workflow);

        // alert
        workflowDef.setTimeoutPolicy(WorkflowDef.TimeoutPolicy.ALERT_ONLY);
        workflowDef.setTimeoutSeconds(2);
        workflow.setWorkflowDefinition(workflowDef);
        deciderService.checkWorkflowTimeout(workflow);

        // time out
        workflowDef.setTimeoutPolicy(WorkflowDef.TimeoutPolicy.TIME_OUT_WF);
        workflow.setWorkflowDefinition(workflowDef);
        try {
            deciderService.checkWorkflowTimeout(workflow);
        } catch (TerminateWorkflowException twe) {
            assertTrue(twe.getMessage().contains("Workflow timed out"));
        }

        // for a retried workflow
        workflow.setLastRetriedTime(System.currentTimeMillis() - 5_000);
        try {
            deciderService.checkWorkflowTimeout(workflow);
        } catch (TerminateWorkflowException twe) {
            assertTrue(twe.getMessage().contains("Workflow timed out"));
        }
    }

    @Test
    public void testCheckForWorkflowCompletion() {
        WorkflowDef conditionalWorkflowDef = createConditionalWF();
        WorkflowTask terminateWT = new WorkflowTask();
        terminateWT.setType(TaskType.TERMINATE.name());
        terminateWT.setTaskReferenceName("terminate");
        terminateWT.setName("terminate");
        terminateWT.getInputParameters().put("terminationStatus", "COMPLETED");
        conditionalWorkflowDef.getTasks().add(terminateWT);

        // when workflow has no tasks
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(conditionalWorkflowDef);

        // then workflow completion check returns false
        assertFalse(deciderService.checkForWorkflowCompletion(workflow));

        // when only part of the tasks are completed
        TaskModel decTask = new TaskModel();
        decTask.setTaskType(DECISION.name());
        decTask.setReferenceTaskName("conditional2");
        decTask.setStatus(TaskModel.Status.COMPLETED);

        TaskModel task1 = new TaskModel();
        decTask.setTaskType(SIMPLE.name());
        task1.setReferenceTaskName("t1");
        task1.setStatus(TaskModel.Status.COMPLETED);

        workflow.getTasks().addAll(Arrays.asList(decTask, task1));

        // then workflow completion check returns false
        assertFalse(deciderService.checkForWorkflowCompletion(workflow));

        // when the terminate task is COMPLETED
        TaskModel task2 = new TaskModel();
        decTask.setTaskType(SIMPLE.name());
        task2.setReferenceTaskName("t2");
        task2.setStatus(TaskModel.Status.SCHEDULED);

        TaskModel terminateTask = new TaskModel();
        decTask.setTaskType(TaskType.TERMINATE.name());
        terminateTask.setReferenceTaskName("terminate");
        terminateTask.setStatus(TaskModel.Status.COMPLETED);

        workflow.getTasks().addAll(Arrays.asList(task2, terminateTask));

        // then the workflow completion check returns true
        assertTrue(deciderService.checkForWorkflowCompletion(workflow));
    }

    @Test
    public void testWorkflowCompleted_WhenAllOptionalTasksInTerminalState() {
        var workflowDef = createOnlyOptionalTaskWorkflow();

        var workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(workflowDef);
        workflow.setStatus(WorkflowModel.Status.RUNNING);

        // Workflow should be running
        assertFalse(deciderService.checkForWorkflowCompletion(workflow));

        var task1 = new TaskModel();
        task1.setTaskType(SIMPLE.name());
        task1.setReferenceTaskName("o1");
        task1.setStatus(TaskModel.Status.FAILED_WITH_TERMINAL_ERROR);

        assertFalse(deciderService.checkForWorkflowCompletion(workflow));

        var task2 = new TaskModel();
        task2.setTaskType(SIMPLE.name());
        task2.setReferenceTaskName("o2");
        task2.setStatus(TaskModel.Status.COMPLETED_WITH_ERRORS);

        workflow.getTasks().addAll(List.of(task1, task2));

        // Workflow should be COMPLETED. All optional tasks have reached a terminal
        // state.
        assertTrue(deciderService.checkForWorkflowCompletion(workflow));
    }

    private WorkflowDef createOnlyOptionalTaskWorkflow() {
        var workflowTask1 = new WorkflowTask();
        workflowTask1.setName("junit_task_1");
        workflowTask1.setTaskReferenceName("o1");
        workflowTask1.setTaskDefinition(new TaskDef("junit_task_1"));
        workflowTask1.setOptional(true);

        var workflowTask2 = new WorkflowTask();
        workflowTask2.setName("junit_task_2");
        workflowTask2.setTaskReferenceName("o2");
        workflowTask2.setTaskDefinition(new TaskDef("junit_task_2"));
        workflowTask2.setOptional(true);

        var workflowDef = new WorkflowDef();
        workflowDef.setSchemaVersion(2);
        workflowDef.setName("only_optional_tasks_workflow");
        workflowDef.getTasks().addAll(Arrays.asList(workflowTask1, workflowTask2));
        return workflowDef;
    }

    private WorkflowDef createConditionalWF() {

        WorkflowTask workflowTask1 = new WorkflowTask();
        workflowTask1.setName("junit_task_1");
        Map<String, Object> inputParams1 = new HashMap<>();
        inputParams1.put("p1", "workflow.input.param1");
        inputParams1.put("p2", "workflow.input.param2");
        workflowTask1.setInputParameters(inputParams1);
        workflowTask1.setTaskReferenceName("t1");
        workflowTask1.setTaskDefinition(new TaskDef("junit_task_1"));

        WorkflowTask workflowTask2 = new WorkflowTask();
        workflowTask2.setName("junit_task_2");
        Map<String, Object> inputParams2 = new HashMap<>();
        inputParams2.put("tp1", "workflow.input.param1");
        workflowTask2.setInputParameters(inputParams2);
        workflowTask2.setTaskReferenceName("t2");
        workflowTask2.setTaskDefinition(new TaskDef("junit_task_2"));

        WorkflowTask workflowTask3 = new WorkflowTask();
        workflowTask3.setName("junit_task_3");
        Map<String, Object> inputParams3 = new HashMap<>();
        inputParams2.put("tp3", "workflow.input.param2");
        workflowTask3.setInputParameters(inputParams3);
        workflowTask3.setTaskReferenceName("t3");
        workflowTask3.setTaskDefinition(new TaskDef("junit_task_3"));

        WorkflowDef workflowDef = new WorkflowDef();
        workflowDef.setName("Conditional Workflow");
        workflowDef.setDescription("Conditional Workflow");
        workflowDef.setInputParameters(Arrays.asList("param1", "param2"));

        WorkflowTask decisionTask2 = new WorkflowTask();
        decisionTask2.setType(DECISION.name());
        decisionTask2.setCaseValueParam("case");
        decisionTask2.setName("conditional2");
        decisionTask2.setTaskReferenceName("conditional2");
        Map<String, List<WorkflowTask>> dc = new HashMap<>();
        dc.put("one", Arrays.asList(workflowTask1, workflowTask3));
        dc.put("two", Collections.singletonList(workflowTask2));
        decisionTask2.setDecisionCases(dc);
        decisionTask2.getInputParameters().put("case", "workflow.input.param2");

        WorkflowTask decisionTask = new WorkflowTask();
        decisionTask.setType(DECISION.name());
        decisionTask.setCaseValueParam("case");
        decisionTask.setName("conditional");
        decisionTask.setTaskReferenceName("conditional");
        Map<String, List<WorkflowTask>> decisionCases = new HashMap<>();
        decisionCases.put("nested", Collections.singletonList(decisionTask2));
        decisionCases.put("three", Collections.singletonList(workflowTask3));
        decisionTask.setDecisionCases(decisionCases);
        decisionTask.getInputParameters().put("case", "workflow.input.param1");
        decisionTask.getDefaultCase().add(workflowTask2);
        workflowDef.getTasks().add(decisionTask);

        WorkflowTask notifyTask = new WorkflowTask();
        notifyTask.setName("junit_task_4");
        notifyTask.setTaskReferenceName("junit_task_4");
        notifyTask.setTaskDefinition(new TaskDef("junit_task_4"));

        WorkflowTask finalDecisionTask = new WorkflowTask();
        finalDecisionTask.setName("finalcondition");
        finalDecisionTask.setTaskReferenceName("tf");
        finalDecisionTask.setType(DECISION.name());
        finalDecisionTask.setCaseValueParam("finalCase");
        Map<String, Object> fi = new HashMap<>();
        fi.put("finalCase", "workflow.input.finalCase");
        finalDecisionTask.setInputParameters(fi);
        finalDecisionTask.getDecisionCases().put("notify", Collections.singletonList(notifyTask));

        workflowDef.getTasks().add(finalDecisionTask);
        return workflowDef;
    }

    private WorkflowDef createLinearWorkflow() {

        Map<String, Object> inputParams = new HashMap<>();
        inputParams.put("p1", "workflow.input.param1");
        inputParams.put("p2", "workflow.input.param2");

        WorkflowTask workflowTask1 = new WorkflowTask();
        workflowTask1.setName("junit_task_l1");
        workflowTask1.setInputParameters(inputParams);
        workflowTask1.setTaskReferenceName("s1");
        workflowTask1.setTaskDefinition(new TaskDef("junit_task_l1"));

        WorkflowTask workflowTask2 = new WorkflowTask();
        workflowTask2.setName("junit_task_l2");
        workflowTask2.setInputParameters(inputParams);
        workflowTask2.setTaskReferenceName("s2");
        workflowTask2.setTaskDefinition(new TaskDef("junit_task_l2"));

        WorkflowDef workflowDef = new WorkflowDef();
        workflowDef.setSchemaVersion(2);
        workflowDef.setInputParameters(Arrays.asList("param1", "param2"));
        workflowDef.setName("Linear Workflow");
        workflowDef.getTasks().addAll(Arrays.asList(workflowTask1, workflowTask2));

        return workflowDef;
    }

    private WorkflowModel createDefaultWorkflow() {

        WorkflowDef workflowDef = new WorkflowDef();
        workflowDef.setName("TestDeciderService");
        workflowDef.setVersion(1);

        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(workflowDef);

        workflow.getInput().put("requestId", "request id 001");
        workflow.getInput().put("hasAwards", true);
        workflow.getInput().put("channelMapping", 5);
        Map<String, Object> name = new HashMap<>();
        name.put("name", "The Who");
        name.put("year", 1970);
        Map<String, Object> name2 = new HashMap<>();
        name2.put("name", "The Doors");
        name2.put("year", 1975);

        List<Object> names = new LinkedList<>();
        names.add(name);
        names.add(name2);

        workflow.addOutput("name", name);
        workflow.addOutput("names", names);
        workflow.addOutput("awards", 200);

        TaskModel task = new TaskModel();
        task.setReferenceTaskName("task2");
        task.addOutput("location", "http://location");
        task.setStatus(TaskModel.Status.COMPLETED);

        TaskModel task2 = new TaskModel();
        task2.setReferenceTaskName("task3");
        task2.addOutput("refId", "abcddef_1234_7890_aaffcc");
        task2.setStatus(TaskModel.Status.SCHEDULED);

        workflow.getTasks().add(task);
        workflow.getTasks().add(task2);

        return workflow;
    }

    private WorkflowDef createNestedWorkflow() {

        WorkflowDef workflowDef = new WorkflowDef();
        workflowDef.setName("Nested Workflow");
        workflowDef.setDescription(workflowDef.getName());
        workflowDef.setVersion(1);
        workflowDef.setInputParameters(Arrays.asList("param1", "param2"));

        Map<String, Object> inputParams = new HashMap<>();
        inputParams.put("p1", "workflow.input.param1");
        inputParams.put("p2", "workflow.input.param2");

        List<WorkflowTask> tasks = new ArrayList<>(10);

        for (int i = 0; i < 10; i++) {
            WorkflowTask workflowTask = new WorkflowTask();
            workflowTask.setName("junit_task_" + i);
            workflowTask.setInputParameters(inputParams);
            workflowTask.setTaskReferenceName("t" + i);
            workflowTask.setTaskDefinition(new TaskDef("junit_task_" + i));
            tasks.add(workflowTask);
        }

        WorkflowTask decisionTask = new WorkflowTask();
        decisionTask.setType(DECISION.name());
        decisionTask.setName("Decision");
        decisionTask.setTaskReferenceName("d1");
        decisionTask.setDefaultCase(Collections.singletonList(tasks.get(8)));
        decisionTask.setCaseValueParam("case");
        Map<String, List<WorkflowTask>> decisionCases = new HashMap<>();
        decisionCases.put("a", Arrays.asList(tasks.get(6), tasks.get(9)));
        decisionCases.put("b", Collections.singletonList(tasks.get(7)));
        decisionTask.setDecisionCases(decisionCases);

        WorkflowDef subWorkflowDef = createLinearWorkflow();
        WorkflowTask subWorkflow = new WorkflowTask();
        subWorkflow.setType(SUB_WORKFLOW.name());
        subWorkflow.setName("sw1");
        SubWorkflowParams subWorkflowParams = new SubWorkflowParams();
        subWorkflowParams.setName(subWorkflowDef.getName());
        subWorkflow.setSubWorkflowParam(subWorkflowParams);
        subWorkflow.setTaskReferenceName("sw1");

        WorkflowTask forkTask2 = new WorkflowTask();
        forkTask2.setType(FORK_JOIN.name());
        forkTask2.setName("second fork");
        forkTask2.setTaskReferenceName("fork2");
        forkTask2.getForkTasks().add(Arrays.asList(tasks.get(2), tasks.get(4)));
        forkTask2.getForkTasks().add(Arrays.asList(tasks.get(3), decisionTask));

        WorkflowTask joinTask2 = new WorkflowTask();
        joinTask2.setName("join2");
        joinTask2.setType(JOIN.name());
        joinTask2.setTaskReferenceName("join2");
        joinTask2.setJoinOn(Arrays.asList("t4", "d1"));

        WorkflowTask forkTask1 = new WorkflowTask();
        forkTask1.setType(FORK_JOIN.name());
        forkTask1.setName("fork1");
        forkTask1.setTaskReferenceName("fork1");
        forkTask1.getForkTasks().add(Collections.singletonList(tasks.get(1)));
        forkTask1.getForkTasks().add(Arrays.asList(forkTask2, joinTask2));
        forkTask1.getForkTasks().add(Collections.singletonList(subWorkflow));

        WorkflowTask joinTask1 = new WorkflowTask();
        joinTask1.setName("join1");
        joinTask1.setType(JOIN.name());
        joinTask1.setTaskReferenceName("join1");
        joinTask1.setJoinOn(Arrays.asList("t1", "fork2"));

        workflowDef.getTasks().add(forkTask1);
        workflowDef.getTasks().add(joinTask1);
        workflowDef.getTasks().add(tasks.get(5));

        return workflowDef;
    }

    @Test
    public void aNativeWorkflowWhoseCodeReturnedWithoutCallingAnythingIsComplete() {
        WorkflowDef def = new WorkflowDef();
        def.setName("native");
        def.getMetadata().put("native", Map.of("sdk", "test"));
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(def);
        TaskContinuation bootstrap = new TaskContinuation();
        NativeState state = new NativeState();
        state.setBootstrap(bootstrap);
        workflow.setNativeState(state);

        // the code has not returned yet
        assertFalse(deciderService.checkForWorkflowCompletion(workflow));

        bootstrap.setEndTime(1);
        bootstrap.setDone(true);
        workflow.setOutput(Map.of("result", "value")); // set when the code's return applied
        assertTrue(deciderService.checkForWorkflowCompletion(workflow));
        assertEquals(Map.of("result", "value"), workflow.getOutput());

        // a lane nothing joined finished its task but its code has not resumed
        TaskModel laneTask = new TaskModel();
        laneTask.setReferenceTaskName("lane_task");
        laneTask.setStatus(TaskModel.Status.COMPLETED);
        laneTask.setExecuted(true);
        TaskContinuation laneMarker = new TaskContinuation();
        setMarker(workflow, laneTask, laneMarker);
        workflow.getTasks().add(laneTask);
        assertFalse(deciderService.checkForWorkflowCompletion(workflow));

        laneMarker.setEndTime(1);
        assertTrue(deciderService.checkForWorkflowCompletion(workflow));
    }

    private static org.conductoross.conductor.common.metadata.tasks.TaskContinuation marker(
            WorkflowModel workflow, TaskModel task) {
        return NativeWorkflows.markerOf(workflow, task);
    }

    private static void setMarker(
            WorkflowModel workflow,
            TaskModel task,
            org.conductoross.conductor.common.metadata.tasks.TaskContinuation marker) {
        if (workflow.getNativeState() == null) {
            workflow.setNativeState(new org.conductoross.conductor.common.run.NativeState());
        }
        if (marker == null) {
            workflow.getNativeState().getMarkers().remove(task.getTaskId());
        } else {
            workflow.getNativeState().getMarkers().put(task.getTaskId(), marker);
        }
    }

    @Test
    public void aSkippedHumanTaskTheCodePausedOnSchedulesWhatTheCodeCalledNext() {
        assertSchedulesWhatFollows(TaskType.TASK_TYPE_HUMAN, TaskModel.Status.SKIPPED);
    }

    @Test
    public void aSkippedWaitTaskTheCodePausedOnSchedulesWhatTheCodeCalledNext() {
        assertSchedulesWhatFollows(TaskType.TASK_TYPE_WAIT, TaskModel.Status.SKIPPED);
    }

    @Test
    public void aCompletedHumanTaskTheCodePausedOnSchedulesWhatTheCodeCalledNext() {
        assertSchedulesWhatFollows(TaskType.TASK_TYPE_HUMAN, TaskModel.Status.COMPLETED);
    }

    @Test
    public void aSkippedNativeTaskJustReleasedIsEvaluatedAndSchedulesNothingYet() {
        WorkflowModel workflow = nativeWorkflowPausedOn(TaskType.TASK_TYPE_HUMAN, false, false);

        DeciderOutcome outcome = deciderService.decide(workflow);

        assertTrue(outcome.tasksToBeScheduled.isEmpty());
        assertTrue(workflow.getTaskByRefName("approval").isExecuted());
        assertFalse(outcome.isComplete);
    }

    @Test
    public void aSkippedNativeTaskAlreadyEvaluatedIsNotEvaluatedAgain() {
        WorkflowModel workflow = nativeWorkflowPausedOn(TaskType.TASK_TYPE_HUMAN, true, false);

        DeciderOutcome outcome = deciderService.decide(workflow);

        assertTrue(outcome.tasksToBeScheduled.isEmpty());
        assertTrue(outcome.tasksToBeUpdated.isEmpty());
        assertFalse(outcome.isComplete);
    }

    /**
     * A native task the code paused on, after another, has ended with the given status and its
     * continuation has applied: the entry it appended is scheduled.
     */
    private void assertSchedulesWhatFollows(String type, TaskModel.Status status) {
        WorkflowModel workflow = nativeWorkflowPausedOn(type, false, true);
        TaskModel task = workflow.getTaskByRefName("approval");
        task.setStatus(status);

        DeciderOutcome outcome = deciderService.decide(workflow);

        assertEquals(
                List.of("charge"),
                outcome.tasksToBeScheduled.stream()
                        .map(TaskModel::getReferenceTaskName)
                        .collect(Collectors.toList()));
        assertTrue(task.isExecuted());
        assertFalse(outcome.isComplete);
    }

    /**
     * A native workflow whose code ran {@code lookup} and paused on {@code approval}, which a
     * release ended. Once that continuation applied, the code had called {@code charge}.
     */
    private static WorkflowModel nativeWorkflowPausedOn(
            String type, boolean executed, boolean continuationApplied) {
        WorkflowDef def = new WorkflowDef();
        def.setName("native");
        def.setSchemaVersion(2);
        def.getMetadata()
                .put(
                        "native",
                        Map.of(
                                "protocol", 2,
                                "codeType", "native.v1.code",
                                "continuationTimeoutSeconds", 30));
        WorkflowTask first = nativeEntry("lookup", TaskType.TASK_TYPE_SIMPLE, 2);
        WorkflowTask paused = nativeEntry("approval", type, 3);
        def.getTasks().addAll(List.of(first, paused));
        if (continuationApplied) {
            def.getTasks().add(nativeEntry("charge", TaskType.TASK_TYPE_SIMPLE, 4));
        }
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowId("wf-1");
        workflow.setStatus(WorkflowModel.Status.RUNNING);
        workflow.setWorkflowDefinition(def);
        TaskContinuation bootstrap = new TaskContinuation();
        bootstrap.setEndTime(1);
        NativeState state = new NativeState();
        state.setBootstrap(bootstrap);
        workflow.setNativeState(state);

        addNativeTask(workflow, first, TaskModel.Status.COMPLETED, true, 2);
        addNativeTask(
                workflow, paused, TaskModel.Status.SKIPPED, executed, continuationApplied ? 3 : 0);
        return workflow;
    }

    /** Adds a task for the entry, with its marker; {@code appliedAt} 0 means not applied. */
    private static void addNativeTask(
            WorkflowModel workflow,
            WorkflowTask entry,
            TaskModel.Status status,
            boolean executed,
            long appliedAt) {
        TaskModel task = new TaskModel();
        task.setTaskId(entry.getTaskReferenceName() + "-id");
        task.setReferenceTaskName(entry.getTaskReferenceName());
        task.setTaskType(entry.getType());
        task.setTaskDefName(entry.getName());
        task.setWorkflowTask(entry);
        task.setStatus(status);
        task.setExecuted(executed);
        workflow.getTasks().add(task);
        TaskContinuation marker = new TaskContinuation();
        marker.setEndTime(appliedAt);
        setMarker(workflow, task, marker);
    }

    private static WorkflowTask nativeEntry(String ref, String type, int continuation) {
        WorkflowTask entry = new WorkflowTask();
        entry.setName(ref);
        entry.setTaskReferenceName(ref);
        entry.setType(type);
        entry.getMetadata().put("lane", "main");
        entry.getMetadata().put("continuation", continuation);
        return entry;
    }

    // ── A retry runs a mapper that builds part of the task's input again ────────

    @Test
    public void retryRebuildsTheInputWhenTheMapperBuildsIt() {
        InputBuildingMapper mapper = new InputBuildingMapper(true, null);
        WorkflowModel workflow = createDefaultWorkflow();
        TaskModel failed = failedInputBuildingTask(workflow);
        failed.setExternalInputPayloadStoragePath("input/t1.json");

        TaskModel retried =
                deciderWith(mapper)
                        .retry(new TaskDef(), failed.getWorkflowTask(), failed, workflow)
                        .orElseThrow();

        assertEquals(1, mapper.calls);
        assertEquals(retried.getTaskId(), retried.getInputData().get("task_id"));
        assertEquals("request id 001", retried.getInputData().get("request"));
        assertEquals(
                "built from " + workflow.getTasks().size() + " tasks for " + retried.getTaskId(),
                retried.getInputData().get("built"));
        // the whole input comes from the mapper, as for a newly scheduled task
        assertFalse(retried.getInputData().containsKey("added_by_first_attempt"));
        assertNull(retried.getExternalInputPayloadStoragePath());
    }

    @Test
    public void retryResolvesTheParametersWhenTheMapperDoesNotRebuild() {
        InputBuildingMapper mapper = new InputBuildingMapper(false, null);
        WorkflowModel workflow = createDefaultWorkflow();
        TaskModel failed = failedInputBuildingTask(workflow);

        TaskModel retried =
                deciderWith(mapper)
                        .retry(new TaskDef(), failed.getWorkflowTask(), failed, workflow)
                        .orElseThrow();

        assertEquals(0, mapper.calls);
        assertEquals(retried.getTaskId(), retried.getInputData().get("task_id"));
        assertEquals("stale", retried.getInputData().get("built"));
        assertEquals(true, retried.getInputData().get("added_by_first_attempt"));
    }

    @Test
    public void retryResolvesTheParametersWhenTheRebuildFails() {
        InputBuildingMapper mapper =
                new InputBuildingMapper(true, new IllegalStateException("mapper failed"));
        WorkflowModel workflow = createDefaultWorkflow();
        TaskModel failed = failedInputBuildingTask(workflow);

        TaskModel retried =
                deciderWith(mapper)
                        .retry(new TaskDef(), failed.getWorkflowTask(), failed, workflow)
                        .orElseThrow();

        assertEquals(1, mapper.calls);
        assertEquals(TaskModel.Status.SCHEDULED, retried.getStatus());
        assertEquals(retried.getTaskId(), retried.getInputData().get("task_id"));
        assertEquals("stale", retried.getInputData().get("built"));
    }

    @Test
    public void aRepeatedRebuildGivesTheSameInput() {
        // The decider can handle the same failed task twice (at-least-once delivery).
        InputBuildingMapper mapper = new InputBuildingMapper(true, null);
        DeciderService decider = deciderWith(mapper);
        WorkflowModel workflow = createDefaultWorkflow();
        TaskModel failed = failedInputBuildingTask(workflow);

        TaskModel retried =
                decider.retry(new TaskDef(), failed.getWorkflowTask(), failed, workflow)
                        .orElseThrow();
        Map<String, Object> again =
                decider.rebuildInputForRetry(
                                workflow, failed.getWorkflowTask(), new TaskDef(), retried)
                        .orElseThrow();

        assertEquals(retried.getInputData(), again);
    }

    private TaskModel failedInputBuildingTask(WorkflowModel workflow) {
        workflow.getWorkflowDefinition().setSchemaVersion(2);
        WorkflowTask workflowTask = new WorkflowTask();
        workflowTask.setName("build");
        workflowTask.setType(InputBuildingMapper.TYPE);
        workflowTask.setTaskReferenceName("build");
        workflowTask.getInputParameters().put("task_id", "${CPEWF_TASK_ID}");
        workflowTask.getInputParameters().put("request", "${workflow.input.requestId}");
        TaskModel task = new TaskModel();
        task.setTaskId("t1");
        task.setTaskType(InputBuildingMapper.TYPE);
        task.setReferenceTaskName("build");
        task.setWorkflowTask(workflowTask);
        task.setStatus(TaskModel.Status.FAILED);
        task.getInputData().put("task_id", "t1");
        task.getInputData().put("request", "request id 001");
        task.getInputData().put("built", "stale");
        task.getInputData().put("added_by_first_attempt", true);
        workflow.getTasks().add(task);
        return task;
    }

    private DeciderService deciderWith(TaskMapper mapper) {
        Map<String, TaskMapper> mappers = new HashMap<>(taskMappers);
        mappers.put(mapper.getTaskType(), mapper);
        return new DeciderService(
                new IDGenerator(),
                parametersUtils,
                metadataDAO,
                externalPayloadStorageUtils,
                systemTaskRegistry,
                WorkflowDriversFixture.drivers(
                        parametersUtils,
                        externalPayloadStorageUtils,
                        WorkflowDriversFixture.nativeContinuationService(
                                objectMapper, new ConductorProperties(), metadataDAO, mappers),
                        metadataDAO,
                        mock(ExecutionDAOFacade.class),
                        mock(QueueDAO.class),
                        systemTaskRegistry),
                mappers,
                new HashMap<>(),
                Duration.ofMinutes(60));
    }

    /**
     * Maps one task: its parameters plus a value built from the workflow, as an LLM mapper does.
     */
    private static final class InputBuildingMapper implements TaskMapper {
        static final String TYPE = "INPUT_BUILDING";
        private final boolean rebuilds;
        private final RuntimeException failure;
        private int calls;

        InputBuildingMapper(boolean rebuilds, RuntimeException failure) {
            this.rebuilds = rebuilds;
            this.failure = failure;
        }

        @Override
        public String getTaskType() {
            return TYPE;
        }

        @Override
        public List<TaskModel> getMappedTasks(TaskMapperContext context) {
            calls++;
            if (failure != null) {
                throw failure;
            }
            TaskModel task = context.createTaskModel();
            Map<String, Object> input = new HashMap<>(context.getTaskInput());
            input.put(
                    "built",
                    "built from "
                            + context.getWorkflowModel().getTasks().size()
                            + " tasks for "
                            + context.getTaskId());
            task.setInputData(input);
            return List.of(task);
        }

        @Override
        public boolean rebuildsInputOnRetry() {
            return rebuilds;
        }
    }
}
