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

import java.util.Map;

import org.conductoross.conductor.ai.WebFetch;
import org.conductoross.conductor.ai.model.WebFetchRequest;
import org.conductoross.conductor.config.AIIntegrationEnabledCondition;
import org.conductoross.conductor.core.execution.tasks.AnnotatedSystemTaskWorker;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

import com.netflix.conductor.sdk.workflow.task.WorkerTask;

@Component
@Conditional(AIIntegrationEnabledCondition.class)
public class WebFetchWorker implements AnnotatedSystemTaskWorker {

    private final WebFetch webFetch;

    public WebFetchWorker(WebFetch webFetch) {
        this.webFetch = webFetch;
    }

    @WorkerTask(value = "WEB_FETCH")
    public Map<String, Object> webFetch(WebFetchRequest input) {
        return webFetch.fetch(input);
    }
}
