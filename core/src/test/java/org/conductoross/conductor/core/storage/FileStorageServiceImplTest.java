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
package org.conductoross.conductor.core.storage;

import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import org.conductoross.conductor.core.exception.FileStorageException;
import org.conductoross.conductor.model.FileModel;
import org.conductoross.conductor.model.file.FileDownloadUrlResponse;
import org.conductoross.conductor.model.file.FileHandle;
import org.conductoross.conductor.model.file.FileIdToFileHandleIdConverter;
import org.conductoross.conductor.model.file.FileUploadCompleteResponse;
import org.conductoross.conductor.model.file.FileUploadRequest;
import org.conductoross.conductor.model.file.FileUploadResponse;
import org.conductoross.conductor.model.file.FileUploadStatus;
import org.conductoross.conductor.model.file.FileUploadUrlResponse;
import org.conductoross.conductor.model.file.MultipartInitResponse;
import org.conductoross.conductor.model.file.StorageType;
import org.junit.Before;
import org.junit.Test;

import com.netflix.conductor.common.run.SearchResult;
import com.netflix.conductor.core.exception.AccessForbiddenException;
import com.netflix.conductor.core.exception.ConflictException;
import com.netflix.conductor.core.exception.NonTransientException;
import com.netflix.conductor.core.exception.NotFoundException;

import static org.junit.Assert.*;

public class FileStorageServiceImplTest {

    private StubFileStorage fileStorage;
    private StubFileMetadataDAO fileMetadataDAO;
    private FileStorageProperties properties;
    private FileStorageServiceImpl service;

    private static final String WORKFLOW_ID = "wf-test";

    @Before
    public void setUp() {
        fileStorage = new StubFileStorage();
        fileMetadataDAO = new StubFileMetadataDAO();
        properties = new FileStorageProperties();
        service =
                new FileStorageServiceImpl(
                        fileStorage, fileMetadataDAO, properties, new StubWorkflowFamilyResolver());
    }

    @Test
    public void testCreateFile() {
        FileUploadRequest request = newRequest("report.pdf", "application/pdf");

        FileUploadResponse response = service.createFile(request);

        assertNotNull(response.getFileHandleId());
        assertTrue(response.getFileHandleId().startsWith(FileIdToFileHandleIdConverter.PREFIX));
        assertEquals("report.pdf", response.getFileName());
        assertEquals("application/pdf", response.getContentType());
        assertEquals(StorageType.CONDUCTOR, response.getStorageType());
        assertEquals(FileUploadStatus.UPLOADING, response.getUploadStatus());
        assertNotNull(response.getUploadUrl());
        assertTrue(response.getUploadUrlExpiresAt() > 0);
        assertTrue(response.getCreatedAt() > 0);
    }

    @Test
    public void testGetUploadUrl() {
        String fileId = createTestFileId();
        FileUploadUrlResponse response = service.getUploadUrl(WORKFLOW_ID, fileId);

        assertEquals(
                FileIdToFileHandleIdConverter.toFileHandleId(fileId), response.getFileHandleId());
        assertNotNull(response.getUploadUrl());
        assertTrue(response.getExpiresAt() > 0);
    }

    @Test(expected = NotFoundException.class)
    public void testGetUploadUrlNotFound() {
        service.getUploadUrl(WORKFLOW_ID, "nonexistent");
    }

    @Test
    public void testConfirmUpload() {
        String fileId = createTestFileId();
        simulateFileOnStorage(fileId);

        FileUploadCompleteResponse response = service.confirmUpload(WORKFLOW_ID, fileId);

        assertEquals(
                FileIdToFileHandleIdConverter.toFileHandleId(fileId), response.getFileHandleId());
        assertEquals(FileUploadStatus.UPLOADED, response.getUploadStatus());
    }

    @Test(expected = ConflictException.class)
    public void testConfirmUploadAlreadyUploaded() {
        String fileId = createTestFileId();
        simulateFileOnStorage(fileId);

        service.confirmUpload(WORKFLOW_ID, fileId);
        service.confirmUpload(WORKFLOW_ID, fileId);
    }

