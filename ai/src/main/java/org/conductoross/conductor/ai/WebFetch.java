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

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.Charset;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.conductoross.conductor.ai.TextPages.Part;
import org.conductoross.conductor.ai.TextPages.Piece;
import org.conductoross.conductor.ai.document.BlockedAddresses;
import org.conductoross.conductor.ai.document.DocumentAccessDeniedException;
import org.conductoross.conductor.ai.document.DocumentAccessPolicy;
import org.conductoross.conductor.ai.model.WebFetchRequest;
import org.conductoross.conductor.config.AIIntegrationEnabledCondition;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

import com.netflix.conductor.sdk.workflow.executor.task.NonRetryableException;
import com.netflix.conductor.sdk.workflow.executor.task.TaskContext;

import lombok.extern.slf4j.Slf4j;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;

import static com.google.common.base.Preconditions.checkArgument;
import static org.apache.commons.lang3.StringUtils.isBlank;

/**
 * Fetches a web page for an agent and returns part of its text: a page of lines, or the lines that
 * mention some words. {@link PageText} turns the page into text, and {@link TextPages} picks the
 * part to return.
 *
 * <p>The URL comes from an LLM, so the server must not fetch itself or a cloud metadata service for
 * it. Every hop of a redirect is checked with {@link DocumentAccessPolicy#validateWebHost}, on the
 * host that OkHttp parsed and will connect to: the blocked hosts, and the addresses the host
 * resolves to, checked with {@link BlockedAddresses}. Only the host is checked; the path rules of
 * the policy are for local files. Switching the policy off switches this check off. The client's
 * {@link Dns} checks a hostname's addresses again when the connection is made, so a host that
 * resolves to another address after the policy check (DNS rebinding) is still refused. OkHttp skips
 * the {@link Dns} for a URL that gives an IP address and for a request through an HTTP proxy; then
 * the policy check is the only one. Like {@link DocumentAccessPolicy}, private addresses are
 * allowed, so an agent can read pages on an internal network.
 */
@Slf4j
@Component
@Conditional(AIIntegrationEnabledCondition.class)
@EnableConfigurationProperties(WebFetchProperties.class)
public class WebFetch {

    static final int MAX_REDIRECTS = 5;

    private static final String ACCEPT =
            "text/html,application/xhtml+xml,application/pdf,text/*;q=0.9,*/*;q=0.5";

    private final DocumentAccessPolicy accessPolicy;
    private final OkHttpClient client;
    private final String userAgent;
    private final long maxBytes;

    @Autowired
    public WebFetch(DocumentAccessPolicy accessPolicy, WebFetchProperties properties) {
        this(accessPolicy, properties, new NoBlockedAddresses());
    }

    WebFetch(DocumentAccessPolicy accessPolicy, WebFetchProperties properties, Dns dns) {
        checkArgument(
                properties.getMaxBytes() > 0,
                "%s.max-bytes must be positive, got %s",
                WebFetchProperties.PREFIX,
                properties.getMaxBytes());
        // OkHttp reads a zero timeout as no timeout, so only a negative one is refused.
        checkArgument(
                isNotNegative(properties.getConnectTimeout()),
                "%s.connect-timeout must not be negative, got %s",
                WebFetchProperties.PREFIX,
                properties.getConnectTimeout());
        checkArgument(
                isNotNegative(properties.getReadTimeout()),
                "%s.read-timeout must not be negative, got %s",
                WebFetchProperties.PREFIX,
                properties.getReadTimeout());
        checkArgument(
                isNotNegative(properties.getCallTimeout()),
                "%s.call-timeout must not be negative, got %s",
                WebFetchProperties.PREFIX,
                properties.getCallTimeout());
        this.accessPolicy = accessPolicy;
        this.userAgent = properties.getUserAgent();
        this.maxBytes = properties.getMaxBytes();
        this.client =
                new OkHttpClient.Builder()
                        .dns(dns)
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .connectTimeout(properties.getConnectTimeout())
                        .readTimeout(properties.getReadTimeout())
                        .callTimeout(properties.getCallTimeout())
                        .build();
    }

    private static boolean isNotNegative(Duration value) {
        return value != null && !value.isNegative();
    }

    public Map<String, Object> fetch(WebFetchRequest input) {
        if (isBlank(input.getUrl())) {
            throw new NonRetryableException("No url given to fetch");
        }
        Page page = downloadOrFailed(input.getUrl());
        if (page.error() != null) {
            return errorOutput(input.getUrl(), page.error());
        }
        return readPart(page, input);
    }

    /**
     * Downloads the page. A refused or unknown host comes back as a failed page, for the LLM to
     * read; other network trouble fails the task, so that it is retried.
     */
    private Page downloadOrFailed(String url) {
        try {
            return download(url);
        } catch (DocumentAccessDeniedException | BlockedHostException e) {
            // The LLM asked for the server itself or a metadata service: worth a trace for ops.
            log.warn("WEB_FETCH task {} refused {}: {}", taskId(), forLog(url), e.getMessage(), e);
            return Page.failed(url, e.getMessage());
        } catch (UnknownHostException e) {
            return Page.failed(url, e.getMessage());
        } catch (IOException e) {
            throw new RuntimeException(couldNotFetch(url, e.toString()), e);
        }
    }

