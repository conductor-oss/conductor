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
package org.conductoross.conductor.ai.tasks.worker;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.conductoross.conductor.ai.AIModelProvider;
import org.conductoross.conductor.ai.LLMs;
import org.conductoross.conductor.ai.model.LLMResponse;
import org.conductoross.conductor.ai.model.VideoGenRequest;
import org.conductoross.conductor.ai.providers.openai.OpenAI;
import org.conductoross.conductor.ai.providers.openai.OpenAIConfiguration;
import org.conductoross.conductor.core.execution.tasks.annotated.AnnotatedWorkflowSystemTask;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * Runs {@link LLMWorkers#generateVideo} through {@link AnnotatedWorkflowSystemTask} and asserts on
 * the {@link TaskModel} the server ends up with — not on the {@code TaskResult} the worker returns.
 * {@code LLMWorkersTest} covers the worker's return value; issue #2123 showed that the
 * annotated-task lifecycle ({@code AnnotatedMethodResultMapper.applyLifecycle}) keeps any result
 * that requests a callback IN_PROGRESS, so a finished video was downloaded again every 5 seconds.
 *
 * <p>The contract under test: a terminal GENERATE_VIDEO result (COMPLETED/FAILED) must not carry
 * {@code callbackAfterSeconds > 0}; a still-generating result must keep the 5-second callback.
 */
class LLMWorkersGenerateVideoLifecycleTest {

    /** Poll task that already carries the persisted {@code jobId} from the start invocation. */
    private TaskModel pollTask() {
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowId("workflow-1");
        TaskModel task = new TaskModel();
        task.setTaskId("task-1");
        task.setWorkflowInstanceId("workflow-1");
        task.setReferenceTaskName("video_ref");
        task.setTaskType("GENERATE_VIDEO");
        task.setInputData(
                new HashMap<>(
                        Map.of(
                                "llmProvider",
                                "openai",
                                "model",
                                "any",
                                "prompt",
                                "a lake at dawn")));
        task.setOutputData(new HashMap<>(Map.of("jobId", "video_1")));
        task.setStatus(TaskModel.Status.IN_PROGRESS);
        return task;
    }

    private AnnotatedWorkflowSystemTask generateVideoSystemTask(LLMWorkers workers)
            throws Exception {
        Method method = LLMWorkers.class.getMethod("generateVideo", VideoGenRequest.class);
        WorkerTask annotation = method.getAnnotation(WorkerTask.class);
        return new AnnotatedWorkflowSystemTask("GENERATE_VIDEO", method, workers, annotation);
    }

    @Test
    void finishedVideoPollCompletesTheTaskWithoutRequestingAnotherCallback() throws Exception {
        CountingLLMs llms = new CountingLLMs();
        llms.stagedVideoStatusResponse =
                LLMResponse.builder().jobId("video_1").finishReason("COMPLETED").build();

        TaskModel task = pollTask();
        generateVideoSystemTask(new LLMWorkers(llms))
                .start(new WorkflowModel(), task, mock(WorkflowExecutor.class));

        assertEquals(TaskModel.Status.COMPLETED, task.getStatus());
        assertEquals(
                0L,
                task.getCallbackAfterSeconds(),
                "a finished video must not request a callback, "
                        + "or the annotated-task lifecycle keeps the task IN_PROGRESS");
        assertEquals(1, llms.statusCalls, "the finished video must be downloaded exactly once");
    }

    @Test
    void stillGeneratingPollKeepsRequestingTheFiveSecondCallback() throws Exception {
        CountingLLMs llms = new CountingLLMs();
        llms.stagedVideoStatusResponse =
                LLMResponse.builder().jobId("video_1").finishReason("PROCESSING").build();

        TaskModel task = pollTask();
        generateVideoSystemTask(new LLMWorkers(llms))
                .start(new WorkflowModel(), task, mock(WorkflowExecutor.class));

        assertEquals(TaskModel.Status.IN_PROGRESS, task.getStatus());
        assertEquals(5L, task.getCallbackAfterSeconds());
    }

    @Test
    void failedVideoPollMarksTheTaskFailed() throws Exception {
        CountingLLMs llms = new CountingLLMs();
        llms.stagedVideoStatusResponse =
                LLMResponse.builder().jobId("video_1").finishReason("FAILED").build();

        TaskModel task = pollTask();
        generateVideoSystemTask(new LLMWorkers(llms))
                .start(new WorkflowModel(), task, mock(WorkflowExecutor.class));

        assertEquals(TaskModel.Status.FAILED, task.getStatus());
    }

    @Test
    void startInvocationRecordsTheJobIdAndRequestsTheCallback() throws Exception {
        CountingLLMs llms = new CountingLLMs();
        llms.stagedVideoStartResponse =
                LLMResponse.builder().jobId("video_1").finishReason("PROCESSING").build();

        TaskModel task = pollTask();
        task.getOutputData().clear();
        task.setStatus(TaskModel.Status.SCHEDULED);
        generateVideoSystemTask(new LLMWorkers(llms))
                .start(new WorkflowModel(), task, mock(WorkflowExecutor.class));

        assertEquals(TaskModel.Status.IN_PROGRESS, task.getStatus());
        assertEquals(5L, task.getCallbackAfterSeconds());
        assertEquals("video_1", task.getOutputData().get("jobId"));
        assertEquals(0, llms.statusCalls, "the start invocation must not poll");
    }

    /**
     * The issue's reproduction, served by the repository's offline stand-in for OpenAI's /v1/videos
     * API: the real {@link OpenAI} provider downloads the finished video exactly once and the task
     * completes instead of looping with 5-second re-downloads.
     */
    @Test
    void openaiStubServerFinishedVideoIsDownloadedOnceAndTheTaskCompletes() throws Exception {
        AtomicInteger statusFetches = new AtomicInteger();
        AtomicInteger contentDownloads = new AtomicInteger();
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(
                    new Dispatcher() {
                        @Override
                        public MockResponse dispatch(RecordedRequest request) {
                            String path = request.getPath();
                            if (path != null && path.contains("variant=thumbnail")) {
                                return new MockResponse().setResponseCode(404);
                            }
                            if (path != null && path.endsWith("/content")) {
                                contentDownloads.incrementAndGet();
                                return new MockResponse()
                                        .setBody("video-bytes")
                                        .addHeader("Content-Type", "video/mp4");
                            }
                            statusFetches.incrementAndGet();
                            return new MockResponse()
                                    .setBody(
                                            "{\"id\":\"video_1\",\"status\":\"completed\",\"progress\":100}")
                                    .addHeader("Content-Type", "application/json");
                        }
                    });
            server.start();

            OpenAI openai =
                    new OpenAI(
                            new OpenAIConfiguration(
                                    "test", server.url("/v1").toString(), null, new OkHttpClient()),
                            new OkHttpClient());

            TaskModel task = pollTask();
            generateVideoSystemTask(new LLMWorkers(new OpenAIBackedLLMs(openai)))
                    .start(new WorkflowModel(), task, mock(WorkflowExecutor.class));

            assertEquals(TaskModel.Status.COMPLETED, task.getStatus());
            assertEquals(0L, task.getCallbackAfterSeconds());
            assertEquals(1, statusFetches.get());
            assertEquals(
                    1,
                    contentDownloads.get(),
                    "the finished video must be downloaded exactly once");
        }
    }

    /** Counts poll invocations; each poll of a COMPLETED job downloads and stores the video. */
    static class CountingLLMs extends LLMs {

        LLMResponse stagedVideoStartResponse;
        LLMResponse stagedVideoStatusResponse;
        int statusCalls;

        CountingLLMs() {
            // An empty modelConfigurations list makes the provider constructor a no-op, so the
            // Environment is never dereferenced. Every LLMWorkers call site is overridden below.
            super(new ArrayList<>(), null, new AIModelProvider(new ArrayList<>(), null), null);
        }

        @Override
        public LLMResponse generateVideo(Task task, VideoGenRequest req) {
            return stagedVideoStartResponse;
        }

        @Override
        public LLMResponse checkVideoStatus(Task task, VideoGenRequest req) {
            statusCalls++;
            return stagedVideoStatusResponse;
        }
    }

    /** Polls through the real OpenAI provider against a local /v1/videos stub server. */
    static class OpenAIBackedLLMs extends CountingLLMs {

        private final OpenAI openai;

        OpenAIBackedLLMs(OpenAI openai) {
            this.openai = openai;
        }

        @Override
        public LLMResponse generateVideo(Task task, VideoGenRequest req) {
            return openai.generateVideo(req);
        }

        @Override
        public LLMResponse checkVideoStatus(Task task, VideoGenRequest req) {
            statusCalls++;
            return openai.checkVideoStatus(req);
        }
    }
}
