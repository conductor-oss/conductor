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
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.TextNode;

import static java.util.function.Predicate.not;

/** The text of a downloaded page: HTML, PDF or text, one block of text per line. */
final class PageText {

    private static final byte[] PDF_MAGIC = {'%', 'P', 'D', 'F', '-'};

    private static final String BLOCKS =
            "p, div, br, li, tr, h1, h2, h3, h4, h5, h6, table, section, article, header, footer,"
                    + " pre, blockquote, dt, dd";

    private static final Pattern LINE_BREAK = Pattern.compile("\\R");
    private static final Pattern SPACES = Pattern.compile("(?U)\\s+");

    private PageText() {}

    /**
     * A PDF is known by its content type or, when a server labels it as something else (often
     * application/octet-stream), by the "%PDF-" header every PDF file starts with.
     */
    static boolean isPdf(String type, byte[] bytes) {
        String lower = type.toLowerCase(Locale.ROOT);
        if (lower.equals("application/pdf") || lower.equals("application/x-pdf")) {
            return true;
        }
        return bytes.length >= PDF_MAGIC.length
                && Arrays.equals(bytes, 0, PDF_MAGIC.length, PDF_MAGIC, 0, PDF_MAGIC.length);
    }

    /**
     * The text of a response, or null when it is not text. The charset comes from the Content-Type
     * header; without one, an HTML page's own declaration is used, and other text is read as UTF-8.
     */
    static String toText(String type, byte[] bytes, Charset charset, String url)
            throws IOException {
        type = type.toLowerCase(Locale.ROOT);
        if (isPdf(type, bytes)) {
            try (PDDocument pdf = Loader.loadPDF(bytes)) {
                return tidy(new PDFTextStripper().getText(pdf));
            }
        }
        if (type.equals("text/html") || type.equals("application/xhtml+xml")) {
            Document doc =
                    charset != null
                            ? Jsoup.parse(new String(bytes, charset), url)
                            : Jsoup.parse(new ByteArrayInputStream(bytes), null, url);
            return htmlToText(doc);
        }
        if (isPlainText(type)) {
            String text = new String(bytes, charset != null ? charset : StandardCharsets.UTF_8);
            return text.startsWith("﻿") ? text.substring(1) : text; // drop a byte order mark
        }
        return null;
    }

    private static boolean isPlainText(String type) {
        return type.startsWith("text/")
                || type.equals("application/json")
                || type.endsWith("+json")
                || type.equals("application/xml")
                || type.endsWith("+xml");
    }

    /** The visible text of a page, one block per line. */
    static String htmlToText(Document doc) {
        doc.select("script, style, noscript, svg, template, head").remove();
        doc.select(BLOCKS)
                .forEach(
                        block -> {
                            block.before(new TextNode("\n"));
                            block.after(new TextNode("\n"));
                        });
        return tidy(doc.body() == null ? doc.wholeText() : doc.body().wholeText());
    }

    /** Each line with its spaces collapsed, and without blank lines. */
    private static String tidy(String text) {
        return LINE_BREAK
                .splitAsStream(text)
                .map(line -> SPACES.matcher(line).replaceAll(" ").strip())
                .filter(not(String::isEmpty))
                .map(line -> line + "\n")
                .collect(Collectors.joining());
    }
}
