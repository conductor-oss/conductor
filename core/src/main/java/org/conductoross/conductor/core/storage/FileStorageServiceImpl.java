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

import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.conductoross.conductor.core.storage.converter.FileModelConverter;
import org.conductoross.conductor.dao.FileMetadataDAO;
import org.conductoross.conductor.model.FileModel;
import org.conductoross.conductor.model.file.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;

import com.netflix.conductor.common.run.SearchResult;
import com.netflix.conductor.core.exception.AccessForbiddenException;
import com.netflix.conductor.core.exception.ConflictException;
import com.netflix.conductor.core.exception.NonTransientException;
import com.netflix.conductor.core.exception.NotFoundException;

import com.google.common.base.Preconditions;

/**
 * Default {@link FileStorageService} implementation. Activated when {@code
 * conductor.file-storage.enabled=true}.
 */
@Service
@ConditionalOnProperty(name = "conductor.file-storage.enabled", havingValue = "true")
@EnableConfigurationProperties(FileStorageProperties.class)
public class FileStorageServiceImpl implements FileStorageService {

    private static final Logger log = LoggerFactory.getLogger(FileStorageServiceImpl.class);

    private static final String STORAGE_PATH = "conductor/%s/%s";

    private final FileStorage fileStorage;
    private final FileMetadataDAO fileMetadataDAO;
    private final FileStorageProperties properties;
    private final WorkflowFamilyResolver workflowFamilyResolver;

    public FileStorageServiceImpl(
            FileStorage fileStorage,
            FileMetadataDAO fileMetadataDAO,
            FileStorageProperties properties,
            WorkflowFamilyResolver workflowFamilyResolver) {
        this.fileStorage = fileStorage;
        this.fileMetadataDAO = fileMetadataDAO;
        this.properties = properties;
        this.workflowFamilyResolver = workflowFamilyResolver;
    }

    @Override
    public FileUploadResponse createFile(FileUploadRequest request) {
        FileModel model = createFileRecord(request);
        String storagePath = model.getStoragePath();

        String uploadUrl =
                fileStorage.generateUploadUrl(storagePath, properties.getSignedUrlExpiration());
        long expiresAt = Instant.now().plus(properties.getSignedUrlExpiration()).toEpochMilli();

        return FileModelConverter.toFileUploadResponse(model, uploadUrl, expiresAt);
    }

    @Override
    public String storeContent(FileUploadRequest request, InputStream content) {
        FileModel stored = uploadedByTask(request);
        if (stored != null) {
            log.info(
                    "Task {} of workflow {} already stored {} as file {}; returning that file",
                    request.getTaskId(),
                    request.getWorkflowId(),
                    request.getFileName(),
                    stored.getFileId());
            return FileIdToFileHandleIdConverter.toFileHandleId(stored.getFileId());
        }
        FileModel model = createFileRecord(request);
        try {
            writeContent(request.getWorkflowId(), model.getFileId(), content);
            return confirmUpload(request.getWorkflowId(), model.getFileId()).getFileHandleId();
        } catch (RuntimeException e) {
            markFailed(request.getWorkflowId(), model.getFileId(), e);
            throw e;
        }
    }

    /**
     * The file this task already stored under the same name. A task that runs again, for example
     * after a server restart, then returns the first file instead of storing a second one.
     *
     * <p>The lookup and the write are not atomic: two runs of the same task at the same time can
     * both miss and each store a file. The result is one extra file, which is accepted; preventing
     * it needs a unique key in every file metadata DAO.
     */
    private FileModel uploadedByTask(FileUploadRequest request) {
        if (request.getTaskId() == null) {
            return null;
        }
        return fileMetadataDAO.getFilesByTaskId(request.getTaskId()).stream()
                .filter(file -> file.getUploadStatus() == FileUploadStatus.UPLOADED)
                .filter(file -> request.getWorkflowId().equals(file.getWorkflowId()))
                .filter(file -> request.getFileName().equals(file.getFileName()))
                .findFirst()
                .orElse(null);
    }

    /**
     * The server owns the whole write, so it marks the record itself; no client retries it. A
     * failed status update is attached to the write failure so the real cause is kept.
     */
    private void markFailed(String workflowId, String fileId, RuntimeException failure) {
        log.warn(
                "Server-side write failed for workflowId={} fileId={}",
                workflowId,
                fileId,
                failure);
        try {
            fileMetadataDAO.updateUploadStatus(fileId, FileUploadStatus.FAILED);
        } catch (RuntimeException statusFailure) {
            failure.addSuppressed(statusFailure);
        }
    }

