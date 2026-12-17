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
package com.netflix.conductor.test.integration

import java.time.Instant

import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.TestPropertySource

import com.netflix.conductor.common.metadata.tasks.Task
import com.netflix.conductor.common.metadata.tasks.TaskDef
import com.netflix.conductor.common.metadata.tasks.TaskResult
import com.netflix.conductor.common.metadata.workflow.RerunWorkflowRequest
import com.netflix.conductor.common.metadata.workflow.WorkflowDef
import com.netflix.conductor.common.metadata.workflow.WorkflowTask
import com.netflix.conductor.common.model.WorkflowMessage
import com.netflix.conductor.common.run.Workflow
import com.netflix.conductor.core.config.ConductorProperties
import com.netflix.conductor.core.exception.ConflictException
import com.netflix.conductor.core.execution.WorkflowExecutor
import com.netflix.conductor.dao.QueueDAO
import com.netflix.conductor.dao.WorkflowMessageQueueDAO
import com.netflix.conductor.test.base.AbstractSpecification

/**
 * Plays the native workflow SDK against the server: polls the workflow's code type like any task
 * type and completes continuations through the ordinary task update, with hand-written fragments,
 * the way a worker holding workflow code would. No SDK is involved, so the server side of the
 * protocol is tested on its own.
 *
 * <p>The execution holds exactly the tasks the code called: a continuation is a marker on the
 * task the code paused on, not a task of its own.
 */
@TestPropertySource(properties = ["conductor.workflow-message-queue.enabled=true"])
class NativeWorkflowSpec extends AbstractSpecification {

    static final String SKELETON = 'native_skeleton'
    static final String CODE_TYPE = 'native_skeleton.v1.code'
    static final String WITH_HANDLERS = 'native_handlers'
    static final String HANDLERS_CODE_TYPE = 'native_handlers.v1.code'
    static final String INLINE = 'native_inline'
    static final String INLINE_CODE_TYPE = 'native_inline.v1.code'

    @Autowired
    QueueDAO queueDAO

    @Autowired
    WorkflowMessageQueueDAO messageQueueDAO

    @Autowired
    WorkflowExecutor workflowExecutor

    @Autowired
    ConductorProperties conductorProperties

    def setup() {
        workflowTestUtil.registerWorkflows('native_skeleton_integration_test.json',
                'native_handlers_integration_test.json')
    }

    def cleanup() {
        conductorProperties.nativeWorkflow.enabled = true
    }

    def "a linear native workflow grows its definition one continuation at a time and holds only the tasks the code called"() {
        given: 'a native workflow started with an input'
        def workflowId = startWorkflow(SKELETON, 1, 'native-linear', [mod: 5], null)

        when: 'the worker polls the code type'
        def bootstrap = workflowExecutionService.poll(CODE_TYPE, 'worker-a')

        then: 'it is handed the first continuation of the main lane, with the workflow input'
        bootstrap != null
        bootstrap.taskId == "${workflowId}|main"
        bootstrap.taskType == CODE_TYPE
        laneOf(bootstrap) == 'main'
        nOf(bootstrap) == 1
        bootstrap.continuation.leased

        when: 'the worker completes it with the first task the code called, marked as where the code paused'
        complete(bootstrap, 'worker-a', completion(bootstrap,
                [paused(simple('integration_task_1', [p: '${workflow.input.mod}']), 'main', 2)],
                [stage: 'classic']))

        then: 'the execution holds that one task, and nothing else'
        with(workflowExecutionService.getExecutionStatus(workflowId, true)) { Workflow wf ->
            wf.status == Workflow.WorkflowStatus.RUNNING
            refs(wf.workflowDefinition.tasks) == ['integration_task_1']
            wf.tasks.size() == 1
            wf.tasks[0].referenceTaskName == 'integration_task_1'
            wf.tasks[0].status == Task.Status.SCHEDULED
            wf.tasks[0].inputData.p == 5
            laneOf(wf.tasks[0]) == 'main'
            nOf(wf.tasks[0]) == 2
            !wf.tasks[0].continuation.leased && !wf.tasks[0].continuation.applied
            wf.variables.stage == 'classic'
            wf.nativeState.bootstrap.applied
        }

        when: 'the task completes'
        def polled = workflowTestUtil.pollAndCompleteTask('integration_task_1', 'task1.worker', [result: 'ok'])

        then: 'the finished task itself is handed back as the next continuation'
        workflowTestUtil.verifyPolledAndAcknowledgedTask(polled)
        def next = workflowExecutionService.poll(CODE_TYPE, 'worker-a')
        next != null
        next.referenceTaskName == 'integration_task_1'
        next.status == Task.Status.COMPLETED
        next.outputData.result == 'ok'
        nOf(next) == 2
        next.continuation.leased

        when: 'the code returns'
        complete(next, 'worker-a', completion(next, [], [stage: 'done'], true, [answer: 42]))

        then: 'the workflow completes with the returned value as its output, still with one task'
        with(workflowExecutionService.getExecutionStatus(workflowId, true)) { Workflow wf ->
            wf.status == Workflow.WorkflowStatus.COMPLETED
            wf.output == [answer: 42]
            wf.variables.stage == 'done'
            refs(wf.workflowDefinition.tasks) == ['integration_task_1']
            wf.tasks.size() == 1
            wf.tasks[0].status == Task.Status.COMPLETED
            wf.tasks[0].continuation.applied
            wf.tasks[0].continuation.done
        }
    }

