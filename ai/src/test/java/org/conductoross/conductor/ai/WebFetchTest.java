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

import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.conductoross.conductor.ai.document.DocumentAccessDeniedException;
import org.conductoross.conductor.ai.document.DocumentAccessPolicy;
import org.conductoross.conductor.ai.model.WebFetchRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.Environment;

import okhttp3.Dns;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okio.Buffer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class WebFetchTest {

    private MockWebServer server;
    private DocumentAccessPolicy policy;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        policy = mock(DocumentAccessPolicy.class);
        realPolicyExceptTheMockServer();
    }

    @AfterEach
    void tearDown() throws Exception {
        server.shutdown();
    }

    /** Fetches through the mock server, which listens on localhost. */
    private WebFetch webFetch(long maxBytes) {
        return new WebFetch(policy, properties(maxBytes), Dns.SYSTEM);
    }

    private static WebFetchProperties properties(long maxBytes) {
        WebFetchProperties properties = new WebFetchProperties();
        properties.setUserAgent("test-agent");
        properties.setMaxBytes(maxBytes);
        return properties;
    }

    /**
     * The real policy, except that the mock server's host may be reached: the real policy refuses
     * localhost, where the mock server listens. Tests that need a refused loopback host use
     * 127.0.0.1.
     */
    private void realPolicyExceptTheMockServer() {
        Environment env = mock(Environment.class);
        DocumentAccessPolicy real = new DocumentAccessPolicy(env);
        String mockServerHost = server.url("/").host();
        doAnswer(
                        call -> {
                            String host = call.getArgument(0);
                            if (!mockServerHost.equals(host)) {
                                real.validateWebHost(host);
                            }
                            return null;
                        })
                .when(policy)
                .validateWebHost(anyString());
    }

    private String url(String path) {
        return server.url(path).toString(); // http://localhost:port/path
    }

    private static WebFetchRequest request(String url) {
        WebFetchRequest input = new WebFetchRequest();
        input.setUrl(url);
        return input;
    }

    @Test
    void anHtmlPageComesBackAsItsVisibleTextOneBlockPerLine() throws Exception {
        server.enqueue(
                new MockResponse()
                        .setHeader("Content-Type", "text/html; charset=utf-8")
                        .setBody(
                                "<html><head><title>t</title><style>p{}</style></head><body>"
                                        + "<h1>Neoclouds</h1><script>var x=1;</script>"
                                        + "<p>CoreWeave   rents GPUs.</p><ul><li>Nebius</li></ul>"
                                        + "</body></html>"));

        Map<String, Object> out = webFetch(1_000_000).fetch(request(url("/page")));

        assertEquals("Neoclouds\nCoreWeave rents GPUs.\nNebius\n", out.get("text"));
        assertEquals(3, out.get("totalLines"));
        assertFalse(out.containsKey("nextOffset"));
        assertEquals("test-agent", server.takeRequest().getHeader("User-Agent"));
    }

    @Test
    void aLongPageIsReadAPageAtATime() {
        String line = "x".repeat(99) + "\n";
        server.enqueue(
                new MockResponse()
                        .setHeader("Content-Type", "text/plain")
                        .setBody(line.repeat(200)));
        server.enqueue(
                new MockResponse()
                        .setHeader("Content-Type", "text/plain")
                        .setBody(line.repeat(200)));

        Map<String, Object> first = webFetch(1_000_000).fetch(request(url("/long")));
        WebFetchRequest more = request(url("/long"));
        more.setOffset((int) first.get("nextOffset"));
        Map<String, Object> second = webFetch(1_000_000).fetch(more);

        assertEquals(81, first.get("nextOffset"));
        assertEquals(161, second.get("nextOffset"));
    }

    @Test
    void findReturnsTheNumberedLinesAroundEachMention() {
        server.enqueue(
                new MockResponse()
                        .setHeader("Content-Type", "text/plain")
                        .setBody("a\nb\nc\nrevenue was 5\nd\ne\nf\ng\n"));
        WebFetchRequest input = request(url("/f"));
        input.setFind("Revenue");

        Map<String, Object> out = webFetch(1_000_000).fetch(input);

        assertEquals("2: b\n3: c\n4: revenue was 5\n5: d\n6: e\n", out.get("text"));
    }

    @Test
    void aPdfServedAsOctetStreamIsKnownByItsHeader() throws Exception {
        server.enqueue(
                new MockResponse()
                        .setHeader("Content-Type", "application/octet-stream")
                        .setBody(new Buffer().write(pdf("Annual report 2026"))));

        Map<String, Object> out = webFetch(1_000_000).fetch(request(url("/download?id=7")));

        assertEquals("Annual report 2026\n", out.get("text"));
    }

    @Test
    void aPdfLargerThanTheLimitIsReportedAsTooLarge() throws Exception {
        byte[] pdf = pdf("Annual report 2026");
        server.enqueue(
                new MockResponse()
                        .setHeader("Content-Type", "application/pdf")
                        .setBody(new Buffer().write(pdf)));

        Map<String, Object> out = webFetch(pdf.length - 1).fetch(request(url("/r.pdf")));

        assertTrue(
                out.get("error")
                        .toString()
                        .endsWith(
                                "the PDF is larger than "
                                        + (pdf.length - 1)
                                        + " bytes, and a PDF cannot be read in part"));
    }

    private static byte[] pdf(String text) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (PDDocument pdf = new PDDocument()) {
            PDPage page = new PDPage();
            pdf.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(pdf, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(72, 700);
                content.showText(text);
                content.endText();
            }
            pdf.save(bytes);
        }
        return bytes.toByteArray();
    }

    @Test
    void aPdfComesBackAsText() throws Exception {
        server.enqueue(
                new MockResponse()
                        .setHeader("Content-Type", "application/pdf")
                        .setBody(new Buffer().write(pdf("Annual report 2026"))));

        Map<String, Object> out = webFetch(1_000_000).fetch(request(url("/r.pdf")));

        assertEquals("Annual report 2026\n", out.get("text"));
    }

    @Test
    void aLineLongerThanAPageIsReadInPieces() {
        String json = "{\"data\": \"" + "x".repeat(20_000) + "\"}";
        server.enqueue(
                new MockResponse().setHeader("Content-Type", "application/json").setBody(json));

        Map<String, Object> out = webFetch(1_000_000).fetch(request(url("/big.json")));

        assertEquals(3, out.get("totalLines"));
        assertEquals(TextPages.PAGE_CHARS + 1, out.get("text").toString().length());
        assertEquals(2, out.get("nextOffset"));
    }

    @Test
    void findFromAnOffsetSkipsTheEarlierLines() {
        server.enqueue(
                new MockResponse()
                        .setHeader("Content-Type", "text/plain")
                        .setBody("revenue up\nflat\nrevenue down\n"));
        WebFetchRequest input = request(url("/r.txt"));
        input.setFind("revenue");
        input.setOffset(2);

        Map<String, Object> out = webFetch(1_000_000).fetch(input);

        String text = out.get("text").toString();
        assertTrue(text.contains("3: revenue down"), text);
        assertFalse(text.contains("1: revenue up"), text);
        assertFalse(out.containsKey("nextOffset"), out.toString());
    }

    @Test
    void aPageWithoutTextIsReportedAsAnError() {
        server.enqueue(
                new MockResponse()
                        .setHeader("Content-Type", "text/html")
                        .setBody("<html><body><script>render()</script></body></html>"));

        Map<String, Object> out = webFetch(1_000_000).fetch(request(url("/app")));

        assertTrue(out.get("error").toString().contains("the page has no text"));
        assertFalse(out.containsKey("text"));
    }

    @Test
    void aByteOrderMarkIsDropped() {
        server.enqueue(
                new MockResponse()
                        .setHeader("Content-Type", "text/plain")
                        .setBody("\uFEFFfirst line\nsecond"));

        Map<String, Object> out = webFetch(1_000_000).fetch(request(url("/bom.txt")));

        assertEquals("first line\nsecond\n", out.get("text"));
    }

    @Test
    void aPageStopsBeforeALineThatWouldMakeItTooLong() {
        server.enqueue(
                new MockResponse()
                        .setHeader("Content-Type", "text/plain")
                        .setBody("a".repeat(7998) + "\n" + "b".repeat(8000) + "\nc"));

        Map<String, Object> out = webFetch(1_000_000).fetch(request(url("/a.txt")));

        assertEquals(7999, out.get("text").toString().length());
        assertEquals(2, out.get("nextOffset"));
    }

    @Test
    void anOffsetPastTheLastLineIsReported() {
        server.enqueue(
                new MockResponse().setHeader("Content-Type", "text/plain").setBody("one\ntwo"));
        WebFetchRequest input = request(url("/b.txt"));
        input.setOffset(50);

        Map<String, Object> out = webFetch(1_000_000).fetch(input);

        assertEquals("offset 50 is past the last line, 2", out.get("error"));
        assertFalse(out.containsKey("text"));
    }

    @Test
    void findIgnoresSpacesAroundTheWords() {
        server.enqueue(
                new MockResponse()
                        .setHeader("Content-Type", "text/plain")
                        .setBody("a\nb\nc\nd\ne\nf\ng\nrevenue grew\nh"));
        WebFetchRequest input = request(url("/r.txt"));
        input.setFind("  revenue growth ");

        Map<String, Object> out = webFetch(1_000_000).fetch(input);

        assertEquals("6: f\n7: g\n8: revenue grew\n9: h\n", out.get("text"));
    }

    @Test
    void findSplitsChineseAndJapaneseWordsOnTheIdeographicSpace() {
        server.enqueue(
                new MockResponse()
                        .setHeader("Content-Type", "text/plain; charset=utf-8")
                        .setBody("前言\n第一章\n第二章\n第三章\n2026年营收增长12%\n结语\n附录\n参考\n索引"));
        WebFetchRequest input = request(url("/r.txt"));
        input.setFind("营收\u3000增长");

        Map<String, Object> out = webFetch(1_000_000).fetch(input);

        assertTrue(out.get("text").toString().contains("5: 2026年营收增长12%"));
        assertFalse(out.get("text").toString().contains("9: 索引"));
    }

    @Test
    void theCharsetInTheContentTypeIsUsed() throws Exception {
        server.enqueue(
                new MockResponse()
                        .setHeader("Content-Type", "text/plain; charset=Shift_JIS")
                        .setBody(new Buffer().write("東京タワーは333メートルです".getBytes("Shift_JIS"))));

        Map<String, Object> out = webFetch(1_000_000).fetch(request(url("/ja.txt")));

        assertEquals("東京タワーは333メートルです\n", out.get("text"));
    }

    @Test
    void anHtmlPageWithoutACharsetHeaderUsesItsOwnDeclaration() throws Exception {
        String html =
                "<html><head><meta charset=\"GBK\"></head><body><p>北京欢迎你</p>"
                        + "<p>서울에 오신 것을 환영합니다</p></body></html>";
        server.enqueue(
                new MockResponse()
                        .setHeader("Content-Type", "text/html")
                        .setBody(new Buffer().write(html.getBytes("GBK"))));
        server.enqueue(
                new MockResponse()
                        .setHeader("Content-Type", "text/html; charset=EUC-KR")
                        .setBody(new Buffer().write("<p>서울에 오신 것을 환영합니다</p>".getBytes("EUC-KR"))));

        Map<String, Object> zh = webFetch(1_000_000).fetch(request(url("/zh.html")));
        Map<String, Object> ko = webFetch(1_000_000).fetch(request(url("/ko.html")));

        assertTrue(zh.get("text").toString().startsWith("北京欢迎你\n"));
        assertEquals("서울에 오신 것을 환영합니다\n", ko.get("text"));
    }

    @Test
    void aRedirectWithoutALocationIsReportedAsSuch() {
        server.enqueue(new MockResponse().setResponseCode(302));

        Map<String, Object> out = webFetch(1_000_000).fetch(request(url("/go")));

        assertTrue(out.get("error").toString().endsWith("redirect without a Location header"));
    }

    @Test
    void aRedirectIsFollowedAndEachHopIsChecked() {
        server.enqueue(new MockResponse().setResponseCode(301).setHeader("Location", "/new"));
        server.enqueue(
                new MockResponse().setHeader("Content-Type", "text/plain").setBody("moved here"));

        Map<String, Object> out = webFetch(1_000_000).fetch(request(url("/old")));

        assertEquals("moved here\n", out.get("text"));
        assertEquals(url("/new"), out.get("url"));
        verify(policy, times(2)).validateWebHost(anyString());
    }

    @Test
    void aRedirectToAFileUrlIsNotFollowed() {
        server.enqueue(
                new MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", "file:///etc/passwd"));

        Map<String, Object> out = webFetch(1_000_000).fetch(request(url("/go")));

        assertEquals(
                "could not fetch " + url("/go") + ": redirected to a URL that is not http or https",
                out.get("error"));
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void aUrlThatIsNotHttpIsNotFetched() {
        Map<String, Object> out = webFetch(1_000_000).fetch(request("file:///etc/passwd"));

        assertEquals(
                "could not fetch file:///etc/passwd: not an http or https URL", out.get("error"));
        assertEquals(0, server.getRequestCount());
    }

    @Test
    void aRedirectToTheMetadataServiceIsRefused() {
        server.enqueue(
                new MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", "http://169.254.169.254/latest/meta-data/"));

        Map<String, Object> out = webFetch(1_000_000).fetch(request(url("/go")));

        String error = out.get("error").toString();
        assertTrue(error.contains("169.254.169.254") && error.contains("blocked"), error);
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void aBlockedAddressIsRefusedWhenTheQueryHasCharactersJavaUriRejects() {
        // OkHttp leaves '|', '{' and '}' in the query as they are, and java.net.URI rejects them.
        // The check must still see the host OkHttp connects to.
        WebFetch webFetch = webFetch(1_000_000);
        for (String url :
                List.of(
                        "http://169.254.169.254/latest/meta-data/?x=|",
                        "http://127.0.0.1:" + server.getPort() + "/admin?x={}")) {
            Map<String, Object> out = webFetch.fetch(request(url));
            assertTrue(out.get("error").toString().contains("blocked"), out.toString());
        }
        assertEquals(0, server.getRequestCount());
    }

    @Test
    void aRedirectToABlockedAddressWithSuchAQueryIsRefused() {
        server.enqueue(
                new MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", "http://169.254.169.254/latest/meta-data/?x=|"));

        Map<String, Object> out = webFetch(1_000_000).fetch(request(url("/go")));

        String error = out.get("error").toString();
        assertTrue(error.contains("169.254.169.254") && error.contains("blocked"), error);
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void pagesWhosePathLooksLikeASystemFileAreFetched() throws Exception {
        // Path rules are for local files; a web page at /security or /dev/... is a normal page.
        List<String> paths = List.of("/org/repo/security", "/dev/blog", "/etc/ssl/guide", "/SAM");
        for (String path : paths) {
            server.enqueue(
                    new MockResponse().setHeader("Content-Type", "text/plain").setBody("ok"));
        }
        WebFetch webFetch = webFetch(1_000_000);
        for (String path : paths) {
            Map<String, Object> out = webFetch.fetch(request(url(path)));
            assertNull(out.get("error"), out.toString());
            assertEquals(path, server.takeRequest().getPath());
        }
    }

    @Test
    void aUrlThePolicyDeniesIsNotFetched() {
        doThrow(new DocumentAccessDeniedException("Access denied: host 'x' is blocked"))
                .when(policy)
                .validateWebHost(anyString());

        Map<String, Object> out = webFetch(1_000_000).fetch(request(url("/x")));

        assertTrue(out.get("error").toString().contains("is blocked"));
        assertEquals(0, server.getRequestCount());
    }

    @Test
    void aHostThatResolvesToTheServerItselfIsRefused() {
        Map<String, Object> out =
                new WebFetch(policy, properties(1_000_000), new WebFetch.NoBlockedAddresses())
                        .fetch(request(url("/x")));

        assertTrue(out.get("error").toString().contains("which is blocked"));
        assertEquals(0, server.getRequestCount());
    }

    @Test
    void aBlockedHostIsRefusedEvenThroughAProxy() throws Exception {
        // The proxy is the mock server. OkHttp hands it the hostname without resolving it, which
        // skips the client's Dns, so only the policy check before each hop refuses 127.0.0.1.
        server.enqueue(
                new MockResponse().setHeader("Content-Type", "text/plain").setBody("via proxy"));
        WebFetch webFetch =
                new WebFetch(policy, properties(1_000_000), new WebFetch.NoBlockedAddresses());
        // An IP address: OkHttp resolves a proxy given by name with the client's Dns too.
        System.setProperty(
                "http.proxyHost", InetAddress.getByName(server.getHostName()).getHostAddress());
        System.setProperty("http.proxyPort", String.valueOf(server.getPort()));
        System.setProperty("http.nonProxyHosts", "");
        try {
            Map<String, Object> refused = webFetch.fetch(request("http://127.0.0.1/admin"));
            assertTrue(refused.get("error").toString().contains("is blocked"), refused.toString());
            assertEquals(0, server.getRequestCount());

            Map<String, Object> fetched = webFetch.fetch(request("http://public.example/"));
            assertEquals("via proxy\n", fetched.get("text"));
            assertEquals(
                    "GET http://public.example/ HTTP/1.1", server.takeRequest().getRequestLine());
        } finally {
            System.clearProperty("http.proxyHost");
            System.clearProperty("http.proxyPort");
            System.clearProperty("http.nonProxyHosts");
        }
    }

    @Test
    void theLoggedUrlHasNoCredentialsOrQuery() {
        assertEquals(
                "http://169.254.169.254/latest/meta-data/",
                WebFetch.forLog(
                        "http://user:secret@169.254.169.254/latest/meta-data/?token=abc#x"));
        assertEquals("(not an http or https URL)", WebFetch.forLog("file:///etc/passwd"));
    }

    @Test
    void settingsOutOfRangeAreRefusedAtStartup() {
        IllegalArgumentException noBytes =
                assertThrows(IllegalArgumentException.class, () -> webFetch(0));
        assertTrue(noBytes.getMessage().contains("conductor.ai.web-fetch.max-bytes"));

        WebFetchProperties negativeTimeout = properties(1_000_000);
        negativeTimeout.setReadTimeout(Duration.ofSeconds(-1));
        IllegalArgumentException timeout =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> new WebFetch(policy, negativeTimeout, Dns.SYSTEM));
        assertTrue(timeout.getMessage().contains("conductor.ai.web-fetch.read-timeout"));

        WebFetchProperties noTimeout = properties(1_000_000);
        noTimeout.setCallTimeout(Duration.ZERO);
        assertDoesNotThrow(() -> new WebFetch(policy, noTimeout, Dns.SYSTEM));
    }

    @Test
    void anHttpErrorAndABinaryPageAreReportedAsErrors() {
        server.enqueue(new MockResponse().setResponseCode(404));
        server.enqueue(
                new MockResponse()
                        .setHeader("Content-Type", "image/png")
                        .setBody(new Buffer().write(new byte[] {1, 2, 3})));

        assertEquals(
                "could not fetch " + url("/a") + ": HTTP 404",
                webFetch(1_000_000).fetch(request(url("/a"))).get("error"));
        assertTrue(
                webFetch(1_000_000)
                        .fetch(request(url("/b")))
                        .get("error")
                        .toString()
                        .endsWith("image/png is not text"));
    }

    @Test
    void aResponseWithoutAContentTypeIsReportedAsSuch() {
        server.enqueue(new MockResponse().setBody("some bytes"));

        assertEquals(
                "could not fetch " + url("/a") + ": the response has no content type",
                webFetch(1_000_000).fetch(request(url("/a"))).get("error"));
    }

    @Test
    void onlyTheStartOfAPageLargerThanTheLimitIsRead() {
        server.enqueue(
                new MockResponse()
                        .setHeader("Content-Type", "text/plain")
                        .setBody("0123456789".repeat(10)));

        Map<String, Object> out = webFetch(25).fetch(request(url("/big")));

        assertEquals("0123456789012345678901234\n", out.get("text"));
        assertTrue(out.get("note").toString().contains("25 bytes"));
    }
}
