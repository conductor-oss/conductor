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
import java.util.List;

import org.conductoross.conductor.model.file.*;
import org.springframework.validation.annotation.Validated;

import com.netflix.conductor.common.run.SearchResult;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * Server-side service layer for file storage. Coordinates {@link FileStorage} (backend transfer)
 * with {@code FileMetadataDAO} (persistence). Consumed by the REST controller.
 *
 * <p>All methods take the bare {@code fileId} (no prefix); responses carry the prefixed {@code
 * fileHandleId}.
 */
@Validated
public interface FileStorageService {

    /** The largest page that {@link #searchFiles} returns. */
    int MAX_SEARCH_SIZE = 5_000;

    /** The page size {@code GET /api/files/{workflowId}/search} uses when the caller sends none. */
    String DEFAULT_SEARCH_SIZE = "100";

    /**
     * Validates size, generates a new {@code fileId}, persists a {@code FileModel} with status
     * {@code UPLOADING}, and returns the response carrying a fresh presigned upload URL.
     *
     * <p>{@code workflowId} in the request is required. Throws {@link IllegalArgumentException} if
     * blank.
     */
    FileUploadResponse createFile(@NotNull @Valid FileUploadRequest request);

    /**
     * Searches the uploaded files owned by {@code workflowId}, oldest first. Files still uploading
     * are omitted. Files of other workflows, such as sub-workflows, are not included: search each
     * workflow to combine them.
     *
     * @param start Start index of pagination
     * @param size Number of entries
     * @return one page of files; {@code totalHits} counts every uploaded file of the workflow
     */
    SearchResult<FileHandle> searchFiles(
            @NotBlank String workflowId,
            @Min(value = 0, message = "start cannot be negative") int start,
            @Min(value = 0, message = "size cannot be negative")
                    @Max(
                            value = MAX_SEARCH_SIZE,
                            message =
                                    "Cannot return more than {value} files. Please use pagination.")
                    int size);

    /** Issues a fresh presigned upload URL when the exact owning workflow requests it. */
    FileUploadUrlResponse getUploadUrl(@NotBlank String workflowId, @NotBlank String fileId);

    /**
     * Verifies the object is present on the backend, reads and persists {@code contentHash} and
     * actual size, transitions the record to {@code UPLOADED}.
     */
    FileUploadCompleteResponse confirmUpload(@NotBlank String workflowId, @NotBlank String fileId);

    /**
     * Issues a presigned download URL. Requires status {@code UPLOADED}.
     *
     * <p>Access control:
     *
     * <ul>
     *   <li>The file must have a {@code workflowId} (files without one are forbidden).
     *   <li>The caller's {@code workflowId} must belong to the same workflow family as the file's
     *       owner (self, ancestors, or descendants — no depth limit).
     * </ul>
     *
     * @throws com.netflix.conductor.core.exception.AccessForbiddenException if the caller is not in
     *     the file's workflow family
     */
    FileDownloadUrlResponse getDownloadUrl(@NotBlank String workflowId, @NotBlank String fileId);

    /**
     * Streams content into a file that {@link #createFile} created and {@code workflowId} owns. The
     * file stays {@code UPLOADING} until the caller calls {@link #confirmUpload}.
     */
    void uploadContent(
            @NotBlank String workflowId, @NotBlank String fileId, @NotNull InputStream content);

    /**
     * Uploads content the server itself produced, such as a file an AI task generated, as a new
     * file: creates the file record, streams the content to storage and marks it {@code UPLOADED},
     * without issuing transfer URLs. Returns the uploaded file.
     *
     * <p>Each call creates a new file, even when a task uploaded one under the same name before:
     * generated content can differ between runs, so an earlier file may not match the rest of the
     * task output.
     */
    FileHandle uploadContent(
            @NotNull @Valid FileUploadRequest request, @NotNull InputStream content);

    /**
     * Opens completed file content for a member of the owning workflow's family, matching {@link
     * #getDownloadUrl} — for the Conductor backend that URL <em>is</em> this endpoint, so a
     * narrower rule here would hand a caller a URL it is then forbidden to fetch. The caller must
     * close the returned descriptor when streaming is complete.
     */
    FileContent downloadContent(@NotBlank String workflowId, @NotBlank String fileId);

    /**
     * Returns file metadata to a member of the owning workflow's family. The server-internal {@code
     * storagePath} is not exposed.
     */
    FileHandle getFileMetadata(@NotBlank String workflowId, @NotBlank String fileId);

    /**
     * Starts a backend-native multipart upload. Returns the backend upload ID, recommended part
     * size, and — for GCS/Azure — a resumable session URL. For S3 the response URL is {@code null}
     * and per-part URLs are obtained via {@link #getPartUploadUrl}.
     */
    MultipartInitResponse initiateMultipartUpload(
            @NotBlank String workflowId, @NotBlank String fileId);

    /**
     * Issues a presigned URL for a single S3 multipart part. Not used for GCS/Azure.
     *
     * @param partNumber 1-based part number
     */
    FileUploadUrlResponse getPartUploadUrl(
            @NotBlank String workflowId,
            @NotBlank String fileId,
            @NotBlank String uploadId,
            int partNumber);

    /**
     * Finalizes a multipart upload and transitions the record to {@code UPLOADED}, persisting the
     * backend-reported {@code contentHash} and actual size.
     *
     * @param partETags ordered ETags (or backend equivalents) from each part upload
     */
    FileUploadCompleteResponse completeMultipartUpload(
            @NotBlank String workflowId,
            @NotBlank String fileId,
            @NotBlank String uploadId,
            @NotNull List<String> partETags);

    /** Best-effort cancellation of a multipart session by the exact owning workflow. */
    void abortMultipartUpload(
            @NotBlank String workflowId, @NotBlank String fileId, @NotBlank String uploadId);
}