    def "a fork branch grows independently of its sibling"() {
        given:
        def workflowId = startWorkflow(SKELETON, 1, 'native-fork', [:], null)
        def bootstrap = workflowExecutionService.poll(CODE_TYPE, 'worker-a')

        when: 'the main lane forks two lanes, each paused on its first task, and pauses on the join'
        def fork = new WorkflowTask(name: 'fork_1', taskReferenceName: 'fork_1', type: 'FORK_JOIN')
        fork.metadata.lane = 'main'
        fork.forkTasks = [
                [paused(simple('integration_task_1', [:], 'fork_1.0'), 'fork_1.0', 1)],
                [paused(simple('integration_task_2', [:], 'fork_1.1'), 'fork_1.1', 1)]
        ]
        def join = new WorkflowTask(name: 'join_1', taskReferenceName: 'join_1', type: 'JOIN', joinOn: [])
        join.metadata.lane = 'main'
        complete(bootstrap, 'worker-a', completion(bootstrap, [fork, paused(join, 'main', 2)], null))

        then: 'both branch tasks are scheduled'
        with(workflowExecutionService.getExecutionStatus(workflowId, true)) { Workflow wf ->
            wf.status == Workflow.WorkflowStatus.RUNNING
            refs(wf.workflowDefinition.tasks) == ['fork_1', 'join_1']
            wf.getTaskByRefName('integration_task_1').status == Task.Status.SCHEDULED
            wf.getTaskByRefName('integration_task_2').status == Task.Status.SCHEDULED
            wf.getTaskByRefName('join_1').status == Task.Status.IN_PROGRESS
        }

        when: 'only branch 0 completes its task'
        workflowTestUtil.pollAndCompleteTask('integration_task_1', 'task1.worker', [:])

        then: 'branch 0 continuation is offered while branch 1 is still waiting'
        def branch0 = workflowExecutionService.poll(CODE_TYPE, 'worker-a')
        branch0 != null
        branch0.referenceTaskName == 'integration_task_1'
        laneOf(branch0) == 'fork_1.0'
        workflowExecutionService.getExecutionStatus(workflowId, true).getTaskByRefName('integration_task_2').status == Task.Status.SCHEDULED

        when: 'branch 0 continues with another task'
        complete(branch0, 'worker-a', completion(branch0,
                [paused(simple('integration_task_3', [:], 'fork_1.0'), 'fork_1.0', 2)], null))

        then: 'the fragment lands inside branch 0 only, and its task runs before branch 1 has moved'
        with(workflowExecutionService.getExecutionStatus(workflowId, true)) { Workflow wf ->
            def branches = wf.workflowDefinition.tasks[0].forkTasks
            refs(branches[0]) == ['integration_task_1', 'integration_task_3']
            refs(branches[1]) == ['integration_task_2']
            wf.getTaskByRefName('integration_task_3').status == Task.Status.SCHEDULED
            wf.getTaskByRefName('integration_task_2').status == Task.Status.SCHEDULED
            wf.getTaskByRefName('join_1').status == Task.Status.IN_PROGRESS
            wf.tasks.size() == 5 // fork, join, and the three tasks the code called
        }
    }

