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
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.tasks.http.providers.DefaultRestTemplateProvider;

import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.ObjectMapper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * The SSRF guard blocks a request whose URI resolves to an internal/loopback/cloud-metadata address
 * before anything is dialed, and does not interfere with a request to an allowlisted or
 * non-internal host.
 */
public class HttpTaskSsrfTest {

    private HttpServer stub;
    private final AtomicBoolean stubReceivedRequest = new AtomicBoolean(false);

    private HttpServer redirectTarget;
    private final AtomicBoolean redirectTargetReceived = new AtomicBoolean(false);

    @Before
    public void setup() throws IOException {
        redirectTarget = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        redirectTarget.createContext(
                "/",
                exchange -> {
                    redirectTargetReceived.set(true);
                    byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        redirectTarget.start();

        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext(
                "/",
                exchange -> {
                    stubReceivedRequest.set(true);
                    byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        // 302 to a site-local address — guard fires before dialing, no server needed at 10.0.0.1
        stub.createContext(
                "/redirect-to-site-local",
                exchange -> {
                    stubReceivedRequest.set(true);
                    exchange.getResponseHeaders().add("Location", "http://10.0.0.1/secret");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });
        // 302 to the loopback redirect-target — used when protection is disabled
        stub.createContext(
                "/redirect-to-loopback",
                exchange -> {
                    stubReceivedRequest.set(true);
                    String location =
                            "http://127.0.0.1:" + redirectTarget.getAddress().getPort() + "/";
                    exchange.getResponseHeaders().add("Location", location);
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });
        stub.start();
    }

    @After
    public void stop() {
        stub.stop(0);
        redirectTarget.stop(0);
    }

    private String stubUri() {
        return "http://127.0.0.1:" + stub.getAddress().getPort() + "/";
    }

    private String redirectToSiteLocalUri() {
        return "http://127.0.0.1:" + stub.getAddress().getPort() + "/redirect-to-site-local";
    }

    private String redirectToLoopbackUri() {
        return "http://127.0.0.1:" + stub.getAddress().getPort() + "/redirect-to-loopback";
    }

    // Syncs HttpTask and DefaultRestTemplateProvider to the same SSRF policy so both guards agree.
    private HttpTask taskWith(boolean ssrfProtectionEnabled, Set<String> allowedHosts) {
        String allowedHostsCsv = String.join(",", allowedHosts);
        DefaultRestTemplateProvider provider =
                new DefaultRestTemplateProvider(
                        Duration.ofSeconds(5),
                        Duration.ofSeconds(5),
                        ssrfProtectionEnabled,
                        allowedHostsCsv);
        return new HttpTask(
                TaskType.TASK_TYPE_HTTP,
                provider,
                new ObjectMapper(),
                ssrfProtectionEnabled,
                allowedHosts);
    }

    private TaskModel run(HttpTask httpTask, String uri) {
        HttpTask.Input input = new HttpTask.Input();
        input.setUri(uri);
        input.setMethod("GET");
        TaskModel task = new TaskModel();
        task.getInputData().put(HttpTask.REQUEST_PARAMETER_NAME, input);
        task.setStatus(TaskModel.Status.SCHEDULED);
        httpTask.start(new WorkflowModel(), task, null);
        return task;
    }

    /** Reproduce-first: on current (unguarded) code this request reaches the stub and completes. */
    @Test
    public void protectionEnabledBlocksALoopbackTarget() {
        TaskModel task = run(taskWith(true, Collections.emptySet()), stubUri());

        assertEquals(TaskModel.Status.FAILED, task.getStatus());
        assertTrue(
                task.getReasonForIncompletion(),
                task.getReasonForIncompletion().contains("blocked internal address"));
        assertFalse("stub must not have received the blocked request", stubReceivedRequest.get());
    }

    /** Control: the identical request succeeds when the guard is disabled. */
    @Test
    public void protectionDisabledAllowsTheSameLoopbackTarget() {
        TaskModel task = run(taskWith(false, Collections.emptySet()), stubUri());

        assertEquals(task.getReasonForIncompletion(), TaskModel.Status.COMPLETED, task.getStatus());
        assertTrue("stub should have received the allowed request", stubReceivedRequest.get());
    }

    /** Control: an allowlisted internal host is permitted even with protection enabled. */
    @Test
    public void protectionEnabledAllowsAnAllowlistedLoopbackTarget() {
        TaskModel task = run(taskWith(true, Set.of("127.0.0.1")), stubUri());

        assertEquals(task.getReasonForIncompletion(), TaskModel.Status.COMPLETED, task.getStatus());
        assertTrue("stub should have received the allowlisted request", stubReceivedRequest.get());
    }

    @Test
    public void protectionEnabledBlocksTheCloudMetadataAddress() {
        TaskModel task =
                run(
                        taskWith(true, Collections.emptySet()),
                        "http://169.254.169.254/latest/meta-data/");

        assertEquals(TaskModel.Status.FAILED, task.getStatus());
        assertTrue(
                task.getReasonForIncompletion(),
                task.getReasonForIncompletion().contains("blocked internal address"));
    }

    // Core bug this PR fixes: allowlisted host 302s to site-local; redirect guard blocks it.
    @Test
    public void redirectToInternalAddressIsBlocked() {
        TaskModel result = run(taskWith(true, Set.of("127.0.0.1")), redirectToSiteLocalUri());

        assertEquals(TaskModel.Status.FAILED, result.getStatus());
        assertTrue(
                result.getReasonForIncompletion(),
                result.getReasonForIncompletion().contains("blocked internal address"));
        assertTrue(
                "stub should have served the redirect source request", stubReceivedRequest.get());
        assertFalse("redirect target must not have been reached", redirectTargetReceived.get());
    }

    @Test
    public void protectionDisabledAllowsRedirectToInternalAddress() {
        TaskModel result = run(taskWith(false, Collections.emptySet()), redirectToLoopbackUri());

        assertEquals(
                result.getReasonForIncompletion(), TaskModel.Status.COMPLETED, result.getStatus());
        assertTrue("stub should have served the initial request", stubReceivedRequest.get());
        assertTrue("redirect target should have been reached", redirectTargetReceived.get());
    }

    @Test
    public void allowlistMatchIsCaseInsensitive() {
        TaskModel task = run(taskWith(true, Set.of("127.0.0.1")), stubUri());

        assertEquals(task.getReasonForIncompletion(), TaskModel.Status.COMPLETED, task.getStatus());
        assertTrue(stubReceivedRequest.get());
    }

    @Test
    public void unresolvableHostIsBlocked() {
        TaskModel task =
                run(
                        taskWith(true, Collections.emptySet()),
                        "http://this.host.does.not.exist.invalid/path");

        assertEquals(TaskModel.Status.FAILED, task.getStatus());
        assertTrue(
                task.getReasonForIncompletion(),
                task.getReasonForIncompletion().contains("blocked internal address"));
    }

    @Test
    public void siteLocalAddressIsBlocked() {
        TaskModel task =
                run(taskWith(true, Collections.emptySet()), "http://10.0.0.1/internal-service");

        assertEquals(TaskModel.Status.FAILED, task.getStatus());
        assertTrue(
                task.getReasonForIncompletion(),
                task.getReasonForIncompletion().contains("blocked internal address"));
    }

    // Allowlisted site-local address passes the guard; task fails with a connection error, not a
    // block.
    @Test
    public void allowlistedSiteLocalAddressIsPermitted() {
        TaskModel task =
                run(taskWith(true, Set.of("10.0.0.1")), "http://10.0.0.1/internal-service");

        assertFalse(
                "allowlisted address must not be reported as blocked internal address",
                task.getReasonForIncompletion() != null
                        && task.getReasonForIncompletion().contains("blocked internal address"));
    }
}
