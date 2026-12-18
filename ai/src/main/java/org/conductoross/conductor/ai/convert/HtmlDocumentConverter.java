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

import org.conductoross.conductor.ai.MimeExtensionResolver;
import org.conductoross.conductor.ai.document.DataUri;
import org.conductoross.conductor.ai.document.DocumentLoader;
import org.conductoross.conductor.ai.model.ConvertDocumentRequest;
import org.conductoross.conductor.ai.pdf.PdfImageResolver;
import org.conductoross.conductor.config.AIIntegrationEnabledCondition;
import org.conductoross.conductor.model.file.FileIdToFileHandleIdConverter;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document.OutputSettings;
import org.jsoup.safety.Safelist;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

import com.vladsch.flexmark.ast.Heading;
import com.vladsch.flexmark.ast.Image;
import com.vladsch.flexmark.html.HtmlRenderer;
import com.vladsch.flexmark.util.ast.Document;
import com.vladsch.flexmark.util.ast.Node;
import com.vladsch.flexmark.util.sequence.BasedSequence;

/**
 * A complete, offline HTML page. Images given as file handles are embedded as {@code data:} URIs;
 * {@code http(s)} images stay links, and relative image paths become links under {@code
 * imageBaseUrl} when one is given. Raw HTML in the markdown is escaped, and the rendered body is
 * cleaned with jsoup's {@link Safelist#relaxed()} allowlist, so text taken from the web cannot add
 * scripts, event handlers or {@code javascript:} links to the page.
 */
@Component
@Conditional(AIIntegrationEnabledCondition.class)
public class HtmlDocumentConverter implements DocumentConverter {

    private static final HtmlRenderer RENDERER =
            HtmlRenderer.builder(MarkdownParsing.options()).escapeHtml(true).build();

    /**
     * jsoup's standard allowlist for user content, plus what the markdown renders that it leaves
     * out: {@code data:} sources for the images this converter embeds, rules, strikethrough and
     * task list checkboxes.
     */
    private static final Safelist SAFELIST =
            Safelist.relaxed()
                    .addProtocols("img", "src", "data")
                    .addTags("hr", "del")
                    .addAttributes("input", "type", "checked", "disabled")
                    .preserveRelativeLinks(true);

    /** Resolves relative links (such as {@code #section}) so the allowlist can check them. */
    private static final String BASE_URI = "http://localhost/";

    private static final OutputSettings OUTPUT = new OutputSettings().prettyPrint(false);

    private static final String STYLE =
            "body{font-family:-apple-system,'Segoe UI',Helvetica,Arial,sans-serif;"
                    + "max-width:860px;margin:2rem auto;padding:0 1rem;line-height:1.6;color:#1f2328}"
                    + "h1,h2,h3{line-height:1.25}"
                    + "table{border-collapse:collapse;margin:1rem 0}"
                    + "th,td{border:1px solid #d0d7de;padding:6px 12px;text-align:left}"
                    + "th{background:#f6f8fa}"
                    + "pre{background:#f6f8fa;padding:12px;overflow:auto}"
                    + "code{font-family:ui-monospace,Menlo,Consolas,monospace}"
                    + "blockquote{margin:0;padding:0 1rem;color:#59636e;border-left:4px solid #d0d7de}"
                    + "img{max-width:100%}";

    private final PdfImageResolver imageResolver;

    public HtmlDocumentConverter(PdfImageResolver imageResolver) {
        this.imageResolver = imageResolver;
    }

    @Override
    public String format() {
        return "html";
    }

    @Override
    public String contentType() {
        return "text/html";
    }

    @Override
    public String extension() {
        return ".html";
    }

    @Override
    public byte[] convert(ConvertDocumentRequest request) {
        Document document = MarkdownParsing.parse(request.getMarkdown());
        for (Node node : document.getDescendants()) {
            if (node instanceof Image image) {
                resolveImage(image, request.getImageBaseUrl());
            }
        }
        String page =
                "<!DOCTYPE html>\n<html>\n<head>\n<meta charset=\"utf-8\">\n"
                        + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n"
                        + "<title>"
                        + escape(title(document))
                        + "</title>\n<style>"
                        + STYLE
                        + "</style>\n</head>\n<body>\n"
                        + Jsoup.clean(RENDERER.render(document), BASE_URI, SAFELIST, OUTPUT)
                        + "</body>\n</html>\n";
        return page.getBytes(StandardCharsets.UTF_8);
    }

    private void resolveImage(Image image, String imageBaseUrl) {
        String url = image.getUrl().toString();
        if (url.startsWith("data:")) {
            return;
        }
        if (!FileIdToFileHandleIdConverter.isFileHandleId(url)) {
            image.setUrl(BasedSequence.of(PdfImageResolver.withBaseUrl(url, imageBaseUrl)));
            return;
        }
        DocumentLoader.DownloadedDocument stored = imageResolver.resolveWithContentType(url);
        if (stored == null) {
            return;
        }
        String contentType = stored.contentType();
        if (contentType == null || !contentType.startsWith("image/")) {
            contentType = MimeExtensionResolver.getMimeTypeFromContent(stored.data());
        }
        image.setUrl(BasedSequence.of(DataUri.of(contentType, stored.data())));
    }

    private static String title(Document document) {
        for (Node node : document.getDescendants()) {
            if (node instanceof Heading heading && heading.getLevel() == 1) {
                return heading.getText().toString();
            }
        }
        return "Document";
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
