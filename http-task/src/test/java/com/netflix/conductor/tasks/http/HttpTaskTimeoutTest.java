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

import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;

import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.tasks.http.providers.DefaultRestTemplateProvider;

import tools.jackson.databind.ObjectMapper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * HTTP tasks run through one provider against a real HTTP server. Tasks with different read
 * timeouts running at the same time must each time out at their own value, and a cookie one call
 * receives must not be sent on another call.
 */
public class HttpTaskTimeoutTest {

    @ClassRule
    public static GenericContainer<?> httpbin =
            new GenericContainer<>(DockerImageName.parse("mccutchen/go-httpbin:v2.15.0"))
                    .withExposedPorts(8080)
                    .withEnv("MAX_DURATION", "10s")
                    .waitingFor(Wait.forHttp("/get").forStatusCode(200));

    private static HttpTask httpTask;

    @BeforeClass
    public static void setup() {
        // Server defaults, so a task without its own timeout would fail after 150 ms.
        DefaultRestTemplateProvider provider =
                new DefaultRestTemplateProvider(
                        Duration.ofMillis(150), Duration.ofMillis(100), false, "");
        // SSRF guard disabled: this test exercises per-call timeouts against a local httpbin
        // container, not the SSRF guard.
        httpTask =
                new HttpTask(
                        TaskType.TASK_TYPE_HTTP,
                        provider,
                        new ObjectMapper(),
                        false,
                        Collections.emptySet());
    }

    @Test
    public void eachTaskTimesOutAtItsOwnReadTimeout() {
        // Open pooled connections first, so the timed calls also run on reused connections.
        for (int i = 0; i < 3; i++) {
            assertEquals(TaskModel.Status.COMPLETED, run("/get", 2_000).task.getStatus());
        }

        CompletableFuture<Result> shortTimeout =
                CompletableFuture.supplyAsync(() -> run("/delay/1", 300));
        CompletableFuture<Result> longTimeoutFast =
                CompletableFuture.supplyAsync(() -> run("/delay/1", 2_000));
        CompletableFuture<Result> longTimeoutSlow =
                CompletableFuture.supplyAsync(() -> run("/delay/3", 2_000));

        // 300 ms timeout, server answers after 1 s: fails at about 300 ms.
        Result r1 = shortTimeout.join();
        assertEquals(TaskModel.Status.FAILED, r1.task.getStatus());
        assertTimedOut(r1);
        assertBetween(r1, 300, 900);

        // 2 s timeout, server answers after 1 s: completes, so neither 300 ms nor 150 ms leaked in.
        Result r2 = longTimeoutFast.join();
        assertEquals(
                r2.task.getReasonForIncompletion(),
                TaskModel.Status.COMPLETED,
                r2.task.getStatus());
        assertBetween(r2, 1_000, 1_900);

        // 2 s timeout, server answers after 3 s: fails at about 2 s.
        Result r3 = longTimeoutSlow.join();
        assertEquals(TaskModel.Status.FAILED, r3.task.getStatus());
        assertTimedOut(r3);
        assertBetween(r3, 2_000, 2_900);
    }

    @Test
    public void aTimedOutCallDoesNotLeakIntoTheNextCallOnThatConnection() {
        assertEquals(TaskModel.Status.COMPLETED, run("/get", 1_000).task.getStatus());

        // 1 s timeout, server answers after 1.5 s, likely on the connection the call above left in
        // the pool.
        Result slow = run("/delay/1.5", 1_000);
        assertEquals(TaskModel.Status.FAILED, slow.task.getStatus());
        assertTimedOut(slow);
        assertBetween(slow, 1_000, 1_450);

        // The timed-out connection is closed, not returned to the pool, so the next call gets its
        // own answer, not the late one from /delay/1.5.
        Result next = run("/get?probe=next", 1_000);
        assertEquals(
                next.task.getReasonForIncompletion(),
                TaskModel.Status.COMPLETED,
                next.task.getStatus());
        String body = String.valueOf(next.task.getOutputData().get("response"));
        assertTrue(body, body.contains("probe=next"));
        assertTrue("took " + next.elapsedMs + " ms", next.elapsedMs < 500);
    }

    @Test
    public void aCookieOneCallReceivesIsNotSentOnTheNextCall() {
        // The server sets the cookie and redirects to /cookies: within this call it is sent on the
        // redirect, so the call sees its own cookie.
        Result first = run("/cookies/set?session=workflowA", 2_000);
        assertEquals(
                first.task.getReasonForIncompletion(),
                TaskModel.Status.COMPLETED,
                first.task.getStatus());
        String firstBody = String.valueOf(first.task.getOutputData().get("response"));
        assertTrue(firstBody, firstBody.contains("workflowA"));

        // Another call (another workflow) to the same host shares the client and its connections,
        // but not the cookie.
        Result next = run("/cookies", 2_000);
        assertEquals(
                next.task.getReasonForIncompletion(),
                TaskModel.Status.COMPLETED,
                next.task.getStatus());
        String nextBody = String.valueOf(next.task.getOutputData().get("response"));
        assertTrue(nextBody, !nextBody.contains("workflowA"));
    }

    private static Result run(String path, int readTimeoutMs) {
        HttpTask.Input input = new HttpTask.Input();
        input.setUri("http://" + httpbin.getHost() + ":" + httpbin.getMappedPort(8080) + path);
        input.setMethod("GET");
        input.setReadTimeOut(readTimeoutMs);
        input.setConnectionTimeOut(1_000);
        TaskModel task = new TaskModel();
        task.getInputData().put(HttpTask.REQUEST_PARAMETER_NAME, input);
        long start = System.nanoTime();
        httpTask.start(new WorkflowModel(), task, mock(WorkflowExecutor.class));
        return new Result(task, (System.nanoTime() - start) / 1_000_000);
    }

    private static void assertTimedOut(Result r) {
        String reason = String.valueOf(r.task.getReasonForIncompletion());
        assertTrue(reason, reason.toLowerCase().contains("timed out"));
    }

    private static void assertBetween(Result r, long minMs, long maxMs) {
        assertTrue(
                "took " + r.elapsedMs + " ms, expected " + minMs + "-" + maxMs + " ms",
                r.elapsedMs >= minMs && r.elapsedMs <= maxMs);
    }

    private record Result(TaskModel task, long elapsedMs) {}
}