    private FileModel createFileRecord(FileUploadRequest request) {
        Preconditions.checkArgument(
                request.getWorkflowId() != null && !request.getWorkflowId().isBlank(),
                "workflowId is required");

        String fileId = UUID.randomUUID().toString();
        String storagePath = STORAGE_PATH.formatted(request.getWorkflowId(), fileId);

        FileModel model =
                FileModelConverter.toFileModel(
                        request, fileId, storagePath, fileStorage.getStorageType());
        fileMetadataDAO.createFileMetadata(model);
        return model;
    }

    @Override
    public SearchResult<FileHandle> searchFiles(String workflowId, int start, int size) {
        Preconditions.checkArgument(
                workflowId != null && !workflowId.isBlank(), "workflowId is required");
        SearchResult<FileModel> page = fileMetadataDAO.searchUploadedFiles(workflowId, start, size);
        return new SearchResult<>(
                page.getTotalHits(),
                page.getResults().stream().map(FileModelConverter::toFileHandle).toList());
    }

    @Override
    public FileUploadUrlResponse getUploadUrl(String workflowId, String fileId) {
        FileModel model = getOwnedFile(workflowId, fileId);
        String uploadUrl =
                fileStorage.generateUploadUrl(
                        model.getStoragePath(), properties.getSignedUrlExpiration());
        long expiresAt = Instant.now().plus(properties.getSignedUrlExpiration()).toEpochMilli();

        FileUploadUrlResponse response = new FileUploadUrlResponse();
        response.setFileHandleId(FileIdToFileHandleIdConverter.toFileHandleId(fileId));
        response.setUploadUrl(uploadUrl);
        response.setExpiresAt(expiresAt);
        return response;
    }

    @Override
    public FileUploadCompleteResponse confirmUpload(String workflowId, String fileId) {
        FileModel model = getOwnedFile(workflowId, fileId);
        if (model.getUploadStatus() == FileUploadStatus.UPLOADED) {
            throw new ConflictException("File already uploaded: " + fileId);
        }

        StorageFileInfo info = fileStorage.getStorageFileInfo(model.getStoragePath());
        if (info == null || !info.isExists()) {
            throw new NonTransientException("File not found on storage backend: " + fileId);
        }

        fileMetadataDAO.updateUploadComplete(
                fileId, FileUploadStatus.UPLOADED, info.getContentHash(), info.getContentSize());

        FileUploadCompleteResponse response = new FileUploadCompleteResponse();
        response.setFileHandleId(FileIdToFileHandleIdConverter.toFileHandleId(fileId));
        response.setUploadStatus(FileUploadStatus.UPLOADED);
        response.setContentHash(info.getContentHash());
        return response;
    }

    @Override
    public FileDownloadUrlResponse getDownloadUrl(String workflowId, String fileId) {
        FileModel model = getFamilyAccessibleFile(workflowId, fileId);
        if (model.getUploadStatus() != FileUploadStatus.UPLOADED) {
            throw new IllegalArgumentException(
                    "File not yet uploaded: " + fileId + ", status=" + model.getUploadStatus());
        }
        String downloadUrl =
                fileStorage.generateDownloadUrl(
                        model.getStoragePath(), properties.getSignedUrlExpiration());
        long expiresAt = Instant.now().plus(properties.getSignedUrlExpiration()).toEpochMilli();

        FileDownloadUrlResponse response = new FileDownloadUrlResponse();
        response.setFileHandleId(FileIdToFileHandleIdConverter.toFileHandleId(fileId));
        response.setDownloadUrl(downloadUrl);
        response.setExpiresAt(expiresAt);
        return response;
    }

    @Override
    public void uploadContent(String workflowId, String fileId, InputStream content) {
        writeContent(workflowId, fileId, content);
    }

    private void writeContent(String workflowId, String fileId, InputStream content) {
        FileModel model = getOwnedFile(workflowId, fileId);
        if (model.getUploadStatus() != FileUploadStatus.UPLOADING) {
            throw new ConflictException("File is not accepting content uploads: " + fileId);
        }
        fileStorage.writeContent(model.getStoragePath(), limited(content));
    }

    /**
     * Applies {@code max-content-size} to backends without their own limit. The {@code conductor}
     * backend enforces {@code conductor.file-storage.conductor.max-size} itself.
     */
    private InputStream limited(InputStream content) {
        if (fileStorage.getStorageType() == StorageType.CONDUCTOR) {
            return content;
        }
        return new SizeLimitedInputStream(content, properties.getMaxContentSize());
    }