    def "a JOIN is checked with no delay when its last lane ends"() {
        given: 'two lanes with one task each, and a JOIN that is in its backoff'
        def workflowId = startWorkflow(SKELETON, 1, 'native-join-wake', [:], null)
        def bootstrap = workflowExecutionService.poll(CODE_TYPE, 'worker-a')
        def fork = new WorkflowTask(name: 'fork_1', taskReferenceName: 'fork_1', type: 'FORK_JOIN')
        fork.metadata.lane = 'main'
        fork.forkTasks = [
                [simple('integration_task_1', [:], 'fork_1.0')],
                [simple('integration_task_2', [:], 'fork_1.1')]
        ]
        def join = new WorkflowTask(name: 'join_1', taskReferenceName: 'join_1', type: 'JOIN', joinOn: [])
        join.metadata.lane = 'main'
        complete(bootstrap, 'worker-a', completion(bootstrap, [fork, paused(join, 'main', 2)], null))
        def joinId = workflowExecutionService.getExecutionStatus(workflowId, true).getTaskByRefName('join_1').taskId
        queueDAO.postpone('JOIN', joinId, 0, 600)

        when: 'the first lane ends'
        workflowTestUtil.pollAndCompleteTask('integration_task_1', 'task1.worker', [:])

        then: 'the JOIN stays in its backoff'
        !queueDAO.pop('JOIN', 100, 100).contains(joinId)

        when: 'the last lane ends'
        workflowTestUtil.pollAndCompleteTask('integration_task_2', 'task2.worker', [:])

        then: 'the JOIN is on its queue with no delay'
        queueDAO.pop('JOIN', 100, 100).contains(joinId)
    }

    def "a completion that does not match the current lease is refused"() {
        given: 'a workflow whose first continuation was handed to worker-a'
        def workflowId = startWorkflow(SKELETON, 1, 'native-stale', [:], null)
        def first = workflowExecutionService.poll(CODE_TYPE, 'worker-a')
        first != null

        when: 'a completion arrives for a lease the server never handed out'
        def stale = completion(first, [paused(simple('integration_task_1', [:]), 'main', 2)], [cancelled: true])
        stale.retryCount = first.continuation.retryCount + 1
        complete(first, 'worker-a', stale)

        then: 'it is refused and nothing was applied'
        thrown(ConflictException)
        with(workflowExecutionService.getExecutionStatus(workflowId, true)) { Workflow wf ->
            wf.status == Workflow.WorkflowStatus.RUNNING
            wf.tasks.isEmpty()
            wf.workflowDefinition.tasks.isEmpty()
            !wf.variables.containsKey('cancelled')
        }

        when: 'the holder of the lease completes it'
        complete(first, 'worker-a', completion(first, [paused(simple('integration_task_1', [:]), 'main', 2)], null))

        then: 'it is applied'
        with(workflowExecutionService.getExecutionStatus(workflowId, true)) { Workflow wf ->
            refs(wf.workflowDefinition.tasks) == ['integration_task_1']
        }

        when: 'the same completion is delivered again (a retried update after a lost response)'
        complete(first, 'worker-a', completion(first, [paused(simple('integration_task_1', [:]), 'main', 2)], null))

        then: 'it is refused: the continuation was already applied'
        thrown(ConflictException)
        workflowExecutionService.getExecutionStatus(workflowId, true).tasks.size() == 1
    }

