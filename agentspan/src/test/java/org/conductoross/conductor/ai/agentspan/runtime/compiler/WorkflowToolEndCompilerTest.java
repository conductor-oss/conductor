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
package org.conductoross.conductor.ai.agentspan.runtime.compiler;

import java.util.List;
import java.util.Map;

import org.conductoross.conductor.common.metadata.agent.*;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;

import static org.assertj.core.api.Assertions.assertThat;

class WorkflowToolEndCompilerTest {

    private static final String END_CHECK = "AGENT_WORKFLOW_END_CHECK";
    private static final String END_WAIT = "AGENT_WORKFLOW_END_WAIT";

    private final AgentCompiler compiler = new AgentCompiler();

    private static ToolConfig tool(String name, String type) {
        return ToolConfig.builder()
                .name(name)
                .description(name)
                .inputSchema(Map.of("type", "object"))
                .toolType(type)
                .build();
    }

    private static AgentConfig agent(String name, List<ToolConfig> tools) {
        return AgentConfig.builder().name(name).model("openai/gpt-4o").tools(tools).build();
    }

    private static WorkflowTask loop(WorkflowDef wf) {
        return wf.getTasks().stream()
                .filter(t -> "DO_WHILE".equals(t.getType()))
                .findFirst()
                .orElseThrow();
    }

    private static WorkflowTask llm(WorkflowTask loop) {
        return loop.getLoopOver().stream()
                .filter(t -> t.getTaskReferenceName().endsWith("_llm"))
                .findFirst()
                .orElseThrow();
    }

    private static List<String> types(List<WorkflowTask> tasks) {
        return tasks.stream().map(WorkflowTask::getType).toList();
    }

    @Test
    void anAgentWithAWorkflowToolGetsTheCheckTheReminderAndTheWait() {
        WorkflowDef wf =
                compiler.compile(
                        agent(
                                "sre",
                                List.of(tool("start_server", "workflow"), tool("calc", "worker"))));
        WorkflowTask loop = loop(wf);

        assertThat(types(loop.getLoopOver())).contains(END_CHECK);
        WorkflowTask route =
                loop.getLoopOver().stream()
                        .filter(t -> "sre_workflow_end_route".equals(t.getTaskReferenceName()))
                        .findFirst()
                        .orElseThrow();
        assertThat(route.getDecisionCases().get("retry"))
                .extracting(WorkflowTask::getTaskReferenceName)
                .containsExactly("sre_workflow_reminder");
        assertThat(llm(loop).getInputParameters().get("participants"))
                .isEqualTo(Map.of("sre_workflow_reminder", "user"));
        assertThat(loop.getLoopCondition())
                .contains(
                        "($.sre_workflow_end_check != null &&"
                                + " $.sre_workflow_end_check.should_continue == true)");
        assertThat(loop.getInputParameters()).containsKey("sre_workflow_end_check");

        List<String> topLevel = types(wf.getTasks());
        assertThat(topLevel.indexOf(END_WAIT)).isEqualTo(topLevel.indexOf("DO_WHILE") + 1);
        WorkflowTask wait = wf.getTasks().get(topLevel.indexOf(END_WAIT));
        // No limit in the tree, so no token check to read.
        assertThat(wait.getInputParameters()).doesNotContainKey("limitStop");
        assertThat(wf.getOutputParameters())
                .containsEntry(
                        "startedWorkflows", "${sre_workflow_end_wait.output.startedWorkflows}");
    }

    @Test
    void anAgentWithoutAWorkflowToolIsUnchanged() {
        WorkflowDef wf = compiler.compile(agent("plain", List.of(tool("calc", "worker"))));

        assertThat(wf.collectTasks())
                .extracting(WorkflowTask::getType)
                .doesNotContain(END_CHECK, END_WAIT);
        assertThat(llm(loop(wf)).getInputParameters()).doesNotContainKey("participants");
        assertThat(loop(wf).getLoopCondition()).doesNotContain("workflow_end_check");
        assertThat(wf.getOutputParameters()).doesNotContainKey("startedWorkflows");
    }