    /** The part of the page text that the input asks for, with the line count and notes. */
    private Map<String, Object> readPart(Page page, WebFetchRequest input) {
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("url", page.url());
        if (page.text().isBlank()) {
            output.put(
                    "error",
                    "the page has no text; it may be a scanned PDF or a page built by JavaScript");
            return output;
        }
        List<Piece> pieces = TextPages.pieces(page.text());
        output.put("totalLines", pieces.size());
        int first = Math.max(1, input.getOffset());
        if (first > pieces.size()) {
            output.put("error", "offset " + first + " is past the last line, " + pieces.size());
            return output;
        }
        Part part =
                isBlank(input.getFind())
                        ? TextPages.page(pieces, first)
                        : TextPages.passages(pieces, input.getFind(), first);
        output.put("text", part.text());
        if (part.nextOffset() > 0) {
            output.put("nextOffset", part.nextOffset());
        }
        if (page.cut()) {
            output.put(
                    "note",
                    "the page is larger than " + maxBytes + " bytes; only the start was read");
        }
        return output;
    }

    private static Map<String, Object> errorOutput(String url, String reason) {
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("url", url);
        output.put("error", couldNotFetch(url, reason));
        return output;
    }

    private static String couldNotFetch(String url, String reason) {
        return "could not fetch " + url + ": " + reason;
    }

    /** The text of a page, or why it could not be read; cut is true when only its start was. */
    private record Page(String url, String text, String error, boolean cut) {
        static Page failed(String url, String error) {
            return new Page(url, null, error, false);
        }
    }

    /** The bytes of a body up to the limit; cut is true when the body is longer. */
    private record Body(byte[] bytes, boolean cut) {}

    private Page download(String location) throws IOException {
        HttpUrl url = HttpUrl.parse(location);
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            if (url == null) {
                return Page.failed(
                        location,
                        hop == 0
                                ? "not an http or https URL"
                                : "redirected to a URL that is not http or https");
            }
            accessPolicy.validateWebHost(url.host());
            try (Response response = client.newCall(request(url)).execute()) {
                if (!response.isRedirect()) {
                    return read(url.toString(), response);
                }
                String next = response.header("Location");
                if (next == null) {
                    return Page.failed(
                            url.toString(),
                            "HTTP " + response.code() + " redirect without a Location header");
                }
                url = url.resolve(next);
            }
        }
        return Page.failed(location, "more than " + MAX_REDIRECTS + " redirects");
    }

    private Request request(HttpUrl url) {
        return new Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Accept", ACCEPT)
                .build();
    }

    private Page read(String url, Response response) throws IOException {
        if (!response.isSuccessful()) {
            return Page.failed(url, "HTTP " + response.code());
        }
        ResponseBody body = response.body();
        MediaType mediaType = body == null ? null : body.contentType();
        String type = mediaType == null ? "" : mediaType.type() + "/" + mediaType.subtype();
        Charset charset = mediaType == null ? null : mediaType.charset();
        Body capped = readCapped(body);
        if (capped.cut() && PageText.isPdf(type, capped.bytes())) {
            return Page.failed(
                    url,
                    "the PDF is larger than "
                            + maxBytes
                            + " bytes, and a PDF cannot be read in part");
        }
        String text = PageText.toText(type, capped.bytes(), charset, url);
        if (text == null) {
            return Page.failed(
                    url,
                    type.isEmpty() ? "the response has no content type" : type + " is not text");
        }
        return new Page(url, text, null, capped.cut());
    }

    private Body readCapped(ResponseBody body) throws IOException {
        if (body == null) {
            return new Body(new byte[0], false);
        }
        BufferedSource source = body.source();
        source.request(maxBytes + 1);
        Buffer buffer = source.getBuffer();
        boolean cut = buffer.size() > maxBytes;
        return new Body(buffer.readByteArray(Math.min(buffer.size(), maxBytes)), cut);
    }

    /** The URL without its user info, query and fragment, which may hold credentials. */
    static String forLog(String url) {
        HttpUrl parsed = HttpUrl.parse(url);
        if (parsed == null) {
            return "(not an http or https URL)";
        }
        return parsed.newBuilder()
                .username("")
                .password("")
                .query(null)
                .fragment(null)
                .build()
                .toString();
    }

    private static String taskId() {
        TaskContext context = TaskContext.get();
        return context == null ? null : context.getTaskId();
    }

    /** A host that resolves to a blocked address. */
    static final class BlockedHostException extends UnknownHostException {
        BlockedHostException(String message) {
            super(message);
        }
    }

    /** Resolves a host and refuses it if any of its addresses is blocked. */
    static final class NoBlockedAddresses implements Dns {
        @Override
        public List<InetAddress> lookup(String host) throws UnknownHostException {
            List<InetAddress> addresses = Dns.SYSTEM.lookup(host);
            Optional<InetAddress> blocked = BlockedAddresses.firstBlocked(addresses);
            if (blocked.isPresent()) {
                throw new BlockedHostException(
                        host
                                + " resolves to "
                                + blocked.get().getHostAddress()
                                + ", which is blocked");
            }
            return addresses;
        }
    }
}
