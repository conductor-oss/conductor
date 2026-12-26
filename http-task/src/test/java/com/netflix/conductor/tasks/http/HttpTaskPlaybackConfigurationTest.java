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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.tasks.http.providers.DefaultRestTemplateProvider;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.ObjectMapper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Exercises the playback fixture exception through the production Spring constructors. A configured
 * private origin may be called only with the explicit opt-in; other private targets, including a
 * redirect destination and cloud metadata, stay blocked before the target can receive a request.
 */
public class HttpTaskPlaybackConfigurationTest {

    private HttpServer fixture;
    private HttpServer redirectTarget;
    private final AtomicInteger fixtureRequests = new AtomicInteger();
    private final AtomicInteger redirectTargetRequests = new AtomicInteger();

    @Before
    public void startServers() throws IOException {
        fixture = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fixture.createContext("/", this::respondFromFixture);
        fixture.start();

        redirectTarget = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        redirectTarget.createContext("/", this::respondFromRedirectTarget);
        redirectTarget.start();
    }

    @After
    public void stopServers() {
        fixture.stop(0);
        redirectTarget.stop(0);
    }

    @Test
    public void configuredPlaybackFixtureWithPrivateNetworkOptInCompletes() {
        try (AnnotationConfigApplicationContext context = contextFor(fixtureOrigin(), true)) {
            TaskModel task = run(context.getBean(HttpTask.class), fixtureOrigin());

            assertEquals(
                    task.getReasonForIncompletion(), TaskModel.Status.COMPLETED, task.getStatus());
            assertEquals(
                    "configured playback fixture receives the request once",
                    1,
                    fixtureRequests.get());
        }
    }

    @Test
    public void indexedConfiguredPlaybackOriginWithPrivateNetworkOptInCompletes() {
        Map<String, Object> properties = new HashMap<>();
        properties.put("conductor.ai.outbound.allowed-origins[0]", fixtureOrigin());
        properties.put("conductor.ai.outbound.allow-private-networks", "true");
        properties.put("conductor.tasks.http.readTimeout", "5s");
        properties.put("conductor.tasks.http.connectTimeout", "5s");

        try (AnnotationConfigApplicationContext context = contextFor(properties)) {
            TaskModel task = run(context.getBean(HttpTask.class), fixtureOrigin());

            assertEquals(
                    task.getReasonForIncompletion(), TaskModel.Status.COMPLETED, task.getStatus());
            assertEquals(
                    "the indexed configured playback fixture receives the request once",
                    1,
                    fixtureRequests.get());
        }
    }

    @Test
    public void configuredPlaybackFixtureWithoutPrivateNetworkOptInIsBlockedBeforeDialing() {
        try (AnnotationConfigApplicationContext context = contextFor(fixtureOrigin(), false)) {
            TaskModel task = run(context.getBean(HttpTask.class), fixtureOrigin());

            assertBlocked(task);
            assertEquals("blocked fixture must not receive a request", 0, fixtureRequests.get());
        }
    }

    @Test
    public void differentConfiguredOriginIsBlockedBeforeDialing() {
        try (AnnotationConfigApplicationContext context =
                contextFor("http://localhost:" + (fixture.getAddress().getPort() + 1), true)) {
            TaskModel task = run(context.getBean(HttpTask.class), fixtureOrigin());

            assertBlocked(task);
            assertEquals(
                    "an exact origin mismatch must not reach the fixture",
                    0,
                    fixtureRequests.get());
        }
    }

    @Test
    public void redirectToUnlistedLoopbackOriginIsBlockedBeforeTheSecondDial() {
        try (AnnotationConfigApplicationContext context = contextFor(fixtureOrigin(), true)) {
            TaskModel task = run(context.getBean(HttpTask.class), fixtureOrigin() + "/redirect");

            assertBlocked(task);
            assertEquals("the allowed origin serves the redirect once", 1, fixtureRequests.get());
            assertEquals(
                    "the unlisted redirect destination must not receive a request",
                    0,
                    redirectTargetRequests.get());
        }
    }

    @Test
    public void cloudMetadataAddressesAreBlockedEvenWhenConfiguredAsOutboundOrigins() {
        for (String metadataUri :
                List.of(
                        "http://169.254.169.254/latest/meta-data/",
                        "http://[fd00:ec2::254]/latest/meta-data/")) {
            try (AnnotationConfigApplicationContext context =
                    contextFor(originOf(metadataUri), true)) {
                TaskModel task = run(context.getBean(HttpTask.class), metadataUri);

                assertBlocked(task);
            }
        }
    }

    private void respondFromFixture(HttpExchange exchange) throws IOException {
        fixtureRequests.incrementAndGet();
        if ("/redirect".equals(exchange.getRequestURI().getPath())) {
            exchange.getResponseHeaders().add("Location", redirectTargetUri());
            exchange.sendResponseHeaders(302, -1);
        } else {
            sendJsonResponse(exchange);
        }
        exchange.close();
    }

    private void respondFromRedirectTarget(HttpExchange exchange) throws IOException {
        redirectTargetRequests.incrementAndGet();
        sendJsonResponse(exchange);
        exchange.close();
    }

    private static void sendJsonResponse(HttpExchange exchange) throws IOException {
        byte[] response = "{}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, response.length);
        exchange.getResponseBody().write(response);
    }

    private AnnotationConfigApplicationContext contextFor(
            String allowedOrigin, boolean allowPrivateNetworks) {
        return contextFor(
                Map.<String, Object>of(
                        "conductor.ai.outbound.allowed-origins",
                        allowedOrigin,
                        "conductor.ai.outbound.allow-private-networks",
                        Boolean.toString(allowPrivateNetworks),
                        "conductor.tasks.http.readTimeout",
                        "5s",
                        "conductor.tasks.http.connectTimeout",
                        "5s"));
    }

    private AnnotationConfigApplicationContext contextFor(Map<String, Object> properties) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        // A bare application context does not install Boot's Duration converters. Production does,
        // and registering the same converter keeps the test's string properties representative.
        context.getBeanFactory()
                .setConversionService(ApplicationConversionService.getSharedInstance());
        context.getEnvironment()
                .getPropertySources()
                .addFirst(new MapPropertySource("playback-http-task-test", properties));
        context.registerBean(ObjectMapper.class);
        context.register(HttpTask.class, DefaultRestTemplateProvider.class);
        context.refresh();
        return context;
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

    private String fixtureOrigin() {
        return "http://localhost:" + fixture.getAddress().getPort();
    }

    private String redirectTargetUri() {
        return "http://127.0.0.1:" + redirectTarget.getAddress().getPort() + "/";
    }

    private static String originOf(String uri) {
        java.net.URI parsedUri = java.net.URI.create(uri);
        return parsedUri.getScheme() + "://" + parsedUri.getAuthority();
    }

    private static void assertBlocked(TaskModel task) {
        assertEquals(TaskModel.Status.FAILED, task.getStatus());
        assertTrue(
                task.getReasonForIncompletion(),
                task.getReasonForIncompletion().contains("blocked internal address"));
    }
}