    def "a continuation that fails runs again and leaves the task it paused on as its worker finished it"() {
        given: 'a workflow paused on a finished task, whose continuation a worker holds'
        def workflowId = startWorkflow(SKELETON, 1, 'native-failed-continuation', [:], null)
        def bootstrap = workflowExecutionService.poll(CODE_TYPE, 'worker-a')
        complete(bootstrap, 'worker-a', completion(bootstrap, [paused(simple('integration_task_1', [:]), 'main', 2)], null))
        workflowTestUtil.pollAndCompleteTask('integration_task_1', 'task1.worker', [result: 'ok'])
        def held = workflowExecutionService.poll(CODE_TYPE, 'worker-a')
        held != null

        when: 'the code fails to run, for a reason that has nothing to do with the task'
        def result = new TaskResult(held)
        result.status = TaskResult.Status.FAILED
        result.reasonForIncompletion = 'timeout reading the execution'
        result.workerId = 'worker-a'
        result.outputData = [protocol: 2, n: nOf(held), retryCount: held.continuation.retryCount]
        workflowExecutionService.updateTask(result)

        then: 'the task keeps its result and the continuation is offered again'
        with(workflowExecutionService.getExecutionStatus(workflowId, true)) { Workflow wf ->
            wf.status == Workflow.WorkflowStatus.RUNNING
            wf.tasks.size() == 1
            wf.tasks[0].status == Task.Status.COMPLETED
            wf.tasks[0].outputData.result == 'ok'
            // offered again at once as a retry, delivered after its backoff
            wf.tasks[0].continuation.leased
            wf.tasks[0].continuation.retryCount == held.continuation.retryCount + 1
            wf.reasonForIncompletion == 'worker reported FAILED'
        }
        workflowExecutionService.poll(CODE_TYPE, 'worker-b') == null // within the backoff

        when: 'the backoff has passed'
        Thread.sleep(1500)
        def again = workflowExecutionService.poll(CODE_TYPE, 'worker-b')

        then:
        again != null
        again.continuation.retryCount == held.continuation.retryCount + 1
    }

    def "a task whose name looks like a code type is an ordinary task"() {
        given: 'task definitions named like code types'
        metadataService.registerTaskDef(['plain.code', 'paused.code'].collect { new TaskDef(it, it, 'test@harness.com', 0, 0, 60) })

        and: 'a workflow that calls one without pausing on it and pauses on the other'
        def workflowId = startWorkflow(SKELETON, 1, 'native-code-suffix', [:], null)
        def bootstrap = workflowExecutionService.poll(CODE_TYPE, 'worker-a')
        complete(bootstrap, 'worker-a', completion(bootstrap,
                [simple('plain.code', [:]), paused(simple('paused.code', [:]), 'main', 2)], null))

        when: 'workers poll both task types'
        def first = workflowTestUtil.pollAndCompleteTask('plain.code', 'task.worker', [from: 'plain'])
        def second = workflowTestUtil.pollAndCompleteTask('paused.code', 'task.worker', [from: 'paused'])

        then: 'both are delivered and run, in order'
        workflowTestUtil.verifyPolledAndAcknowledgedTask(first)
        workflowTestUtil.verifyPolledAndAcknowledgedTask(second)
        with(workflowExecutionService.getExecutionStatus(workflowId, true)) { Workflow wf ->
            wf.tasks*.status == [Task.Status.COMPLETED, Task.Status.COMPLETED]
            wf.tasks*.outputData*.from == ['plain', 'paused']
        }

        and: 'the continuation of the one paused on still arrives on the code type'
        def next = workflowExecutionService.poll(CODE_TYPE, 'worker-a')
        next != null
        next.referenceTaskName == 'paused.code'
        next.continuation.leased
    }

