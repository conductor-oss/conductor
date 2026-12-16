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
package org.conductoross.conductor.ai.agentspan.runtime.util;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import org.conductoross.conductor.common.metadata.agent.AgentConfig;
import org.conductoross.conductor.common.metadata.agent.TerminationConfig;
import org.conductoross.conductor.common.metadata.agent.ToolConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.run.AggregateTokenUsage;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * The token and time limits of an agent that the server enforces: those of each token usage or time
 * limit condition in the agent's termination condition that is the whole condition, or is reached
 * from the top only through {@code or}. Such a condition under any {@code and} is left to the
 * termination worker. A limit that is not set is null. The time limit counts the seconds since the
 * root workflow started.
 */
public record ExecutionLimits(
        Integer maxTotalTokens,
        Integer maxPromptTokens,
        Integer maxCompletionTokens,
        Integer maxSeconds) {

    /** Key of the limits in a compiled agent's workflow definition metadata. */
    public static final String METADATA_KEY = "executionLimits";

    public static final String TOKEN_USAGE = "token_usage";
    public static final String TIME_LIMIT = "time_limit";

    private static final ObjectMapper MAPPER = new ObjectMapperProvider().getObjectMapper();

    private static final Logger log = LoggerFactory.getLogger(ExecutionLimits.class);

    /**
     * @return the enforced limits, or null when the condition has none
     */
    public static ExecutionLimits of(TerminationConfig config) {
        if (config == null || config.getType() == null) {
            return null;
        }
        switch (config.getType()) {
            case TOKEN_USAGE -> {
                ExecutionLimits limits =
                        new ExecutionLimits(
                                config.getMaxTotalTokens(),
                                config.getMaxPromptTokens(),
                                config.getMaxCompletionTokens(),
                                null);
                return limits.isEmpty() ? null : limits;
            }
            case TIME_LIMIT -> {
                return config.getMaxSeconds() == null
                        ? null
                        : new ExecutionLimits(null, null, null, config.getMaxSeconds());
            }
            case "or" -> {
                ExecutionLimits merged = null;
                if (config.getConditions() != null) {
                    for (TerminationConfig condition : config.getConditions()) {
                        merged = smallest(merged, of(condition));
                    }
                }
                return merged;
            }
            default -> {
                return null;
            }
        }
    }

    /**
     * The enforced limits of an agent and every agent under it (sub-agents, planner, fallback,
     * router, agent tools): the smallest of each kind. A limit set on any agent applies to the
     * whole execution. Agents from other frameworks are not read.
     *
     * @return the limits, or null when no agent in the tree has one
     */
    public static ExecutionLimits ofTree(AgentConfig config) {
        return ofTree(config, Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private static ExecutionLimits ofTree(AgentConfig config, Set<AgentConfig> seen) {
        if (config == null || !seen.add(config)) {
            return null;
        }
        return childAgents(config)
                .map(child -> ofTree(child, seen))
                .reduce(of(config.getTermination()), ExecutionLimits::smallest);
    }

    /**
     * Sub-agents, planner, fallback, router and agent tools; null entries are skipped by ofTree.
     */
    private static Stream<AgentConfig> childAgents(AgentConfig config) {
        AgentConfig router = config.getRouter() instanceof AgentConfig agent ? agent : null;
        Stream<AgentConfig> agentTools =
                streamOf(config.getTools()).map(tool -> agentToolConfig(tool, config.getName()));
        return Stream.of(
                        streamOf(config.getAgents()),
                        Stream.of(config.getPlanner(), config.getFallback(), router),
                        agentTools)
                .flatMap(stream -> stream);
    }

    private static <T> Stream<T> streamOf(List<T> list) {
        return Optional.ofNullable(list).stream().flatMap(List::stream);
    }

    @SuppressWarnings("unchecked")
    private static AgentConfig agentToolConfig(ToolConfig tool, String agentName) {
        if (!"agent_tool".equals(tool.getToolType()) || tool.getConfig() == null) {
            return null;
        }
        Object child = tool.getConfig().get("agentConfig");
        if (child instanceof AgentConfig agentConfig) {
            return agentConfig;
        }
        if (child instanceof Map<?, ?> map
                && map.get("_framework") == null
                && map.get("framework") == null) {
            try {
                return MAPPER.convertValue(map, AgentConfig.class);
            } catch (JacksonException e) {
                // The tool's own token limits are then not part of the agent's limits.
                log.warn(
                        "Agent tool {} of agent {} has an unreadable agentConfig; its token"
                                + " limits are ignored",
                        tool.getName(),
                        agentName,
                        e);
                return null;
            }
        }
        return null;
    }

    /**
     * Whether the condition is only token usage and time limit conditions joined by {@code or}.
     * Then the server enforces all of it, and the agent needs no termination worker.
     */
    public static boolean coversWholeCondition(TerminationConfig config) {
        if (config == null || config.getType() == null) {
            return false;
        }
        return switch (config.getType()) {
            case TOKEN_USAGE, TIME_LIMIT -> of(config) != null;
            case "or" ->
                    config.getConditions() != null
                            && !config.getConditions().isEmpty()
                            && config.getConditions().stream()
                                    .allMatch(ExecutionLimits::coversWholeCondition);
            default -> false;
        };
    }

    /** Reads limits written by {@link #toMap()}; null when absent or empty. */
    public static ExecutionLimits fromMap(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return null;
        }
        ExecutionLimits limits =
                new ExecutionLimits(
                        toInteger(map.get("maxTotalTokens")),
                        toInteger(map.get("maxPromptTokens")),
                        toInteger(map.get("maxCompletionTokens")),
                        toInteger(map.get("maxSeconds")));
        return limits.isEmpty() ? null : limits;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        if (maxTotalTokens != null) map.put("maxTotalTokens", maxTotalTokens);
        if (maxPromptTokens != null) map.put("maxPromptTokens", maxPromptTokens);
        if (maxCompletionTokens != null) map.put("maxCompletionTokens", maxCompletionTokens);
        if (maxSeconds != null) map.put("maxSeconds", maxSeconds);
        return map;
    }

    /** Whether a token limit is set, so the token usage has to be counted. */
    public boolean hasTokenLimits() {
        return maxTotalTokens != null || maxPromptTokens != null || maxCompletionTokens != null;
    }

    /**
     * The first limit reached (usage or elapsed time greater than or equal to the limit), as a
     * reason for the stop; null when no limit is reached.
     *
     * @param usage the token usage, or null when no token limit is set
     * @param elapsedSeconds the seconds since the root workflow started
     */
    public String reachedReason(AggregateTokenUsage usage, long elapsedSeconds) {
        if (maxSeconds != null && elapsedSeconds >= maxSeconds) {
            return "Elapsed seconds (" + elapsedSeconds + ") >= limit (" + maxSeconds + ")";
        }
        if (usage == null) {
            return null;
        }
        if (maxTotalTokens != null && usage.getTotalTokens() >= maxTotalTokens) {
            return "Total tokens ("
                    + usage.getTotalTokens()
                    + ") >= limit ("
                    + maxTotalTokens
                    + ")";
        }
        if (maxPromptTokens != null && usage.getPromptTokens() >= maxPromptTokens) {
            return "Prompt tokens ("
                    + usage.getPromptTokens()
                    + ") >= limit ("
                    + maxPromptTokens
                    + ")";
        }
        if (maxCompletionTokens != null && usage.getCompletionTokens() >= maxCompletionTokens) {
            return "Completion tokens ("
                    + usage.getCompletionTokens()
                    + ") >= limit ("
                    + maxCompletionTokens
                    + ")";
        }
        return null;
    }

    private boolean isEmpty() {
        return !hasTokenLimits() && maxSeconds == null;
    }

    /** In an {@code or}, the first limit reached stops the loop, so the smallest one counts. */
    private static ExecutionLimits smallest(ExecutionLimits a, ExecutionLimits b) {
        if (a == null) return b;
        if (b == null) return a;
        return new ExecutionLimits(
                min(a.maxTotalTokens, b.maxTotalTokens),
                min(a.maxPromptTokens, b.maxPromptTokens),
                min(a.maxCompletionTokens, b.maxCompletionTokens),
                min(a.maxSeconds, b.maxSeconds));
    }

    private static Integer min(Integer a, Integer b) {
        if (a == null) return b;
        if (b == null) return a;
        return Math.min(a, b);
    }

    private static Integer toInteger(Object value) {
        if (value instanceof Number number) return number.intValue();
        if (value instanceof String text) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }
}
