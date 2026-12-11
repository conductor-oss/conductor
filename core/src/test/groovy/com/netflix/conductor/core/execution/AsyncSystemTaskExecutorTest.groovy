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
package com.netflix.conductor.core.execution

import java.time.Duration

import com.netflix.conductor.common.metadata.tasks.TaskDef
import com.netflix.conductor.common.metadata.tasks.TaskExecLog
import com.netflix.conductor.core.config.ConductorProperties
import com.netflix.conductor.core.dal.ExecutionDAOFacade
import com.netflix.conductor.core.execution.tasks.SubWorkflow
import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask
import com.netflix.conductor.core.utils.IDGenerator
import com.netflix.conductor.core.utils.ParametersUtils
import com.netflix.conductor.core.utils.QueueUtils
import com.netflix.conductor.dao.MetadataDAO
import com.netflix.conductor.dao.QueueDAO
import com.netflix.conductor.model.TaskModel
import com.netflix.conductor.model.WorkflowModel

import spock.lang.Specification
import spock.lang.Subject
import tools.jackson.databind.ObjectMapper

import static com.netflix.conductor.common.metadata.tasks.TaskType.SUB_WORKFLOW

class AsyncSystemTaskExecutorTest extends Specification {

    ExecutionDAOFacade executionDAOFacade
    QueueDAO queueDAO
    MetadataDAO metadataDAO
    WorkflowExecutor workflowExecutor
    ParametersUtils parametersUtils

    @Subject
    AsyncSystemTaskExecutor executor

    WorkflowSystemTask workflowSystemTask
    ConductorProperties properties = new ConductorProperties()

    def setup() {
        executionDAOFacade = Mock(ExecutionDAOFacade.class)
        queueDAO = Mock(QueueDAO.class)
        metadataDAO = Mock(MetadataDAO.class)
        workflowExecutor = Mock(WorkflowExecutor.class)
        parametersUtils = Mock(ParametersUtils.class)

        workflowSystemTask = Mock(WorkflowSystemTask.class) {
            isTaskRetrievalRequired() >> true
        }

        properties.taskExecutionPostponeDuration = Duration.ofSeconds(1)
        properties.systemTaskWorkerCallbackDuration = Duration.ofSeconds(1)

        parametersUtils.substituteSecrets(_) >> { args -> args[0] }
        // the last save of a run: the stored task has not finished, so the save is done
        executionDAOFacade.updateTaskIfNotTerminal(_) >> true

        executor = new AsyncSystemTaskExecutor(executionDAOFacade, queueDAO, metadataDAO, properties, workflowExecutor, parametersUtils)
    }

    // this is not strictly a unit test, but its essential to test AsyncSystemTaskExecutor with SubWorkflow
    def "Execute SubWorkflow task"() {
        given:
        String workflowId = "workflowId"
        IDGenerator idGenerator = new IDGenerator()
        String parentTaskId = idGenerator.generate()
        String subWorkflowId = idGenerator.generateSubWorkflowId(workflowId, parentTaskId, 0)
        SubWorkflow subWorkflowTask = new SubWorkflow(new ObjectMapper(), idGenerator)

        TaskModel task1 = new TaskModel()
        task1.setTaskType(SUB_WORKFLOW.name())
        task1.setReferenceTaskName("waitTask")
        task1.setWorkflowInstanceId(workflowId)
        task1.setScheduledTime(System.currentTimeMillis())
        task1.setTaskId(parentTaskId)
        task1.getInputData().put("asyncComplete", true)
        task1.getInputData().put("subWorkflowName", "junit1")
        task1.getInputData().put("subWorkflowVersion", 1)
        task1.setStatus(TaskModel.Status.SCHEDULED)

        String queueName = QueueUtils.getQueueName(task1)
        WorkflowModel workflow = new WorkflowModel(workflowId: workflowId, status: WorkflowModel.Status.RUNNING)
        WorkflowModel subWorkflow = new WorkflowModel(workflowId: subWorkflowId, status: WorkflowModel.Status.RUNNING)

        when:
        executor.execute(subWorkflowTask, parentTaskId)

        then:
        1 * executionDAOFacade.getTaskModel(parentTaskId) >> task1
        1 * executionDAOFacade.getWorkflowModel(workflowId, subWorkflowTask.isTaskRetrievalRequired()) >> workflow
        1 * workflowExecutor.startWorkflowIdempotent(*_) >> subWorkflow

        // SUB_WORKFLOW is asyncComplete so its removed from the queue
        1 * queueDAO.remove(queueName, parentTaskId)

        task1.status == TaskModel.Status.IN_PROGRESS
        task1.subWorkflowId == subWorkflowId
        task1.startTime != 0
    }