    def "a task whose own output has a key named protocol completes as its worker set it"() {
        given: 'a workflow paused on a task'
        def workflowId = startWorkflow(SKELETON, 1, 'native-protocol-key', [:], null)
        def bootstrap = workflowExecutionService.poll(CODE_TYPE, 'worker-a')
        complete(bootstrap, 'worker-a', completion(bootstrap, [paused(simple('integration_task_1', [:]), 'main', 2)], null))

        when: "the task's worker returns an object with a field named protocol (a URL's scheme)"
        def polled = workflowTestUtil.pollAndCompleteTask('integration_task_1', 'task1.worker',
                [host: 'example.com', protocol: 'https'])

        then: 'the task completes with that output'
        workflowTestUtil.verifyPolledAndAcknowledgedTask(polled)
        with(workflowExecutionService.getExecutionStatus(workflowId, true)) { Workflow wf ->
            wf.tasks.size() == 1
            wf.tasks[0].status == Task.Status.COMPLETED
            wf.tasks[0].outputData == [host: 'example.com', protocol: 'https']
        }

        and: 'the continuation that waits on it is offered'
        def next = workflowExecutionService.poll(CODE_TYPE, 'worker-a')
        next != null
        next.referenceTaskName == 'integration_task_1'
        next.continuation.leased
    }

    def "a first continuation's completion applies only to the execution its id names"() {
        given: 'two executions, each waiting for its first continuation'
        def a = startWorkflow(SKELETON, 1, 'native-synthetic-a', [:], null)
        def b = startWorkflow(SKELETON, 1, 'native-synthetic-b', [:], null)

        when: "a completion names A's first continuation but B's workflow id"
        def result = new TaskResult()
        result.taskId = "${a}|main"
        result.workflowInstanceId = b
        result.status = TaskResult.Status.COMPLETED
        result.workerId = 'worker-a'
        result.outputData = [protocol: 2, n: 1, retryCount: 0, fragment: [], done: true, result: [from: 'a']]
        workflowExecutionService.updateTask(result)

        then: 'it is refused, and neither execution changed'
        thrown(IllegalArgumentException)
        with(workflowExecutionService.getExecutionStatus(b, true)) { Workflow wf ->
            wf.status == Workflow.WorkflowStatus.RUNNING
            !wf.nativeState.bootstrap.applied
        }
        with(workflowExecutionService.getExecutionStatus(a, true)) { Workflow wf ->
            wf.status == Workflow.WorkflowStatus.RUNNING
            !wf.nativeState.bootstrap.applied
        }
    }

    def "a paused workflow runs no code: a continuation running when it was paused applies after resume"() {
        given: 'a workflow whose continuation after its first task a worker is running'
        def workflowId = startWorkflow(SKELETON, 1, 'native-pause-leased', [:], null)
        def bootstrap = workflowExecutionService.poll(CODE_TYPE, 'worker-a')
        complete(bootstrap, 'worker-a', completion(bootstrap, [paused(simple('integration_task_1', [:]), 'main', 2)], null))
        workflowTestUtil.pollAndCompleteTask('integration_task_1', 'task1.worker', [result: 'ok'])
        def running = workflowExecutionService.poll(CODE_TYPE, 'worker-a')
        running != null

        when: 'the workflow is paused, then the code returns'
        workflowExecutor.pauseWorkflow(workflowId)
        complete(running, 'worker-a', completion(running, [], [stage: 'done'], true, [answer: 42]))

        then: 'the workflow stays paused and the completion is not applied'
        with(workflowExecutionService.getExecutionStatus(workflowId, true)) { Workflow wf ->
            wf.status == Workflow.WorkflowStatus.PAUSED
            !wf.tasks[0].continuation.applied
            !wf.tasks[0].continuation.leased
            !wf.variables.containsKey('stage')
        }

        and: 'no continuation is offered while it is paused'
        workflowExecutionService.poll(CODE_TYPE, 'worker-b') == null

        when: 'the workflow is resumed'
        workflowExecutor.resumeWorkflow(workflowId)
        sweep(workflowId)
        def again = workflowExecutionService.poll(CODE_TYPE, 'worker-b')

        then: 'the continuation is offered again'
        again != null
        again.referenceTaskName == 'integration_task_1'
        again.continuation.retryCount == running.continuation.retryCount + 1

        when: 'the code returns'
        complete(again, 'worker-b', completion(again, [], [stage: 'done'], true, [answer: 42]))

        then: 'the workflow completes'
        with(workflowExecutionService.getExecutionStatus(workflowId, true)) { Workflow wf ->
            wf.status == Workflow.WorkflowStatus.COMPLETED
            wf.output == [answer: 42]
        }
    }

