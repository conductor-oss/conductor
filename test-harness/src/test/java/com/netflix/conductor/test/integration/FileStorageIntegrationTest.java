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
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.conductoross.conductor.core.storage.FileStorageProperties;
import org.conductoross.conductor.core.storage.FileStorageService;
import org.conductoross.conductor.core.storage.FileStorageServiceImpl;
import org.conductoross.conductor.model.file.FileDownloadUrlResponse;
import org.conductoross.conductor.model.file.FileHandle;
import org.conductoross.conductor.model.file.FileIdToFileHandleIdConverter;
import org.conductoross.conductor.model.file.FileUploadCompleteResponse;
import org.conductoross.conductor.model.file.FileUploadRequest;
import org.conductoross.conductor.model.file.FileUploadResponse;
import org.conductoross.conductor.model.file.FileUploadStatus;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import com.netflix.conductor.core.exception.NotFoundException;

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
    void searchFilesReturnsOnlyTheWorkflowsOwnUploadedFiles() {
        String parent = "wf-parent-" + UUID.randomUUID();
        String child = "wf-child-" + UUID.randomUUID();
        String parentFile = uploadFile(parent, "plan.md");
        String childFile = uploadFile(child, "notes.md");
        fileStorageService.createFile(request(child, "pending.md"));

        // A search returns only the workflow's own uploaded files, nothing from other workflows.
        assertEquals(Set.of(childFile), handleIds(child));
        assertEquals(Set.of(parentFile), handleIds(parent));
    }

    @Test
    void searchFilesRejectsAPageLargerThanTheLimit() {
        assertThrows(
                ConstraintViolationException.class,
                () -> fileStorageService.searchFiles(WORKFLOW_ID, 0, 5_001));
    }

    @Test
    void searchFilesRejectsANegativeStart() {
        assertThrows(
                ConstraintViolationException.class,
                () -> fileStorageService.searchFiles(WORKFLOW_ID, -1, 10));
    }

    /** The conductor backend enforces its own max-size, so max-content-size does not apply. */
    @Test
    void theConductorBackendIgnoresMaxContentSize() {
        FileStorageProperties limited = new FileStorageProperties();
        limited.setMaxContentSize(1);
        FileStorageService limitedService =
                new FileStorageServiceImpl(
                        fileStorage, fileMetadataDAO, limited, workflowFamilyResolver);
        FileUploadRequest request = newRequest("small.bin", "application/octet-stream");
        request.setWorkflowId("wf-conductor-limit-" + UUID.randomUUID());

        String handle =
                limitedService
                        .uploadContent(request, new ByteArrayInputStream(new byte[3]))
                        .getFileHandleId();

        FileHandle stored =
                limitedService.getFileMetadata(
                        request.getWorkflowId(), FileIdToFileHandleIdConverter.toFileId(handle));
        assertEquals(FileUploadStatus.UPLOADED, stored.getUploadStatus());
    }

    @Test
    void searchFilesRejectsABlankWorkflowId() {
        assertThrows(
                ConstraintViolationException.class,
                () -> fileStorageService.searchFiles(" ", 0, 10));
    }

    private Set<String> handleIds(String workflowId) {
        return fileStorageService.searchFiles(workflowId, 0, 100).getResults().stream()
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
}