    def "Execute with a non-existing task id"() {
        given:
        String taskId = "taskId"

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> null
        0 * workflowSystemTask.start(*_)
        0 * executionDAOFacade.updateTask(_)
    }

    def "execution logs are indexed under the calling task only for an accepted update"() {
        given:
        def task = new TaskModel(taskId: "task", taskType: "AGENT", workflowInstanceId: "wf",
                status: TaskModel.Status.IN_PROGRESS)
        def workflow = new WorkflowModel(workflowId: "wf", status: WorkflowModel.Status.RUNNING)
        executionDAOFacade.getTaskModel("task") >> task
        executionDAOFacade.getWorkflowModel("wf", true) >> workflow
        workflowSystemTask.execute(workflow, task, _) >> {
            task.pendingExecutionLogs = [new TaskExecLog("Running tests")]
            true
        }

        when:
        executor.execute(workflowSystemTask, "task")

        then:
        1 * executionDAOFacade.updateTaskIfNotTerminal(task) >> accepted
        count * executionDAOFacade.addTaskExecLog({ it.size() == 1 && it[0].taskId == "task" && it[0].log == "Running tests" })

        where:
        accepted | count
        true     | 1
        false    | 0
    }

    def "Execute with a task id that fails to load"() {
        given:
        String taskId = "taskId"

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> { throw new RuntimeException("datastore unavailable") }
        0 * workflowSystemTask.start(*_)
        0 * executionDAOFacade.updateTask(_)
    }

    def "Execute with a task id that is in terminal state"() {
        given:
        String taskId = "taskId"
        TaskModel task = new TaskModel(taskType: "type1", status: TaskModel.Status.COMPLETED, taskId: taskId)

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * queueDAO.remove(task.taskType, taskId)
        0 * workflowSystemTask.start(*_)
        0 * executionDAOFacade.updateTask(_)
    }

    def "Execute with a task id that is part of a workflow in terminal state"() {
        given:
        String workflowId = "workflowId"
        String taskId = "taskId"
        TaskModel task = new TaskModel(taskType: "type1", status: TaskModel.Status.SCHEDULED, taskId: taskId, workflowInstanceId: workflowId)
        WorkflowModel workflow = new WorkflowModel(workflowId: workflowId, status: WorkflowModel.Status.COMPLETED)
        String queueName = QueueUtils.getQueueName(task)

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * executionDAOFacade.getWorkflowModel(workflowId, true) >> workflow
        1 * queueDAO.remove(queueName, taskId)

        task.status == TaskModel.Status.CANCELED
        task.startTime == 0
    }

    def "Execute with a task id that exceeds in-progress limit"() {
        given:
        String workflowId = "workflowId"
        String taskId = "taskId"

        TaskModel task = new TaskModel(taskType: "type1", status: TaskModel.Status.SCHEDULED, taskId: taskId, workflowInstanceId: workflowId,
                workflowPriority: 10)
        String queueName = QueueUtils.getQueueName(task)

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * executionDAOFacade.exceedsInProgressLimit(task) >> true
        1 * queueDAO.postpone(queueName, taskId, task.workflowPriority, properties.taskExecutionPostponeDuration.seconds)

        task.status == TaskModel.Status.SCHEDULED
        task.startTime == 0
    }

    def "Execute with a task id that is rate limited"() {
        given:
        String workflowId = "workflowId"
        String taskId = "taskId"
        TaskModel task = new TaskModel(taskType: "type1", status: TaskModel.Status.SCHEDULED, taskId: taskId, workflowInstanceId: workflowId,
                rateLimitPerFrequency: 1, taskDefName: "taskDefName", workflowPriority: 10)
        String queueName = QueueUtils.getQueueName(task)
        TaskDef taskDef = new TaskDef()

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * metadataDAO.getTaskDef(task.taskDefName) >> taskDef
        1 * executionDAOFacade.exceedsRateLimitPerFrequency(task, taskDef) >> taskDef
        1 * queueDAO.postpone(queueName, taskId, task.workflowPriority, properties.taskExecutionPostponeDuration.seconds)

        task.status == TaskModel.Status.SCHEDULED
        task.startTime == 0
    }