    def "a continuation whose task ends while the workflow is paused is offered after resume"() {
        given: 'a paused workflow, paused on a task that is still running'
        def workflowId = startWorkflow(SKELETON, 1, 'native-pause-task', [:], null)
        def bootstrap = workflowExecutionService.poll(CODE_TYPE, 'worker-a')
        complete(bootstrap, 'worker-a', completion(bootstrap, [paused(simple('integration_task_1', [:]), 'main', 2)], null))
        workflowExecutor.pauseWorkflow(workflowId)

        when: 'the task ends'
        workflowTestUtil.pollAndCompleteTask('integration_task_1', 'task1.worker', [result: 'ok'])

        then: 'no continuation is offered while it is paused'
        workflowExecutionService.poll(CODE_TYPE, 'worker-a') == null
        workflowExecutionService.getExecutionStatus(workflowId, true).status == Workflow.WorkflowStatus.PAUSED

        when: 'the workflow is resumed'
        workflowExecutor.resumeWorkflow(workflowId)
        sweep(workflowId)

        then: 'the continuation is offered'
        def next = workflowExecutionService.poll(CODE_TYPE, 'worker-a')
        next != null
        next.referenceTaskName == 'integration_task_1'
    }

    def "a #type task a handler run releases as SKIPPED lets the code call the next task"() {
        given: 'code that ran one task and now waits on a #type task'
        def workflowId = startWorkflow(WITH_HANDLERS, 1, "native-skipped-${type}", [:], null)
        def bootstrap = workflowExecutionService.poll(HANDLERS_CODE_TYPE, 'worker-a')
        complete(bootstrap, 'worker-a', completion(bootstrap,
                [paused(simple('integration_task_1', [:]), 'main', 2)], null))
        workflowTestUtil.pollAndCompleteTask('integration_task_1', 'task1.worker', [:])
        def afterFirst = workflowExecutionService.poll(HANDLERS_CODE_TYPE, 'worker-a')
        complete(afterFirst, 'worker-a', completion(afterFirst,
                [paused(new WorkflowTask(name: 'approval', taskReferenceName: 'approval', type: type,
                        inputParameters: inputs), 'main', 3)], null))

        when: 'a message arrives and the handler run releases the task as SKIPPED'
        pushMessage(workflowId, [decision: 'cancel'])
        def handlerRun = workflowExecutionService.poll(HANDLERS_CODE_TYPE, 'worker-a')
        def handled = completion(handlerRun, [], null)
        handled.releases = [[ref: 'approval', status: 'SKIPPED', output: [endedBy: 'condition']]]
        complete(handlerRun, 'worker-a', handled)

        then: 'the task ends SKIPPED and the code waiting on it resumes'
        with(workflowExecutionService.getExecutionStatus(workflowId, true)) { Workflow wf ->
            wf.getTaskByRefName('approval').status == Task.Status.SKIPPED
        }
        def resumed = workflowExecutionService.poll(HANDLERS_CODE_TYPE, 'worker-a')
        resumed != null
        resumed.referenceTaskName == 'approval'
        nOf(resumed) == 3

        when: 'the code calls another task'
        complete(resumed, 'worker-a', completion(resumed,
                [paused(simple('integration_task_2', [:]), 'main', 4)], null))

        then: 'that task is scheduled'
        with(workflowExecutionService.getExecutionStatus(workflowId, true)) { Workflow wf ->
            wf.status == Workflow.WorkflowStatus.RUNNING
            wf.tasks*.referenceTaskName == ['integration_task_1', 'approval', 'integration_task_2']
            wf.getTaskByRefName('integration_task_2').status == Task.Status.SCHEDULED
        }

        when: 'it completes and the code returns'
        workflowTestUtil.pollAndCompleteTask('integration_task_2', 'task2.worker', [:])
        def last = workflowExecutionService.poll(HANDLERS_CODE_TYPE, 'worker-a')
        complete(last, 'worker-a', completion(last, [], null, true, [answer: 'done']))

        then: 'the workflow completes'
        with(workflowExecutionService.getExecutionStatus(workflowId, true)) { Workflow wf ->
            wf.status == Workflow.WorkflowStatus.COMPLETED
            wf.output == [answer: 'done']
        }

        where:
        type    | inputs
        'HUMAN' | [:]
        'WAIT'  | [duration: '1 hour']
    }

