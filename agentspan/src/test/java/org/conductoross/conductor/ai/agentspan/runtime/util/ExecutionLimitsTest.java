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

import java.util.List;
import java.util.Map;

import org.conductoross.conductor.common.metadata.agent.AgentConfig;
import org.conductoross.conductor.common.metadata.agent.TerminationConfig;
import org.conductoross.conductor.common.metadata.agent.ToolConfig;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.run.AggregateTokenUsage;

import static org.assertj.core.api.Assertions.assertThat;

class ExecutionLimitsTest {

    @Test
    void tokenConditionAloneIsEnforced() {
        assertThat(ExecutionLimits.of(tokens(1000, null, null)))
                .isEqualTo(new ExecutionLimits(1000, null, null, null));
    }

    @Test
    void orTakesTheSmallestLimitOfEachKind() {
        TerminationConfig or = or(tokens(1000, 800, null), text("DONE"), tokens(500, null, 90));

        assertThat(ExecutionLimits.of(or)).isEqualTo(new ExecutionLimits(500, 800, 90, null));
    }

    @Test
    void nestedOrIsEnforced() {
        assertThat(ExecutionLimits.of(or(text("DONE"), or(text("STOP"), tokens(700, null, null)))))
                .isEqualTo(new ExecutionLimits(700, null, null, null));
    }

    @Test
    void andIsLeftToTheWorker() {
        assertThat(ExecutionLimits.of(and(text("DONE"), tokens(1000, null, null)))).isNull();
    }

    @Test
    void orInsideAndIsLeftToTheWorker() {
        assertThat(ExecutionLimits.of(and(text("DONE"), or(tokens(1000, null, null), text("X")))))
                .isNull();
    }

    @Test
    void noTokenConditionHasNoLimits() {
        assertThat(ExecutionLimits.of(text("DONE"))).isNull();
        assertThat(ExecutionLimits.of(null)).isNull();
        assertThat(ExecutionLimits.of(tokens(null, null, null))).isNull();
    }

    @Test
    void onlyTokenConditionsJoinedByOrCoverTheWholeCondition() {
        assertThat(ExecutionLimits.coversWholeCondition(tokens(1000, null, null))).isTrue();
        assertThat(
                        ExecutionLimits.coversWholeCondition(
                                or(tokens(1000, null, null), tokens(5, 5, 5))))
                .isTrue();
        assertThat(ExecutionLimits.coversWholeCondition(or(tokens(1000, null, null), text("DONE"))))
                .isFalse();
        assertThat(
                        ExecutionLimits.coversWholeCondition(
                                and(tokens(1000, null, null), tokens(9, 9, 9))))
                .isFalse();
        assertThat(ExecutionLimits.coversWholeCondition(text("DONE"))).isFalse();
    }

    @Test
    void reachedMeansGreaterThanOrEqual() {
        ExecutionLimits limits = new ExecutionLimits(100, null, null, null);

        assertThat(limits.reachedReason(usage(0, 0, 99), 0L)).isNull();
        assertThat(limits.reachedReason(usage(0, 0, 100), 0L))
                .isEqualTo("Total tokens (100) >= limit (100)");
    }

    @Test
    void promptAndCompletionLimitsAreChecked() {
        assertThat(new ExecutionLimits(null, 50, null, null).reachedReason(usage(60, 0, 60), 0L))
                .isEqualTo("Prompt tokens (60) >= limit (50)");
        assertThat(new ExecutionLimits(null, null, 10, null).reachedReason(usage(0, 12, 12), 0L))
                .isEqualTo("Completion tokens (12) >= limit (10)");
    }

    @Test
    void mapRoundTrip() {
        ExecutionLimits limits = new ExecutionLimits(1000, null, 90, null);

        assertThat(limits.toMap())
                .isEqualTo(Map.of("maxTotalTokens", 1000, "maxCompletionTokens", 90));
        assertThat(ExecutionLimits.fromMap(limits.toMap())).isEqualTo(limits);
        assertThat(ExecutionLimits.fromMap(Map.of())).isNull();
        assertThat(ExecutionLimits.fromMap("not a map")).isNull();
    }

