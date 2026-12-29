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
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.web.util.DefaultUriBuilderFactory;

import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.tasks.http.providers.DefaultRestTemplateProvider;

import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.ObjectMapper;

import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.mock;

/** What an HTTP task sends for the URI it is given: the request line a server receives. */
public class HttpTaskUriTest {

    private HttpServer server;
    private final AtomicReference<String> received = new AtomicReference<>();
    private HttpTask httpTask;

    @Before
    public void setup() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    // the path and query exactly as they arrived, still encoded
                    received.set(
                            exchange.getRequestURI().getRawPath()
                                    + (exchange.getRequestURI().getRawQuery() == null
                                            ? ""
                                            : "?" + exchange.getRequestURI().getRawQuery()));
                    byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        server.start();
        httpTask =
                new HttpTask(
                        com.netflix.conductor.common.metadata.tasks.TaskType.TASK_TYPE_HTTP,
                        new DefaultRestTemplateProvider(
                                Duration.ofSeconds(5), Duration.ofSeconds(5)),
                        new ObjectMapper(),
                        false,
                        java.util.Collections.emptySet());
    }

    @After
    public void stop() {
        server.stop(0);
    }

    private String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Runs a GET of {@code uri} and returns the task's status and what the server received. */
    private String[] get(String uri) {
        received.set(null);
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
        return new String[] {
            task.getStatus().name(), received.get(), task.getReasonForIncompletion()
        };
    }

    @Test
    public void bracesInTheQueryAreSentEncodedInsteadOfReadAsATemplate() {
        String[] out = get(base() + "/loki?query={service=\"checkout\"}&limit=10");
        assertEquals(out[2], "COMPLETED", out[0]);
        assertEquals("/loki?query=%7Bservice%3D%22checkout%22%7D&limit=10", out[1]);
        assertEquals(
                "query={service=\"checkout\"}&limit=10",
                URLDecoder.decode(
                        out[1].substring(out[1].indexOf('?') + 1), StandardCharsets.UTF_8));
    }

    @Test
    public void aQueryTheCallerEncodedIsSentAsWritten() {
        String[] out = get(base() + "/loki?query=%7Bservice%3D%22checkout%22%7D");
        assertEquals("COMPLETED", out[0]);
        assertEquals("/loki?query=%7Bservice%3D%22checkout%22%7D", out[1]);
    }

    @Test
    public void bracesInThePathAreText() {
        String[] out = get(base() + "/items/{id}");
        assertEquals(out[2], "COMPLETED", out[0]);
        assertEquals("/items/%7Bid%7D", out[1]);
    }

    @Test
    public void aURIThatIsNotEncodedIsEncodedAsBefore() {
        // the encoding the task used before: RestTemplate's, for a URI given as a string
        DefaultUriBuilderFactory before = new DefaultUriBuilderFactory();
        for (String path :
                new String[] {
                    "/search?q=red shoes", "/sale?off=50%", "/a b/c?x=1&y=two words", "/plain?q=up"
                }) {
            String uri = base() + path;
            String[] out = get(uri);
            assertEquals(uri, "COMPLETED", out[0]);
            String expected = before.expand(uri, Map.of()).toString().substring(base().length());
            assertEquals(uri, expected, out[1]);
        }
    }

    @Test
    public void toUriSendsAnEncodedURIUnchangedAndEncodesAnyOther() {
        assertEquals("http://h/q?x=%7Ba%7D", HttpTask.toUri("http://h/q?x=%7Ba%7D").toString());
        assertEquals("http://h/q?x=%7Ba%7D", HttpTask.toUri("http://h/q?x={a}").toString());
        assertEquals("http://h/q?x=a%20b", HttpTask.toUri("http://h/q?x=a b").toString());
        assertEquals("http://h/q?x=50%25", HttpTask.toUri("http://h/q?x=50%").toString());
        assertEquals("http://h/q?x=up", HttpTask.toUri("http://h/q?x=up").toString());
    }
}
