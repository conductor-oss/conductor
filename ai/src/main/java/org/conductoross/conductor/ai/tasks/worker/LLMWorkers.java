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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.LLMs;
import org.conductoross.conductor.ai.WebSearch;
import org.conductoross.conductor.ai.model.AudioGenRequest;
import org.conductoross.conductor.ai.model.ChatCompletion;
import org.conductoross.conductor.ai.model.ChatMessage;
import org.conductoross.conductor.ai.model.EmbeddingGenRequest;
import org.conductoross.conductor.ai.model.ImageGenRequest;
import org.conductoross.conductor.ai.model.LLMResponse;
import org.conductoross.conductor.ai.model.TextCompletion;
import org.conductoross.conductor.ai.model.VideoGenRequest;
import org.conductoross.conductor.ai.model.WebSearchRequest;
import org.conductoross.conductor.config.AIIntegrationEnabledCondition;
import org.conductoross.conductor.core.execution.tasks.AnnotatedSystemTaskWorker;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskResult;
import com.netflix.conductor.sdk.workflow.executor.task.NonRetryableException;
import com.netflix.conductor.sdk.workflow.executor.task.TaskContext;
import com.netflix.conductor.sdk.workflow.task.OutputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

import static org.apache.commons.lang3.StringUtils.isBlank;

@Slf4j
@Component
@Conditional(AIIntegrationEnabledCondition.class)
public class LLMWorkers implements AnnotatedSystemTaskWorker {

    private final ObjectMapper objectMapper = new ObjectMapperProvider().getObjectMapper();
    private final LLMs llm;

    public LLMWorkers(LLMs llm) {
        this.llm = llm;
        log.info("AI Workers initialized {}", llm.getClass());
    }

    @WorkerTask(value = "GENERATE_IMAGE")
    public LLMResponse generateImage(ImageGenRequest input) {
        return llm.generateImage(TaskContext.get().getTask(), input);
    }

    @WorkerTask(value = "GENERATE_AUDIO")
    public LLMResponse generateAudio(AudioGenRequest input) {
        return llm.generateAudio(TaskContext.get().getTask(), input);
    }

    @WorkerTask(value = "GENERATE_VIDEO")
    @SuppressWarnings("all")
    public TaskResult generateVideo(VideoGenRequest input) {
        Task task = TaskContext.get().getTask();
        String jobId = (String) task.getOutputData().get("jobId");
        if (jobId == null) {
            // start generation
            LLMResponse response = llm.generateVideo(task, input);
            TaskResult result = new TaskResult(task);
            result.setCallbackAfterSeconds(5L);
            result.setStatus(TaskResult.Status.IN_PROGRESS);
            result.getOutputData().putAll(objectMapper.convertValue(response, Map.class));
            result.getOutputData().put("jobId", response.getJobId());
            return result;
        }
        input.setJobId(jobId);
        LLMResponse response = llm.checkVideoStatus(task, input);
        TaskResult result = new TaskResult(task);
        result.getOutputData().putAll(objectMapper.convertValue(response, Map.class));
        if ("COMPLETED".equals(response.getFinishReason())) {
            result.setStatus(TaskResult.Status.COMPLETED);
        } else if ("FAILED".equals(response.getFinishReason())) {
            result.setStatus(TaskResult.Status.FAILED);
        } else {
            // Still generating: ask to be polled again after 5 seconds.
            result.setCallbackAfterSeconds(5L);
        }
        // Terminal results must not request a callback: the annotated-task lifecycle keeps every
        // callback-requesting result IN_PROGRESS (#2123), and TaskResult(Task) copies the previous
        // poll's callbackAfterSeconds, so it must be cleared here.
        if (result.getStatus() != TaskResult.Status.IN_PROGRESS) {
            result.setCallbackAfterSeconds(0);
        }

        return result;
    }

    @WorkerTask(value = "WEB_SEARCH")
    public Map<String, Object> webSearch(WebSearchRequest input) {
        return WebSearch.search(llm, TaskContext.get().getTask(), input);
    }

    @WorkerTask(value = "LLM_TEXT_COMPLETE")
    public LLMResponse textCompletion(TextCompletion input) {
        ChatCompletion chatCompletion = new ChatCompletion();

        boolean jsonOutput = input.isJsonOutput();
        chatCompletion.setTemperature(input.getTemperature());
        chatCompletion.setMaxResults(input.getMaxResults());
        chatCompletion.setMaxTokens(input.getMaxTokens());
        chatCompletion.setTopP(input.getTopP());
        chatCompletion.setStopWords(input.getStopWords());
        chatCompletion.setLlmProvider(input.getLlmProvider());
        chatCompletion.setModel(input.getModel());
        chatCompletion.setJsonOutput(jsonOutput);
        chatCompletion.setInstructions(
                input.getPromptName() != null ? input.getPromptName() : input.getPrompt());
        chatCompletion.setPromptVersion(input.getPromptVersion());
        chatCompletion.setPromptVariables(input.getPromptVariables());
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(
                new ChatMessage(
                        ChatMessage.Role.user,
                        "use the instructions given to generate the response."));
        chatCompletion.setMessages(messages);
        return llm.chatComplete(TaskContext.get().getTask(), chatCompletion);
    }

    @SneakyThrows
    @WorkerTask("LLM_CHAT_COMPLETE")
    public LLMResponse chatCompletion(ChatCompletion chatCompletion) {
        return llm.chatComplete(TaskContext.get().getTask(), chatCompletion);
    }

    @WorkerTask("LLM_GENERATE_EMBEDDINGS")
    public @OutputParam("result") List<Float> generateEmbeddings(EmbeddingGenRequest input) {
        if (isBlank(input.getText())) {
            throw new NonRetryableException("No input text provided to generate embeddings");
        }
        String llmProvider = input.getLlmProvider();
        return generateEmbeddings(
                TaskContext.get().getTask(),
                llmProvider,
                input.getModel(),
                input.getText(),
                input.getDimensions());
    }

    private List<Float> generateEmbeddings(
            Task task,
            String embeddingModelProvider,
            String embeddingModel,
            String text,
            Integer dimensions) {
        EmbeddingGenRequest request =
                EmbeddingGenRequest.builder()
                        .model(embeddingModel)
                        .dimensions(dimensions)
                        .text(text)
                        .build();
        request.setLlmProvider(embeddingModelProvider);
        return llm.generateEmbeddings(task, request);
    }
}