    def "Execute with a task id that is rate limited but postpone fails"() {
        given:
        String workflowId = "workflowId"
        String taskId = "taskId"
        TaskModel task = new TaskModel(taskType: "type1", status: TaskModel.Status.SCHEDULED, taskId: taskId, workflowInstanceId: workflowId,
                rateLimitPerFrequency: 1, taskDefName: "taskDefName", workflowPriority: 10)
        String queueName = QueueUtils.getQueueName(task)
        TaskDef taskDef = new TaskDef()

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * metadataDAO.getTaskDef(task.taskDefName) >> taskDef
        1 * executionDAOFacade.exceedsRateLimitPerFrequency(task, taskDef) >> taskDef
        1 * queueDAO.postpone(queueName, taskId, task.workflowPriority, properties.taskExecutionPostponeDuration.seconds) >> { throw new RuntimeException("queue unavailable") }

        task.status == TaskModel.Status.SCHEDULED
        task.startTime == 0
    }

    def "Execute with a task id that is in SCHEDULED state"() {
        given:
        String workflowId = "workflowId"
        String taskId = "taskId"
        TaskModel task = new TaskModel(taskType: "type1", status: TaskModel.Status.SCHEDULED, taskId: taskId, workflowInstanceId: workflowId,
                taskDefName: "taskDefName", workflowPriority: 10)
        WorkflowModel workflow = new WorkflowModel(workflowId: workflowId, status: WorkflowModel.Status.RUNNING)
        String queueName = QueueUtils.getQueueName(task)
        workflowSystemTask.getEvaluationOffset(task, 1) >> Optional.empty();


        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * executionDAOFacade.getWorkflowModel(workflowId, true) >> workflow
        1 * executionDAOFacade.updateTask(task) // startTime persist before start()
        1 * executionDAOFacade.updateTaskIfNotTerminal(task) >> true // the last save
        1 * queueDAO.postpone(queueName, taskId, task.workflowPriority, properties.systemTaskWorkerCallbackDuration.seconds)
        1 * workflowSystemTask.start(workflow, task, workflowExecutor) >> { task.status = TaskModel.Status.IN_PROGRESS }

        0 * workflowExecutor.decide(workflowId) // verify that workflow is NOT decided

        task.status == TaskModel.Status.IN_PROGRESS
        task.startTime != 0 // verify that startTime is set
        task.endTime == 0 // verify that endTime is not set
        task.pollCount == 1 // verify that poll count is incremented
        task.callbackAfterSeconds == properties.systemTaskWorkerCallbackDuration.seconds
    }

    def "Reserves the in-flight message with responseTimeout before invoking the task"() {
        given:
        String workflowId = "workflowId"
        String taskId = "taskId"
        TaskModel task = new TaskModel(taskType: "type1", status: TaskModel.Status.SCHEDULED, taskId: taskId, workflowInstanceId: workflowId,
                taskDefName: "taskDefName", workflowPriority: 10, responseTimeoutSeconds: 120)
        WorkflowModel workflow = new WorkflowModel(workflowId: workflowId, status: WorkflowModel.Status.RUNNING)
        String queueName = QueueUtils.getQueueName(task)

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * executionDAOFacade.getWorkflowModel(workflowId, true) >> workflow
        // the message is reserved for responseTimeout (120s) so a running task keeps its queue
        // message and is not redelivered/re-queued mid-execution (issue #1321)
        1 * queueDAO.setUnackTimeout(queueName, taskId, 121_000L) // responseTimeout + 1 s
        1 * workflowSystemTask.start(workflow, task, workflowExecutor) >> { task.status = TaskModel.Status.COMPLETED }
    }

    def "Reserves the in-flight message with the default responseTimeout when unset"() {
        given:
        String workflowId = "workflowId"
        String taskId = "taskId"
        TaskModel task = new TaskModel(taskType: "type1", status: TaskModel.Status.SCHEDULED, taskId: taskId, workflowInstanceId: workflowId,
                taskDefName: "taskDefName", workflowPriority: 10, responseTimeoutSeconds: 0)
        WorkflowModel workflow = new WorkflowModel(workflowId: workflowId, status: WorkflowModel.Status.RUNNING)
        String queueName = QueueUtils.getQueueName(task)

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * executionDAOFacade.getWorkflowModel(workflowId, true) >> workflow
        // no responseTimeout set -> falls back to the default (TaskDef.ONE_HOUR = 3600s)
        1 * queueDAO.setUnackTimeout(queueName, taskId, 3_601_000L) // the default responseTimeout + 1 s
        1 * workflowSystemTask.start(workflow, task, workflowExecutor) >> { task.status = TaskModel.Status.COMPLETED }
    }