    @Override
    public FileContent downloadContent(String workflowId, String fileId) {
        // Family-accessible, like getDownloadUrl: for the Conductor backend that URL is this
        // endpoint, so requiring the exact owner here would 403 a URL we just handed out.
        FileModel model = getFamilyAccessibleFile(workflowId, fileId);
        if (model.getUploadStatus() != FileUploadStatus.UPLOADED) {
            throw new IllegalArgumentException("File has not been uploaded: " + fileId);
        }
        return new FileContent(
                fileStorage.readContent(model.getStoragePath()),
                model.getContentType(),
                model.getStorageContentSize());
    }

    @Override
    public FileHandle getFileMetadata(String workflowId, String fileId) {
        FileModel model = getFamilyAccessibleFile(workflowId, fileId);
        return FileModelConverter.toFileHandle(model);
    }

    @Override
    public MultipartInitResponse initiateMultipartUpload(String workflowId, String fileId) {
        FileModel model = getOwnedFile(workflowId, fileId);
        String uploadId = fileStorage.initiateMultipartUpload(model.getStoragePath());

        MultipartInitResponse response = new MultipartInitResponse();
        response.setFileHandleId(FileIdToFileHandleIdConverter.toFileHandleId(fileId));
        response.setUploadId(uploadId);
        return response;
    }

    @Override
    public FileUploadUrlResponse getPartUploadUrl(
            String workflowId, String fileId, String uploadId, int partNumber) {
        FileModel model = getOwnedFile(workflowId, fileId);
        String url =
                fileStorage.generatePartUploadUrl(
                        model.getStoragePath(),
                        uploadId,
                        partNumber,
                        properties.getSignedUrlExpiration());
        long expiresAt = Instant.now().plus(properties.getSignedUrlExpiration()).toEpochMilli();

        FileUploadUrlResponse response = new FileUploadUrlResponse();
        response.setFileHandleId(FileIdToFileHandleIdConverter.toFileHandleId(fileId));
        response.setUploadUrl(url);
        response.setExpiresAt(expiresAt);
        return response;
    }

    @Override
    public FileUploadCompleteResponse completeMultipartUpload(
            String workflowId, String fileId, String uploadId, List<String> partETags) {
        FileModel model = getOwnedFile(workflowId, fileId);
        fileStorage.completeMultipartUpload(model.getStoragePath(), uploadId, partETags);

        StorageFileInfo info = fileStorage.getStorageFileInfo(model.getStoragePath());
        if (info == null || !info.isExists()) {
            throw new NonTransientException(
                    "File not found on storage after multipart complete: " + fileId);
        }

        fileMetadataDAO.updateUploadComplete(
                fileId, FileUploadStatus.UPLOADED, info.getContentHash(), info.getContentSize());

        FileUploadCompleteResponse response = new FileUploadCompleteResponse();
        response.setFileHandleId(FileIdToFileHandleIdConverter.toFileHandleId(fileId));
        response.setUploadStatus(FileUploadStatus.UPLOADED);
        response.setContentHash(info.getContentHash());
        return response;
    }

    @Override
    public void abortMultipartUpload(String workflowId, String fileId, String uploadId) {
        FileModel model = getOwnedFile(workflowId, fileId);
        fileStorage.abortMultipartUpload(model.getStoragePath(), uploadId);
    }

    /** Upload state may only be mutated by the workflow that created the file record. */
    private @NonNull FileModel getOwnedFile(String workflowId, String fileId) {
        FileModel model = getFileModelOrThrow(fileId);
        if (workflowId == null
                || workflowId.isBlank()
                || !workflowId.equals(model.getWorkflowId())) {
            throw new AccessForbiddenException("Workflow does not own file: " + fileId);
        }
        return model;
    }

    /** Downloads and metadata are visible to the owning workflow's full workflow family. */
    private @NonNull FileModel getFamilyAccessibleFile(String workflowId, String fileId) {
        FileModel model = getFileModelOrThrow(fileId);
        if (model.getWorkflowId() == null || model.getWorkflowId().isBlank()) {
            throw new AccessForbiddenException("File has no workflowId: " + fileId);
        }

        Set<String> family = workflowFamilyResolver.getFamily(workflowId);
        if (!family.contains(model.getWorkflowId())) {
            throw new AccessForbiddenException("Workflow cannot access file: " + fileId);
        }
        return model;
    }

    private FileModel getFileModelOrThrow(String fileId) {
        FileModel model = fileMetadataDAO.getFileMetadata(fileId);
        if (model == null) {
            throw new NotFoundException("File not found: " + fileId);
        }
        return model;
    }
}
