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
package com.netflix.conductor.test.integration

import com.netflix.conductor.common.metadata.tasks.Task
import com.netflix.conductor.common.metadata.tasks.TaskResult
import com.netflix.conductor.common.metadata.workflow.WorkflowDef
import com.netflix.conductor.common.metadata.workflow.WorkflowTask
import com.netflix.conductor.common.run.Workflow
import com.netflix.conductor.test.base.AbstractSpecification

import spock.lang.Shared

class SetVariableTaskSpec extends AbstractSpecification {

    @Shared
    def SET_VARIABLE_WF = 'test_set_variable_wf'

    def setup() {
        workflowTestUtil.registerWorkflows(
                'simple_set_variable_workflow_integration_test.json'
        )
    }

    def "Test workflow with set variable task"() {
        given: "workflow input"
        def workflowInput = new HashMap()
        workflowInput['var'] = "var_test_value"

        when: "Start the workflow which has the set variable task"
        def workflowInstanceId = startWorkflow(SET_VARIABLE_WF, 1,
                '', workflowInput, null)

        then: "verify that the task is completed and variables were set"
        with(workflowExecutionService.getExecutionStatus(workflowInstanceId, true)) {
            status == Workflow.WorkflowStatus.COMPLETED
            tasks.size() == 1
            tasks[0].taskType == 'SET_VARIABLE'
            tasks[0].status == Task.Status.COMPLETED
            variables as String == '[var:var_test_value]'
            output as String == '[variables:[var:var_test_value]]'
        }
    }

    def "Test workflow with set variable task passing variables payload size threshold"() {
        given: "workflow input"
        def workflowInput = new HashMap()
        long maxThreshold = 2
        workflowInput['var'] = String.join("",
                Collections.nCopies(1 + ((int) (maxThreshold * 1024 / 8)), "01234567"))

        when: "Start the workflow which has the set variable task"
        def workflowInstanceId = startWorkflow(SET_VARIABLE_WF, 1,
                '', workflowInput, null)
        def EXTRA_HASHMAP_SIZE = 17
        def expectedErrorPrefix =
                String.format(
                        "The variables payload size: %d of workflow: %s is greater than the permissible limit: %d kilobytes",
                        EXTRA_HASHMAP_SIZE + maxThreshold * 1024 + 1, workflowInstanceId, maxThreshold)

        then: "verify that the task is completed and variables were set"
        with(workflowExecutionService.getExecutionStatus(workflowInstanceId, true)) {
            status == Workflow.WorkflowStatus.FAILED
            tasks.size() == 1
            tasks[0].taskType == 'SET_VARIABLE'
            tasks[0].status == Task.Status.FAILED_WITH_TERMINAL_ERROR
            tasks[0].reasonForIncompletion.startsWith(expectedErrorPrefix)
            tasks[0].reasonForIncompletion.contains("Largest variables: var=")
            variables as String == '[:]'
            output as String == '[variables:[:]]'
        }
    }

    def "restart initializes variables from the selected definition"() {
        given: "v1 overwrites a default and adds a variable at runtime"
        def name = "restart_variables_" + UUID.randomUUID()
        def gate = new WorkflowTask(name: 'gate', taskReferenceName: 'gate', type: 'WAIT')
        def write = new WorkflowTask(name: 'write', taskReferenceName: 'write', type: 'SET_VARIABLE',
                inputParameters: [counter: 5, runtimeOnly: true])
        metadataService.registerWorkflowDef(new WorkflowDef(name: name, version: 1, ownerEmail: 'test@example.com',
                variables: [counter: 1], tasks: [gate, write]))
        def id = startWorkflow(name, 1, '', [:], null)
        def firstTask = workflowExecutionService.getExecutionStatus(id, true).tasks.first()
        firstTask.status = Task.Status.COMPLETED
        workflowExecutor.updateTask(new TaskResult(firstTask))

        expect:
        def first = workflowExecutionService.getExecutionStatus(id, false)
        first.status == Workflow.WorkflowStatus.COMPLETED
        first.variables == [counter: 5, runtimeOnly: true]

        when: "the same execution restarts after a v2 without the writer is registered"
        metadataService.registerWorkflowDef(new WorkflowDef(name: name, version: 2, ownerEmail: 'test@example.com',
                variables: latestDefaults, tasks: [gate]))
        workflowExecutor.restart(id, useLatest)

        then: "the selected defaults are visible before any task can write again"
        def restarted = workflowExecutionService.getExecutionStatus(id, true)
        restarted.workflowVersion == (useLatest ? 2 : 1)
        restarted.tasks*.referenceTaskName == ['gate']
        restarted.variables == expected

        where:
        useLatest | latestDefaults | expected
        false     | [counter: 0]   | [counter: 1]
        true      | [counter: 0]   | [counter: 0]
        true      | [:]            | [:]
    }

    def "a first SET_VARIABLE task preserves the definition defaults across restart"() {
        given:
        def name = 'first_set_variable_' + UUID.randomUUID()
        def write = new WorkflowTask(name: 'write', taskReferenceName: 'write', type: 'SET_VARIABLE',
                inputParameters: [observed: '${workflow.variables.counter}', counter: 5])
        metadataService.registerWorkflowDef(new WorkflowDef(name: name, version: 1, ownerEmail: 'test@example.com',
                variables: [counter: 0], tasks: [write]))
        def id = startWorkflow(name, 1, '', [:], null)
        def first = workflowExecutionService.getExecutionStatus(id, false)

        when:
        workflowExecutor.restart(id, useLatest)

        then:
        def restarted = workflowExecutionService.getExecutionStatus(id, false)
        restarted.status == Workflow.WorkflowStatus.COMPLETED
        restarted.variables == [counter: 5, observed: 0]
        restarted.workflowDefinition.variables == [counter: 0]
        first.variables == [counter: 5, observed: 0]
        first.workflowDefinition.variables == [counter: 0]

        where:
        useLatest << [false, true]
    }
}
