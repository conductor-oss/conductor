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
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import org.conductoross.conductor.core.exception.FileStorageException;
import org.conductoross.conductor.core.storage.FileContent;
import org.conductoross.conductor.core.storage.FileStorage;
import org.conductoross.conductor.core.storage.FileStorageProperties;
import org.conductoross.conductor.core.storage.FileStorageService;
import org.conductoross.conductor.core.storage.FileStorageServiceImpl;
import org.conductoross.conductor.core.storage.WorkflowFamilyResolver;
import org.conductoross.conductor.dao.FileMetadataDAO;
import org.conductoross.conductor.model.FileModel;
import org.conductoross.conductor.model.file.FileIdToFileHandleIdConverter;
import org.conductoross.conductor.model.file.FileUploadRequest;
import org.conductoross.conductor.model.file.FileUploadStatus;
import org.conductoross.conductor.model.file.StorageType;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import com.netflix.conductor.ConductorTestApp;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * Base for file-storage integration tests. Starts a Redis testcontainer (matches the wiring of
 * {@code AbstractSpecification} in the Spock specs) and exposes the {@link FileStorageService} bean
 * for subclasses to exercise. Backend-specific configuration (storage type, presigned URL provider,
 * extra containers) is layered on by each subclass.
 */
@SpringBootTest(classes = ConductorTestApp.class)
@TestPropertySource(
        locations = "classpath:application-integrationtest.properties",
        properties = {
            "conductor.db.type=redis_standalone",
            "conductor.queue.type=redis_standalone",
            "conductor.app.sweeperThreadCount=1",
            "conductor.app.sweeper.sweepBatchSize=1",
            "conductor.app.sweeper.queuePopTimeout=750"
        })
public abstract class AbstractFileStorageIntegrationTest {

    protected static final String WORKFLOW_ID = "wf-test";

    @SuppressWarnings("resource")
    private static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:6.2-alpine"))
                    .withExposedPorts(6379);

    static {
        REDIS.start();
    }

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("conductor.db.type", () -> "redis_standalone");
        registry.add("conductor.redis.availability-zone", () -> "us-east-1c");
        registry.add("conductor.redis.data-center-region", () -> "us-east-1");
        registry.add("conductor.redis.workflow-namespace-prefix", () -> "integration-test");
        registry.add("conductor.redis.queue-namespace-prefix", () -> "integtest");
        registry.add(
                "conductor.redis.hosts",
                () -> "localhost:" + REDIS.getFirstMappedPort() + ":us-east-1c");
        registry.add(
                "conductor.redis-lock.serverAddress",
                () -> "redis://localhost:" + REDIS.getFirstMappedPort());
        registry.add("conductor.queue.type", () -> "redis_standalone");
    }

    @Autowired protected FileStorageService fileStorageService;

    @Autowired private FileStorageProperties fileStorageProperties;

    @Autowired protected FileMetadataDAO fileMetadataDAO;

    @Autowired protected FileStorage fileStorage;

    @Autowired protected WorkflowFamilyResolver workflowFamilyResolver;

    /** Content longer than one stream part, so part-based backends write more than one part. */
    @Test
    void contentStreamedThroughTheServerReadsBackUnchanged() throws Exception {
        byte[] payload = new byte[fileStorageProperties.getStreamPartSize() + 3];
        new Random(42).nextBytes(payload);
        String fileId =
                FileIdToFileHandleIdConverter.toFileId(
                        fileStorageService
                                .uploadContent(
                                        newRequest("stream.bin", "application/octet-stream"),
                                        new ByteArrayInputStream(payload))
                                .getFileHandleId());

        try (FileContent content = fileStorageService.downloadContent(WORKFLOW_ID, fileId)) {
            assertEquals("stream.bin", content.getFileName());
            assertEquals(payload.length, content.getContentLength());
            assertArrayEquals(payload, content.getInputStream().readAllBytes());
        }
    }

    /** Object stores sign the name into the URL; the conductor backend's endpoint sends it. */
    @Test
    void aSignedDownloadUrlNamesTheFile() throws Exception {
        assumeFalse(
                fileStorage.getStorageType() == StorageType.CONDUCTOR,
                "the conductor backend's content endpoint sets Content-Disposition itself");
        byte[] payload = "%PDF".getBytes(StandardCharsets.UTF_8);
        String fileId =
                FileIdToFileHandleIdConverter.toFileId(
                        fileStorageService
                                .uploadContent(
                                        newRequest("report.pdf", "application/pdf"),
                                        new ByteArrayInputStream(payload))
                                .getFileHandleId());
        String url = fileStorageService.getDownloadUrl(WORKFLOW_ID, fileId).getDownloadUrl();

        HttpResponse<byte[]> response =
                HttpClient.newHttpClient()
                        .send(
                                HttpRequest.newBuilder(URI.create(url)).build(),
                                HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(200, response.statusCode());
        assertEquals(
                "attachment; filename=\"report.pdf\"; filename*=UTF-8''report.pdf",
                response.headers().firstValue("Content-Disposition").orElse(null));
        assertArrayEquals(payload, response.body());
    }

    @Test
    void aServerWriteOverTheLimitLeavesAFailedRecordAndNoObject() {
        assumeFalse(
                fileStorage.getStorageType() == StorageType.CONDUCTOR,
                "the conductor backend enforces conductor.file-storage.conductor.max-size");
        int partSize = fileStorageProperties.getStreamPartSize();
        // A service of its own with a limit just over one part, so S3 and Azure fail in the middle
        // of a multipart write, and the shared properties bean is never changed.
        FileStorageProperties limited = new FileStorageProperties();
        limited.setStreamPartSize(partSize);
        limited.setMaxContentSize(partSize + 1L);
        FileStorageService limitedService =
                new FileStorageServiceImpl(
                        fileStorage, fileMetadataDAO, limited, workflowFamilyResolver);
        FileUploadRequest request = newRequest("too-big.bin", "application/octet-stream");
        request.setWorkflowId("wf-over-limit-" + UUID.randomUUID());

        assertThrows(
                FileStorageException.class,
                () ->
                        limitedService.uploadContent(
                                request, new ByteArrayInputStream(new byte[2 * partSize])));

        List<FileModel> records = fileMetadataDAO.getFilesByWorkflowId(request.getWorkflowId());
        assertEquals(1, records.size());
        assertEquals(FileUploadStatus.FAILED, records.get(0).getUploadStatus());
        assertNull(fileStorage.getStorageFileInfo(records.get(0).getStoragePath()));
    }

    protected static FileUploadRequest newRequest(String name, String contentType) {
        FileUploadRequest req = new FileUploadRequest();
        req.setFileName(name);
        req.setContentType(contentType);
        req.setWorkflowId(WORKFLOW_ID);
        return req;
    }
}
