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
package org.conductoross.conductor.ai.tasks.worker;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

import org.conductoross.conductor.ai.convert.DocumentConverter;
import org.conductoross.conductor.ai.convert.PdfDocumentConverter;
import org.conductoross.conductor.ai.document.DocumentLoader;
import org.conductoross.conductor.ai.document.GeneratedFileLocation;
import org.conductoross.conductor.ai.model.ConvertDocumentRequest;
import org.conductoross.conductor.ai.model.LLMResponse;
import org.conductoross.conductor.ai.model.MarkdownToPdfRequest;
import org.conductoross.conductor.ai.model.Media;
import org.conductoross.conductor.ai.pdf.MarkdownToPdfConverter;
import org.conductoross.conductor.config.AIIntegrationEnabledCondition;
import org.conductoross.conductor.core.execution.tasks.AnnotatedSystemTaskWorker;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.sdk.workflow.executor.task.NonRetryableException;
import com.netflix.conductor.sdk.workflow.executor.task.TaskContext;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import lombok.extern.slf4j.Slf4j;

import static org.apache.commons.lang3.StringUtils.isBlank;

/** Worker for document generation tasks such as PDF generation from markdown. */
@Slf4j
@Component
@Conditional(AIIntegrationEnabledCondition.class)
public class DocumentGenWorkers implements AnnotatedSystemTaskWorker {

    /** A converter format name, for example {@code pdf}. */
    private static final Pattern FORMAT_NAME = Pattern.compile("[a-z0-9]+");

    private final MarkdownToPdfConverter pdfConverter;
    private final Map<String, DocumentConverter> converters;
    private final List<DocumentLoader> documentLoaders;
    private final String payloadStoreLocation;

    public DocumentGenWorkers(
            MarkdownToPdfConverter pdfConverter,
            List<DocumentConverter> converters,
            List<DocumentLoader> documentLoaders,
            Environment env) {
        this.pdfConverter = pdfConverter;
        this.converters = new TreeMap<>();
        for (DocumentConverter converter : converters) {
            if (!FORMAT_NAME.matcher(converter.format()).matches()) {
                throw new IllegalStateException(
                        "Document converter format must be lowercase letters and digits: '"
                                + converter.format()
                                + "' in "
                                + converter.getClass().getName());
            }
            DocumentConverter other = this.converters.put(converter.format(), converter);
            if (other != null) {
                throw new IllegalStateException(
                        "Two document converters for format "
                                + converter.format()
                                + ": "
                                + other.getClass().getName()
                                + " and "
                                + converter.getClass().getName());
            }
        }
        this.documentLoaders = documentLoaders;
        this.payloadStoreLocation = GeneratedFileLocation.base(env);
        log.info("Document Workers initialized");
    }

    @WorkerTask("GENERATE_PDF")
    public LLMResponse generatePdf(MarkdownToPdfRequest input) {
        requireMarkdown(input, "GENERATE_PDF");
        byte[] pdf = pdfConverter.convert(input);
        return store(
                input,
                PdfDocumentConverter.EXTENSION,
                PdfDocumentConverter.CONTENT_TYPE,
                pdf,
                Map.of());
    }

    /**
     * Converts markdown to the requested {@code format} with the converter for that format, and
     * stores the document like any generated file.
     */
    @WorkerTask("CONVERT_DOCUMENT")
    public LLMResponse convertDocument(ConvertDocumentRequest input) {
        requireMarkdown(input, "CONVERT_DOCUMENT");
        DocumentConverter converter = converterFor(input.getFormat());
        byte[] document = converter.convert(input);
        return store(
                input,
                converter.extension(),
                converter.contentType(),
                document,
                Map.ofEntries(
                        Map.entry("format", converter.format()),
                        Map.entry("contentType", converter.contentType())));
    }

    private static void requireMarkdown(MarkdownToPdfRequest input, String taskType) {
        if (isBlank(input.getMarkdown())) {
            throw new NonRetryableException("markdown input is required for " + taskType + " task");
        }
    }

    /**
     * Stores a generated document and returns it as the task result: {@code location} and {@code
     * sizeBytes}, plus the task's own {@code details}, and the document as media.
     */
    private LLMResponse store(
            MarkdownToPdfRequest input,
            String extension,
            String contentType,
            byte[] document,
            Map<String, Object> details) {
        String location =
                storeDocument(
                        outputLocation(
                                input.getOutputLocation(), TaskContext.get().getTask(), extension),
                        contentType,
                        document);
        Map<String, Object> result = new LinkedHashMap<>(details);
        result.put("location", location);
        result.put("sizeBytes", document.length);
        return LLMResponse.builder()
                .result(result)
                .media(List.of(Media.builder().location(location).mimeType(contentType).build()))
                .finishReason("COMPLETED")
                .build();
    }

    /** Format names ignore case and surrounding spaces. */
    private DocumentConverter converterFor(String format) {
        DocumentConverter converter = converters.get(formatKey(format));
        if (converter == null) {
            throw new NonRetryableException(
                    "Unsupported format '"
                            + format
                            + "'. Supported formats: "
                            + String.join(", ", converters.keySet()));
        }
        return converter;
    }

    /** A caller's format in the form converters are registered in. */
    private static String formatKey(String format) {
        return format == null ? "" : format.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * The same name when the server runs one scheduled task again, so it stores no second file. A
     * retry is a new task, and a rerun from this task schedules it again; both get a new name.
     */
    private String outputLocation(String requested, Task task, String extension) {
        if (!isBlank(requested)) {
            return requested;
        }
        return payloadStoreLocation
                + task.getWorkflowInstanceId()
                + "/"
                + task.getTaskId()
                + "/"
                + task.getTaskId()
                + "-"
                + task.getScheduledTime()
                + extension;
    }

    private String storeDocument(String location, String contentType, byte[] data) {
        return documentLoaders.stream()
                .filter(loader -> loader.supports(location))
                .findFirst()
                .map(loader -> loader.upload(Map.of(), contentType, data, location))
                .orElseThrow(
                        () ->
                                new NonRetryableException(
                                        "No DocumentLoader supports output location: " + location));
    }
}
