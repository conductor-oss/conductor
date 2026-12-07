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
package org.conductoross.conductor.ai.agentspan.runtime.compiler;

import java.util.*;

import org.conductoross.conductor.common.metadata.agent.AgentConfig;
import org.conductoross.conductor.common.metadata.agent.GuardrailConfig;
import org.conductoross.conductor.common.metadata.agent.ToolConfig;
import org.conductoross.conductor.common.metadata.agent.WorkerRef;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every workflow the agent compiler generates must use the agent's {@code timeoutSeconds}. None may
 * keep the 60 s base timeout from {@code AgentCompiler.createWorkflow}.
 */
class AgentTimeoutCoverageTest {

    private static final int TIMEOUT = 300;
    private static final String MODEL = "openai/gpt-4o";

    @Test
    void agentWithoutToolsUsesAgentTimeout() {
        assertTimeout(new AgentCompiler().compile(agent("solo", false, TIMEOUT)), TIMEOUT);
    }

    @Test
    void agentWithoutToolsOrTimeoutHasNoWorkflowTimeout() {
        WorkflowDef wf = new AgentCompiler().compile(agent("solo", false, 0));
        assertThat(wf.getTimeoutSeconds()).isZero();
    }

    @ParameterizedTest
    @EnumSource(AgentConfig.Strategy.class)
    void everyGeneratedWorkflowUsesAgentTimeout(AgentConfig.Strategy strategy) {
        Map<String, WorkflowDef> defs = compileAll(multiAgent(strategy, TIMEOUT));

        assertThat(defs).allSatisfy((name, def) -> assertTimeout(def, TIMEOUT, name));
    }

    @ParameterizedTest
    @EnumSource(AgentConfig.Strategy.class)
    void noGeneratedWorkflowKeepsTheBaseTimeoutWhenAgentsSetNone(AgentConfig.Strategy strategy) {
        Map<String, WorkflowDef> defs = compileAll(multiAgent(strategy, 0));

        assertThat(defs)
                .allSatisfy((name, def) -> assertThat(def.getTimeoutSeconds()).as(name).isZero());
    }

    @Test
    void handoffRouterSubWorkflowUsesParentTimeout() {
        // A HANDOFF parent without tools uses the router sub-workflow. No guardrails and children
        // with tools, so only the router sub-workflow is under test.
        AgentConfig parent = agent("boss", false, TIMEOUT);
        parent.setStrategy(AgentConfig.Strategy.HANDOFF);
        parent.setAgents(List.of(agent("kid_a", true, TIMEOUT), agent("kid_b", true, TIMEOUT)));

        Map<String, WorkflowDef> defs = compileAll(parent);

        assertThat(defs).containsKey("boss_router_wf");
        assertTimeout(defs.get("boss_router_wf"), TIMEOUT, "boss_router_wf");
    }

    @Test
    void frameworkPassthroughUsesAgentTimeout() {
        AgentConfig config =
                AgentConfig.builder()
                        .name("my_graph")
                        .metadata(Map.of("_framework_passthrough", true))
                        .tools(
                                List.of(
                                        ToolConfig.builder()
                                                .name("my_graph")
                                                .toolType("worker")
                                                .build()))
                        .timeoutSeconds(TIMEOUT)
                        .build();

        assertTimeout(new AgentCompiler().compile(config), TIMEOUT);
    }

    @Test
    void graphStructureUsesAgentTimeout() {
        Map<String, Object> graphStructure =
                Map.of(
                        "nodes",
                        List.of(Map.of("name", "fetch", "_worker_ref", "seq_graph_fetch")),
                        "edges",
                        List.of(
                                Map.of("source", "__start__", "target", "fetch"),
                                Map.of("source", "fetch", "target", "__end__")),
                        "input_key",
                        "query");
        AgentConfig config =
                AgentConfig.builder()
                        .name("seq_graph")
                        .metadata(Map.of("_graph_structure", graphStructure))
                        .tools(
                                List.of(
                                        ToolConfig.builder()
                                                .name("seq_graph_fetch")
                                                .toolType("worker")
                                                .build()))
                        .timeoutSeconds(TIMEOUT)
                        .build();

        assertTimeout(new AgentCompiler().compile(config), TIMEOUT);
    }

