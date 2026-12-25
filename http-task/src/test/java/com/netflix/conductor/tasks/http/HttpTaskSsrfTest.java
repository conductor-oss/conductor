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
package com.netflix.conductor.tasks.http;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.web.client.RestTemplate;

import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.tasks.http.providers.DefaultRestTemplateProvider;
import com.netflix.conductor.tasks.http.providers.RestTemplateProvider;

import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.ObjectMapper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class HttpTaskSsrfTest {

    private static HttpServer server;
    private static int serverPort;
    private static final AtomicInteger okHits = new AtomicInteger();
    private static final AtomicInteger redirectHits = new AtomicInteger();

    private static final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeClass
    public static void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverPort = server.getAddress().getPort();

        server.createContext(
                "/ok",
                exchange -> {
                    okHits.incrementAndGet();
                    byte[] response = "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, response.length);
                    exchange.getResponseBody().write(response);
                    exchange.close();
                });

        server.createContext(
                "/redirect-to-metadata",
                exchange -> {
                    redirectHits.incrementAndGet();
                    exchange.getResponseHeaders()
                            .add("Location", "http://169.254.169.254/latest/meta-data/");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });

        server.start();
    }

    @AfterClass
    public static void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    private TaskModel executeTask(HttpTask httpTask, String uri) {
        HttpTask.Input input = new HttpTask.Input();
        input.setUri(uri);
        input.setMethod("GET");
        TaskModel task = new TaskModel();
        task.getInputData().put(HttpTask.REQUEST_PARAMETER_NAME, input);
        task.setStatus(TaskModel.Status.SCHEDULED);

        httpTask.start(
                new WorkflowModel(),
                task,
                mock(com.netflix.conductor.core.execution.WorkflowExecutor.class));
        return task;
    }

    @Test
    public void testDefaultPolicyBlocksSsrfTargets() {
        HttpTask defaultTask =
                new HttpTask(
                        new DefaultRestTemplateProvider(
                                Duration.ofSeconds(2), Duration.ofSeconds(2)),
                        objectMapper);

        String[] blockedUris = {
            "http://169.254.169.254/latest/meta-data/",
            "http://2852039166/",
            "http://[::ffff:169.254.169.254]/",
            "http://[::ffff:169.254.169.254]/latest/meta-data/",
            "http://[fd00:ec2::254]/",
            "http://[64:ff9b::a9fe:a9fe]/",
            "http://[2002:a9fe:a9fe::]/",
            "http://[::169.254.169.254]/",
            "http://metadata.google.internal/",
            "http://metadata/",
            "http://100.100.100.200/",
            "http://127.0.0.1:" + serverPort + "/ok",
            "http://localhost:" + serverPort + "/ok",
            "http://10.0.0.1/",
            "http://172.16.0.1/",
            "http://192.168.1.1/",
            "http://[::1]/",
            "http://[fe80::1]/",
            "http://[fc00::1]/",
            "file:///etc/passwd",
            "ftp://example.com/file",
            "gopher://example.com/",
            "http://user:pass@example.com/",
            "http://0.0.0.0/",
            "http://[::]/",
            "http://224.0.0.1/",
            "http://240.0.0.1/"
        };

        int okHitsBefore = okHits.get();
        for (String uri : blockedUris) {
            TaskModel task = executeTask(defaultTask, uri);
            assertEquals(
                    "Task should fail for URI: " + uri, TaskModel.Status.FAILED, task.getStatus());
            String reason = task.getReasonForIncompletion();
            assertNotNull("Reason for incompletion should not be null for URI: " + uri, reason);
            assertTrue(
                    "Reason should contain 'Blocked SSRF target' for URI: "
                            + uri
                            + " but was: "
                            + reason,
                    reason.contains("Blocked SSRF target"));
        }
        assertEquals(
                "Blocked loopback endpoint must not be contacted under default policy",
                okHitsBefore,
                okHits.get());
    }

    @Test
    public void testRedirectToMetadataIsBlocked() {
        // Even when private networks are allowed (so reaching 127.0.0.1 succeeds),
        // redirecting to metadata 169.254.169.254 MUST be blocked!
        HttpTask privateTask =
                new HttpTask(
                        new DefaultRestTemplateProvider(
                                Duration.ofSeconds(2),
                                Duration.ofSeconds(2),
                                HttpTaskUrlValidator.allowPrivateNetworks()),
                        objectMapper,
                        HttpTaskUrlValidator.allowPrivateNetworks());

        int redirectHitsBefore = redirectHits.get();
        TaskModel task =
                executeTask(
                        privateTask, "http://127.0.0.1:" + serverPort + "/redirect-to-metadata");
        assertEquals(
                "Task should fail on redirect to metadata",
                TaskModel.Status.FAILED,
                task.getStatus());
        assertEquals(
                "Redirect endpoint should have been contacted once before blocking redirect target",
                redirectHitsBefore + 1,
                redirectHits.get());
        String reason = task.getReasonForIncompletion();
        assertNotNull(reason);
        assertTrue(
                "Reason should contain 'Blocked SSRF target' on redirect, got: " + reason,
                reason.contains("Blocked SSRF target"));
    }

    @Test
    public void testValidateAndSanitizePreservesEncoding() {
        HttpTaskUrlValidator validator = HttpTaskUrlValidator.defaultPolicy();
        String original = "https://example.com/api/v1/items?a=1%202&b=%7Bkey%7D";
        URI sanitized = validator.validateAndSanitize(original);

        assertEquals(original, sanitized.toString());
        assertEquals("/api/v1/items", sanitized.getRawPath());
        assertEquals("a=1%202&b=%7Bkey%7D", sanitized.getRawQuery());
    }

    @Test
    public void testAllowPrivateNetworksOptIn() {
        HttpTask privateTask =
                new HttpTask(
                        new DefaultRestTemplateProvider(
                                Duration.ofSeconds(2),
                                Duration.ofSeconds(2),
                                HttpTaskUrlValidator.allowPrivateNetworks()),
                        objectMapper,
                        HttpTaskUrlValidator.allowPrivateNetworks());

        // Private network call to local server should succeed
        int okHitsBefore = okHits.get();
        TaskModel task = executeTask(privateTask, "http://127.0.0.1:" + serverPort + "/ok");
        assertEquals(task.getReasonForIncompletion(), TaskModel.Status.COMPLETED, task.getStatus());
        assertEquals(okHitsBefore + 1, okHits.get());
        Object responseObj = task.getOutputData().get("response");
        assertTrue("Expected response map in task output", responseObj instanceof Map);
        assertEquals(200, ((Map<?, ?>) responseObj).get("statusCode"));

        // Cloud metadata must STILL be blocked
        TaskModel metadataTask =
                executeTask(privateTask, "http://169.254.169.254/latest/meta-data/");
        assertEquals(TaskModel.Status.FAILED, metadataTask.getStatus());
        assertTrue(
                metadataTask.getReasonForIncompletion() != null
                        && metadataTask.getReasonForIncompletion().contains("Blocked SSRF target"));

        TaskModel decimalMetadataTask = executeTask(privateTask, "http://2852039166/");
        assertEquals(TaskModel.Status.FAILED, decimalMetadataTask.getStatus());
        assertTrue(
                decimalMetadataTask.getReasonForIncompletion() != null
                        && decimalMetadataTask
                                .getReasonForIncompletion()
                                .contains("Blocked SSRF target"));

        TaskModel awsIpv6MetadataTask = executeTask(privateTask, "http://[fd00:ec2::254]/");
        assertEquals(TaskModel.Status.FAILED, awsIpv6MetadataTask.getStatus());
        assertTrue(
                awsIpv6MetadataTask.getReasonForIncompletion() != null
                        && awsIpv6MetadataTask
                                .getReasonForIncompletion()
                                .contains("Blocked SSRF target"));
    }

    @Test
    public void testWithAllowedHostsOptIn() {
        HttpTask allowedHostsTask =
                new HttpTask(
                        new DefaultRestTemplateProvider(
                                Duration.ofSeconds(2),
                                Duration.ofSeconds(2),
                                HttpTaskUrlValidator.withAllowedHosts(List.of("127.0.0.1"))),
                        objectMapper,
                        HttpTaskUrlValidator.withAllowedHosts(List.of("127.0.0.1")));

        // 127.0.0.1 is in allowedHosts, should succeed
        TaskModel task = executeTask(allowedHostsTask, "http://127.0.0.1:" + serverPort + "/ok");
        assertEquals(task.getReasonForIncompletion(), TaskModel.Status.COMPLETED, task.getStatus());

        // 10.0.0.1 is not in allowedHosts, should be blocked
        TaskModel blockedTask = executeTask(allowedHostsTask, "http://10.0.0.1/");
        assertEquals(TaskModel.Status.FAILED, blockedTask.getStatus());
        assertTrue(blockedTask.getReasonForIncompletion().contains("Blocked SSRF target"));

        // Cloud metadata remains blocked even if someone attempted to allow it
        HttpTask metadataAttempt =
                new HttpTask(
                        new DefaultRestTemplateProvider(
                                Duration.ofSeconds(2),
                                Duration.ofSeconds(2),
                                HttpTaskUrlValidator.withAllowedHosts(List.of("169.254.169.254"))),
                        objectMapper,
                        HttpTaskUrlValidator.withAllowedHosts(List.of("169.254.169.254")));
        TaskModel metadataTask =
                executeTask(metadataAttempt, "http://169.254.169.254/latest/meta-data/");
        assertEquals(TaskModel.Status.FAILED, metadataTask.getStatus());
        assertTrue(metadataTask.getReasonForIncompletion().contains("Blocked SSRF target"));
    }

    @Test
    public void testWildcardAllowedHosts() {
        HttpTaskUrlValidator validator =
                HttpTaskUrlValidator.withAllowedHosts(List.of("*.internal.domain"));

        URI allowedUri = validator.validateAndSanitize("http://service.internal.domain/api");
        assertEquals("http://service.internal.domain/api", allowedUri.toString());

        try {
            validator.validateAndSanitize("http://other.domain/api");
            fail("Expected other.domain to be blocked");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("Blocked SSRF target"));
        }
    }

    @Test
    public void testInvalidPortAndMissingHost() {
        HttpTaskUrlValidator validator = HttpTaskUrlValidator.defaultPolicy();

        try {
            validator.validateAndSanitize("http://example.com:0/api");
            fail("Port 0 should be blocked");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("Blocked SSRF target"));
        }

        try {
            validator.validateAndSanitize("http://example.com:65536/api");
            fail("Port 65536 should be blocked");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("Blocked SSRF target"));
        }

        try {
            validator.validateAndSanitize("http:///path");
            fail("Missing host should be blocked");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("Blocked SSRF target"));
        }
    }

    @Test
    public void testValidateResolvedAddressesBlocksBlockedTargets() throws Exception {
        HttpTaskUrlValidator validator = HttpTaskUrlValidator.defaultPolicy();

        // 169.254.169.254 must be blocked
        try {
            validator.validateResolvedAddresses(
                    "metadata.attacker.com",
                    new InetAddress[] {InetAddress.getByName("169.254.169.254")});
            fail("Expected DNS resolution to 169.254.169.254 to be blocked");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("Blocked SSRF target"));
        }

        // Loopback 127.0.0.1 must be blocked under default policy
        try {
            validator.validateResolvedAddresses(
                    "rebind.attacker.com", new InetAddress[] {InetAddress.getByName("127.0.0.1")});
            fail("Expected DNS resolution to 127.0.0.1 to be blocked under default policy");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("Blocked SSRF target"));
        }

        // IPv4-mapped IPv6 literals must be rejected directly by validateAndSanitize
        // without relying on DNS resolution (Java returns Inet4Address for ::ffff:x.x.x.x).
        String[] mappedUris = {"http://[::ffff:169.254.169.254]/", "http://[::ffff:127.0.0.1]/"};
        for (String mappedUri : mappedUris) {
            try {
                validator.validateAndSanitize(mappedUri);
                fail("Expected validateAndSanitize to block " + mappedUri);
            } catch (IllegalArgumentException e) {
                assertTrue(e.getMessage().contains("Blocked SSRF target"));
            }
        }

        // Public IP should pass
        validator.validateResolvedAddresses(
                "example.com", new InetAddress[] {InetAddress.getByName("93.184.216.34")});

        // Loopback should pass when allowPrivateNetworks is true
        HttpTaskUrlValidator privateValidator = HttpTaskUrlValidator.allowPrivateNetworks();
        privateValidator.validateResolvedAddresses(
                "localhost", new InetAddress[] {InetAddress.getByName("127.0.0.1")});
    }

    @Test
    public void testFromEnvironmentConfiguration() {
        Environment env = mock(Environment.class);
        when(env.getProperty("conductor.tasks.http.allow-private-networks", "false"))
                .thenReturn("true");
        when(env.getProperty("conductor.tasks.http.allowed-hosts"))
                .thenReturn("internal.corp, trusted.net");

        HttpTaskUrlValidator validator = HttpTaskUrlValidator.fromEnvironment(env);
        assertTrue(validator.isAllowPrivateNetworks());

        URI uri1 = validator.validateAndSanitize("http://internal.corp/api");
        assertEquals("http://internal.corp/api", uri1.toString());

        URI uri2 = validator.validateAndSanitize("http://trusted.net/api");
        assertEquals("http://trusted.net/api", uri2.toString());

        try {
            validator.validateAndSanitize("http://unlisted.corp/api");
            fail("Expected unlisted host to be blocked when allowed-hosts is configured");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("Blocked SSRF target"));
        }
    }

    private static StandardEnvironment envWith(Map<String, Object> props) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", props));
        return env;
    }

    private static void assertSanitizeBlocked(HttpTaskUrlValidator validator, String uri) {
        try {
            URI out = validator.validateAndSanitize(uri);
            fail("Expected validateAndSanitize to block '" + uri + "', but returned: " + out);
        } catch (IllegalArgumentException e) {
            assertNotNull(e.getMessage());
            assertTrue(
                    "Expected 'Blocked SSRF target' for '" + uri + "', got: " + e.getMessage(),
                    e.getMessage().contains("Blocked SSRF target"));
        }
    }

    private static void assertResolvedBlocked(
            HttpTaskUrlValidator validator, String host, InetAddress[] addrs) {
        try {
            validator.validateResolvedAddresses(host, addrs);
            fail("Expected validateResolvedAddresses to block '" + host + "'");
        } catch (IllegalArgumentException e) {
            assertNotNull(e.getMessage());
            assertTrue(
                    "Expected 'Blocked SSRF target' for '" + host + "', got: " + e.getMessage(),
                    e.getMessage().contains("Blocked SSRF target"));
        }
    }

    @Test
    public void testAiAllowedOriginsEnforcesExactPortAndScheme() throws IOException {
        // Default-port origin http://127.0.0.1:80 permits only http on port 80, not arbitrary ports
        // or https.
        StandardEnvironment envDefaultPort =
                envWith(
                        Map.of(
                                "conductor.ai.outbound.allow-private-networks", "true",
                                "conductor.ai.outbound.allowed-origins", "http://127.0.0.1:80"));
        DefaultRestTemplateProvider providerDefaultPort =
                new DefaultRestTemplateProvider(
                        Duration.ofSeconds(2), Duration.ofSeconds(2), envDefaultPort);
        HttpTask taskDefaultPort = new HttpTask(providerDefaultPort, objectMapper, envDefaultPort);
        HttpTaskUrlValidator validatorDefaultPort = taskDefaultPort.getUrlValidator();

        assertEquals(
                "http://127.0.0.1/ok",
                validatorDefaultPort.validateAndSanitize("http://127.0.0.1/ok").toString());
        assertEquals(
                "http://127.0.0.1:80/ok",
                validatorDefaultPort.validateAndSanitize("http://127.0.0.1:80/ok").toString());

        assertSanitizeBlocked(validatorDefaultPort, "http://127.0.0.1:" + serverPort + "/ok");
        assertSanitizeBlocked(validatorDefaultPort, "https://127.0.0.1/ok");
        assertSanitizeBlocked(validatorDefaultPort, "https://127.0.0.1:80/ok");

        int okHitsBefore = okHits.get();
        TaskModel crossPortTask =
                executeTask(taskDefaultPort, "http://127.0.0.1:" + serverPort + "/ok");
        assertEquals(TaskModel.Status.FAILED, crossPortTask.getStatus());
        assertNotNull(crossPortTask.getReasonForIncompletion());
        assertTrue(crossPortTask.getReasonForIncompletion().contains("Blocked SSRF target"));
        assertEquals(okHitsBefore, okHits.get());

        // Explicit non-default port origin permits exact match and blocks other ports, schemes,
        // and cross-port 302 redirects on both IP and hostname origins.
        HttpServer allowedOriginServer =
                HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        HttpServer forbiddenServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger allowedOriginHits = new AtomicInteger();
        AtomicInteger forbiddenHits = new AtomicInteger();
        int allowedPort = allowedOriginServer.getAddress().getPort();
        int forbiddenPort = forbiddenServer.getAddress().getPort();
        allowedOriginServer.createContext(
                "/ok",
                exchange -> {
                    allowedOriginHits.incrementAndGet();
                    byte[] resp = "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, resp.length);
                    exchange.getResponseBody().write(resp);
                    exchange.close();
                });
        allowedOriginServer.createContext(
                "/redirect-cross-port",
                exchange -> {
                    exchange.getResponseHeaders()
                            .add("Location", "http://localhost:" + forbiddenPort + "/secret");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });
        forbiddenServer.createContext(
                "/secret",
                exchange -> {
                    forbiddenHits.incrementAndGet();
                    byte[] resp = "{\"secret\":\"leaked\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, resp.length);
                    exchange.getResponseBody().write(resp);
                    exchange.close();
                });
        allowedOriginServer.start();
        forbiddenServer.start();
        try {
            StandardEnvironment envExplicitPort =
                    envWith(
                            Map.of(
                                    "conductor.ai.outbound.allow-private-networks",
                                    "true",
                                    "conductor.ai.outbound.allowed-origins",
                                    "http://127.0.0.1:"
                                            + allowedPort
                                            + ",http://localhost:"
                                            + allowedPort));
            DefaultRestTemplateProvider providerExplicitPort =
                    new DefaultRestTemplateProvider(
                            Duration.ofSeconds(2), Duration.ofSeconds(2), envExplicitPort);
            HttpTask taskExplicitPort =
                    new HttpTask(providerExplicitPort, objectMapper, envExplicitPort);

            TaskModel allowedIpTask =
                    executeTask(taskExplicitPort, "http://127.0.0.1:" + allowedPort + "/ok");
            assertEquals(
                    allowedIpTask.getReasonForIncompletion(),
                    TaskModel.Status.COMPLETED,
                    allowedIpTask.getStatus());
            assertEquals(1, allowedOriginHits.get());
            assertEquals(
                    200,
                    ((Map<?, ?>) allowedIpTask.getOutputData().get("response")).get("statusCode"));

            TaskModel allowedHostTask =
                    executeTask(taskExplicitPort, "http://localhost:" + allowedPort + "/ok");
            assertEquals(
                    allowedHostTask.getReasonForIncompletion(),
                    TaskModel.Status.COMPLETED,
                    allowedHostTask.getStatus());
            assertEquals(2, allowedOriginHits.get());

            TaskModel blockedOtherPortIp =
                    executeTask(taskExplicitPort, "http://127.0.0.1:" + forbiddenPort + "/secret");
            assertEquals(TaskModel.Status.FAILED, blockedOtherPortIp.getStatus());
            assertTrue(
                    blockedOtherPortIp.getReasonForIncompletion().contains("Blocked SSRF target"));

            TaskModel blockedOtherPortHost =
                    executeTask(taskExplicitPort, "http://localhost:" + forbiddenPort + "/secret");
            assertEquals(TaskModel.Status.FAILED, blockedOtherPortHost.getStatus());
            assertTrue(
                    blockedOtherPortHost
                            .getReasonForIncompletion()
                            .contains("Blocked SSRF target"));

            TaskModel blockedCrossSchemeHost =
                    executeTask(taskExplicitPort, "https://localhost:" + allowedPort + "/secret");
            assertEquals(TaskModel.Status.FAILED, blockedCrossSchemeHost.getStatus());
            assertTrue(
                    blockedCrossSchemeHost
                            .getReasonForIncompletion()
                            .contains("Blocked SSRF target"));

            TaskModel blockedRedirectCrossPort =
                    executeTask(
                            taskExplicitPort,
                            "http://localhost:" + allowedPort + "/redirect-cross-port");
            assertEquals(TaskModel.Status.FAILED, blockedRedirectCrossPort.getStatus());
            assertTrue(
                    blockedRedirectCrossPort
                            .getReasonForIncompletion()
                            .contains("Blocked SSRF target"));
            assertEquals(0, forbiddenHits.get());
        } finally {
            allowedOriginServer.stop(0);
            forbiddenServer.stop(0);
        }
    }

    @Test
    public void testValidateResolvedAddressesRequiresActiveMatchingOriginScope() throws Exception {
        StandardEnvironment env =
                envWith(
                        Map.of(
                                "conductor.ai.outbound.allow-private-networks", "true",
                                "conductor.ai.outbound.allowed-origins",
                                        "http://ai-local.corp:9090"));
        HttpTaskUrlValidator validator = HttpTaskUrlValidator.fromEnvironment(env);
        InetAddress[] loopback = new InetAddress[] {InetAddress.getByName("127.0.0.1")};

        // Direct call without an active hop scope must not bypass private-network restrictions.
        assertResolvedBlocked(validator, "ai-local.corp", loopback);

        // Wrong port in active hop scope must be blocked.
        try (HttpTaskUrlValidator.OriginScope ignored =
                validator.openOriginScope("http", "ai-local.corp", 9091)) {
            assertResolvedBlocked(validator, "ai-local.corp", loopback);
        }

        // Wrong scheme in active hop scope must be blocked.
        try (HttpTaskUrlValidator.OriginScope ignored =
                validator.openOriginScope("https", "ai-local.corp", 9090)) {
            assertResolvedBlocked(validator, "ai-local.corp", loopback);
        }

        // Nested redirect hop scope (innermost wins) must block cross-port redirect even when outer
        // hop was allowlisted.
        try (HttpTaskUrlValidator.OriginScope outer =
                validator.openOriginScope("http", "ai-local.corp", 9090)) {
            validator.validateResolvedAddresses("ai-local.corp", loopback);
            try (HttpTaskUrlValidator.OriginScope inner =
                    validator.openOriginScope("http", "ai-local.corp", 9091)) {
                assertResolvedBlocked(validator, "ai-local.corp", loopback);
            }
            // Outer scope is restored after inner closes.
            validator.validateResolvedAddresses("ai-local.corp", loopback);
        }

        // After all scopes close, ThreadLocal is cleared and direct call is blocked again.
        assertResolvedBlocked(validator, "ai-local.corp", loopback);
    }

    @Test
    public void testTrailingDotFqdnCanonicalizationBlocksMetadataAndLocalhost() throws Exception {
        HttpTaskUrlValidator defaultValidator = HttpTaskUrlValidator.defaultPolicy();
        HttpTaskUrlValidator privateValidator = HttpTaskUrlValidator.allowPrivateNetworks();
        HttpTaskUrlValidator allowedMetaValidator =
                HttpTaskUrlValidator.withAllowedHosts(
                        List.of(
                                "metadata.google.internal",
                                "metadata.google.internal.",
                                "metadata",
                                "metadata."));

        for (String uri :
                List.of(
                        "http://metadata.google.internal./computeMetadata/v1/",
                        "http://compute.metadata.google.internal./computeMetadata/v1/",
                        "http://metadata./",
                        "http://sub.metadata./",
                        "http://./",
                        "http://../",
                        "http://.example.com/",
                        "http://a..b.com/")) {
            assertSanitizeBlocked(defaultValidator, uri);
            assertSanitizeBlocked(privateValidator, uri);
            assertSanitizeBlocked(allowedMetaValidator, uri);
        }

        InetAddress[] loopback = new InetAddress[] {InetAddress.getByName("127.0.0.1")};
        assertResolvedBlocked(privateValidator, "metadata.google.internal.", loopback);
        assertResolvedBlocked(privateValidator, "metadata.google.internal", loopback);
        assertResolvedBlocked(privateValidator, "metadata.", loopback);
        assertResolvedBlocked(defaultValidator, "localhost.", loopback);
        assertResolvedBlocked(defaultValidator, ".", loopback);

        assertSanitizeBlocked(defaultValidator, "http://localhost./");
        assertSanitizeBlocked(defaultValidator, "http://sub.localhost./");

        // End-to-end HttpTask checks under defaultPolicy with both custom and default providers.
        int okHitsBefore = okHits.get();
        RestTemplateProvider customProvider = input -> new RestTemplate();
        HttpTask customTask = new HttpTask(customProvider, objectMapper);
        TaskModel customLocalhostDot =
                executeTask(customTask, "http://localhost.:" + serverPort + "/ok");
        assertEquals(TaskModel.Status.FAILED, customLocalhostDot.getStatus());
        assertTrue(customLocalhostDot.getReasonForIncompletion().contains("Blocked SSRF target"));

        HttpTask defaultTask =
                new HttpTask(
                        new DefaultRestTemplateProvider(
                                Duration.ofSeconds(2), Duration.ofSeconds(2)),
                        objectMapper);
        TaskModel defaultLocalhostDot =
                executeTask(defaultTask, "http://localhost.:" + serverPort + "/ok");
        assertEquals(TaskModel.Status.FAILED, defaultLocalhostDot.getStatus());
        assertTrue(defaultLocalhostDot.getReasonForIncompletion().contains("Blocked SSRF target"));
        assertEquals(okHitsBefore, okHits.get());

        // Contrasting controls: public rooted FQDN preserves query encoding and canonicalizes host.
        assertEquals(
                "https://example.com/api/v1/items?a=1%202",
                defaultValidator
                        .validateAndSanitize("https://example.com./api/v1/items?a=1%202")
                        .toString());

        HttpTaskUrlValidator corpAllowed =
                HttpTaskUrlValidator.withAllowedHosts(List.of("trusted.corp", "*.svc.corp"));
        assertEquals(
                "https://trusted.corp/v1",
                corpAllowed.validateAndSanitize("https://trusted.corp./v1").toString());
        assertEquals(
                "https://api.svc.corp/v1",
                corpAllowed.validateAndSanitize("https://api.svc.corp./v1").toString());

        // Under allowPrivateNetworks(), localhost. succeeds while metadata.google.internal. fails.
        HttpTask privateTask =
                new HttpTask(
                        new DefaultRestTemplateProvider(
                                Duration.ofSeconds(2), Duration.ofSeconds(2), privateValidator),
                        objectMapper,
                        privateValidator);
        TaskModel allowedLocalhostDot =
                executeTask(privateTask, "http://localhost.:" + serverPort + "/ok");
        assertEquals(
                allowedLocalhostDot.getReasonForIncompletion(),
                TaskModel.Status.COMPLETED,
                allowedLocalhostDot.getStatus());
        assertEquals(
                200,
                ((Map<?, ?>) allowedLocalhostDot.getOutputData().get("response"))
                        .get("statusCode"));

        TaskModel blockedMetaDot =
                executeTask(
                        privateTask,
                        "http://metadata.google.internal.:" + serverPort + "/computeMetadata/v1/");
        assertEquals(TaskModel.Status.FAILED, blockedMetaDot.getStatus());
        assertTrue(blockedMetaDot.getReasonForIncompletion().contains("Blocked SSRF target"));
    }
}