    def "Reserves the in-flight message briefly for a task that is safe to re-run"() {
        given:
        // e.g. PULL_WORKFLOW_MESSAGES with claims, or JOIN: if this server dies mid-run, another
        // picks the task up in seconds instead of after the hour-long default (found by the
        // durability bench on a three-server cluster)
        String workflowId = "workflowId"
        String taskId = "taskId"
        TaskModel task = new TaskModel(taskType: "type1", status: TaskModel.Status.SCHEDULED, taskId: taskId, workflowInstanceId: workflowId,
                taskDefName: "taskDefName", workflowPriority: 10, responseTimeoutSeconds: 0)
        WorkflowModel workflow = new WorkflowModel(workflowId: workflowId, status: WorkflowModel.Status.RUNNING)
        String queueName = QueueUtils.getQueueName(task)

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        _ * workflowSystemTask.isExecuteIdempotent() >> true
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * executionDAOFacade.getWorkflowModel(workflowId, true) >> workflow
        // 2 x systemTaskWorkerCallbackDuration (1s in this spec), not the 3600s default
        1 * queueDAO.setUnackTimeout(queueName, taskId, 3_000L) // the short window + 1 s
        1 * workflowSystemTask.start(workflow, task, workflowExecutor) >> { task.status = TaskModel.Status.COMPLETED }
    }

    def "Does not start the task when reserving the in-flight message fails"() {
        given:
        String workflowId = "workflowId"
        String taskId = "taskId"
        TaskModel task = new TaskModel(taskType: "type1", status: TaskModel.Status.SCHEDULED, taskId: taskId, workflowInstanceId: workflowId,
                taskDefName: "taskDefName", workflowPriority: 10, responseTimeoutSeconds: 120)
        WorkflowModel workflow = new WorkflowModel(workflowId: workflowId, status: WorkflowModel.Status.RUNNING)
        String queueName = QueueUtils.getQueueName(task)

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * executionDAOFacade.getWorkflowModel(workflowId, true) >> workflow
        // the reserve fails (e.g. transient queue error); the message is still leased at the queue's
        // default unack timeout, so starting the task would risk a parallel re-run on redelivery (#1321)
        1 * queueDAO.setUnackTimeout(queueName, taskId, 121_000L) >> { throw new RuntimeException("queue unavailable") }
        // so the task is NOT started and the message is left to redeliver and retry cleanly
        0 * workflowSystemTask.start(*_)
        0 * workflowSystemTask.execute(*_)
        0 * queueDAO.postpone(*_)
        0 * queueDAO.remove(*_)

        task.status == TaskModel.Status.SCHEDULED
        task.startTime == 0
    }

    def "Times out a redelivered SCHEDULED task whose blocking start() outlived responseTimeout instead of re-executing it"() {
        given:
        String workflowId = "workflowId"
        String taskId = "taskId"
        // A blocking start() never moves the task off SCHEDULED; here it started but has not been
        // updated within responseTimeout (updateTime is 20s old, timeout 10s) — the run overran.
        long stale = System.currentTimeMillis() - 20_000
        TaskModel task = new TaskModel(taskType: "type1", status: TaskModel.Status.SCHEDULED, taskId: taskId, workflowInstanceId: workflowId,
                taskDefName: "taskDefName", workflowPriority: 10, responseTimeoutSeconds: 10, startTime: stale, updateTime: stale)
        WorkflowModel workflow = new WorkflowModel(workflowId: workflowId, status: WorkflowModel.Status.RUNNING)
        String queueName = QueueUtils.getQueueName(task)

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * executionDAOFacade.getWorkflowModel(workflowId, true) >> workflow
        // the overrunning task is timed out, NOT invoked again (issue #1321)
        0 * workflowSystemTask.start(*_)
        0 * workflowSystemTask.execute(*_)
        0 * queueDAO.setUnackTimeout(*_)
        1 * queueDAO.remove(queueName, taskId)
        1 * workflowExecutor.decide(workflowId)

        task.status == TaskModel.Status.TIMED_OUT
    }

