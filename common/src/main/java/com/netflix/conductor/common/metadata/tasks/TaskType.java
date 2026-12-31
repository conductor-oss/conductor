/*
 * Copyright 2021 Conductor Authors.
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
package com.netflix.conductor.common.metadata.tasks;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.netflix.conductor.annotations.protogen.ProtoEnum;

@ProtoEnum
public enum TaskType {
    SIMPLE,
    DYNAMIC,
    FORK_JOIN,
    FORK_JOIN_DYNAMIC,
    DECISION,
    SWITCH,
    JOIN,
    DO_WHILE,
    SUB_WORKFLOW,
    START_WORKFLOW,
    EVENT,
    WAIT,
    HUMAN,
    USER_DEFINED,
    HTTP,
    LAMBDA,
    INLINE,
    EXCLUSIVE_JOIN,
    TERMINATE,
    KAFKA_PUBLISH,
    JSON_JQ_TRANSFORM,
    SET_VARIABLE,
    NOOP,
    LLM_TEXT_COMPLETE,
    LLM_CHAT_COMPLETE,
    LLM_INDEX_TEXT,
    LLM_SEARCH_INDEX,
    LLM_GENERATE_EMBEDDINGS,
    LLM_STORE_EMBEDDINGS,
    LLM_GET_EMBEDDINGS,
    LIST_MCP_TOOLS,
    CALL_MCP_TOOL,
    PULL_WORKFLOW_MESSAGES,
    AGENT,
    GET_AGENT_CARD,
    CANCEL_AGENT;

    /**
     * TaskType constants representing each of the possible enumeration values. Motivation: to not
     * have any hardcoded/inline strings used in the code.
     */
    public static final String TASK_TYPE_DECISION = "DECISION";

    public static final String TASK_TYPE_SWITCH = "SWITCH";
    public static final String TASK_TYPE_DYNAMIC = "DYNAMIC";
    public static final String TASK_TYPE_JOIN = "JOIN";
    public static final String TASK_TYPE_DO_WHILE = "DO_WHILE";
    public static final String TASK_TYPE_FORK_JOIN_DYNAMIC = "FORK_JOIN_DYNAMIC";
    public static final String TASK_TYPE_EVENT = "EVENT";
    public static final String TASK_TYPE_WAIT = "WAIT";
    public static final String TASK_TYPE_HUMAN = "HUMAN";
    public static final String TASK_TYPE_SUB_WORKFLOW = "SUB_WORKFLOW";
    public static final String TASK_TYPE_START_WORKFLOW = "START_WORKFLOW";
    public static final String TASK_TYPE_FORK_JOIN = "FORK_JOIN";
    public static final String TASK_TYPE_SIMPLE = "SIMPLE";
    public static final String TASK_TYPE_HTTP = "HTTP";
    public static final String TASK_TYPE_LAMBDA = "LAMBDA";
    public static final String TASK_TYPE_INLINE = "INLINE";
    public static final String TASK_TYPE_EXCLUSIVE_JOIN = "EXCLUSIVE_JOIN";
    public static final String TASK_TYPE_TERMINATE = "TERMINATE";
    public static final String TASK_TYPE_KAFKA_PUBLISH = "KAFKA_PUBLISH";
    public static final String TASK_TYPE_JSON_JQ_TRANSFORM = "JSON_JQ_TRANSFORM";
    public static final String TASK_TYPE_SET_VARIABLE = "SET_VARIABLE";
    public static final String TASK_TYPE_FORK = "FORK";
    public static final String TASK_TYPE_NOOP = "NOOP";
    public static final String TASK_TYPE_PULL_WORKFLOW_MESSAGES = "PULL_WORKFLOW_MESSAGES";

    public static final String TASK_TYPE_AGENT = "AGENT";
    public static final String TASK_TYPE_GET_AGENT_CARD = "GET_AGENT_CARD";
    public static final String TASK_TYPE_CANCEL_AGENT = "CANCEL_AGENT";

    private static final Set<String> BUILT_IN_TASKS = new HashSet<>();

    /**
     * The constants by name, for {@link #of(String)}: an unknown name must cost no exception.
     * Callers such as {@code WorkflowTask.has} call {@link #of(String)} for every task of a
     * definition, and a definition can have many tasks of custom types: a system task type that a
     * module adds, or a worker's task type.
     */
    private static final Map<String, TaskType> BY_NAME = new HashMap<>();

    static {
        for (TaskType type : values()) {
            BY_NAME.put(type.name(), type);
        }
    }

    static {
        BUILT_IN_TASKS.add(TASK_TYPE_DECISION);
        BUILT_IN_TASKS.add(TASK_TYPE_SWITCH);
        BUILT_IN_TASKS.add(TASK_TYPE_FORK);
        BUILT_IN_TASKS.add(TASK_TYPE_JOIN);
        BUILT_IN_TASKS.add(TASK_TYPE_EXCLUSIVE_JOIN);
        BUILT_IN_TASKS.add(TASK_TYPE_DO_WHILE);
    }

    /**
     * Converts a task type string to {@link TaskType}. For an unknown string, the value is
     * defaulted to {@link TaskType#USER_DEFINED}.
     *
     * <p>NOTE: Use {@link Enum#valueOf(Class, String)} if the default of USER_DEFINED is not
     * necessary.
     *
     * @param taskType The task type string.
     * @return The {@link TaskType} enum.
     */
    public static TaskType of(String taskType) {
        // As valueOf, a null name is an error; an unknown name is USER_DEFINED, without the
        // exception that valueOf throws for it.
        Objects.requireNonNull(taskType, "Name is null");
        return BY_NAME.getOrDefault(taskType, USER_DEFINED);
    }

    public static boolean isBuiltIn(String taskType) {
        return BUILT_IN_TASKS.contains(taskType);
    }
}
