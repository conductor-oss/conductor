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
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.conductoross.conductor.ai.document.FileStorageFixture;
import org.conductoross.conductor.ai.model.EmbeddingGenRequest;
import org.conductoross.conductor.ai.model.LLMResponse;
import org.conductoross.conductor.ai.model.VideoGenRequest;
import org.conductoross.conductor.model.file.FileUploadRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.image.ImageModel;

import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.sdk.workflow.executor.task.NonRetryableException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LLMHelperVideoTest {

    private final AtomicReference<String> sentInputImage = new AtomicReference<>();

    private final AIModel model =
            new AIModel() {
                @Override
                public String getModelProvider() {
                    return "fake";
                }

                @Override
                public List<Float> generateEmbeddings(EmbeddingGenRequest request) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public ChatModel getChatModel() {
                    throw new UnsupportedOperationException();
                }

                @Override
                public ImageModel getImageModel() {
                    throw new UnsupportedOperationException();
                }

                @Override
                public LLMResponse generateVideo(VideoGenRequest request) {
                    sentInputImage.set(request.getInputImage());
                    return LLMResponse.builder().jobId("job-1").build();
                }
            };

    private final FileStorageFixture storage = new FileStorageFixture();
    private final LLMHelper helper = new LLMHelper(null, List.of(storage.loader));

    LLMHelperVideoTest() throws Exception {}

    @BeforeEach
    void runAsTask() {
        FileStorageFixture.runAs("wf-1", "task-1");
    }

    @AfterEach
    void clearTask() {
        FileStorageFixture.clearRunningTask();
    }

    /** A stored file with no extension, so only the stored content type says what it holds. */
    private String storedImage() {
        return storage.loader.upload(Map.of(), "image/png", new byte[] {1, 2, 3}, "frames/start");
    }

    @Test
    void aFileHandleInputImageReachesTheProviderAsADataUri() {
        VideoGenRequest request = new VideoGenRequest();
        request.setInputImage(storedImage());

        helper.generateVideo(new Task(), model, request, null, log -> {});

        String expected =
                "data:image/png;base64," + Base64.getEncoder().encodeToString(new byte[] {1, 2, 3});
        assertEquals(expected, sentInputImage.get());
    }

    @Test
    void aFileHandleWithNoStoredContentTypeGetsATypeFromItsBytes() {
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'};
        FileUploadRequest upload = new FileUploadRequest();
        upload.setWorkflowId("wf-1");
        upload.setFileName("start");
        String handle =
                storage.service
                        .uploadContent(upload, new ByteArrayInputStream(png))
                        .getFileHandleId();
        VideoGenRequest request = new VideoGenRequest();
        request.setInputImage(handle);

        helper.generateVideo(new Task(), model, request, null, log -> {});

        String expected = "data:image/png;base64," + Base64.getEncoder().encodeToString(png);
        assertEquals(expected, sentInputImage.get());
    }

    @Test
    void anInputImageThatIsNotAFileHandleIsPassedOnUnchanged() {
        VideoGenRequest request = new VideoGenRequest();
        request.setInputImage("https://example.com/start.png");

        helper.generateVideo(new Task(), model, request, null, log -> {});

        assertEquals("https://example.com/start.png", sentInputImage.get());
    }

    @Test
    void aFileHandleWithoutFileStorageFailsBeforeTheProviderIsCalled() {
        LLMHelper withoutFileStorage = new LLMHelper(null, List.of());
        VideoGenRequest request = new VideoGenRequest();
        request.setInputImage(storedImage());

        assertThrows(
                NonRetryableException.class,
                () ->
                        withoutFileStorage.generateVideo(
                                new Task(), model, request, null, log -> {}));
        assertNull(sentInputImage.get());
    }
}