    def "Re-runs start() instead of timing out a redelivered SCHEDULED SUB_WORKFLOW past responseTimeout"() {
        given:
        String workflowId = "workflowId"
        String taskId = "taskId"
        // Same stale timing as the overrun-timeout test above; only the task type differs.
        // SUB_WORKFLOW's start() is idempotent, so a redelivery must retry rather than force the
        // task TIMED_OUT and strand the branch (#1615).
        long stale = System.currentTimeMillis() - 20_000
        TaskModel task = new TaskModel(taskType: SUB_WORKFLOW.name(), status: TaskModel.Status.SCHEDULED, taskId: taskId, workflowInstanceId: workflowId,
                taskDefName: "taskDefName", workflowPriority: 10, responseTimeoutSeconds: 10, startTime: stale, updateTime: stale)
        WorkflowModel workflow = new WorkflowModel(workflowId: workflowId, status: WorkflowModel.Status.RUNNING)
        String queueName = QueueUtils.getQueueName(task)

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * executionDAOFacade.getWorkflowModel(workflowId, true) >> workflow
        // re-reserved and re-started (self-healing retry), NOT timed out
        1 * queueDAO.setUnackTimeout(queueName, taskId, 3_000L) // the short window + 1 s
        1 * workflowSystemTask.start(workflow, task, workflowExecutor)
        0 * workflowSystemTask.execute(*_)

        task.status != TaskModel.Status.TIMED_OUT
        task.status == TaskModel.Status.SCHEDULED
    }

    def "Reserves a SUB_WORKFLOW's message for a short window rather than its responseTimeout"() {
        given:
        String workflowId = "workflowId"
        String taskId = "taskId"
        // The reserve bounds how long a branch stays stranded when its worker dies mid-start(),
        // so an idempotent start() must not inherit the 3600s responseTimeout (#1615).
        TaskModel task = new TaskModel(taskType: SUB_WORKFLOW.name(), status: TaskModel.Status.SCHEDULED, taskId: taskId, workflowInstanceId: workflowId,
                taskDefName: "taskDefName", workflowPriority: 10, responseTimeoutSeconds: 3600)
        WorkflowModel workflow = new WorkflowModel(workflowId: workflowId, status: WorkflowModel.Status.RUNNING)
        String queueName = QueueUtils.getQueueName(task)

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * executionDAOFacade.getWorkflowModel(workflowId, true) >> workflow
        // 2 x systemTaskWorkerCallbackDuration (1s in this spec), not the 3600s responseTimeout
        1 * queueDAO.setUnackTimeout(queueName, taskId, 3_000L) // the short window + 1 s
        1 * workflowSystemTask.start(workflow, task, workflowExecutor) >> { task.status = TaskModel.Status.COMPLETED }
    }

    def "Does not time out an IN_PROGRESS task waiting for its callback even when the callback interval exceeds responseTimeout"() {
        given:
        String workflowId = "workflowId"
        String taskId = "taskId"
        // IN_PROGRESS task re-polled after its callback; the updateTime gap (40s) exceeds
        // responseTimeout (10s). The executor must NOT time it out — IN_PROGRESS response-timeouts
        // are owned by DeciderService.isResponseTimedOut, which budgets responseTimeout +
        // callbackAfterSeconds. Timing out here would fire earlier than DeciderService whenever
        // callbackAfterSeconds >= responseTimeout.
        long stale = System.currentTimeMillis() - 40_000
        TaskModel task = new TaskModel(taskType: "type1", status: TaskModel.Status.IN_PROGRESS, taskId: taskId, workflowInstanceId: workflowId,
                taskDefName: "taskDefName", workflowPriority: 10, responseTimeoutSeconds: 10, startTime: stale, updateTime: stale)
        WorkflowModel workflow = new WorkflowModel(workflowId: workflowId, status: WorkflowModel.Status.RUNNING)
        String queueName = QueueUtils.getQueueName(task)

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * executionDAOFacade.getWorkflowModel(workflowId, true) >> workflow
        // reserved and executed (normal callback loop), NOT timed out
        1 * queueDAO.setUnackTimeout(queueName, taskId, _)
        1 * workflowSystemTask.execute(workflow, task, _)
        0 * workflowSystemTask.start(*_)
        task.status != TaskModel.Status.TIMED_OUT
    }

