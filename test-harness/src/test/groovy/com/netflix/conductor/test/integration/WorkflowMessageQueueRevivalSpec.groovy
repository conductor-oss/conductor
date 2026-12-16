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

import java.nio.file.Files

import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.test.context.TestPropertySource
import org.sqlite.SQLiteDataSource

import com.netflix.conductor.common.config.ObjectMapperProvider
import com.netflix.conductor.common.metadata.workflow.RerunWorkflowRequest
import com.netflix.conductor.common.metadata.workflow.WorkflowDef
import com.netflix.conductor.common.metadata.workflow.WorkflowTask
import com.netflix.conductor.core.config.WorkflowMessageQueueProperties
import com.netflix.conductor.core.execution.tasks.PullWorkflowMessages
import com.netflix.conductor.dao.WorkflowMessageQueueDAO
import com.netflix.conductor.model.TaskModel
import com.netflix.conductor.model.WorkflowModel
import com.netflix.conductor.rest.controllers.WorkflowMessageQueueResource
import com.netflix.conductor.sqlite.dao.SqliteWorkflowMessageQueueDAO
import com.netflix.conductor.test.base.AbstractSpecification

/**
 * A workflow that ends and is restarted or rerun pulls its messages from iteration 1 again. A
 * claim that another server made after the end, from a stale read of the workflow, must not fence
 * the new run out. The queue is the SQLite one, whose claims keep a fence per claimant.
 */
@TestPropertySource(properties = ["conductor.workflow-message-queue.enabled=true"])
class WorkflowMessageQueueRevivalSpec extends AbstractSpecification {

    static final String NAME = 'wmq_revival'

    @TestConfiguration
    static class SqliteMessageQueue {

        @Bean
        @Primary
        WorkflowMessageQueueDAO sqliteWorkflowMessageQueueDAO() {
            def file = Files.createTempFile('wmq-revival', '.db')
            file.toFile().deleteOnExit()
            def dataSource = new SQLiteDataSource(url: "jdbc:sqlite:${file}")
            def ddl = SqliteWorkflowMessageQueueDAO.getResourceAsStream('/db/migration_sqlite/V9__workflow_message_queue.sql').text
            dataSource.connection.withCloseable { c ->
                ddl.split(';').collect { it.replaceAll('(?m)^--.*$', '').trim() }.findAll().each { c.createStatement().execute(it) }
            }
            return new SqliteWorkflowMessageQueueDAO(dataSource, new ObjectMapperProvider().objectMapper, new WorkflowMessageQueueProperties())
        }
    }

    @Autowired
    WorkflowMessageQueueDAO messageQueue

    @Autowired
    WorkflowMessageQueueResource messageResource

    @Autowired
    PullWorkflowMessages pullWorkflowMessages

    def setup() {
        def pull = new WorkflowTask(name: 'pull', taskReferenceName: 'pull', type: 'PULL_WORKFLOW_MESSAGES',
                inputParameters: [batchSize: 5, blocking: true])
        def loop = new WorkflowTask(name: 'loop', taskReferenceName: 'loop', type: 'DO_WHILE',
                inputParameters: [msgs: '${pull.output.messages}'],
                loopCondition: 'if ($.msgs && $.msgs.some(function(m){return m.payload.stop;})) { false; } else { true; }',
                loopOver: [pull])
        metadataService.updateWorkflowDef([new WorkflowDef(name: NAME, version: 1, schemaVersion: 2,
                ownerEmail: 'test@harness.com', tasks: [loop])])
    }

    def "a restarted workflow gets its messages although a stale claim came after it ended"() {
        given: 'a workflow whose loop is at iteration 3, terminated'
        def workflowId = workflowAtIteration3()
        workflowExecutor.terminateWorkflow(workflowId, 'test')

        and: 'a server that read the workflow before it ended claims for iteration 3 after the end'
        messageQueue.claim(workflowId, 5, 'pull', 3)

        when: 'the workflow is restarted and gets a message'
        workflowExecutor.restart(workflowId, false)
        push(workflowId, [n: 'after'])

        then: 'the pull of iteration 1 gets it'
        pullAt(workflowId, 1) == [[n: 'after']]
    }

    def "a workflow rerun from the start gets its messages although a stale claim came after it ended"() {
        given:
        def workflowId = workflowAtIteration3()
        workflowExecutor.terminateWorkflow(workflowId, 'test')
        messageQueue.claim(workflowId, 5, 'pull', 3)

        when:
        workflowExecutor.rerun(new RerunWorkflowRequest(reRunFromWorkflowId: workflowId))
        push(workflowId, [n: 'after'])

        then:
        pullAt(workflowId, 1) == [[n: 'after']]
    }

    /** Starts the workflow and runs its pull twice, each time with one message. */
    private String workflowAtIteration3() {
        def workflowId = startWorkflow(NAME, 1, 'revival', [:], null)
        push(workflowId, [n: 1])
        assert pullAt(workflowId, 1) == [[n: 1]]
        push(workflowId, [n: 2])
        assert pullAt(workflowId, 2) == [[n: 2]]
        assert pending(workflowId).iteration == 3
        return workflowId
    }

    private void push(String workflowId, Map payload) {
        assert messageResource.pushMessage(workflowId, payload).statusCode.value() == 200
    }

    /** Runs the pending pull, which must be at {@code iteration}; the payloads it got. */
    private List<Map> pullAt(String workflowId, int iteration) {
        TaskModel task = pending(workflowId)
        assert task.iteration == iteration
        asyncSystemTaskExecutor.execute(pullWorkflowMessages, task.taskId)
        def done = workflowExecutionService.getTask(task.taskId)
        return done.status.name() == 'COMPLETED' ? done.outputData.messages*.payload : []
    }

    private TaskModel pending(String workflowId) {
        def workflow = workflowExecutor.getWorkflow(workflowId, true)
        assert workflow.status == WorkflowModel.Status.RUNNING
        def task = workflow.tasks.find { it.taskType == 'PULL_WORKFLOW_MESSAGES' && it.status == TaskModel.Status.IN_PROGRESS }
        assert task
        return task
    }
}