    // ── fixtures ──────────────────────────────────────────────────

    /**
     * Parent with an output guardrail and two children without tools. This shape reaches the
     * guardrail wrapper and the no-tools path in every strategy.
     */
    private static AgentConfig multiAgent(AgentConfig.Strategy strategy, int timeoutSeconds) {
        AgentConfig parent = agent("boss", true, timeoutSeconds);
        parent.setStrategy(strategy);
        parent.setAgents(
                List.of(
                        agent("kid_a", false, timeoutSeconds),
                        agent("kid_b", false, timeoutSeconds)));
        parent.setGuardrails(
                List.of(
                        GuardrailConfig.builder()
                                .name("no_secret")
                                .guardrailType("regex")
                                .position("output")
                                .onFail("retry")
                                .patterns(List.of("secret"))
                                .mode("block")
                                .build()));
        if (strategy == AgentConfig.Strategy.ROUTER) {
            parent.setRouter(WorkerRef.builder().taskName("route_fn").build());
        }
        if (strategy == AgentConfig.Strategy.PLAN_EXECUTE) {
            parent.setPlanner(agent("planner", false, timeoutSeconds));
        }
        return parent;
    }

    private static AgentConfig agent(String name, boolean withTool, int timeoutSeconds) {
        return AgentConfig.builder()
                .name(name)
                .model(MODEL)
                .instructions("do " + name)
                .maxTurns(3)
                .timeoutSeconds(timeoutSeconds)
                .tools(
                        withTool
                                ? List.of(
                                        ToolConfig.builder()
                                                .name(name + "_tool")
                                                .description(name + " tool")
                                                .inputSchema(Map.of("type", "object"))
                                                .toolType("worker")
                                                .build())
                                : null)
                .build();
    }

    private static void assertTimeout(WorkflowDef def, int expected) {
        assertTimeout(def, expected, def.getName());
    }

    private static void assertTimeout(WorkflowDef def, int expected, String label) {
        assertThat(def.getTimeoutSeconds()).as(label).isEqualTo((long) expected);
        assertThat(def.getTimeoutPolicy())
                .as(label)
                .isEqualTo(WorkflowDef.TimeoutPolicy.TIME_OUT_WF);
    }

    /** The root definition plus every definition embedded in a SUB_WORKFLOW task, by name. */
    private static Map<String, WorkflowDef> compileAll(AgentConfig config) {
        WorkflowDef root = new AgentCompiler().compile(config);
        Map<String, WorkflowDef> defs = new LinkedHashMap<>();
        defs.put(root.getName(), root);
        collectEmbeddedDefs(root.getTasks(), defs);
        return defs;
    }

    private static void collectEmbeddedDefs(
            List<WorkflowTask> tasks, Map<String, WorkflowDef> out) {
        if (tasks == null) return;
        for (WorkflowTask task : tasks) {
            collectEmbeddedDefs(task.getLoopOver(), out);
            if (task.getDecisionCases() != null) {
                task.getDecisionCases().values().forEach(b -> collectEmbeddedDefs(b, out));
            }
            collectEmbeddedDefs(task.getDefaultCase(), out);
            if (task.getForkTasks() != null) {
                task.getForkTasks().forEach(b -> collectEmbeddedDefs(b, out));
            }
            // PLAN_EXECUTE's plan sub-workflow is a runtime expression (a String), not a def.
            if (task.getSubWorkflowParam() != null
                    && task.getSubWorkflowParam().getWorkflowDefinition()
                            instanceof WorkflowDef def) {
                String key = def.getName();
                while (out.containsKey(key)) key = key + "'";
                out.put(key, def);
                collectEmbeddedDefs(def.getTasks(), out);
            }
        }
    }
}