    def "an execution started from an inline native definition restarts and reruns from that definition"() {
        given: 'a native workflow started from a definition that is not registered, run to its end'
        def workflowId = workflowExecutor.startWorkflow(startWorkflowInput(inlineDefinition(), 'native-inline'))
        runToTheEnd(INLINE_CODE_TYPE, workflowId)

        when: 'it is restarted'
        workflowExecutor.restart(workflowId, false)

        then: 'its code runs again from the start'
        isBackAtItsBeginning(workflowId)

        when: 'it runs to its end again, and is rerun'
        runToTheEnd(INLINE_CODE_TYPE, workflowId)
        workflowExecutor.rerun(new RerunWorkflowRequest(reRunFromWorkflowId: workflowId))

        then: 'its code runs again from the start'
        isBackAtItsBeginning(workflowId)
        runToTheEnd(INLINE_CODE_TYPE, workflowId)
    }

    def "with native workflows disabled, no native code starts from the beginning, and a run already going finishes"() {
        given: 'a native run that ended, and a native run that waits on its first task'
        def ended = startWorkflow(SKELETON, 1, 'native-disabled-ended', [:], null)
        runToTheEnd(CODE_TYPE, ended)
        def going = startWorkflow(SKELETON, 1, 'native-disabled-going', [:], null)
        def bootstrap = workflowExecutionService.poll(CODE_TYPE, 'worker-a')
        complete(bootstrap, 'worker-a', completion(bootstrap, [paused(simple('integration_task_1', [:]), 'main', 2)], null))

        when: 'native workflows are disabled, and a registered native workflow is started'
        conductorProperties.nativeWorkflow.enabled = false
        startWorkflow(SKELETON, 1, 'native-disabled-new', [:], null)

        then: 'it is refused'
        def registered = thrown(IllegalArgumentException)
        registered.message.contains('native workflows are disabled')

        when: 'a native workflow is started from an inline definition'
        workflowExecutor.startWorkflow(startWorkflowInput(inlineDefinition(), 'native-disabled-inline'))

        then: 'it is refused'
        thrown(IllegalArgumentException)

        when: 'the run that ended is restarted'
        workflowExecutor.restart(ended, false)

        then: 'it is refused, and the run is as it was'
        thrown(IllegalArgumentException)
        endedWithItsTask(ended)

        when: 'the run that ended is rerun'
        workflowExecutor.rerun(new RerunWorkflowRequest(reRunFromWorkflowId: ended))

        then: 'it is refused, and the run keeps its tasks'
        thrown(IllegalArgumentException)
        endedWithItsTask(ended)

        when: 'the task of the run that is going completes, and its code returns'
        workflowTestUtil.pollAndCompleteTask('integration_task_1', 'task1.worker', [result: 'ok'])
        def next = workflowExecutionService.poll(CODE_TYPE, 'worker-a')
        complete(next, 'worker-a', completion(next, [], null, true, [answer: 42]))

        then: 'it completes'
        with(workflowExecutionService.getExecutionStatus(going, true)) { Workflow wf ->
            wf.status == Workflow.WorkflowStatus.COMPLETED
            wf.output == [answer: 42]
        }
    }