    @Test
    void aHybridAgentWithAWorkflowToolGetsTheCheckAndTheWaitBeforeTheTransfer() {
        AgentConfig config =
                AgentConfig.builder()
                        .name("lead")
                        .model("openai/gpt-4o")
                        .tools(List.of(tool("start_server", "workflow")))
                        .agents(
                                List.of(
                                        AgentConfig.builder()
                                                .name("helper")
                                                .model("openai/gpt-4o")
                                                .build()))
                        .build();

        WorkflowDef wf = compiler.compile(config);
        WorkflowTask loop = loop(wf);

        assertThat(types(loop.getLoopOver())).contains(END_CHECK);
        assertThat(llm(loop).getInputParameters().get("participants"))
                .isEqualTo(Map.of("lead_workflow_reminder", "user"));
        assertThat(loop.getLoopCondition())
                .contains("$.lead_workflow_end_check.should_continue == true");
        List<String> refs = wf.getTasks().stream().map(WorkflowTask::getTaskReferenceName).toList();
        assertThat(refs.indexOf("lead_workflow_end_wait"))
                .isEqualTo(refs.indexOf("lead_loop") + 1)
                .isLessThan(refs.indexOf("lead_transfer_check"));
        assertThat(wf.getOutputParameters()).containsKey("startedWorkflows");
    }

    @Test
    void theWaitReadsTheTokenCheckWhenTheAgentHasALimit() {
        AgentConfig config =
                AgentConfig.builder()
                        .name("sre")
                        .model("openai/gpt-4o")
                        .tools(List.of(tool("start_server", "workflow")))
                        .termination(
                                TerminationConfig.builder()
                                        .type("time_limit")
                                        .maxSeconds(60)
                                        .build())
                        .build();

        WorkflowDef wf = compiler.compile(config);

        WorkflowTask wait =
                wf.getTasks().stream()
                        .filter(t -> END_WAIT.equals(t.getType()))
                        .findFirst()
                        .orElseThrow();
        assertThat(wait.getInputParameters())
                .containsEntry("limitStop", "${sre_loop_token_stop_when.output.stop}");
        assertThat(loop(wf).getLoopOver())
                .anyMatch(t -> "sre_loop_token_stop_when".equals(t.getTaskReferenceName()));
    }

    @Test
    void aSwarmAgentWithAWorkflowToolGetsTheCheckAndTheWaitBeforeTheTransferMessage() {
        WorkflowDef wf =
                new MultiAgentCompiler(compiler)
                        .compileSwarmAgentWorkflow(
                                agent("sre", List.of(tool("start_server", "workflow"))),
                                List.of(tool("transfer_to_billing", "worker")));
        WorkflowTask loop = loop(wf);

        assertThat(types(loop.getLoopOver())).contains(END_CHECK);
        assertThat(llm(loop).getInputParameters().get("participants"))
                .isEqualTo(Map.of("sre_workflow_reminder", "user"));
        assertThat(loop.getLoopCondition())
                .contains(
                        "($.sre_workflow_end_check != null &&"
                                + " $.sre_workflow_end_check.should_continue == true)");
        assertThat(loop.getInputParameters()).containsKey("sre_workflow_end_check");

        List<String> topLevel =
                wf.getTasks().stream().map(WorkflowTask::getTaskReferenceName).toList();
        assertThat(topLevel.indexOf("sre_workflow_end_wait"))
                .isEqualTo(topLevel.indexOf("sre_loop") + 1)
                .isLessThan(topLevel.indexOf("sre_transfer_msg"));
        assertThat(wf.getOutputParameters())
                .containsEntry(
                        "startedWorkflows", "${sre_workflow_end_wait.output.startedWorkflows}");
    }

    @Test
    void aSwarmAgentWithoutAWorkflowToolIsUnchanged() {
        WorkflowDef wf =
                new MultiAgentCompiler(compiler)
                        .compileSwarmAgentWorkflow(
                                agent("plain", List.of(tool("calc", "worker"))),
                                List.of(tool("transfer_to_billing", "worker")));

        assertThat(wf.collectTasks())
                .extracting(WorkflowTask::getType)
                .doesNotContain(END_CHECK, END_WAIT);
        assertThat(llm(loop(wf)).getInputParameters()).doesNotContainKey("participants");
        assertThat(loop(wf).getLoopCondition()).doesNotContain("workflow_end_check");
        assertThat(wf.getOutputParameters()).doesNotContainKey("startedWorkflows");
    }
}
