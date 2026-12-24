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
package org.conductoross.conductor.ai.document;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.MimeExtensionResolver;
import org.conductoross.conductor.core.exception.FileStorageException;
import org.conductoross.conductor.core.storage.FileContent;
import org.conductoross.conductor.core.storage.FileStorageProperties;
import org.conductoross.conductor.core.storage.FileStorageService;
import org.conductoross.conductor.model.file.FileIdToFileHandleIdConverter;
import org.conductoross.conductor.model.file.FileUploadRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.sdk.workflow.executor.task.NonRetryableException;
import com.netflix.conductor.sdk.workflow.executor.task.TaskContext;

/**
 * Reads and writes {@code conductor://file/} locations through file storage, on behalf of the
 * running task's workflow.
 *
 * <p>A download location is a file handle. An upload location is a target whose last path segment
 * is the file name; the upload creates a new file owned by the running task and returns its handle.
 */
@Component
public class FileStorageDocumentLoader implements DocumentLoader {

    /** The largest array the JVM can allocate; {@code max-content-size} is a long. */
    private static final int MAX_ARRAY_SIZE = Integer.MAX_VALUE - 8;

    private static final String MAX_CONTENT_SIZE_PROPERTY =
            "conductor.file-storage.max-content-size";

    private final ObjectProvider<FileStorageService> fileStorageService;
    private final ObjectProvider<FileStorageProperties> properties;

    public FileStorageDocumentLoader(
            ObjectProvider<FileStorageService> fileStorageService,
            ObjectProvider<FileStorageProperties> properties) {
        this.fileStorageService = fileStorageService;
        this.properties = properties;
    }

    @Override
    public boolean supports(String location) {
        return FileIdToFileHandleIdConverter.isFileHandleId(location)
                && fileStorageService.getIfAvailable() != null;
    }

    @Override
    public byte[] download(String location) {
        return downloadWithContentType(location).data();
    }

    /**
     * The bytes and the content type recorded when the file was stored, from one storage read.
     *
     * <p>The {@link DocumentLoader} contract returns the whole file in memory, so the read stops at
     * {@code conductor.file-storage.max-content-size}, or at the largest array when that is bigger:
     * files uploaded with a signed URL have no size cap of their own. The same limit applies to
     * every backend, also to the {@code conductor} backend, which caps writes with its own {@code
     * conductor.max-size}.
     */
    @Override
    public DownloadedDocument downloadWithContentType(String location) {
        String fileId = FileIdToFileHandleIdConverter.toFileId(location);
        int maxSize =
                (int) Math.min(properties.getObject().getMaxContentSize(), MAX_ARRAY_SIZE - 1);
        try (FileContent content =
                fileStorageService
                        .getObject()
                        .downloadContent(runningTask().getWorkflowInstanceId(), fileId)) {
            if (content.getContentLength() > maxSize) {
                throw tooLarge(location, maxSize);
            }
            byte[] data = content.getInputStream().readNBytes(maxSize + 1);
            if (data.length > maxSize) {
                throw tooLarge(location, maxSize);
            }
            return new DownloadedDocument(data, content.getContentType());
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read " + location, e);
        }
    }

    private static FileStorageException tooLarge(String location, int maxSize) {
        return new FileStorageException(
                "%s is larger than the maximum of %d bytes that AI tasks read (%s)"
                        .formatted(location, maxSize, MAX_CONTENT_SIZE_PROPERTY));
    }

    @Override
    public String upload(
            Map<String, String> headers, String contentType, byte[] data, String fileURI) {
        return upload(headers, contentType, new ByteArrayInputStream(data), fileURI);
    }

    @Override
    public String upload(
            Map<String, String> headers, String contentType, InputStream data, String fileURI) {
        String fileName = fileName(fileURI);
        Task task = runningTask();
        FileUploadRequest request = new FileUploadRequest();
        request.setWorkflowId(task.getWorkflowInstanceId());
        request.setTaskId(task.getTaskId());
        request.setFileName(fileName);
        request.setContentType(concreteContentType(contentType, fileName));
        return fileStorageService.getObject().uploadContent(request, data).getFileHandleId();
    }

    /** A handle names one file, never a directory, so it lists only itself. */
    @Override
    public List<String> listFiles(String location) {
        return List.of(location);
    }

    /**
     * A content type that HTTP can send back. Some providers report a wildcard such as {@code
     * audio/*}; the file extension then gives the concrete type.
     */
    static String concreteContentType(String contentType, String fileName) {
        if (contentType != null && !contentType.isBlank() && !contentType.contains("*")) {
            return contentType;
        }
        int dot = fileName.lastIndexOf('.');
        return dot < 0
                ? MimeExtensionResolver.OCTET_STREAM
                : MimeExtensionResolver.getMimeType(fileName.substring(dot));
    }

    private static String fileName(String fileURI) {
        String name = fileURI == null ? "" : fileURI.substring(fileURI.lastIndexOf('/') + 1);
        if (name.isBlank()) {
            throw new NonRetryableException(
                    "An upload location must end with a file name: " + fileURI);
        }
        return name;
    }

    private static Task runningTask() {
        TaskContext context = TaskContext.get();
        if (context == null) {
            throw new IllegalStateException(
                    FileIdToFileHandleIdConverter.PREFIX + " locations need a running task");
        }
        return context.getTask();
    }
}