    def "Does not time out a just-scheduled task whose mapper set startTime but has no updateTime (e.g. JOIN)"() {
        given:
        String workflowId = "workflowId"
        String taskId = "taskId"
        // JOIN's mapper sets startTime at scheduling; updateTime is still 0 (createTasks doesn't set it)
        TaskModel task = new TaskModel(taskType: "type1", status: TaskModel.Status.SCHEDULED, taskId: taskId, workflowInstanceId: workflowId,
                taskDefName: "taskDefName", workflowPriority: 10, responseTimeoutSeconds: 0, startTime: System.currentTimeMillis(), updateTime: 0)
        WorkflowModel workflow = new WorkflowModel(workflowId: workflowId, status: WorkflowModel.Status.RUNNING)
        String queueName = QueueUtils.getQueueName(task)

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * executionDAOFacade.getWorkflowModel(workflowId, true) >> workflow
        // it is reserved and started, NOT timed out
        1 * queueDAO.setUnackTimeout(queueName, taskId, _)
        1 * workflowSystemTask.start(workflow, task, _)
        task.status != TaskModel.Status.TIMED_OUT
    }

    def "Execute preserves a callback interval set by the system task"() {
        given:
        properties.systemTaskWorkerCallbackDuration = Duration.ofSeconds(30)
        executor = new AsyncSystemTaskExecutor(executionDAOFacade, queueDAO, metadataDAO, properties, workflowExecutor, parametersUtils)

        String workflowId = "workflowId"
        String taskId = "taskId"
        TaskModel task = new TaskModel(taskType: "type1", status: TaskModel.Status.SCHEDULED, taskId: taskId, workflowInstanceId: workflowId,
                taskDefName: "taskDefName", workflowPriority: 10)
        WorkflowModel workflow = new WorkflowModel(workflowId: workflowId, status: WorkflowModel.Status.RUNNING)
        String queueName = QueueUtils.getQueueName(task)

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * executionDAOFacade.getWorkflowModel(workflowId, true) >> workflow
        1 * workflowSystemTask.start(workflow, task, workflowExecutor) >> {
            task.status = TaskModel.Status.IN_PROGRESS
            task.callbackAfterSeconds = 5
        }
        1 * workflowSystemTask.getEvaluationOffset(task, 30) >> {
            assert task.callbackAfterSeconds == 5
            Optional.of(task.callbackAfterSeconds)
        }
        1 * queueDAO.postpone(queueName, taskId, task.workflowPriority, 5)
        1 * executionDAOFacade.updateTask(task) // startTime persist before start()
        1 * executionDAOFacade.updateTaskIfNotTerminal(task) >> true // the last save

        task.status == TaskModel.Status.IN_PROGRESS
        task.callbackAfterSeconds == 5
    }

    def "Execute with a task id that is in SCHEDULED state and WorkflowSystemTask.start sets the task in a terminal state"() {
        given:
        String workflowId = "workflowId"
        String taskId = "taskId"
        TaskModel task = new TaskModel(taskType: "type1", status: TaskModel.Status.SCHEDULED, taskId: taskId, workflowInstanceId: workflowId,
                taskDefName: "taskDefName", workflowPriority: 10)
        WorkflowModel workflow = new WorkflowModel(workflowId: workflowId, status: WorkflowModel.Status.RUNNING)
        String queueName = QueueUtils.getQueueName(task)

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * executionDAOFacade.getWorkflowModel(workflowId, true) >> workflow
        1 * executionDAOFacade.updateTask(task) // startTime persist before start()
        1 * executionDAOFacade.updateTaskIfNotTerminal(task) >> true // the last save

        1 * workflowSystemTask.start(workflow, task, workflowExecutor) >> { task.status = TaskModel.Status.COMPLETED }
        1 * queueDAO.remove(queueName, taskId)
        1 * workflowExecutor.decide(workflowId) // verify that workflow is decided

        task.status == TaskModel.Status.COMPLETED
        task.startTime != 0 // verify that startTime is set
        task.endTime != 0 // verify that endTime is set
        task.pollCount == 1 // verify that poll count is incremented
    }

