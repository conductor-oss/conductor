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

import org.conductoross.conductor.ai.model.ConvertDocumentRequest;
import org.conductoross.conductor.ai.pdf.MarkdownToPdfConverter;
import org.conductoross.conductor.config.AIIntegrationEnabledCondition;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/** PDF, drawn by the same converter as {@code GENERATE_PDF}. */
@Component
@Conditional(AIIntegrationEnabledCondition.class)
public class PdfDocumentConverter implements DocumentConverter {

    public static final String CONTENT_TYPE = "application/pdf";
    public static final String EXTENSION = ".pdf";

    private final MarkdownToPdfConverter pdfConverter;

    public PdfDocumentConverter(MarkdownToPdfConverter pdfConverter) {
        this.pdfConverter = pdfConverter;
    }

    @Override
    public String format() {
        return "pdf";
    }

    @Override
    public String contentType() {
        return CONTENT_TYPE;
    }

    @Override
    public String extension() {
        return EXTENSION;
    }

    @Override
    public byte[] convert(ConvertDocumentRequest request) {
        return pdfConverter.convert(request);
    }
}
