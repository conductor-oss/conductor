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

import java.util.Map;

import com.netflix.conductor.common.metadata.tasks.TaskType;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class ToolCall {
    private String taskReferenceName;
    private String name;
    private Map<String, String> integrationNames;
    private String type = TaskType.TASK_TYPE_SIMPLE;
    private Map<String, Object> inputParameters;
    private Map<String, Object> output;

    /**
     * The arguments as the provider returned them, a JSON string. Set on the tool calls of an LLM
     * task's output. A later LLM call sends them back unchanged, so the model sees its own call.
     * {@link #inputParameters} hold the parsed arguments for the tool task, which can have keys
     * that the server adds, such as {@code method}.
     */
    private String arguments;
}