    def "Execute with a task id that is in SCHEDULED state but WorkflowSystemTask.start fails"() {
        given:
        String workflowId = "workflowId"
        String taskId = "taskId"
        TaskModel task = new TaskModel(taskType: "type1", status: TaskModel.Status.SCHEDULED, taskId: taskId, workflowInstanceId: workflowId,
                taskDefName: "taskDefName", workflowPriority: 10)
        WorkflowModel workflow = new WorkflowModel(workflowId: workflowId, status: WorkflowModel.Status.RUNNING)

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * executionDAOFacade.getWorkflowModel(workflowId, true) >> workflow
        1 * executionDAOFacade.updateTask(task) // startTime persist before start()
        1 * executionDAOFacade.updateTaskIfNotTerminal(task) >> true // the last save

        // simulating a "start" failure that happens after the Task object is modified
        // the modification will be persisted
        1 * workflowSystemTask.start(workflow, task, workflowExecutor) >> {
            task.status = TaskModel.Status.IN_PROGRESS
            throw new RuntimeException("unknown system task failure")
        }

        0 * workflowExecutor.decide(workflowId) // verify that workflow is NOT decided

        task.status == TaskModel.Status.IN_PROGRESS
        task.startTime != 0 // verify that startTime is set
        task.endTime == 0 // verify that endTime is not set
        task.pollCount == 1 // verify that poll count is incremented
    }

    def "Execute with a task id that is in SCHEDULED state and is set to asyncComplete"() {
        given:
        String workflowId = "workflowId"
        String taskId = "taskId"
        TaskModel task = new TaskModel(taskType: "type1", status: TaskModel.Status.SCHEDULED, taskId: taskId, workflowInstanceId: workflowId,
                taskDefName: "taskDefName", workflowPriority: 10)
        WorkflowModel workflow = new WorkflowModel(workflowId: workflowId, status: WorkflowModel.Status.RUNNING)
        String queueName = QueueUtils.getQueueName(task)

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * executionDAOFacade.getWorkflowModel(workflowId, true) >> workflow
        1 * executionDAOFacade.updateTask(task) // startTime persist before start()
        1 * executionDAOFacade.updateTaskIfNotTerminal(task) >> true // the last save

        1 * workflowSystemTask.isAsyncComplete(task) >> true
        1 * workflowSystemTask.start(workflow, task, workflowExecutor) >> { task.status = TaskModel.Status.IN_PROGRESS }
        1 * queueDAO.remove(queueName, taskId)

        1 * workflowExecutor.decide(workflowId) // verify that workflow is decided

        task.status == TaskModel.Status.IN_PROGRESS
        task.startTime != 0 // verify that startTime is set
        task.endTime == 0 // verify that endTime is not set
        task.pollCount == 1 // verify that poll count is incremented
    }

    def "Execute with a task id that is in IN_PROGRESS state"() {
        given:
        String workflowId = "workflowId"
        String taskId = "taskId"
        TaskModel task = new TaskModel(taskType: "type1", status: TaskModel.Status.IN_PROGRESS, taskId: taskId, workflowInstanceId: workflowId,
                rateLimitPerFrequency: 1, taskDefName: "taskDefName", workflowPriority: 10, pollCount: 1)
        WorkflowModel workflow = new WorkflowModel(workflowId: workflowId, status: WorkflowModel.Status.RUNNING)

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * executionDAOFacade.getWorkflowModel(workflowId, true) >> workflow
        0 * executionDAOFacade.updateTask(task)
        1 * executionDAOFacade.updateTaskIfNotTerminal(task) >> true // the last save

        0 * workflowSystemTask.start(workflow, task, workflowExecutor)
        1 * workflowSystemTask.execute(workflow, task, workflowExecutor)

        task.status == TaskModel.Status.IN_PROGRESS
        task.endTime == 0 // verify that endTime is not set
        task.pollCount == 2 // verify that poll count is incremented
    }

    def "A run does not save its copy of a task that was finished while it ran"() {
        given:
        String workflowId = "workflowId"
        String taskId = "taskId"
        // the copy this run loaded: the task is still running
        TaskModel task = new TaskModel(taskType: "type1", status: TaskModel.Status.IN_PROGRESS, taskId: taskId, workflowInstanceId: workflowId,
                taskDefName: "taskDefName", workflowPriority: 10, pollCount: 1)
        WorkflowModel workflow = new WorkflowModel(workflowId: workflowId, status: WorkflowModel.Status.RUNNING)
        String queueName = QueueUtils.getQueueName(task)
        workflowSystemTask.getEvaluationOffset(task, 1) >> Optional.empty()

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * executionDAOFacade.getWorkflowModel(workflowId, true) >> workflow
        1 * workflowSystemTask.execute(workflow, task, workflowExecutor)
        // another run completed the task meanwhile: the store refuses this run's save
        1 * executionDAOFacade.updateTaskIfNotTerminal(task) >> false
        0 * executionDAOFacade.updateTask(_)
        // a finished task needs no message: the one this run postponed is removed
        1 * queueDAO.remove(queueName, taskId)
        // the update that finished the task decides the workflow
        0 * workflowExecutor.decide(_)
    }