    @Test(expected = NonTransientException.class)
    public void testConfirmUploadFileNotOnStorage() {
        String fileId = createTestFileId();
        service.confirmUpload(WORKFLOW_ID, fileId);
    }

    @Test
    public void testGetDownloadUrl() {
        String fileId = createTestFileId();
        simulateFileOnStorage(fileId);
        service.confirmUpload(WORKFLOW_ID, fileId);

        FileDownloadUrlResponse response = service.getDownloadUrl(WORKFLOW_ID, fileId);

        assertEquals(
                FileIdToFileHandleIdConverter.toFileHandleId(fileId), response.getFileHandleId());
        assertNotNull(response.getDownloadUrl());
        assertTrue(response.getExpiresAt() > 0);
        assertEquals(
                "attachment; filename=\"report.pdf\"; filename*=UTF-8''report.pdf",
                fileStorage.getLastDownloadDisposition());
    }

    @Test
    public void testUploadContentUsesPersistedStoragePath() {
        String fileId = createTestFileId();
        byte[] content = {1, 2, 3};

        service.uploadContent(WORKFLOW_ID, fileId, new ByteArrayInputStream(content));

        assertEquals(
                content.length,
                fileStorage
                        .getStorageFileInfo(
                                fileMetadataDAO.getFileMetadata(fileId).getStoragePath())
                        .getContentSize());
    }

    @Test
    public void testUploadContentForNewFileAcceptsContentAtTheLimit() {
        fileStorage.setStorageType(StorageType.S3);
        properties.setMaxContentSize(3);

        String handle =
                service.uploadContent(
                                newRequest("report.pdf", "application/pdf"),
                                new ByteArrayInputStream(new byte[] {1, 2, 3}))
                        .getFileHandleId();

        assertEquals(
                3,
                fileMetadataDAO
                        .getFileMetadata(FileIdToFileHandleIdConverter.toFileId(handle))
                        .getStorageContentSize());
    }

    @Test
    public void testServerStoresAndReadsContentOnAnObjectStore() throws Exception {
        fileStorage.setStorageType(StorageType.S3);
        String stored =
                FileIdToFileHandleIdConverter.toFileId(
                        service.uploadContent(
                                        newRequest("chart.png", "image/png"),
                                        new ByteArrayInputStream(new byte[] {7}))
                                .getFileHandleId());

        try (FileContent content = service.downloadContent(WORKFLOW_ID, stored)) {
            assertEquals("chart.png", content.getFileName());
            assertArrayEquals(new byte[] {7}, content.getInputStream().readAllBytes());
        }
    }

    @Test
    public void testUploadContentLeavesTheConductorBackendToItsOwnLimit() {
        properties.setMaxContentSize(2);
        String fileId = createTestFileId();

        service.uploadContent(WORKFLOW_ID, fileId, new ByteArrayInputStream(new byte[] {1, 2, 3}));

        assertEquals(
                3,
                fileStorage
                        .getStorageFileInfo(
                                fileMetadataDAO.getFileMetadata(fileId).getStoragePath())
                        .getContentSize());
    }

    @Test
    public void testUploadContentForNewFileLeavesAnUploadedFileWithoutTransferUrls() {
        FileUploadRequest request = newRequest("chart.png", "image/png");
        request.setTaskId("task-1");

        FileHandle handle =
                service.uploadContent(request, new ByteArrayInputStream(new byte[] {1, 2}));

        assertEquals(FileUploadStatus.UPLOADED, handle.getUploadStatus());
        assertEquals("task-1", handle.getTaskId());
        assertEquals("chart.png", handle.getFileName());
        assertEquals(2, handle.getFileSize());
        FileModel model =
                fileMetadataDAO.getFileMetadata(
                        FileIdToFileHandleIdConverter.toFileId(handle.getFileHandleId()));
        assertEquals(FileUploadStatus.UPLOADED, model.getUploadStatus());
        assertEquals(0, fileStorage.getGeneratedUploadUrlCount());
    }