    @Test
    void timeLimitAloneIsEnforced() {
        assertThat(ExecutionLimits.of(seconds(60)))
                .isEqualTo(new ExecutionLimits(null, null, null, 60));
        assertThat(ExecutionLimits.coversWholeCondition(seconds(60))).isTrue();
    }

    @Test
    void timeAndTokenLimitsJoinedByOrAreBothEnforced() {
        TerminationConfig or = or(seconds(600), tokens(1000, null, null), seconds(300));

        assertThat(ExecutionLimits.of(or)).isEqualTo(new ExecutionLimits(1000, null, null, 300));
        assertThat(ExecutionLimits.coversWholeCondition(or)).isTrue();
    }

    @Test
    void timeLimitUnderAndIsLeftToTheWorker() {
        TerminationConfig and = and(text("DONE"), seconds(60));

        assertThat(ExecutionLimits.of(and)).isNull();
        assertThat(ExecutionLimits.coversWholeCondition(and)).isFalse();
    }

    @Test
    void timeLimitIsReachedAtTheLimit() {
        ExecutionLimits limits = new ExecutionLimits(null, null, null, 60);

        assertThat(limits.reachedReason(null, 59)).isNull();
        assertThat(limits.reachedReason(null, 60)).isEqualTo("Elapsed seconds (60) >= limit (60)");
        assertThat(limits.hasTokenLimits()).isFalse();
    }

    @Test
    void theTimeLimitIsCheckedWithTheTokenLimits() {
        ExecutionLimits limits = new ExecutionLimits(1000, null, null, 60);

        assertThat(limits.reachedReason(usage(10, 10, 20), 30)).isNull();
        assertThat(limits.reachedReason(usage(900, 200, 1100), 30))
                .isEqualTo("Total tokens (1100) >= limit (1000)");
        assertThat(limits.reachedReason(usage(10, 10, 20), 61))
                .isEqualTo("Elapsed seconds (61) >= limit (60)");
    }

    @Test
    void timeLimitMapRoundTrip() {
        ExecutionLimits limits = new ExecutionLimits(1000, null, null, 60);

        assertThat(limits.toMap()).isEqualTo(Map.of("maxTotalTokens", 1000, "maxSeconds", 60));
        assertThat(ExecutionLimits.fromMap(limits.toMap())).isEqualTo(limits);
    }

    @Test
    void theTreeTakesTheSmallestTimeLimit() {
        AgentConfig root =
                AgentConfig.builder()
                        .name("root")
                        .termination(seconds(600))
                        .agents(List.of(agent("child", seconds(120)), agent("other", null)))
                        .build();

        assertThat(ExecutionLimits.ofTree(root))
                .isEqualTo(new ExecutionLimits(null, null, null, 120));
    }

    private static TerminationConfig seconds(int maxSeconds) {
        return TerminationConfig.builder().type("time_limit").maxSeconds(maxSeconds).build();
    }

    private static TerminationConfig tokens(Integer total, Integer prompt, Integer completion) {
        return TerminationConfig.builder()
                .type("token_usage")
                .maxTotalTokens(total)
                .maxPromptTokens(prompt)
                .maxCompletionTokens(completion)
                .build();
    }

    private static TerminationConfig text(String text) {
        return TerminationConfig.builder().type("text_mention").text(text).build();
    }

    private static TerminationConfig or(TerminationConfig... conditions) {
        return TerminationConfig.builder().type("or").conditions(List.of(conditions)).build();
    }

    private static TerminationConfig and(TerminationConfig... conditions) {
        return TerminationConfig.builder().type("and").conditions(List.of(conditions)).build();
    }

    private static AggregateTokenUsage usage(long prompt, long completion, long total) {
        AggregateTokenUsage usage = new AggregateTokenUsage();
        usage.setPromptTokens(prompt);
        usage.setCompletionTokens(completion);
        usage.setTotalTokens(total);
        return usage;
    }

