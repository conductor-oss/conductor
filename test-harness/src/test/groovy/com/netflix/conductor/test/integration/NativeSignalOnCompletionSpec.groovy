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

import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.TestPropertySource

import com.netflix.conductor.common.metadata.tasks.Task
import com.netflix.conductor.common.metadata.tasks.TaskResult
import com.netflix.conductor.common.metadata.workflow.WorkflowDef
import com.netflix.conductor.common.metadata.workflow.WorkflowTask
import com.netflix.conductor.common.run.Workflow
import com.netflix.conductor.dao.WorkflowMessageQueueDAO
import com.netflix.conductor.rest.controllers.WorkflowMessageQueueResource
import com.netflix.conductor.test.base.AbstractSpecification

/**
 * A message pushed to a native execution after its code returned. Plays the worker by
 * hand, as {@link NativeWorkflowSpec} does.
 */
@TestPropertySource(properties = ["conductor.workflow-message-queue.enabled=true"])
class NativeSignalOnCompletionSpec extends AbstractSpecification {

    static final String NAME = 'native_signals'
    static final String CODE_TYPE = 'native_signals.v1.code'

    @Autowired
    WorkflowMessageQueueDAO messageQueue

    @Autowired
    WorkflowMessageQueueResource messageResource

    def setup() {
        def def_ = new WorkflowDef(name: NAME, version: 1, schemaVersion: 2, ownerEmail: 'test@harness.com',
                tasks: [])
        def_.metadata.native = [sdk: 'test-harness', protocol: 2, codeType: CODE_TYPE,
                                continuationTimeoutSeconds: 60, handlers: true]
        metadataService.updateWorkflowDef([def_])
    }

    def "a message pushed after the code returned is refused while a trailing task still runs"() {
        given: 'a native execution whose code returned and left a task running'
        def workflowId = startWorkflow(NAME, 1, 'signal-trailing', [:], null)
        def bootstrap = workflowExecutionService.poll(CODE_TYPE, 'worker-a')
        complete(bootstrap, completion(bootstrap, [simple('integration_task_1')], [:], true, [answer: 42]))
        assert workflowExecutionService.getExecutionStatus(workflowId, false).status == Workflow.WorkflowStatus.RUNNING

        when: 'a message is pushed'
        def pushed = messageResource.pushMessage(workflowId, [n: 1])

        then: 'it is refused, and nothing is queued'
        pushed.statusCode.value() == 409
        messageQueue.size(workflowId) == 0

        when: 'the trailing task completes'
        workflowTestUtil.pollAndCompleteTask('integration_task_1', 'task1.worker', [result: 'ok'])

        then: 'the execution completes with what the code returned'
        with(workflowExecutionService.getExecutionStatus(workflowId, false)) {
            status == Workflow.WorkflowStatus.COMPLETED
            output == [answer: 42]
        }
    }

    def "a message pushed before the code returns is accepted and holds the completion for the handlers"() {
        given: 'a native execution whose code has not returned'
        def workflowId = startWorkflow(NAME, 1, 'signal-before', [:], null)
        def bootstrap = workflowExecutionService.poll(CODE_TYPE, 'worker-a')

        when: 'a message is pushed'
        def pushed = messageResource.pushMessage(workflowId, [n: 1])

        then: 'it is acknowledged'
        pushed.statusCode.value() == 200

        when: 'the code returns'
        complete(bootstrap, completion(bootstrap, [], [:], true, [answer: 42]))

        then: 'the execution waits for the handler lane'
        workflowExecutionService.getExecutionStatus(workflowId, false).status == Workflow.WorkflowStatus.RUNNING
        messageQueue.size(workflowId) == 1
    }

    // ------------------------------------------------------------------ the SDK, in miniature

    private void complete(Task task, Map<String, Object> output) {
        def result = new TaskResult(task)
        result.status = TaskResult.Status.COMPLETED
        result.workerId = 'worker-a'
        result.outputData = output
        workflowExecutionService.updateTask(result)
    }

    private static Map<String, Object> completion(Task task, List<WorkflowTask> fragment, Map<String, Object> variables,
                                                  boolean done, Map<String, Object> result) {
        [protocol  : 2, n: task.workflowTask.metadata.continuation as int, retryCount: task.continuation.retryCount,
         fragment  : fragment, done: done, variables: variables, result: result] as Map<String, Object>
    }

    private static WorkflowTask simple(String name) {
        def task = new WorkflowTask(name: name, taskReferenceName: name, type: 'SIMPLE')
        task.optional = true // as the SDK sends a task its code waits on
        task.metadata.lane = 'main'
        return task
    }
}
