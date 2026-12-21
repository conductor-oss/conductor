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
import java.util.Base64;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.document.DocumentLoader;
import org.conductoross.conductor.ai.document.FileStorageFixture;
import org.conductoross.conductor.ai.model.ConvertDocumentRequest;
import org.conductoross.conductor.ai.pdf.PdfImageResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HtmlDocumentConverterTest {

    private static final String HANDLE = "conductor://file/0b6f0c1e-1111-2222-3333-444455556666";

    /** The PNG signature, which is enough for the content type check. */
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 0, 0};

    private final PdfImageResolver resolver = mock(PdfImageResolver.class);
    private final HtmlDocumentConverter converter = new HtmlDocumentConverter(resolver);

    @Test
    void aCompletePageWithTheMarkdownStructure() {
        String html =
                convert(
                        "# Neocloud report\n\n"
                                + "| Provider | GPUs |\n|---|---|\n| A | 10 |\n\n"
                                + "```\nprint(1)\n```\n\n"
                                + "- [x] done\n- [ ] open\n\n"
                                + "A claim.[^1]\n\n[^1]: The source.\n");

        assertTrue(html.startsWith("<!DOCTYPE html>"), html);
        assertTrue(html.contains("<meta charset=\"utf-8\">"));
        assertTrue(html.contains("<title>Neocloud report</title>"));
        assertTrue(html.contains("<style>"));
        assertTrue(html.contains("<h1>Neocloud report</h1>"));
        assertTrue(html.contains("<table>") && html.contains("<td>10</td>"), html);
        assertTrue(html.contains("<pre><code>print(1)"), html);
        assertTrue(html.contains("type=\"checkbox\""), html);
        assertTrue(html.contains("The source."), html);
        assertTrue(html.trim().endsWith("</html>"));
    }

    @Test
    void aHandleImageIsEmbedded() {
        when(resolver.resolveWithContentType(HANDLE))
                .thenReturn(new DocumentLoader.DownloadedDocument(PNG, null));

        String html = convert("![chart](" + HANDLE + ")");

        String dataUri = "data:image/png;base64," + Base64.getEncoder().encodeToString(PNG);
        assertTrue(html.contains("src=\"" + dataUri + "\""), html);
        assertFalse(html.contains(HANDLE));
    }

    @Test
    void aStoredImageUsesItsStoredContentType() throws Exception {
        byte[] webp = {'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B', 'P'};

        String html = convertStored("image/webp", webp, "sketch.webp");

        assertTrue(html.contains("src=\"data:image/webp;base64,"), html);
    }

    @Test
    void aStoredContentTypeThatIsNotAnImageFallsBackToTheGuess() throws Exception {
        String html = convertStored("application/octet-stream", PNG, "chart");

        assertTrue(html.contains("src=\"data:image/png;base64,"), html);
    }

    /** Stores the image in file storage and converts a page that shows it by handle. */
    private static String convertStored(String contentType, byte[] image, String fileName)
            throws Exception {
        FileStorageFixture storage = new FileStorageFixture();
        FileStorageFixture.runAs("wf-1", "task-1");
        try {
            String handle =
                    storage.loader.upload(
                            Map.of(), contentType, image, "conductor://file//wf-1/" + fileName);
            HtmlDocumentConverter stored =
                    new HtmlDocumentConverter(new PdfImageResolver(List.of(storage.loader)));
            ConvertDocumentRequest request = new ConvertDocumentRequest();
            request.setMarkdown("![chart](" + handle + ")");
            request.setFormat("html");
            return new String(stored.convert(request), StandardCharsets.UTF_8);
        } finally {
            FileStorageFixture.clearRunningTask();
        }
    }

    @Test
    void aRelativeImageBecomesALinkUnderTheImageBaseUrl() {
        String html = convert("![a](charts/a.png)", "https://example.com/report");

        assertTrue(html.contains("src=\"https://example.com/report/charts/a.png\""), html);
        verify(resolver, never()).resolveWithContentType(any());
    }

    @Test
    void aRelativeImageStaysRelativeWithoutAnImageBaseUrl() {
        String html = convert("![a](charts/a.png)");

        assertTrue(html.contains("src=\"charts/a.png\""), html);
    }

    @Test
    void anUnreadableHandleImageLosesItsSource() {
        String html = convert("![chart](" + HANDLE + ")");

        assertTrue(html.contains("<img alt=\"chart\">"), html);
        assertFalse(html.contains(HANDLE), html);
    }

    @Test
    void dataAndHttpImagesAreNotFetched() {
        String data = "data:image/png;base64," + Base64.getEncoder().encodeToString(PNG);

        String html = convert("![a](" + data + ")\n\n![b](https://example.com/b.png)");

        assertTrue(html.contains("src=\"" + data + "\""), html);
        assertTrue(html.contains("src=\"https://example.com/b.png\""), html);
        verify(resolver, never()).resolveWithContentType(any());
    }

    @Test
    void rawHtmlIsEscaped() {
        String html = convert("# Report\n\n<script>alert(1)</script>\n");

        assertFalse(html.contains("<script>"), html);
        assertTrue(html.contains("&lt;script&gt;"), html);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "[x](javascript:alert(1))",
                "[x](JAVASCRIPT:alert(1))",
                "[x](javascript&#58;alert(1))",
                "[x](vbscript:msgbox(1))",
                "[x](data:text/html;base64,PHNjcmlwdD4=)"
            })
    void aScriptLinkLosesItsTarget(String markdown) {
        String html = convert(markdown);

        assertTrue(html.contains(">x<"), html);
        assertFalse(html.toLowerCase().contains("script:"), html);
        assertFalse(html.contains("data:text/html"), html);
    }

    @Test
    void safeLinksAreKept() {
        String html = convert("[a](https://example.com/a) [b](mailto:a@example.com) [c](#part)");

        assertTrue(html.contains("<a href=\"https://example.com/a\">a</a>"), html);
        assertTrue(html.contains("<a href=\"mailto:a@example.com\">b</a>"), html);
        assertTrue(html.contains("<a href=\"#part\">c</a>"), html);
    }

    @Test
    void anImageWithAScriptSourceLosesItsSource() {
        String html = convert("![x](JAVASCRIPT:alert(1))");

        assertFalse(html.toLowerCase().contains("javascript"), html);
    }

    @Test
    void rulesStrikethroughAndCheckboxesAreKept() {
        String html = convert("a\n\n---\n\n~~old~~\n\n- [x] done\n");

        assertTrue(html.contains("<hr"), html);
        assertTrue(html.contains("<del>old</del>"), html);
        assertTrue(html.contains("type=\"checkbox\""), html);
    }

    @Test
    void aDocumentWithoutATopHeadingGetsADefaultTitle() {
        assertTrue(convert("## Section\n\ntext").contains("<title>Document</title>"));
    }

    @Test
    void theTitleIsEscaped() {
        assertTrue(convert("# A < B & C").contains("<title>A &lt; B &amp; C</title>"));
    }

    private String convert(String markdown) {
        return convert(markdown, null);
    }

    private String convert(String markdown, String imageBaseUrl) {
        ConvertDocumentRequest request = new ConvertDocumentRequest();
        request.setMarkdown(markdown);
        request.setFormat("html");
        request.setImageBaseUrl(imageBaseUrl);
        return new String(converter.convert(request), StandardCharsets.UTF_8);
    }
}
