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
package org.conductoross.conductor.ai;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

import org.conductoross.conductor.ai.document.DocumentAccessPolicy;
import org.conductoross.conductor.ai.document.FileStorageFixture;
import org.conductoross.conductor.ai.document.FileSystemDocumentLoader;
import org.conductoross.conductor.ai.document.GeneratedFileLocation;
import org.conductoross.conductor.ai.model.LLMResponse;
import org.conductoross.conductor.ai.model.MarkdownToPdfRequest;
import org.conductoross.conductor.ai.model.Media;
import org.conductoross.conductor.ai.pdf.MarkdownToPdfConverter;
import org.conductoross.conductor.ai.pdf.PdfImageResolver;
import org.conductoross.conductor.ai.tasks.worker.DocumentGenWorkers;
import org.conductoross.conductor.model.file.FileHandle;
import org.conductoross.conductor.model.file.FileIdToFileHandleIdConverter;
import org.conductoross.conductor.model.file.FileUploadStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.env.MockEnvironment;

import com.netflix.conductor.sdk.workflow.executor.task.TaskContext;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * Every kind of file an AI task generates lands in file storage behind a handle when file storage
 * is on: images, audio, video and chat media through {@link LLMHelper#storeMedia}, streamed video
 * through {@link LLMHelper#storeMediaStream}, and PDFs through {@link DocumentGenWorkers}.
 */
class GeneratedFilesTest {

    private static final MockEnvironment FILE_STORAGE_ON =
            new MockEnvironment().withProperty("conductor.file-storage.enabled", "true");

    private FileStorageFixture storage;
    private LLMHelper helper;
    private String baseLocation;

    @BeforeEach
    void setUp() throws Exception {
        storage = new FileStorageFixture();
        FileStorageFixture.runAs("wf-1", "task-1");
        helper = new LLMHelper(null, List.of(storage.loader));
        // The same shape LLMs.getPayloadStoreLocation builds from the configured base.
        baseLocation = GeneratedFileLocation.base(FILE_STORAGE_ON) + "/wf-1/task-1/task-1";
    }

    @AfterEach
    void tearDown() {
        FileStorageFixture.clearRunningTask();
    }

    @ParameterizedTest
    @CsvSource({
        "image/png, .png",
        "image/jpeg, .jpg",
        "image/webp, .webp",
        "audio/mpeg, .mp3",
        "audio/wav, .wav",
        "audio/ogg, .ogg",
        "video/mp4, .mp4",
        "video/webm, .webm"
    })
    void generatedMediaIsStoredAsAHandle(String mimeType, String extension) {
        byte[] data = (mimeType + " data").getBytes();
        Media media = Media.builder().data(data).mimeType(mimeType).build();

        helper.storeMedia(baseLocation, List.of(media));

        assertNull(media.getData(), "the bytes leave the task output once stored");
        FileHandle file = uploadedFile(media.getLocation());
        assertEquals(mimeType, file.getContentType());
        assertTrue(file.getFileName().endsWith(extension), file.getFileName());
        assertArrayEquals(data, storage.loader.download(media.getLocation()));
    }

    @Test
    void severalMediaInOneResponseGetTheirOwnFiles() {
        Media video = Media.builder().data(new byte[] {1}).mimeType("video/mp4").build();
        Media thumbnail = Media.builder().data(new byte[] {2}).mimeType("image/jpeg").build();

        helper.storeMedia(baseLocation, List.of(video, thumbnail));

        assertNotEquals(video.getLocation(), thumbnail.getLocation());
        assertArrayEquals(new byte[] {1}, storage.loader.download(video.getLocation()));
        assertArrayEquals(new byte[] {2}, storage.loader.download(thumbnail.getLocation()));
    }

    @Test
    void streamedVideoIsStoredAsAHandle() {
        byte[] data = new byte[64 * 1024];

        String handle =
                helper.storeMediaStream(baseLocation, "video/mp4", new ByteArrayInputStream(data));

        FileHandle file = uploadedFile(handle);
        assertEquals("video/mp4", file.getContentType());
        assertArrayEquals(data, storage.loader.download(handle));
    }

    @Test
    void generatedPdfIsStoredAsAHandleAndEmbedsAnImageGivenAsAHandle() {
        String image = storage.loader.upload(Map.of(), "image/png", png(), "x/chart.png");
        DocumentGenWorkers workers =
                new DocumentGenWorkers(
                        new MarkdownToPdfConverter(new PdfImageResolver(List.of(storage.loader))),
                        List.of(),
                        List.of(storage.loader),
                        FILE_STORAGE_ON);

        LLMResponse response =
                workers.generatePdf(
                        MarkdownToPdfRequest.builder()
                                .markdown("# Report\n\n![chart](" + image + ")")
                                .build());

        String location = (String) ((Map<?, ?>) response.getResult()).get("location");
        assertEquals(location, response.getMedia().get(0).getLocation());
        FileHandle file = uploadedFile(location);
        assertEquals("application/pdf", file.getContentType());
        assertTrue(file.getFileName().endsWith(".pdf"), file.getFileName());
        String pdf =
                new String(
                        storage.loader.download(location),
                        java.nio.charset.StandardCharsets.ISO_8859_1);
        assertTrue(pdf.startsWith("%PDF-"));
        assertTrue(pdf.contains("/Image"), "the PDF embeds the image read through its handle");
    }

    @Test
    void mediaStoredAgainBySameTaskIsStoredAsNewFiles() {
        Media first = Media.builder().data(new byte[] {1}).mimeType("image/png").build();
        Media again = Media.builder().data(new byte[] {2}).mimeType("image/png").build();

        helper.storeMedia(baseLocation, List.of(first));
        helper.storeMedia(baseLocation, List.of(again));

        assertNotEquals(first.getLocation(), again.getLocation());
        assertEquals(2, storage.service.searchFiles("wf-1", 0, 10).getResults().size());
    }

    @Test
    void aPdfGeneratedAgainBySameTaskIsStoredAsANewFile() {
        DocumentGenWorkers workers =
                new DocumentGenWorkers(
                        new MarkdownToPdfConverter(new PdfImageResolver(List.of(storage.loader))),
                        List.of(),
                        List.of(storage.loader),
                        FILE_STORAGE_ON);
        MarkdownToPdfRequest request = MarkdownToPdfRequest.builder().markdown("# Report").build();

        LLMResponse first = workers.generatePdf(request);
        LLMResponse again = workers.generatePdf(request);

        assertNotEquals(
                ((Map<?, ?>) first.getResult()).get("location"),
                ((Map<?, ?>) again.getResult()).get("location"));
        assertEquals(2, storage.service.searchFiles("wf-1", 0, 10).getResults().size());
    }

    @Test
    void aPdfGeneratedAfterARerunFromTheTaskIsStoredAsANewFile() {
        DocumentGenWorkers workers =
                new DocumentGenWorkers(
                        new MarkdownToPdfConverter(new PdfImageResolver(List.of(storage.loader))),
                        List.of(),
                        List.of(storage.loader),
                        FILE_STORAGE_ON);

        LLMResponse first =
                workers.generatePdf(MarkdownToPdfRequest.builder().markdown("# First").build());
        // A rerun from this task keeps its task ID and schedules it again.
        TaskContext.get().getTask().setScheduledTime(System.currentTimeMillis() + 1000);
        LLMResponse rerun =
                workers.generatePdf(MarkdownToPdfRequest.builder().markdown("# Second").build());

        assertNotEquals(
                ((Map<?, ?>) first.getResult()).get("location"),
                ((Map<?, ?>) rerun.getResult()).get("location"));
        assertEquals(2, storage.service.searchFiles("wf-1", 0, 10).getResults().size());
    }

    @Test
    void anExplicitOutputLocationWinsOverFileStorage(@TempDir Path dir) throws Exception {
        Path target = dir.resolve("out/report.pdf");
        DocumentGenWorkers workers =
                new DocumentGenWorkers(
                        new MarkdownToPdfConverter(new PdfImageResolver(List.of(storage.loader))),
                        List.of(),
                        List.of(
                                storage.loader,
                                new FileSystemDocumentLoader(mock(DocumentAccessPolicy.class))),
                        FILE_STORAGE_ON);

        LLMResponse response =
                workers.generatePdf(
                        MarkdownToPdfRequest.builder()
                                .markdown("# Report")
                                .outputLocation(target.toString())
                                .build());

        String location = (String) ((Map<?, ?>) response.getResult()).get("location");
        assertEquals("file://" + target.toAbsolutePath(), location);
        assertTrue(
                Files.readString(target, java.nio.charset.StandardCharsets.ISO_8859_1)
                        .startsWith("%PDF-"));
        assertTrue(
                storage.service.searchFiles("wf-1", 0, 10).getResults().isEmpty(),
                "nothing goes to file storage when the task names its own location");
    }

    private FileHandle uploadedFile(String handle) {
        assertTrue(FileIdToFileHandleIdConverter.isFileHandleId(handle), handle);
        FileHandle file =
                storage.service.getFileMetadata(
                        "wf-1", FileIdToFileHandleIdConverter.toFileId(handle));
        assertEquals(FileUploadStatus.UPLOADED, file.getUploadStatus());
        assertEquals("task-1", file.getTaskId());
        return file;
    }

    /** A valid 8x8 red PNG. */
    private static byte[] png() {
        int size = 8;
        ByteArrayOutputStream rows = new ByteArrayOutputStream();
        for (int y = 0; y < size; y++) {
            rows.write(0);
            for (int x = 0; x < size; x++) {
                rows.writeBytes(new byte[] {(byte) 200, 30, 30});
            }
        }
        Deflater deflater = new Deflater();
        deflater.setInput(rows.toByteArray());
        deflater.finish();
        byte[] buffer = new byte[1024];
        int compressed = deflater.deflate(buffer);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'});
        chunk(
                out,
                "IHDR",
                ByteBuffer.allocate(13)
                        .putInt(size)
                        .putInt(size)
                        .put(new byte[] {8, 2, 0, 0, 0})
                        .array());
        chunk(out, "IDAT", java.util.Arrays.copyOf(buffer, compressed));
        chunk(out, "IEND", new byte[0]);
        return out.toByteArray();
    }

    private static void chunk(ByteArrayOutputStream out, String type, byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(type.getBytes());
        crc.update(data);
        out.writeBytes(ByteBuffer.allocate(4).putInt(data.length).array());
        out.writeBytes(type.getBytes());
        out.writeBytes(data);
        out.writeBytes(ByteBuffer.allocate(4).putInt((int) crc.getValue()).array());
    }
}
