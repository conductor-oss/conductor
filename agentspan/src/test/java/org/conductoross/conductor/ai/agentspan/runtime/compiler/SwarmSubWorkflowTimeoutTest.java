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
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The {@code <agent>_swarm_wf} sub-workflows generated for SWARM participants must use the agent's
 * {@code timeoutSeconds}, not the 60 s base timeout from {@code AgentCompiler.createWorkflow}.
 */
class SwarmSubWorkflowTimeoutTest {

    private static final String MODEL = "openai/gpt-4o";
    private static final List<String> SWARM_WRAPPERS =
            List.of("team_swarm_wf", "lead_swarm_wf", "worker_a_swarm_wf", "worker_b_swarm_wf");

    @Test
    void swarmSubWorkflowsUseAgentTimeout() {
        Map<String, WorkflowDef> defs = compileAll(nestedSwarm(300));

        assertThat(defs).containsKeys(SWARM_WRAPPERS.toArray(String[]::new));
        assertThat(defs)
                .allSatisfy(
                        (name, def) -> {
                            assertThat(def.getTimeoutSeconds()).as(name).isEqualTo(300L);
                            assertThat(def.getTimeoutPolicy())
                                    .as(name)
                                    .isEqualTo(WorkflowDef.TimeoutPolicy.TIME_OUT_WF);
                        });
    }

    @Test
    void swarmSubWorkflowsWithoutAgentTimeoutAreNotCappedAt60Seconds() {
        Map<String, WorkflowDef> defs = compileAll(nestedSwarm(0));

        assertThat(defs).containsKeys(SWARM_WRAPPERS.toArray(String[]::new));
        assertThat(defs)
                .allSatisfy((name, def) -> assertThat(def.getTimeoutSeconds()).as(name).isZero());
    }

    /** team (SWARM) → [lead (SWARM → [worker_b]), worker_a]. */
    private static AgentConfig nestedSwarm(int timeoutSeconds) {
        AgentConfig lead = agent("lead", timeoutSeconds);
        lead.setStrategy(AgentConfig.Strategy.SWARM);
        lead.setAgents(List.of(agent("worker_b", timeoutSeconds)));

        AgentConfig team = agent("team", timeoutSeconds);
        team.setStrategy(AgentConfig.Strategy.SWARM);
        team.setAgents(List.of(lead, agent("worker_a", timeoutSeconds)));
        return team;
    }

    private static AgentConfig agent(String name, int timeoutSeconds) {
        return AgentConfig.builder()
                .name(name)
                .model(MODEL)
                .instructions("do " + name)
                .maxTurns(3)
                .timeoutSeconds(timeoutSeconds)
                .build();
    }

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
            if (task.getSubWorkflowParam() != null
                    && task.getSubWorkflowParam().getWorkflowDef() != null) {
                WorkflowDef def = task.getSubWorkflowParam().getWorkflowDef();
                out.put(def.getName(), def);
                collectEmbeddedDefs(def.getTasks(), out);
            }
        }
    }
}
