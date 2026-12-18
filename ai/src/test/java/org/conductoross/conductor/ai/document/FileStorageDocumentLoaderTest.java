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

import java.util.Map;
import java.util.Set;

import org.conductoross.conductor.core.exception.FileStorageException;
import org.conductoross.conductor.core.storage.FileContent;
import org.conductoross.conductor.core.storage.FileStorageProperties;
import org.conductoross.conductor.core.storage.FileStorageService;
import org.conductoross.conductor.model.file.FileHandle;
import org.conductoross.conductor.model.file.FileIdToFileHandleIdConverter;
import org.conductoross.conductor.model.file.FileUploadStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import com.netflix.conductor.core.exception.AccessForbiddenException;
import com.netflix.conductor.sdk.workflow.executor.task.NonRetryableException;

import static org.junit.jupiter.api.Assertions.*;

class FileStorageDocumentLoaderTest {

    private FileStorageFixture storage;

    @BeforeEach
    void setUp() throws Exception {
        storage =
                new FileStorageFixture(
                        id -> "wf-child".equals(id) ? Set.of("wf-child", "wf-1") : Set.of(id));
        FileStorageFixture.runAs("wf-1", "task-1");
    }

    @AfterEach
    void tearDown() {
        FileStorageFixture.clearRunningTask();
    }

    /** Every kind of file an AI task generates: PDF, images, audio and video. */
    @ParameterizedTest
    @CsvSource({
        "application/pdf, report.pdf",
        "image/png, chart.png",
        "image/jpeg, photo.jpg",
        "image/webp, sketch.webp",
        "audio/mpeg, speech.mp3",
        "audio/wav, speech.wav",
        "video/mp4, clip.mp4",
        "video/webm, clip.webm"
    })
    void eachGeneratedFileTypeRoundTripsThroughAHandle(String contentType, String fileName)
            throws Exception {
        byte[] content = (contentType + " bytes").getBytes();

        String handle =
                storage.loader.upload(
                        Map.of(),
                        contentType,
                        content,
                        "conductor://file//wf-1/task-1/" + fileName);

        assertTrue(FileIdToFileHandleIdConverter.isFileHandleId(handle), handle);
        FileHandle metadata =
                storage.service.getFileMetadata(
                        "wf-1", FileIdToFileHandleIdConverter.toFileId(handle));
        assertEquals(fileName, metadata.getFileName());
        assertEquals(contentType, metadata.getContentType());
        assertEquals(FileUploadStatus.UPLOADED, metadata.getUploadStatus());
        assertEquals("task-1", metadata.getTaskId());
        assertArrayEquals(content, storage.loader.download(handle));
    }

    /** A wildcard or missing type would fail the download, so the file extension decides. */
    @ParameterizedTest
    @CsvSource({
        "audio/*, speech.mp3, audio/mpeg",
        "image/*, chart.png, image/png",
        "'', clip.mp4, video/mp4",
        "audio/*, speech, application/octet-stream"
    })
    void aWildcardContentTypeIsStoredAsTheTypeOfTheExtension(
            String reported, String fileName, String stored) {
        String handle =
                storage.loader.upload(
                        Map.of(), reported, new byte[] {1}, "conductor://file//wf-1/" + fileName);

        FileHandle metadata =
                storage.service.getFileMetadata(
                        "wf-1", FileIdToFileHandleIdConverter.toFileId(handle));
        assertEquals(stored, metadata.getContentType());
    }

    @Test
    void anotherWorkflowInTheFamilyCanReadTheFile() throws Exception {
        String handle = storage.loader.upload(Map.of(), "image/png", new byte[] {1}, "a/b.png");

        FileStorageFixture.runAs("wf-child", "task-2");

        assertArrayEquals(new byte[] {1}, storage.loader.download(handle));
    }

    @Test
    void theStoredContentTypeIsReadFromAnotherWorkflowInTheFamily() {
        String handle =
                storage.loader.upload(Map.of(), "image/webp", new byte[] {1}, "a/sketch.webp");

        FileStorageFixture.runAs("wf-child", "task-2");

        assertEquals("image/webp", storage.loader.downloadWithContentType(handle).contentType());
    }

    @Test
    void anUnrelatedWorkflowCannotReadTheFile() {
        String handle = storage.loader.upload(Map.of(), "image/png", new byte[] {1}, "a/b.png");

        FileStorageFixture.runAs("wf-other", "task-3");

        assertThrows(AccessForbiddenException.class, () -> storage.loader.download(handle));
    }

    @Test
    void supportsHandlesOnlyWhenFileStorageIsOn() {
        assertTrue(storage.loader.supports("conductor://file/abc"));
        assertFalse(storage.loader.supports("file:///tmp/a.pdf"));
        assertFalse(storage.loader.supports("https://example.com/a.pdf"));

        StaticListableBeanFactory empty = new StaticListableBeanFactory();
        FileStorageDocumentLoader withoutFileStorage =
                new FileStorageDocumentLoader(
                        empty.getBeanProvider(FileStorageService.class),
                        empty.getBeanProvider(FileStorageProperties.class));
        assertFalse(withoutFileStorage.supports("conductor://file/abc"));
    }

    @Test
    void aHandleNeedsARunningTask() {
        FileStorageFixture.clearRunningTask();

        assertThrows(
                IllegalStateException.class, () -> storage.loader.download("conductor://file/x"));
    }

    @Test
    void aFileLargerThanTheMaximumIsNotReadIntoMemory() {
        String handle = storage.loader.upload(Map.of(), "video/mp4", new byte[5], "x/big.mp4");
        storage.properties.setMaxContentSize(4);

        FileStorageException error =
                assertThrows(FileStorageException.class, () -> storage.loader.download(handle));
        assertTrue(error.getMessage().contains("4 bytes"), error.getMessage());
        assertTrue(
                error.getMessage().contains("conductor.file-storage.max-content-size"),
                error.getMessage());
    }

    @Test
    void aFileAtTheMaximumIsRead() {
        String handle = storage.loader.upload(Map.of(), "video/mp4", new byte[4], "x/edge.mp4");
        storage.properties.setMaxContentSize(4);

        assertEquals(4, storage.loader.download(handle).length);
    }

    @Test
    void aMaximumBeyondTheLargestArrayStillReadsFiles() {
        String handle = storage.loader.upload(Map.of(), "video/mp4", new byte[3], "x/clip.mp4");
        storage.properties.setMaxContentSize(Long.MAX_VALUE);

        assertEquals(3, storage.loader.download(handle).length);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "x/", "conductor://file/"})
    void anUploadLocationNeedsAFileName(String location) {
        assertThrows(
                NonRetryableException.class,
                () -> storage.loader.upload(Map.of(), "image/png", new byte[] {1}, location));
    }

    @Test
    void downloadReturnsWhatStorageHolds() throws Exception {
        String handle = storage.loader.upload(Map.of(), "audio/mpeg", new byte[] {4, 5}, "x/y.mp3");

        try (FileContent content =
                storage.service.downloadContent(
                        "wf-1", FileIdToFileHandleIdConverter.toFileId(handle))) {
            assertEquals("audio/mpeg", content.getContentType());
            assertEquals(2, content.getContentLength());
        }
    }
}
