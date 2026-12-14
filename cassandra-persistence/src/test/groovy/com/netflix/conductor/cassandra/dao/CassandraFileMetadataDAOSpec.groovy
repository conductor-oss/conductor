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
package com.netflix.conductor.cassandra.dao

import java.time.Instant

import org.conductoross.conductor.model.FileModel
import org.conductoross.conductor.model.file.FileUploadStatus
import org.conductoross.conductor.model.file.StorageType

import spock.lang.Subject

/** CassandraFileMetadataDAO against a real Cassandra, whose session has no default keyspace. */
class CassandraFileMetadataDAOSpec extends CassandraSpec {

    @Subject
    CassandraFileMetadataDAO fileMetadataDAO

    def setup() {
        fileMetadataDAO = new CassandraFileMetadataDAO(session, objectMapper, cassandraProperties)
    }

    def "stores and reads a file record"() {
        given:
        String workflow = workflowId()
        String fileId = store(workflow, UUID.randomUUID().toString(), 1, FileUploadStatus.UPLOADING)

        when:
        fileMetadataDAO.updateUploadStatus(fileId, FileUploadStatus.UPLOADED)

        then:
        fileMetadataDAO.getFileMetadata(fileId).uploadStatus == FileUploadStatus.UPLOADED
        fileMetadataDAO.getFilesByWorkflowId(workflow)*.fileId == [fileId]
    }

    def "finds a file by the task that produced it"() {
        given:
        String taskId = "task-" + UUID.randomUUID()
        String fileId = store(workflowId(), UUID.randomUUID().toString(), 1, FileUploadStatus.UPLOADED, taskId)
        store(workflowId(), UUID.randomUUID().toString(), 2, FileUploadStatus.UPLOADED, "task-" + UUID.randomUUID())

        expect:
        fileMetadataDAO.getFilesByTaskId(taskId)*.fileId == [fileId]
    }

    def "pages the workflow's own uploaded files in creation order"() {
        given:
        String workflow = workflowId()
        String third = store(workflow, UUID.randomUUID().toString(), 3, FileUploadStatus.UPLOADED)
        String first = store(workflow, UUID.randomUUID().toString(), 1, FileUploadStatus.UPLOADED)
        String second = store(workflow, UUID.randomUUID().toString(), 2, FileUploadStatus.UPLOADED)
        store(workflow, UUID.randomUUID().toString(), 4, FileUploadStatus.UPLOADING)
        store(workflowId(), UUID.randomUUID().toString(), 5, FileUploadStatus.UPLOADED)

        when:
        def all = fileMetadataDAO.searchUploadedFiles(workflow, 0, 10)
        def middle = fileMetadataDAO.searchUploadedFiles(workflow, 1, 1)
        def pastTheEnd = fileMetadataDAO.searchUploadedFiles(workflow, 5, 10)

        then:
        all.totalHits == 3
        all.results*.fileId == [first, second, third]
        middle.totalHits == 3
        middle.results*.fileId == [second]
        pastTheEnd.totalHits == 3
        pastTheEnd.results.isEmpty()
    }

    def "breaks createdAt ties by file id"() {
        given:
        String workflow = workflowId()
        String b = store(workflow, "b-" + UUID.randomUUID(), 1, FileUploadStatus.UPLOADED)
        String a = store(workflow, "a-" + UUID.randomUUID(), 1, FileUploadStatus.UPLOADED)

        expect:
        fileMetadataDAO.searchUploadedFiles(workflow, 0, 10).results*.fileId == [a, b]
    }

    def "a workflow with no files is empty"() {
        when:
        def page = fileMetadataDAO.searchUploadedFiles(workflowId(), 0, 10)

        then:
        page.totalHits == 0
        page.results.isEmpty()
    }

    private static String workflowId() {
        return "wf-" + UUID.randomUUID()
    }

    private String store(String workflowId, String fileId, int secondsAfterBase, FileUploadStatus status) {
        return store(workflowId, fileId, secondsAfterBase, status, null)
    }

    private String store(String workflowId, String fileId, int secondsAfterBase, FileUploadStatus status, String taskId) {
        Instant createdAt = Instant.parse("2026-01-01T00:00:00Z").plusSeconds(secondsAfterBase)
        FileModel model = new FileModel()
        model.setFileId(fileId)
        model.setFileName(fileId + ".md")
        model.setContentType("text/markdown")
        model.setStorageType(StorageType.CONDUCTOR)
        model.setStoragePath("files/" + fileId)
        model.setUploadStatus(status)
        model.setWorkflowId(workflowId)
        model.setTaskId(taskId)
        model.setCreatedAt(createdAt)
        model.setUpdatedAt(createdAt)
        fileMetadataDAO.createFileMetadata(model)
        return fileId
    }
}