    @Test
    void theTreeTakesTheSmallestLimitOfEveryAgent() {
        AgentConfig deep = agent("deep", tokens(300, null));
        AgentConfig toolChild = agent("tool_child", null);
        toolChild.setAgents(List.of(deep));
        AgentConfig root = agent("root", tokens(5000, null));
        root.setAgents(List.of(agent("sub", tokens(800, 200))));
        root.setPlanner(agent("planner", tokens(null, 100)));
        root.setTools(
                List.of(
                        ToolConfig.builder()
                                .name("tool_child")
                                .toolType("agent_tool")
                                .config(Map.of("agentConfig", toolChild))
                                .build()));

        assertThat(ExecutionLimits.ofTree(root))
                .isEqualTo(new ExecutionLimits(300, 100, null, null));
    }

    @Test
    void anAgentToolSentAsAMapIsRead() {
        AgentConfig root = agent("root", null);
        root.setTools(
                List.of(
                        ToolConfig.builder()
                                .name("child")
                                .toolType("agent_tool")
                                .config(
                                        Map.of(
                                                "agentConfig",
                                                Map.of(
                                                        "name",
                                                        "child",
                                                        "termination",
                                                        Map.of(
                                                                "type",
                                                                "token_usage",
                                                                "maxTotalTokens",
                                                                700))))
                                .build()));

        assertThat(ExecutionLimits.ofTree(root))
                .isEqualTo(new ExecutionLimits(700, null, null, null));
    }

    @Test
    void aTreeWithoutLimitsHasNone() {
        AgentConfig root = agent("root", null);
        root.setAgents(List.of(agent("sub", null)));

        assertThat(ExecutionLimits.ofTree(root)).isNull();
    }

    @Test
    void aFallbackAgentLimitIsPartOfTheTree() {
        AgentConfig root = agent("root", tokens(5000, null));
        root.setFallback(agent("fallback", tokens(400, null)));

        assertThat(ExecutionLimits.ofTree(root))
                .isEqualTo(new ExecutionLimits(400, null, null, null));
    }

    @Test
    void aRouterAgentLimitIsPartOfTheTree() {
        AgentConfig root = agent("root", null);
        root.setRouter(agent("router", tokens(250, null)));

        assertThat(ExecutionLimits.ofTree(root))
                .isEqualTo(new ExecutionLimits(250, null, null, null));
    }

    @Test
    void anAgentReachedAgainDoesNotLoopForever() {
        AgentConfig root = agent("root", tokens(5000, null));
        AgentConfig sub = agent("sub", tokens(600, null));
        // The sub-agent points back at the root: the walk must still end.
        sub.setAgents(List.of(root));
        root.setAgents(List.of(sub, sub));

        assertThat(ExecutionLimits.ofTree(root))
                .isEqualTo(new ExecutionLimits(600, null, null, null));
    }

    @Test
    void anUnreadableAgentToolIsSkipped() {
        AgentConfig root = agent("root", tokens(5000, null));
        // maxTurns is not a number, so the config cannot be read. Its own limit of 100 must
        // then not apply: a result of 100 would mean the broken config was read after all.
        Map<String, Object> broken =
                Map.of(
                        "name",
                        "broken",
                        "maxTurns",
                        "many",
                        "termination",
                        Map.of("type", "token_usage", "maxTotalTokens", 100));
        root.setTools(
                List.of(
                        ToolConfig.builder()
                                .name("broken")
                                .toolType("agent_tool")
                                .config(Map.of("agentConfig", broken))
                                .build()));

        assertThat(ExecutionLimits.ofTree(root))
                .isEqualTo(new ExecutionLimits(5000, null, null, null));
    }

    private static AgentConfig agent(String name, TerminationConfig termination) {
        return AgentConfig.builder().name(name).termination(termination).build();
    }

    private static TerminationConfig tokens(Integer total, Integer prompt) {
        return TerminationConfig.builder()
                .type("token_usage")
                .maxTotalTokens(total)
                .maxPromptTokens(prompt)
                .build();
    }
}