    def "A run that ends a task that was finished while it ran does not save its result"() {
        given:
        String workflowId = "workflowId"
        String taskId = "taskId"
        TaskModel task = new TaskModel(taskType: "type1", status: TaskModel.Status.IN_PROGRESS, taskId: taskId, workflowInstanceId: workflowId,
                taskDefName: "taskDefName", workflowPriority: 10, pollCount: 1)
        WorkflowModel workflow = new WorkflowModel(workflowId: workflowId, status: WorkflowModel.Status.RUNNING)
        String queueName = QueueUtils.getQueueName(task)

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * executionDAOFacade.getWorkflowModel(workflowId, true) >> workflow
        1 * workflowSystemTask.execute(workflow, task, workflowExecutor) >> { task.status = TaskModel.Status.COMPLETED }
        // another update finished the task first: the store refuses this run's save
        1 * executionDAOFacade.updateTaskIfNotTerminal(task) >> false
        0 * executionDAOFacade.updateTask(_)
        1 * queueDAO.remove(queueName, taskId)
        // the run ended the task as it saw it, so the workflow is evaluated, on what is stored
        1 * workflowExecutor.decide(workflowId)
    }

    def "Execute with a task id that is in IN_PROGRESS state and is set to asyncComplete"() {
        given:
        String workflowId = "workflowId"
        String taskId = "taskId"
        TaskModel task = new TaskModel(taskType: "type1", status: TaskModel.Status.IN_PROGRESS, taskId: taskId, workflowInstanceId: workflowId,
                rateLimitPerFrequency: 1, taskDefName: "taskDefName", workflowPriority: 10, pollCount: 1)
        WorkflowModel workflow = new WorkflowModel(workflowId: workflowId, status: WorkflowModel.Status.RUNNING)

        when:
        executor.execute(workflowSystemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * executionDAOFacade.getWorkflowModel(workflowId, true) >> workflow
        0 * executionDAOFacade.updateTask(task)
        1 * executionDAOFacade.updateTaskIfNotTerminal(task) >> true // the last save

        1 * workflowSystemTask.isAsyncComplete(task) >> true
        0 * workflowSystemTask.start(workflow, task, workflowExecutor)
        1 * workflowSystemTask.execute(workflow, task, workflowExecutor)

        task.status == TaskModel.Status.IN_PROGRESS
        task.endTime == 0 // verify that endTime is not set
        task.pollCount == 1 // verify that poll count is NOT incremented
    }

    def "secrets are substituted for execution then input restored"() {
        given:
        String workflowId = "wfid"
        String taskId = "taskid"
        WorkflowSystemTask systemTask = Mock(WorkflowSystemTask.class) {
            getTaskType() >> "HTTP"
            isAsyncComplete(_) >> false
        }
        TaskModel task = new TaskModel()
        task.setTaskId(taskId)
        task.setTaskType("HTTP")
        task.setStatus(TaskModel.Status.SCHEDULED)
        task.setWorkflowInstanceId(workflowId)
        def literal = [pwd: '${workflow.secrets.DB_PASSWORD}'] as Map
        task.setInputData(literal)

        WorkflowModel workflow = new WorkflowModel()
        workflow.setStatus(WorkflowModel.Status.RUNNING)

        def resolved = [pwd: 's3cr3t'] as Map
        Map seenDuringStart = null

        when:
        executor.execute(systemTask, taskId)

        then:
        1 * executionDAOFacade.getTaskModel(taskId) >> task
        1 * executionDAOFacade.getWorkflowModel(workflowId, _) >> workflow
        1 * parametersUtils.substituteSecrets(literal) >> resolved
        1 * systemTask.start(workflow, task, _) >> { args ->
            seenDuringStart = (args[1] as TaskModel).getInputData()
        }
        // during start the task saw resolved input...
        seenDuringStart == resolved
        // ...and afterwards the literal is restored for persistence
        task.getInputData() == literal
    }

}
