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
package com.netflix.conductor.test.integration;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.conductoross.conductor.model.file.FileDownloadUrlResponse;
import org.conductoross.conductor.model.file.FileHandle;
import org.conductoross.conductor.model.file.FileIdToFileHandleIdConverter;
import org.conductoross.conductor.model.file.FileUploadCompleteResponse;
import org.conductoross.conductor.model.file.FileUploadRequest;
import org.conductoross.conductor.model.file.FileUploadResponse;
import org.conductoross.conductor.model.file.FileUploadStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.core.exception.NotFoundException;
import com.netflix.conductor.dao.ExecutionDAO;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import jakarta.validation.ConstraintViolationException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Integration tests for the file-storage feature backed by the Conductor filesystem adapter. */
@TestPropertySource(
        properties = {
            "conductor.file-storage.enabled=true",
            "conductor.file-storage.type=conductor",
            "conductor.file-storage.conductor.directory=build/tmp/file-storage-spec",
            "conductor.file-storage.conductor.base-url=http://localhost:8080"
        })
class FileStorageIntegrationTest extends AbstractFileStorageIntegrationTest {

    @Autowired private ExecutionDAO executionDAO;

    @Test
    void createFileReturnsPendingUploadResponseWithHandleId() {
        FileUploadResponse response =
                fileStorageService.createFile(newRequest("report.pdf", "application/pdf"));

        assertNotNull(response.getFileHandleId());
        assertEquals("report.pdf", response.getFileName());
        assertEquals(FileUploadStatus.UPLOADING, response.getUploadStatus());
        assertNotNull(response.getUploadUrl());
    }

    @Test
    void getFileMetadataReturnsCorrectFields() {
        FileUploadResponse created =
                fileStorageService.createFile(newRequest("doc.pdf", "application/pdf"));
        String fileId = FileIdToFileHandleIdConverter.toFileId(created.getFileHandleId());

        FileHandle handle = fileStorageService.getFileMetadata(WORKFLOW_ID, fileId);

        assertEquals(created.getFileHandleId(), handle.getFileHandleId());
        assertEquals("doc.pdf", handle.getFileName());
        assertEquals("application/pdf", handle.getContentType());
    }

    @Test
    void getMetadataForUnknownFileThrowsNotFoundException() {
        assertThrows(
                NotFoundException.class,
                () -> fileStorageService.getFileMetadata(WORKFLOW_ID, "nonexistent"));
    }

    @Test
    void downloadUrlRequiresUploadedStatus() {
        FileUploadResponse created =
                fileStorageService.createFile(
                        newRequest("pending.bin", "application/octet-stream"));
        String fileId = FileIdToFileHandleIdConverter.toFileId(created.getFileHandleId());

        assertThrows(
                IllegalArgumentException.class,
                () -> fileStorageService.getDownloadUrl(WORKFLOW_ID, fileId));
    }

    @Test
    void fullLifecycleCreateConfirmDownloadUrl() throws Exception {
        FileUploadResponse created =
                fileStorageService.createFile(newRequest("test.txt", "text/plain"));
        String fileId = FileIdToFileHandleIdConverter.toFileId(created.getFileHandleId());
        URI uploadUrl = URI.create(created.getUploadUrl());
        assertEquals("http", uploadUrl.getScheme());
        assertEquals("localhost", uploadUrl.getHost());
        assertEquals("/api/files/content/" + WORKFLOW_ID + "/" + fileId, uploadUrl.getPath());
        fileStorageService.uploadContent(
                WORKFLOW_ID,
                fileId,
                new ByteArrayInputStream("hello".getBytes(StandardCharsets.UTF_8)));

        FileUploadCompleteResponse confirmed =
                fileStorageService.confirmUpload(WORKFLOW_ID, fileId);
        FileDownloadUrlResponse download = fileStorageService.getDownloadUrl(WORKFLOW_ID, fileId);

        assertEquals(FileUploadStatus.UPLOADED, confirmed.getUploadStatus());
        assertNotNull(download.getDownloadUrl());
    }

