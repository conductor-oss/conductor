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
package org.conductoross.conductor.ai.model;

import java.util.List;

import com.netflix.conductor.common.metadata.workflow.WorkflowDef;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LLMResponse {
    public static final String TOKEN_USED = "tokenUsed";
    public static final String PROMPT_TOKENS = "promptTokens";
    public static final String COMPLETION_TOKENS = "completionTokens";

    private Object result;
    private List<Media> media;
    private String finishReason;
    private int tokenUsed;
    private int promptTokens;
    private int completionTokens;
    private List<ToolCall> toolCalls;
    private WorkflowDef workflow;
    private String jobId;
    private String responseId;
    private String reasoning;
    private Integer reasoningTokens;

    /** Pages the provider's built-in web search returned or cited; null without web search. */
    private List<WebSource> webSources;

    public boolean hasToolCalls() {
        return toolCalls != null && !toolCalls.isEmpty();
    }
}
