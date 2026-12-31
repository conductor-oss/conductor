/*
 * Copyright 2025 Conductor Authors.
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

import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.conductoross.conductor.ai.document.GeneratedFileLocation;
import org.conductoross.conductor.ai.model.LLMWorkerInput;
import org.conductoross.conductor.model.file.FileIdToFileHandleIdConverter;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import com.netflix.conductor.sdk.workflow.executor.task.NonRetryableException;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

@Getter
@Component
@Slf4j
public class AIModelProvider {

    private final Map<String, AIModel> providerToLLM = new HashMap<>();

    private String payloadStoreLocation;

    public AIModelProvider(
            List<ModelConfiguration<? extends AIModel>> modelConfigurations, Environment env) {
        for (ModelConfiguration<? extends AIModel> modelConfiguration : modelConfigurations) {
            try {
                AIModel llm = modelConfiguration.get();
                payloadStoreLocation = GeneratedFileLocation.base(env);
                if (!FileIdToFileHandleIdConverter.isFileHandleId(payloadStoreLocation)) {
                    boolean result = new File(payloadStoreLocation).mkdirs();
                    log.info(
                            "Created directory {} ? {} for storing worker payload data",
                            payloadStoreLocation,
                            result);
                }
                providerToLLM.put(llm.getModelProvider(), llm);
                for (String alias : llm.getProviderAliases()) {
                    providerToLLM.put(alias, llm);
                }
            } catch (Throwable t) {
                log.error(
                        "cannot init {} model, reason: {}",
                        modelConfiguration.getClass().getSimpleName(),
                        t.getMessage());
            }
        }
    }

    /**
     * The model of the input's provider. A missing or unknown provider fails the task with {@link
     * NonRetryableException}: the input is wrong or the server is not configured for it, and no
     * retry changes either.
     */
    public AIModel getModel(LLMWorkerInput input) {
        String name = input.getLlmProvider();
        if (name == null) {
            throw new NonRetryableException("llmProvider not specified: " + name);
        }
        AIModel model = providerToLLM.get(name);
        if (model == null) {
            throw new NonRetryableException("no configuration found for: " + name);
        }
        return model;
    }

    public Consumer<TokenUsageLog> getTokenUsageLogger() {
        return usageLog -> log.info("{}", usageLog);
    }
}