    /** The skeleton under another name, passed with the start request and never registered. */
    private static WorkflowDef inlineDefinition() {
        def definition = new WorkflowDef(name: INLINE, version: 1, schemaVersion: 2, ownerEmail: 'test@harness.com')
        definition.metadata.native = [sdk: 'test-harness', protocol: 2, codeType: INLINE_CODE_TYPE, continuationTimeoutSeconds: 60]
        return definition
    }

    /** The code calls one task, then returns: the workflow completes with that one task. */
    private void runToTheEnd(String codeType, String workflowId) {
        def bootstrap = workflowExecutionService.poll(codeType, 'worker-a')
        assert bootstrap?.taskId == "${workflowId}|main"
        complete(bootstrap, 'worker-a', completion(bootstrap, [paused(simple('integration_task_1', [:]), 'main', 2)], null))
        workflowTestUtil.pollAndCompleteTask('integration_task_1', 'task1.worker', [result: 'ok'])
        def next = workflowExecutionService.poll(codeType, 'worker-a')
        assert next?.referenceTaskName == 'integration_task_1'
        complete(next, 'worker-a', completion(next, [], null, true, [answer: 42]))
        endedWithItsTask(workflowId)
    }

    private void endedWithItsTask(String workflowId) {
        def wf = workflowExecutionService.getExecutionStatus(workflowId, true)
        assert wf.status == Workflow.WorkflowStatus.COMPLETED
        assert wf.output == [answer: 42]
        assert wf.tasks*.referenceTaskName == ['integration_task_1']
    }

    /** The execution is back at its beginning: no tasks, and its first continuation not yet run. */
    private boolean isBackAtItsBeginning(String workflowId) {
        def wf = workflowExecutionService.getExecutionStatus(workflowId, true)
        assert wf.status == Workflow.WorkflowStatus.RUNNING
        assert wf.tasks.isEmpty()
        assert wf.workflowDefinition.tasks.isEmpty()
        assert !wf.nativeState.bootstrap.applied
        return true
    }

    // ------------------------------------------------------------------ the SDK, in miniature

    private void complete(Task task, String workerId, Map<String, Object> output) {
        def result = new TaskResult(task)
        result.status = TaskResult.Status.COMPLETED
        result.workerId = workerId
        result.outputData = output
        workflowExecutionService.updateTask(result)
    }

    /** Queues a message for the workflow's handler lane, under the workflow's lock. */
    private void pushMessage(String workflowId, Map<String, Object> payload) {
        workflowExecutor.decide(workflowId) { wf ->
            messageQueueDAO.push(workflowId, new WorkflowMessage(UUID.randomUUID().toString(),
                    workflowId, payload, Instant.now().toString()))
        }
    }

    private static Map<String, Object> completion(Task task, List<WorkflowTask> fragment, Map<String, Object> variables,
                                                  boolean done = false, Map<String, Object> result = null) {
        def output = [protocol: 2, n: nOf(task), retryCount: task.continuation.retryCount,
                      fragment: fragment, done: done] as Map<String, Object>
        if (variables != null) {
            output.variables = variables
        }
        if (result != null) {
            output.result = result
        }
        return output
    }

    /** The lane of the code a handed-out continuation runs: its entry names it. */
    private static String laneOf(Task task) {
        task.workflowTask.metadata.lane
    }

    /** The continuation's number in its lane. */
    private static int nOf(Task task) {
        task.workflowTask.metadata.continuation as int
    }

    private static WorkflowTask simple(String name, Map<String, Object> input, String lane = 'main') {
        def task = new WorkflowTask(name: name, taskReferenceName: name, type: 'SIMPLE', inputParameters: input)
        task.optional = true
        task.metadata.lane = lane
        return task
    }

    /** Marks the entry as the task the code paused on: continuation {@code n} of {@code lane} follows it. */
    private static WorkflowTask paused(WorkflowTask task, String lane, int n) {
        task.metadata.lane = lane
        task.metadata.continuation = n
        return task
    }

    private static List<String> refs(List<WorkflowTask> tasks) {
        tasks*.taskReferenceName
    }
}