    @Test
    void multipartLifecycleIsUnsupported() {
        FileUploadResponse created =
                fileStorageService.createFile(newRequest("large.bin", "application/octet-stream"));
        String fileId = FileIdToFileHandleIdConverter.toFileId(created.getFileHandleId());

        assertThrows(
                UnsupportedOperationException.class,
                () -> fileStorageService.initiateMultipartUpload(WORKFLOW_ID, fileId));
    }

    @Test
    void listFilesFollowsTheWorkflowFamily() {
        String parent = "wf-parent-" + UUID.randomUUID();
        String child = "wf-child-" + UUID.randomUUID();
        String sibling = "wf-sibling-" + UUID.randomUUID();
        storeWorkflow(parent, null, child, sibling);
        storeWorkflow(child, parent);
        storeWorkflow(sibling, parent);

        String parentFile = uploadFile(parent, "plan.md");
        String childFile = uploadFile(child, "notes.md");
        String siblingFile = uploadFile(sibling, "draft.md");
        fileStorageService.createFile(request(child, "pending.md"));

        // A child sees its ancestors' files, not its sibling's. Files still uploading are left out.
        assertEquals(Set.of(parentFile, childFile), handleIds(child));
        // A parent sees every descendant's files.
        assertEquals(Set.of(parentFile, childFile, siblingFile), handleIds(parent));
    }

    @Test
    void listFilesRejectsAPageLargerThanTheLimit() {
        assertThrows(
                ConstraintViolationException.class,
                () -> fileStorageService.listFiles(WORKFLOW_ID, 0, 5_001));
    }

    private Set<String> handleIds(String workflowId) {
        return fileStorageService.listFiles(workflowId, 0, 100).getResults().stream()
                .map(FileHandle::getFileHandleId)
                .collect(Collectors.toSet());
    }

    private String uploadFile(String workflowId, String name) {
        FileUploadResponse created = fileStorageService.createFile(request(workflowId, name));
        String fileId = FileIdToFileHandleIdConverter.toFileId(created.getFileHandleId());
        fileStorageService.uploadContent(
                workflowId,
                fileId,
                new ByteArrayInputStream(name.getBytes(StandardCharsets.UTF_8)));
        fileStorageService.confirmUpload(workflowId, fileId);
        return created.getFileHandleId();
    }

    private static FileUploadRequest request(String workflowId, String name) {
        FileUploadRequest request = newRequest(name, "text/markdown");
        request.setWorkflowId(workflowId);
        return request;
    }

    /** Stores a workflow record whose SUB_WORKFLOW tasks point at the given children. */
    private void storeWorkflow(String workflowId, String parentId, String... childIds) {
        WorkflowDef def = new WorkflowDef();
        def.setName("file_list_family");
        def.setVersion(1);
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowId(workflowId);
        workflow.setWorkflowDefinition(def);
        workflow.setParentWorkflowId(parentId);
        workflow.setStatus(WorkflowModel.Status.RUNNING);
        workflow.setCreateTime(System.currentTimeMillis());
        executionDAO.createWorkflow(workflow);

        List<TaskModel> tasks =
                Arrays.stream(childIds).map(c -> subWorkflowTask(workflowId, c)).toList();
        if (!tasks.isEmpty()) {
            executionDAO.createTasks(tasks);
        }
    }

    private static TaskModel subWorkflowTask(String workflowId, String childId) {
        TaskModel task = new TaskModel();
        task.setTaskId(UUID.randomUUID().toString());
        task.setWorkflowInstanceId(workflowId);
        task.setReferenceTaskName("start_" + childId);
        task.setTaskType(TaskType.TASK_TYPE_SUB_WORKFLOW);
        task.setTaskDefName(TaskType.TASK_TYPE_SUB_WORKFLOW);
        task.setStatus(TaskModel.Status.COMPLETED);
        task.setSubWorkflowId(childId);
        return task;
    }
}
