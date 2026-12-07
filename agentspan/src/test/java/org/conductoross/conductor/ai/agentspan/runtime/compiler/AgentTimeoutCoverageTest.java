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
 * Workflows built from {@code AgentCompiler.createWorkflow} must replace its 60 s base timeout with
 * the agent's {@code timeoutSeconds}. Two paths kept it: agents without tools and the output
 * guardrail wrapper of multi-agent strategies.
 */
class AgentTimeoutCoverageTest {

    private static final int TIMEOUT = 300;
    private static final String MODEL = "openai/gpt-4o";

    @Test
    void agentWithoutToolsUsesAgentTimeout() {
        assertTimeout(new AgentCompiler().compile(agent("solo", false, TIMEOUT)), TIMEOUT, "solo");
    }

    @Test
    void agentWithoutToolsOrTimeoutDoesNotKeepBaseTimeout() {
        WorkflowDef wf = new AgentCompiler().compile(agent("solo", false, 0));
        assertThat(wf.getTimeoutSeconds()).isZero();
    }

    @ParameterizedTest
    @EnumSource(AgentConfig.Strategy.class)
    void subAgentsWithoutToolsUseAgentTimeout(AgentConfig.Strategy strategy) {
        Map<String, WorkflowDef> defs = compileAll(multiAgent(strategy, false, TIMEOUT));

        assertThat(defs).allSatisfy((name, def) -> assertTimeout(def, TIMEOUT, name));
    }

    @ParameterizedTest
    @EnumSource(AgentConfig.Strategy.class)
    void outputGuardrailWrapperUsesAgentTimeout(AgentConfig.Strategy strategy) {
        Map<String, WorkflowDef> defs = compileAll(multiAgent(strategy, true, TIMEOUT));

        assertThat(defs).allSatisfy((name, def) -> assertTimeout(def, TIMEOUT, name));
    }

    @ParameterizedTest
    @EnumSource(AgentConfig.Strategy.class)
    void noWorkflowKeepsBaseTimeoutWhenAgentsSetNone(AgentConfig.Strategy strategy) {
        Map<String, WorkflowDef> defs = compileAll(multiAgent(strategy, true, 0));

        assertThat(defs)
                .allSatisfy((name, def) -> assertThat(def.getTimeoutSeconds()).as(name).isZero());
    }

    // ── fixtures ──────────────────────────────────────────────────

    /**
     * Parent with a tool and two children without tools. The parent has a tool so a HANDOFF parent
     * compiles through compileHybrid, which has no router sub-workflow.
     */
    private static AgentConfig multiAgent(
            AgentConfig.Strategy strategy, boolean outputGuardrail, int timeoutSeconds) {
        AgentConfig parent = agent("boss", true, timeoutSeconds);
        parent.setStrategy(strategy);
        parent.setAgents(
                List.of(
                        agent("kid_a", false, timeoutSeconds),
                        agent("kid_b", false, timeoutSeconds)));
        if (outputGuardrail) {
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
        }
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