    @Test
    public void testUploadContentForNewFileStoresEachCallAsANewFile() {
        FileUploadRequest request = newRequest("report.pdf", "application/pdf");
        request.setTaskId("task-1");

        FileHandle first =
                service.uploadContent(request, new ByteArrayInputStream(new byte[] {1, 2}));
        FileHandle again =
                service.uploadContent(request, new ByteArrayInputStream(new byte[] {3, 4}));

        assertNotEquals(first.getFileHandleId(), again.getFileHandleId());
        assertEquals(2, fileMetadataDAO.getFilesByWorkflowId(WORKFLOW_ID).size());
    }

    @Test
    public void testUploadContentForNewFileMarksTheRecordFailedWhenTheWriteFails() {
        fileStorage.setStorageType(StorageType.S3);
        properties.setMaxContentSize(1);
        FileUploadRequest request = newRequest("clip.mp4", "video/mp4");

        assertThrows(
                FileStorageException.class,
                () -> service.uploadContent(request, new ByteArrayInputStream(new byte[] {1, 2})));

        List<FileModel> records = fileMetadataDAO.getFilesByWorkflowId(WORKFLOW_ID);
        assertEquals(1, records.size());
        assertEquals(FileUploadStatus.FAILED, records.get(0).getUploadStatus());
        assertNull(fileStorage.getStorageFileInfo(records.get(0).getStoragePath()));
    }

    @Test
    public void testUploadContentForNewFileKeepsTheWriteFailureWhenTheStatusUpdateAlsoFails() {
        fileStorage.setStorageType(StorageType.S3);
        properties.setMaxContentSize(1);
        IllegalStateException statusFailure = new IllegalStateException("metadata store down");
        FileStorageServiceImpl failingStatus =
                new FileStorageServiceImpl(
                        fileStorage,
                        new StubFileMetadataDAO() {
                            @Override
                            public void updateUploadStatus(String fileId, FileUploadStatus status) {
                                throw statusFailure;
                            }
                        },
                        properties,
                        new StubWorkflowFamilyResolver());

        FileStorageException error =
                assertThrows(
                        FileStorageException.class,
                        () ->
                                failingStatus.uploadContent(
                                        newRequest("clip.mp4", "video/mp4"),
                                        new ByteArrayInputStream(new byte[] {1, 2})));

        assertArrayEquals(new Throwable[] {statusFailure}, error.getSuppressed());
    }

    @Test
    public void testUploadContentForNewFileKeepsTheFileUploadedWhenTheReadBackFails() {
        IllegalStateException readFailure = new IllegalStateException("metadata store down");
        AtomicBoolean confirmed = new AtomicBoolean();
        StubFileMetadataDAO dao =
                new StubFileMetadataDAO() {
                    @Override
                    public void updateUploadComplete(
                            String fileId,
                            FileUploadStatus status,
                            String contentHash,
                            long contentSize) {
                        super.updateUploadComplete(fileId, status, contentHash, contentSize);
                        confirmed.set(true);
                    }

                    @Override
                    public FileModel getFileMetadata(String fileId) {
                        if (confirmed.get()) {
                            throw readFailure;
                        }
                        return super.getFileMetadata(fileId);
                    }
                };
        FileStorageServiceImpl failingRead =
                new FileStorageServiceImpl(
                        fileStorage, dao, properties, new StubWorkflowFamilyResolver());

        IllegalStateException error =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                failingRead.uploadContent(
                                        newRequest("chart.png", "image/png"),
                                        new ByteArrayInputStream(new byte[] {1, 2})));

