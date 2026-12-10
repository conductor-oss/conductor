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
package org.conductoross.conductor.ai.providers.mock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.apache.commons.lang3.Validate;
import org.conductoross.conductor.ai.AIModel;
import org.conductoross.conductor.ai.LLMHelper;
import org.conductoross.conductor.ai.model.ChatCompletion;
import org.conductoross.conductor.ai.model.ChatMessage;
import org.conductoross.conductor.ai.model.EmbeddingGenRequest;
import org.conductoross.conductor.ai.recording.LLMRecording;
import org.conductoross.conductor.ai.recording.RecordedRequestNormalizer;
import org.conductoross.conductor.ai.recording.RecordedResponseJson;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.image.ImageModel;

import com.netflix.conductor.sdk.workflow.executor.task.NonRetryableException;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Playback-only provider backed by recorded JSON responses. Never calls a real provider. */
@Slf4j
public final class MockLLM implements AIModel {
    private static final String UNSUPPORTED_OPERATION =
            "MockLLM only plays back recorded chat responses";

    public static final String NAME = "mock";
    private final Map<LLMRecording.Request, JsonNode> responses;
    private final ObjectMapper objectMapper;

    public MockLLM(Path directory, ObjectMapper objectMapper) throws IOException {
        this.objectMapper = objectMapper;
        Map<LLMRecording.Request, JsonNode> loaded = new HashMap<>();
        // A single configured root can contain the same example folders for every SDK.
        try (var files = Files.walk(directory)) {
            for (Path file :
                    files.filter(Files::isRegularFile)
                            .filter(path -> path.getFileName().toString().endsWith(".json"))
                            .sorted()
                            .toList()) {
                String relative = directory.relativize(file).toString().replace('\\', '/');
                try {
                    LLMRecording saved = objectMapper.readValue(file.toFile(), LLMRecording.class);
                    RecordedResponseJson.validate(saved.response());
                    register(saved, loaded);
                } catch (RuntimeException exception) {
                    throw new IllegalArgumentException(
                            "Invalid LLM recording in '"
                                    + relative
                                    + "': "
                                    + exception.getMessage(),
                            exception);
                }
            }
        }
        this.responses = Map.copyOf(loaded);
    }

    private static void register(
            LLMRecording saved, Map<LLMRecording.Request, JsonNode> responses) {
        // Identical responses merge; conflicting responses for the same request fail.
        LLMRecording.Request request =
                RecordedRequestNormalizer.normalizeTransportHistory(saved.request());
        JsonNode existingResponse = responses.putIfAbsent(request, saved.response());
        Validate.isTrue(
                existingResponse == null
                        || RecordedResponseJson.responseContent(existingResponse)
                                .equals(RecordedResponseJson.responseContent(saved.response())),
                "Conflicting recorded responses for the same request");
    }

    @Override
    public String getModelProvider() {
        return NAME;
    }

    /**
     * Logs a request that has no recording, normalized as the recordings store it, so that it can
     * be compared with the recorded requests of the example.
     */
    private void logMissedRequest(LLMRecording.Request request) {
        try {
            log.warn(
                    "No recorded response matches this LLM request (as the recordings store it): {}",
                    objectMapper.writeValueAsString(request));
        } catch (RuntimeException exception) {
            log.warn("No recorded response matches the LLM request: {}", exception.getMessage());
        }
    }

    @Override
    public ChatModel getChatModel() {
        return getChatModel(new ChatCompletion());
    }

    @Override
    public ChatModel getChatModel(ChatCompletion input) {
        RecordedRequestNormalizer.RequestOptions options = RecordedRequestNormalizer.options(input);
        // Request options belong to this call's wrapper, never to the singleton provider.
        return prompt -> {
            LLMRecording.Request request =
                    new RecordedRequestNormalizer().normalize(prompt, options);
            JsonNode response = responses.get(request);
            if (response == null) {
                // Some providers omit prior loop replies. Try that recorded history too, while
                // preserving explicit assistant messages and participant/tool history.
                var messages = new ArrayList<>(prompt.getInstructions());
                messages.removeIf(
                        message ->
                                Boolean.TRUE.equals(
                                        message.getMetadata().get(ChatMessage.LOOP_HISTORY)));
                if (messages.size() != prompt.getInstructions().size()) {
                    LLMHelper.ensureLastMessageIsFromUser(messages);
                    request =
                            new RecordedRequestNormalizer()
                                    .normalize(new Prompt(messages, prompt.getOptions()), options);
                    response = responses.get(request);
                }
            }
            if (response == null) {
                logMissedRequest(request);
                throw new NonRetryableException("No recorded response matches the LLM request");
            }
            return RecordedResponseJson.read(response, UUID.randomUUID().toString());
        };
    }

    @Override
    public ImageModel getImageModel() {
        throw new UnsupportedOperationException(UNSUPPORTED_OPERATION);
    }

    @Override
    public List<Float> generateEmbeddings(EmbeddingGenRequest request) {
        throw new UnsupportedOperationException(UNSUPPORTED_OPERATION);
    }
}
