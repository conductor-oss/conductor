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
package org.conductoross.conductor.ai.convert;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.conductoross.conductor.ai.document.FileStorageFixture;
import org.conductoross.conductor.ai.model.ConvertDocumentRequest;
import org.conductoross.conductor.ai.model.LLMResponse;
import org.conductoross.conductor.ai.pdf.MarkdownToPdfConverter;
import org.conductoross.conductor.ai.pdf.PdfImageResolver;
import org.conductoross.conductor.ai.tasks.worker.DocumentGenWorkers;
import org.conductoross.conductor.model.file.FileHandle;
import org.conductoross.conductor.model.file.FileIdToFileHandleIdConverter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

import com.netflix.conductor.sdk.workflow.executor.task.NonRetryableException;

import static org.junit.jupiter.api.Assertions.*;

/** {@code CONVERT_DOCUMENT} with the real converters and file storage on. */
class ConvertDocumentTest {

    private static final String MARKDOWN =
            "# Report\n\n| Provider | GPUs |\n|---|---|\n| A | 10 |\n";

    private FileStorageFixture storage;
    private DocumentGenWorkers workers;

    @BeforeEach
    void setUp() throws Exception {
        storage = new FileStorageFixture();
        FileStorageFixture.runAs("wf-1", "task-1");
        PdfImageResolver images = new PdfImageResolver(List.of(storage.loader));
        MarkdownToPdfConverter pdf = new MarkdownToPdfConverter(images);
        workers =
                new DocumentGenWorkers(
                        pdf,
                        List.of(new PdfDocumentConverter(pdf), new HtmlDocumentConverter(images)),
                        List.of(storage.loader),
                        new MockEnvironment()
                                .withProperty("conductor.file-storage.enabled", "true"));
    }

    @AfterEach
    void tearDown() {
        FileStorageFixture.clearRunningTask();
    }

    @Test
    void pdfIsStoredAsAHandle() {
        Map<?, ?> result = result(workers.convertDocument(request("pdf")));

        assertEquals("pdf", result.get("format"));
        assertEquals("application/pdf", result.get("contentType"));
        byte[] pdf = stored(result, "application/pdf", ".pdf");
        assertTrue(new String(pdf, StandardCharsets.ISO_8859_1).startsWith("%PDF-"));
        assertEquals(pdf.length, result.get("sizeBytes"));
    }

    @Test
    void htmlIsStoredAsAHandle() {
        Map<?, ?> result = result(workers.convertDocument(request("html")));

        assertEquals("html", result.get("format"));
        assertEquals("text/html", result.get("contentType"));
        String html = new String(stored(result, "text/html", ".html"), StandardCharsets.UTF_8);
        assertTrue(html.startsWith("<!DOCTYPE html>"), html);
        assertTrue(html.contains("<table>"), html);
    }

    @Test
    void twoConvertersForOneFormatFailAtStartup() {
        PdfImageResolver images = new PdfImageResolver(List.of(storage.loader));
        IllegalStateException e =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                new DocumentGenWorkers(
                                        new MarkdownToPdfConverter(images),
                                        List.of(
                                                new HtmlDocumentConverter(images),
                                                new HtmlDocumentConverter(images)),
                                        List.of(storage.loader),
                                        new MockEnvironment()));
        assertTrue(e.getMessage().contains("html"), e.getMessage());
    }

    @Test
    void aConverterFormatThatIsNotLowercaseFailsAtStartup() {
        PdfImageResolver images = new PdfImageResolver(List.of(storage.loader));
        DocumentConverter upperCase =
                new HtmlDocumentConverter(images) {
                    @Override
                    public String format() {
                        return "HTML";
                    }
                };
        IllegalStateException e =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                new DocumentGenWorkers(
                                        new MarkdownToPdfConverter(images),
                                        List.of(upperCase),
                                        List.of(storage.loader),
                                        new MockEnvironment()));
        assertTrue(e.getMessage().contains("'HTML'"), e.getMessage());
    }

    @Test
    void theFormatIgnoresCaseAndSpaces() {
        assertEquals("html", result(workers.convertDocument(request(" HTML "))).get("format"));
    }

    @Test
    void theMediaPointsAtTheStoredDocument() {
        LLMResponse response = workers.convertDocument(request("html"));

        assertEquals(result(response).get("location"), response.getMedia().get(0).getLocation());
        assertEquals("text/html", response.getMedia().get(0).getMimeType());
    }

    @Test
    void thePageSizeReachesThePdf() throws Exception {
        ConvertDocumentRequest request = request("pdf");
        request.setPageSize("LETTER");

        byte[] pdf = stored(result(workers.convertDocument(request)), "application/pdf", ".pdf");

        try (PDDocument document = Loader.loadPDF(pdf)) {
            PDRectangle size = document.getPage(0).getMediaBox();
            assertEquals(PDRectangle.LETTER.getWidth(), size.getWidth(), 0.5);
            assertEquals(PDRectangle.LETTER.getHeight(), size.getHeight(), 0.5);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"docx", "txt"})
    @NullAndEmptySource
    void anUnsupportedFormatFailsWithoutRetry(String format) {
        NonRetryableException error =
                assertThrows(
                        NonRetryableException.class,
                        () -> workers.convertDocument(request(format)));
        assertTrue(error.getMessage().contains("Supported formats: html, pdf"), error.getMessage());
    }

    @ParameterizedTest
    @NullAndEmptySource
    void missingMarkdownFailsWithoutRetry(String markdown) {
        ConvertDocumentRequest request = request("pdf");
        request.setMarkdown(markdown);

        assertThrows(NonRetryableException.class, () -> workers.convertDocument(request));
    }

    private static ConvertDocumentRequest request(String format) {
        ConvertDocumentRequest request = new ConvertDocumentRequest();
        request.setMarkdown(MARKDOWN);
        request.setFormat(format);
        return request;
    }

    private static Map<?, ?> result(LLMResponse response) {
        return (Map<?, ?>) response.getResult();
    }

    private byte[] stored(Map<?, ?> result, String contentType, String extension) {
        String location = (String) result.get("location");
        assertTrue(FileIdToFileHandleIdConverter.isFileHandleId(location), location);
        FileHandle file =
                storage.service.getFileMetadata(
                        "wf-1", FileIdToFileHandleIdConverter.toFileId(location));
        assertEquals(contentType, file.getContentType());
        assertEquals("task-1", file.getTaskId());
        assertTrue(file.getFileName().endsWith(extension), file.getFileName());
        return storage.loader.download(location);
    }
}