        assertSame(readFailure, error);
        List<FileModel> records = dao.getFilesByWorkflowId(WORKFLOW_ID);
        assertEquals(1, records.size());
        assertEquals(FileUploadStatus.UPLOADED, records.get(0).getUploadStatus());
    }

    @Test(expected = AccessForbiddenException.class)
    public void testUploadContentRequiresExactOwner() {
        String fileId = createTestFileId();

        service.uploadContent(
                "unrelated-workflow", fileId, new ByteArrayInputStream(new byte[] {1}));
    }

    @Test
    public void testDownloadContentReturnsRecordedMetadataAndContent() throws Exception {
        String fileId = createTestFileId();
        byte[] content = {1, 2, 3};
        service.uploadContent(WORKFLOW_ID, fileId, new ByteArrayInputStream(content));
        service.confirmUpload(WORKFLOW_ID, fileId);

        try (FileContent download = service.downloadContent(WORKFLOW_ID, fileId)) {
            assertEquals("application/pdf", download.getContentType());
            assertEquals(content.length, download.getContentLength());
            assertArrayEquals(content, download.getInputStream().readAllBytes());
        }
    }

    @Test(expected = AccessForbiddenException.class)
    public void testDownloadContentRejectsUnrelatedWorkflow() {
        String fileId = createTestFileId();
        simulateFileOnStorage(fileId);
        service.confirmUpload(WORKFLOW_ID, fileId);

        service.downloadContent("unrelated-workflow", fileId);
    }

    @Test
    public void testDownloadContentAllowsWorkflowFamilyMember() throws Exception {
        // getDownloadUrl is family-accessible, and for the Conductor backend the URL it
        // returns *is* the content endpoint. A narrower rule here would hand a child
        // workflow a download URL and then reject it, breaking parent/child file exchange.
        String parentId = "wf-parent";
        String childId = "wf-child";
        byte[] content = {7, 8, 9};
        FileStorageServiceImpl svc =
                new FileStorageServiceImpl(
                        fileStorage,
                        fileMetadataDAO,
                        properties,
                        workflowId -> Set.of(parentId, childId));
        FileUploadResponse created =
                svc.createFile(newRequestWithWorkflow("parent-file.bin", parentId));
        String fileId = FileIdToFileHandleIdConverter.toFileId(created.getFileHandleId());
        fileStorage.putFile(fileMetadataDAO.getFileMetadata(fileId).getStoragePath(), content);
        svc.confirmUpload(parentId, fileId);

        try (FileContent download = svc.downloadContent(childId, fileId)) {
            assertArrayEquals(content, download.getInputStream().readAllBytes());
        }
    }

    @Test(expected = IllegalArgumentException.class)
    public void testDownloadContentRejectsFileNotUploaded() {
        String fileId = createTestFileId();

        service.downloadContent(WORKFLOW_ID, fileId);
    }

    @Test(expected = IllegalArgumentException.class)
    public void testGetDownloadUrlNotUploaded() {
        String fileId = createTestFileId();
        service.getDownloadUrl(WORKFLOW_ID, fileId);
    }

    // ── Upload enforcement ────────────────────────────────────────────────────

    @Test(expected = IllegalArgumentException.class)
    public void testCreateFileRequiresWorkflowId() {
        FileUploadRequest request = new FileUploadRequest();
        request.setFileName("f.pdf");
        request.setContentType("application/pdf");
        // workflowId intentionally omitted
        service.createFile(request);
    }

    // ── Download enforcement ──────────────────────────────────────────────────

    @Test(expected = AccessForbiddenException.class)
    public void testDownloadForbiddenWhenFileHasNoWorkflowId() {
        String fileId = UUID.randomUUID().toString();
        FileModel model = uploadedModelWithNoWorkflowId(fileId);
        fileMetadataDAO.createFileMetadata(model);
        fileStorage.putFile(model.getStoragePath(), new byte[] {1});

        service.getDownloadUrl(WORKFLOW_ID, fileId);
    }

    @Test(expected = AccessForbiddenException.class)
    public void testDownloadForbiddenWhenCallerNotInFamily() {
        String fileId = createTestFileId();
        simulateFileOnStorage(fileId);
        service.confirmUpload(WORKFLOW_ID, fileId);

        service.getDownloadUrl("unrelated-workflow", fileId);
    }

    @Test
    public void testDownloadAllowedForFamilyMember() {
        // StubWorkflowFamilyResolver includes WORKFLOW_ID in the family
        String fileId = createTestFileId();
        simulateFileOnStorage(fileId);
        service.confirmUpload(WORKFLOW_ID, fileId);

        FileDownloadUrlResponse response = service.getDownloadUrl(WORKFLOW_ID, fileId);
        assertNotNull(response.getDownloadUrl());
    }

    @Test
    public void testDownloadAllowedForChildWorkflowAccessingParentFile() {
        // File owned by the parent; child workflow requests it.
        // Resolver says child's family = {child, parent} → access granted.
        String parentId = "wf-parent";
        String childId = "wf-child";
        FileStorageServiceImpl svc =
                new FileStorageServiceImpl(
                        fileStorage,
                        fileMetadataDAO,
                        properties,
                        wfId -> wfId.equals(childId) ? Set.of(childId, parentId) : Set.of(wfId));

        FileUploadResponse created =
                svc.createFile(newRequestWithWorkflow("parent-file.bin", parentId));
        String fileId = FileIdToFileHandleIdConverter.toFileId(created.getFileHandleId());
        simulateFileOnStorage(fileId);
        svc.confirmUpload(parentId, fileId);

        FileDownloadUrlResponse response = svc.getDownloadUrl(childId, fileId);
        assertNotNull(response.getDownloadUrl());
    }

    @Test
    public void testDownloadAllowedForParentWorkflowAccessingChildFile() {
        // File owned by the child; parent workflow requests it.
        // Resolver says parent's family = {parent, child} → access granted.
        String parentId = "wf-parent";
        String childId = "wf-child";
        FileStorageServiceImpl svc =
                new FileStorageServiceImpl(
                        fileStorage,
                        fileMetadataDAO,
                        properties,
                        wfId -> wfId.equals(parentId) ? Set.of(parentId, childId) : Set.of(wfId));

        FileUploadResponse created =
                svc.createFile(newRequestWithWorkflow("child-file.bin", childId));
        String fileId = FileIdToFileHandleIdConverter.toFileId(created.getFileHandleId());
        simulateFileOnStorage(fileId);
        svc.confirmUpload(childId, fileId);

        FileDownloadUrlResponse response = svc.getDownloadUrl(parentId, fileId);
        assertNotNull(response.getDownloadUrl());
    }

    @Test
    public void testGetFileMetadata() {
        String fileId = createTestFileId();
        simulateFileOnStorage(fileId);
        service.confirmUpload(WORKFLOW_ID, fileId);

        FileHandle handle = service.getFileMetadata(WORKFLOW_ID, fileId);

        assertEquals(
                FileIdToFileHandleIdConverter.toFileHandleId(fileId), handle.getFileHandleId());
        assertEquals("report.pdf", handle.getFileName());
        assertEquals(StorageType.CONDUCTOR, handle.getStorageType());
        assertEquals(3L, handle.getFileSize());
    }

    @Test(expected = NotFoundException.class)
    public void testGetFileMetadataNotFound() {
        service.getFileMetadata(WORKFLOW_ID, "nonexistent");
    }

    @Test
    public void testInitiateMultipartUpload() {
        String fileId = createTestFileId();
        MultipartInitResponse response = service.initiateMultipartUpload(WORKFLOW_ID, fileId);

        assertEquals(
                FileIdToFileHandleIdConverter.toFileHandleId(fileId), response.getFileHandleId());
        assertNotNull(response.getUploadId());
    }

    @Test
    public void testGetPartUploadUrl() {
        String fileId = createTestFileId();
        FileUploadUrlResponse response =
                service.getPartUploadUrl(WORKFLOW_ID, fileId, "upload-123", 1);

        assertEquals(
                FileIdToFileHandleIdConverter.toFileHandleId(fileId), response.getFileHandleId());
        assertNotNull(response.getUploadUrl());
        assertTrue(response.getExpiresAt() > 0);
    }

    @Test
    public void testCompleteMultipartUpload() {
        String fileId = createTestFileId();
        FileUploadCompleteResponse response =
                service.completeMultipartUpload(
                        WORKFLOW_ID, fileId, "upload-123", List.of("etag1", "etag2"));

        assertEquals(
                FileIdToFileHandleIdConverter.toFileHandleId(fileId), response.getFileHandleId());
        assertEquals(FileUploadStatus.UPLOADED, response.getUploadStatus());
    }

    @Test(expected = AccessForbiddenException.class)
    public void testUploadUrlRequiresExactOwner() {
        String fileId = createTestFileId();
        service.getUploadUrl("unrelated-workflow", fileId);
    }

    @Test(expected = AccessForbiddenException.class)
    public void testUploadMutationRejectsWorkflowFamilyMember() {
        String parentId = "wf-parent";
        String childId = "wf-child";
        FileStorageServiceImpl svc =
                new FileStorageServiceImpl(
                        fileStorage,
                        fileMetadataDAO,
                        properties,
                        wfId -> Set.of(parentId, childId));
        FileUploadResponse created =
                svc.createFile(newRequestWithWorkflow("parent-file.bin", parentId));
        String fileId = FileIdToFileHandleIdConverter.toFileId(created.getFileHandleId());

        svc.initiateMultipartUpload(childId, fileId);
    }

    @Test(expected = AccessForbiddenException.class)
    public void testMetadataRejectsUnrelatedWorkflow() {
        String fileId = createTestFileId();
        service.getFileMetadata("unrelated-workflow", fileId);
    }

    @Test
    public void testMetadataAllowsWorkflowFamilyMember() {
        String parentId = "wf-parent";
        String childId = "wf-child";
        FileStorageServiceImpl svc =
                new FileStorageServiceImpl(
                        fileStorage,
                        fileMetadataDAO,
                        properties,
                        wfId -> Set.of(parentId, childId));
        FileUploadResponse created =
                svc.createFile(newRequestWithWorkflow("parent-file.bin", parentId));
        String fileId = FileIdToFileHandleIdConverter.toFileId(created.getFileHandleId());

        assertNotNull(svc.getFileMetadata(childId, fileId));
    }

    @Test
    public void testAbortMultipartUpload() {
        String fileId = createTestFileId();
        String storagePath = fileMetadataDAO.getFileMetadata(fileId).getStoragePath();

        service.abortMultipartUpload(WORKFLOW_ID, fileId, "upload-123");

        assertTrue(fileStorage.wasMultipartUploadAborted(storagePath, "upload-123"));
    }

    @Test
    public void testSearchFilesReturnsOnlyTheWorkflowsOwnUploadedFiles() {
        String parentId = "wf-parent";
        String childId = "wf-child";
        // Downloads use the family; search does not.
        service =
                new FileStorageServiceImpl(
                        fileStorage,
                        fileMetadataDAO,
                        properties,
                        wfId -> Set.of(parentId, childId));

        // Created later first, so the order must come from the sort.
        String later = uploadFile("notes.md", childId);
        String earlier = uploadFile("plan.md", childId);
        fileMetadataDAO.getFileMetadata(later).setCreatedAt(Instant.ofEpochMilli(2_000));
        fileMetadataDAO.getFileMetadata(earlier).setCreatedAt(Instant.ofEpochMilli(1_000));
        service.createFile(newRequestWithWorkflow("pending.md", childId));
        uploadFile("parent.md", parentId);

        SearchResult<FileHandle> page = service.searchFiles(childId, 0, 100);

        assertEquals(2, page.getTotalHits());
        assertEquals(
                List.of(
                        FileIdToFileHandleIdConverter.toFileHandleId(earlier),
                        FileIdToFileHandleIdConverter.toFileHandleId(later)),
                page.getResults().stream().map(FileHandle::getFileHandleId).toList());
    }

    @Test
    public void testSearchFilesReturnsTheRequestedPageAndTheTotal() {
        String first = uploadFile("a.md", WORKFLOW_ID);
        String second = uploadFile("b.md", WORKFLOW_ID);
        String third = uploadFile("c.md", WORKFLOW_ID);
        fileMetadataDAO.getFileMetadata(first).setCreatedAt(Instant.ofEpochMilli(1_000));
        fileMetadataDAO.getFileMetadata(second).setCreatedAt(Instant.ofEpochMilli(2_000));
        fileMetadataDAO.getFileMetadata(third).setCreatedAt(Instant.ofEpochMilli(3_000));

        SearchResult<FileHandle> page = service.searchFiles(WORKFLOW_ID, 1, 1);
        SearchResult<FileHandle> pastTheEnd = service.searchFiles(WORKFLOW_ID, 3, 1);

        assertEquals(3, page.getTotalHits());
        assertEquals(
                List.of(FileIdToFileHandleIdConverter.toFileHandleId(second)),
                page.getResults().stream().map(FileHandle::getFileHandleId).toList());
        assertEquals(3, pastTheEnd.getTotalHits());
        assertTrue(pastTheEnd.getResults().isEmpty());
        // start + size past Integer.MAX_VALUE must not overflow into a bad range.
        assertEquals(2, service.searchFiles(WORKFLOW_ID, 1, Integer.MAX_VALUE).getResults().size());
    }

    @Test
    public void testSearchFilesIsEmptyWhenTheWorkflowHasNoFiles() {
        SearchResult<FileHandle> page = service.searchFiles(WORKFLOW_ID, 0, 100);
        assertEquals(0, page.getTotalHits());
        assertTrue(page.getResults().isEmpty());
    }

    @Test(expected = IllegalArgumentException.class)
    public void testSearchFilesRequiresWorkflowId() {
        service.searchFiles(" ", 0, 100);
    }

    private String uploadFile(String name, String workflowId) {
        FileUploadResponse created = service.createFile(newRequestWithWorkflow(name, workflowId));
        String fileId = FileIdToFileHandleIdConverter.toFileId(created.getFileHandleId());
        simulateFileOnStorage(fileId);
        service.confirmUpload(workflowId, fileId);
        return fileId;
    }

    private String createTestFileId() {
        FileUploadResponse created =
                service.createFile(newRequest("report.pdf", "application/pdf"));
        return FileIdToFileHandleIdConverter.toFileId(created.getFileHandleId());
    }

    private FileUploadRequest newRequest(String name, String contentType) {
        FileUploadRequest request = new FileUploadRequest();
        request.setFileName(name);
        request.setContentType(contentType);
        request.setWorkflowId(WORKFLOW_ID);
        return request;
    }

    private FileUploadRequest newRequestWithWorkflow(String name, String workflowId) {
        FileUploadRequest request = new FileUploadRequest();
        request.setFileName(name);
        request.setContentType("application/octet-stream");
        request.setWorkflowId(workflowId);
        return request;
    }

    private void simulateFileOnStorage(String fileId) {
        String storagePath = fileMetadataDAO.getFileMetadata(fileId).getStoragePath();
        fileStorage.putFile(storagePath, new byte[] {1, 2, 3});
    }

    private FileModel uploadedModelWithNoWorkflowId(String fileId) {
        FileModel model = new FileModel();
        model.setFileId(fileId);
        model.setFileName("test.bin");
        model.setContentType("application/octet-stream");
        model.setStorageType(StorageType.CONDUCTOR);
        model.setStoragePath("files/" + fileId + "/test.bin");
        model.setUploadStatus(FileUploadStatus.UPLOADED);
        model.setWorkflowId(null);
        model.setCreatedAt(Instant.now());
        model.setUpdatedAt(Instant.now());
        return model;
    }
}
