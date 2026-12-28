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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolCallApprovalTaskMapper;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolCallDecision;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolCallDecisionTask;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolForkInputTask;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Check;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.CheckPoint;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Location;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Pipeline;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailReview;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailReviewProcessTask;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailReviewTaskMapper;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailReviewValidateTask;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailTaskTypes;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailVerdictTask;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailWorkerTaskMapper;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolRegexGuardrailTask;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolResultDecision;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolResultDecisionTask;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolStateMergeTask;
import org.conductoross.conductor.common.metadata.agent.GuardrailConfig;
import org.conductoross.conductor.common.metadata.agent.ToolConfig;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.core.execution.evaluators.GraalJSEvaluator;
import com.netflix.conductor.core.utils.ParametersUtils;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.assertj.core.api.Assertions.*;

class ToolCompilerTest {

    @Test
    void testCompileToolSpecs_Worker() {
        ToolConfig tool =
                ToolConfig.builder()
                        .name("search")
                        .description("Search the web")
                        .inputSchema(Map.of("type", "object"))
                        .toolType("worker")
                        .build();

        ToolCompiler tc = new ToolCompiler();
        List<Map<String, Object>> specs = tc.compileToolSpecs(List.of(tool));

        assertThat(specs).hasSize(1);
        assertThat(specs.get(0).get("name")).isEqualTo("search");
        assertThat(specs.get(0).get("type")).isEqualTo("SIMPLE");
    }

    @Test
    void testCompileToolSpecs_Http() {
        ToolConfig tool =
                ToolConfig.builder()
                        .name("weather_api")
                        .description("Get weather")
                        .toolType("http")
                        .config(Map.of("url", "https://api.weather.com", "method", "GET"))
                        .build();

        ToolCompiler tc = new ToolCompiler();
        List<Map<String, Object>> specs = tc.compileToolSpecs(List.of(tool));

        assertThat(specs.get(0).get("type")).isEqualTo("HTTP");
    }

    @Test
    void testCompileToolSpecs_Mcp() {
        ToolConfig tool =
                ToolConfig.builder()
                        .name("mcp_tool")
                        .description("MCP tool")
                        .toolType("mcp")
                        .config(
                                Map.of(
                                        "server_url",
                                        "http://mcp.example.com",
                                        "headers",
                                        Map.of("auth", "key")))
                        .build();

        ToolCompiler tc = new ToolCompiler();
        List<Map<String, Object>> specs = tc.compileToolSpecs(List.of(tool));

        assertThat(specs.get(0).get("type")).isEqualTo("CALL_MCP_TOOL");
        @SuppressWarnings("unchecked")
        Map<String, Object> configParams = (Map<String, Object>) specs.get(0).get("configParams");
        assertThat(configParams.get("mcpServer")).isEqualTo("http://mcp.example.com");
    }

    @Test
    void buildApiDiscoveryTasksUsesListApiToolsForEachUniqueSpec() {
        ToolConfig first = apiTool("https://api.example.test/openapi.json");
        ToolConfig duplicate = apiTool("https://api.example.test/openapi.json");

        ToolCompiler.DiscoveryResult result =
                new ToolCompiler()
                        .buildApiDiscoveryTasks(
                                "support agent",
                                List.of(first, duplicate),
                                List.of(),
                                "openai/gpt-4o");

        assertThat(result.getPreTasks())
                .filteredOn(task -> "LIST_API_TOOLS".equals(task.getType()))
                .singleElement()
                .satisfies(
                        task -> {
                            assertThat(task.getTaskReferenceName())
                                    .isEqualTo("support_agent_list_api_0");
                            assertThat(task.getInputParameters())
                                    .containsEntry(
                                            "specUrl", "https://api.example.test/openapi.json");
                            assertThat(task.getInputParameters().get("headers"))
                                    .isEqualTo(
                                            Map.of(
                                                    "Authorization",
                                                    "Bearer ${workflow.secrets.API_TOKEN}"));
                        });
        assertThat(result.getPreTasks()).noneMatch(task -> "HTTP".equals(task.getType()));
        assertThat(result.getPreTasks())
                .noneMatch(task -> task.getInputParameters().containsKey("specBody"));

        WorkflowTask prepare = taskByRef(result.getPreTasks(), "support_agent_api_prepare");
        assertThat(prepare.getInputParameters())
                .containsEntry("api_discovered_0", "${support_agent_list_api_0.output}");
    }

    @Test
    void buildDiscoveryTasksFeedsApiToolOutputToCombinedPreparation() {
        ToolConfig mcp =
                ToolConfig.builder()
                        .toolType("mcp")
                        .config(Map.of("server_url", "https://mcp.example.test"))
                        .build();

        ToolCompiler.DiscoveryResult result =
                new ToolCompiler()
                        .buildDiscoveryTasks(
                                "support agent",
                                List.of(mcp),
                                List.of(apiTool("https://api.example.test/openapi.json")),
                                List.of(),
                                "openai/gpt-4o");

        assertThat(result.getPreTasks())
                .filteredOn(task -> "LIST_API_TOOLS".equals(task.getType()))
                .singleElement()
                .satisfies(
                        task -> {
                            assertThat(task.getTaskReferenceName())
                                    .isEqualTo("support_agent_list_api_0");
                            assertThat(task.getInputParameters().get("headers"))
                                    .isEqualTo(
                                            Map.of(
                                                    "Authorization",
                                                    "Bearer ${workflow.secrets.API_TOKEN}"));
                        });
        assertThat(result.getPreTasks()).noneMatch(task -> "HTTP".equals(task.getType()));
        assertThat(result.getPreTasks())
                .noneMatch(task -> task.getInputParameters().containsKey("specBody"));

        WorkflowTask prepare = taskByRef(result.getPreTasks(), "support_agent_discovery_prepare");
        assertThat(prepare.getInputParameters())
                .containsEntry("api_discovered_0", "${support_agent_list_api_0.output}");
    }

    private ToolConfig apiTool(String specUrl) {
        return ToolConfig.builder()
                .toolType("api")
                .config(
                        Map.of(
                                "url",
                                specUrl,
                                "headers",
                                Map.of("Authorization", "Bearer ${API_TOKEN}")))
                .build();
    }

    private WorkflowTask taskByRef(List<WorkflowTask> tasks, String referenceName) {
        return tasks.stream()
                .filter(task -> referenceName.equals(task.getTaskReferenceName()))
                .findFirst()
                .orElseThrow();
    }

    @Test
    void testBuildToolCallRouting() {
        ToolCompiler tc = new ToolCompiler();
        WorkflowTask router = tc.buildToolCallRouting("agent", "agent_llm", null, false, "");

        assertThat(router.getType()).isEqualTo("SWITCH");
        assertThat(router.getTaskReferenceName()).isEqualTo("agent_tool_router");
        assertThat(router.getDecisionCases()).containsKey("tool_call");
    }

    @Test
    void testBuildDynamicFork() {
        ToolCompiler tc = new ToolCompiler();
        WorkflowTask fork = tc.buildDynamicFork("agent", "${ref}", "");

        assertThat(fork.getType()).isEqualTo("FORK_JOIN_DYNAMIC");
        assertThat(fork.getDynamicForkTasksParam()).isEqualTo("dynamicTasks");
    }

    @Test
    void testCompileToolSpecs_AgentTool() {
        ToolConfig tool =
                ToolConfig.builder()
                        .name("research_agent")
                        .description("Invoke the research agent")
                        .toolType("agent_tool")
                        .inputSchema(
                                Map.of(
                                        "type", "object",
                                        "properties", Map.of("request", Map.of("type", "string")),
                                        "required", List.of("request")))
                        .config(Map.of("workflowName", "research_agent_wf"))
                        .build();

        ToolCompiler tc = new ToolCompiler();
        List<Map<String, Object>> specs = tc.compileToolSpecs(List.of(tool));

        assertThat(specs).hasSize(1);
        assertThat(specs.get(0).get("name")).isEqualTo("research_agent");
        assertThat(specs.get(0).get("type")).isEqualTo("SUB_WORKFLOW");
    }

    @Test
    void testApprovalRejectionUsesCompletedStatus() {
        ToolConfig tool =
                ToolConfig.builder()
                        .name("send_email")
                        .description("Send an email")
                        .inputSchema(Map.of("type", "object"))
                        .toolType("worker")
                        .approvalRequired(true)
                        .build();

        ToolCompiler tc = new ToolCompiler();
        WorkflowTask router =
                tc.buildToolCallRouting("agent", "agent_llm", List.of(tool), true, "openai/gpt-4o");

        // Navigate into the tool_call case -> approval routing
        List<WorkflowTask> toolCallTasks = router.getDecisionCases().get("tool_call");
        assertThat(toolCallTasks).isNotEmpty();

        // Find the TERMINATE task for rejection (search recursively through the task tree)
        WorkflowTask terminateTask = findTaskByRef(toolCallTasks, "agent_approval_reject");
        assertThat(terminateTask).isNotNull();
        assertThat(terminateTask.getType()).isEqualTo("TERMINATE");
        assertThat(terminateTask.getInputParameters().get("terminationStatus"))
                .isEqualTo("COMPLETED");

        // Find the SET_VARIABLE task for rejection output
        WorkflowTask setVarTask = findTaskByRef(toolCallTasks, "agent_approval_reject_output");
        assertThat(setVarTask).isNotNull();
        assertThat(setVarTask.getType()).isEqualTo("SET_VARIABLE");
        assertThat(setVarTask.getInputParameters().get("finishReason")).isEqualTo("rejected");
    }

    /** Recursively find a task whose reference name exactly matches. */
    private WorkflowTask findTaskByRef(List<WorkflowTask> tasks, String refName) {
        for (WorkflowTask t : tasks) {
            if (refName.equals(t.getTaskReferenceName())) {
                return t;
            }
            // Check decision cases
            if (t.getDecisionCases() != null) {
                for (List<WorkflowTask> caseTasks : t.getDecisionCases().values()) {
                    WorkflowTask found = findTaskByRef(caseTasks, refName);
                    if (found != null) return found;
                }
            }
            // Check default case
            if (t.getDefaultCase() != null) {
                WorkflowTask found = findTaskByRef(t.getDefaultCase(), refName);
                if (found != null) return found;
            }
            // Check loop body
            if (t.getLoopOver() != null) {
                WorkflowTask found = findTaskByRef(t.getLoopOver(), refName);
                if (found != null) return found;
            }
        }
        return null;
    }

    @Test
    void workflowToolAndCompanionToolsAreInBothDispatchConfigs() {
        ToolConfig workflowTool =
                ToolConfig.builder()
                        .name("start_server")
                        .toolType("workflow")
                        .config(
                                Map.of(
                                        "workflowName", "start_server",
                                        "version", 2,
                                        "syncWaitSeconds", 15,
                                        "retryCount", 3,
                                        "retryDelaySeconds", 5))
                        .build();
        ToolConfig wait =
                ToolConfig.builder().name("wait_for_workflow").toolType("workflow_wait").build();
        ToolCompiler tc = new ToolCompiler();

        for (Object[] result :
                List.of(
                        tc.buildEnrichTask("agent", "agent_llm", List.of(workflowTool, wait), ""),
                        tc.buildEnrichTaskDynamic(
                                "agent", "agent_llm", List.of(workflowTool, wait), "", "mcp"))) {
            String script =
                    (String) ((WorkflowTask) result[0]).getInputParameters().get("expression");
            assertThat(script)
                    .contains(
                            "\"start_server\":{\"taskType\":\"AGENT_WORKFLOW_TOOL\","
                                    + "\"workflowName\":\"start_server\",\"version\":2,"
                                    + "\"syncWaitSeconds\":15,\"autoRetryCount\":3,"
                                    + "\"autoRetryDelaySeconds\":5}")
                    .contains("\"wait_for_workflow\":{\"taskType\":\"AGENT_WORKFLOW_WAIT\"}");
        }
    }

    @Test
    void testBuildEnrichTask_AgentTool() {
        ToolConfig agentTool =
                ToolConfig.builder()
                        .name("researcher")
                        .toolType("agent_tool")
                        .config(Map.of("workflowName", "researcher_agent_wf"))
                        .build();

        ToolCompiler tc = new ToolCompiler();
        Object[] result = tc.buildEnrichTask("agent", "agent_llm", List.of(agentTool), "");

        WorkflowTask enrichTask = (WorkflowTask) result[0];
        assertThat(enrichTask.getType()).isEqualTo("INLINE");

        // The enrichment script should contain the agentToolCfg with the workflow name
        String script = (String) enrichTask.getInputParameters().get("expression");
        assertThat(script).contains("agentToolCfg");
        assertThat(script).contains("researcher_agent_wf");
        assertThat(script).contains("SUB_WORKFLOW");
    }

    @Test
    void testBuildEnrichTask_AgentToolWithRetryConfig() {
        ToolConfig agentTool =
                ToolConfig.builder()
                        .name("researcher")
                        .toolType("agent_tool")
                        .config(
                                Map.of(
                                        "workflowName",
                                        "researcher_agent_wf",
                                        "retryCount",
                                        5,
                                        "retryDelaySeconds",
                                        10,
                                        "optional",
                                        false))
                        .build();

        ToolCompiler tc = new ToolCompiler();
        Object[] result = tc.buildEnrichTask("agent", "agent_llm", List.of(agentTool), "");

        WorkflowTask enrichTask = (WorkflowTask) result[0];
        String script = (String) enrichTask.getInputParameters().get("expression");

        // The enrichment script should contain the retry overrides baked into agentToolCfg
        assertThat(script).contains("\"retryCount\":5");
        assertThat(script).contains("\"retryDelaySeconds\":10");
        assertThat(script).contains("\"optional\":false");
    }

    // ── Tool-level guardrail tests ──────────────────────────────────────

    @Test
    void testBuildToolCallRoutingWithResult_hasGuardrails() {
        GuardrailConfig guard =
                GuardrailConfig.builder()
                        .name("no_dangerous_cmds")
                        .guardrailType("regex")
                        .position("input")
                        .onFail("raise")
                        .patterns(List.of("rm\\s+-rf"))
                        .mode("block")
                        .build();

        ToolConfig tool =
                ToolConfig.builder()
                        .name("run_command")
                        .description("Run a CLI command")
                        .inputSchema(Map.of("type", "object"))
                        .toolType("worker")
                        .guardrails(List.of(guard))
                        .build();

        ToolCompiler tc = new ToolCompiler();
        ToolCompiler.ToolCallRoutingResult result =
                tc.buildToolCallRoutingWithResult(
                        "agent", "agent_llm", List.of(tool), false, "openai/gpt-4o");

        // Should have a router task
        assertThat(result.getRouterTask().getType()).isEqualTo("SWITCH");

        // Should have guardrail refs
        assertThat(result.getToolGuardrailRefs()).hasSize(1);

        // tool_call case should contain format + guardrail tasks before fork chain
        List<WorkflowTask> toolCallTasks =
                result.getRouterTask().getDecisionCases().get("tool_call");
        assertThat(toolCallTasks).isNotEmpty();

        // First task: the guardrail block of the guarded tool. Its regex guardrail reads the calls
        // by reference, so the block does not format them (CCOR-13900).
        assertThat(toolCallTasks.get(0).getTaskReferenceName())
                .isEqualTo("agent_run_command_guard");
        assertThat(toolCallTasks.get(0).getType()).isEqualTo("SWITCH");
        List<WorkflowTask> block = toolCallTasks.get(0).getDecisionCases().get("called");
        assertThat(block.get(0).getType()).isEqualTo(ToolRegexGuardrailTask.TASK_TYPE);
        assertThat(findTaskByRef(block, "agent_run_command_format_calls")).isNull();
    }

    /**
     * CCOR-13900: a regex guardrail of a tool gets where the calls are and where the verdicts of
     * the guardrails before it are, not a copy of the content. Its only expression is its retry
     * count.
     */
    @Test
    void regexToolGuardrailGetsReferencesInsteadOfTheContent() {
        GuardrailConfig custom =
                GuardrailConfig.builder()
                        .name("pii")
                        .guardrailType("custom")
                        .taskName("pii")
                        .position("input")
                        .onFail("fix")
                        .build();
        GuardrailConfig regex =
                GuardrailConfig.builder()
                        .name("no_rm")
                        .guardrailType("regex")
                        .position("input")
                        .onFail("raise")
                        .patterns(List.of("rm\\s+-rf"))
                        .mode("block")
                        .build();
        ToolConfig tool =
                ToolConfig.builder()
                        .name("run_command")
                        .description("Run a CLI command")
                        .inputSchema(Map.of("type", "object"))
                        .toolType("worker")
                        .guardrails(List.of(custom, regex))
                        .build();

        List<WorkflowTask> toolCallTasks =
                new ToolCompiler()
                        .buildToolCallRoutingWithResult(
                                "agent", "agent_llm", List.of(tool), false, "openai/gpt-4o")
                        .getRouterTask()
                        .getDecisionCases()
                        .get("tool_call");

        WorkflowTask regexTask =
                findTaskByRef(toolCallTasks, "agent_run_command_tool_regex_guardrail_no_rm");
        assertThat(regexTask.getType()).isEqualTo(ToolRegexGuardrailTask.TASK_TYPE);
        Map<String, Object> input = regexTask.getInputParameters();
        assertThat(input).doesNotContainKeys("content", "expression");
        assertThat(input.get(ToolRegexGuardrailTask.ITERATION))
                .isEqualTo(
                        "${workflow.variables._guardrail_retries_agent_run_command_tool_regex_guardrail_no_rm}");
        input.entrySet().stream()
                .filter(e -> !ToolRegexGuardrailTask.ITERATION.equals(e.getKey()))
                .forEach(e -> assertOnlyTaskIdExpressions(e.getValue()));
        assertThat(Pipeline.fromInput(input.get(ToolRegexGuardrailTask.PIPELINE)))
                .isEqualTo(
                        new Pipeline(
                                        CheckPoint.CALLS,
                                        "run_command",
                                        new Location("agent_llm", "toolCalls"),
                                        null,
                                        List.of(
                                                new Check(
                                                        new Location(
                                                                "agent_run_command_tool_output_guardrail_pii",
                                                                "result"),
                                                        null,
                                                        // The custom guardrail's fix stays in its
                                                        // worker
                                                        // output.
                                                        new Location(
                                                                "agent_run_command_tool_output_guardrail_pii_worker",
                                                                ""),
                                                        // The name, for the summary of the
                                                        // decision.
                                                        "pii")))
                                .withIdExpressions());
    }

    @Test
    void testBuildToolCallRoutingWithResult_noGuardrails() {
        ToolConfig tool =
                ToolConfig.builder()
                        .name("search")
                        .description("Search")
                        .inputSchema(Map.of("type", "object"))
                        .toolType("worker")
                        .build();

        ToolCompiler tc = new ToolCompiler();
        ToolCompiler.ToolCallRoutingResult result =
                tc.buildToolCallRoutingWithResult("agent", "agent_llm", List.of(tool), false, "");

        // No guardrails -> empty refs
        assertThat(result.getToolGuardrailRefs()).isEmpty();

        // tool_call case should start with enrich (not format_tool_calls)
        List<WorkflowTask> toolCallTasks =
                result.getRouterTask().getDecisionCases().get("tool_call");
        assertThat(toolCallTasks.get(0).getTaskReferenceName()).contains("enrich_tools");
    }

    @Test
    void testBuildToolCallRoutingWithResult_guardrailsBeforeApproval() {
        GuardrailConfig guard =
                GuardrailConfig.builder()
                        .name("block_sudo")
                        .guardrailType("regex")
                        .position("input")
                        .onFail("raise")
                        .patterns(List.of("sudo"))
                        .mode("block")
                        .build();

        ToolConfig guardedTool =
                ToolConfig.builder()
                        .name("run_command")
                        .description("Run a CLI command")
                        .inputSchema(Map.of("type", "object"))
                        .toolType("worker")
                        .guardrails(List.of(guard))
                        .approvalRequired(true)
                        .build();

        ToolCompiler tc = new ToolCompiler();
        ToolCompiler.ToolCallRoutingResult result =
                tc.buildToolCallRoutingWithResult(
                        "agent", "agent_llm", List.of(guardedTool), true, "openai/gpt-4o");

        List<WorkflowTask> toolCallTasks =
                result.getRouterTask().getDecisionCases().get("tool_call");

        // First task: the guardrail block of the guarded tool (guardrails come first)
        assertThat(toolCallTasks.get(0).getTaskReferenceName())
                .isEqualTo("agent_run_command_guard");

        // Approval tasks should come after guardrail tasks
        WorkflowTask checkApproval = findTaskByRef(toolCallTasks, "agent_check_approval");
        assertThat(checkApproval).isNotNull();

        // Verify guardrail refs are populated
        assertThat(result.getToolGuardrailRefs()).hasSize(1);
    }

    @Test
    void testBuildToolCallRoutingWithResult_backwardCompatible() {
        // Existing buildToolCallRouting should still work (returns just the task)
        ToolConfig tool =
                ToolConfig.builder()
                        .name("search")
                        .description("Search")
                        .inputSchema(Map.of("type", "object"))
                        .toolType("worker")
                        .build();

        ToolCompiler tc = new ToolCompiler();
        WorkflowTask router =
                tc.buildToolCallRouting("agent", "agent_llm", List.of(tool), false, "");

        assertThat(router.getType()).isEqualTo("SWITCH");
        assertThat(router.getDecisionCases()).containsKey("tool_call");
    }

    // ── selfDescribing marker (OrkesLLM contract) ────────────────────────

    @Test
    void testCompileToolSpecs_everySpecIsSelfDescribing() {
        // Every Conductor-Agents-compiled tool spec is complete (name + description +
        // inputSchema inline), so every spec must carry the selfDescribing
        // marker that tells OrkesLLM to skip integration resolution.
        List<ToolConfig> tools =
                List.of(
                        ToolConfig.builder()
                                .name("search")
                                .description("Search")
                                .toolType("worker")
                                .build(),
                        ToolConfig.builder()
                                .name("fetch")
                                .description("Fetch")
                                .toolType("http")
                                .config(Map.of("url", "https://example.com"))
                                .build(),
                        ToolConfig.builder()
                                .name("github")
                                .description("GitHub MCP")
                                .toolType("mcp")
                                .config(Map.of("server_url", "http://localhost:3001/mcp"))
                                .build(),
                        ToolConfig.builder()
                                .name("helper")
                                .description("Sub-agent")
                                .toolType("agent_tool")
                                .config(Map.of("workflowName", "helper_wf"))
                                .build());

        List<Map<String, Object>> specs = new ToolCompiler().compileToolSpecs(tools);

        assertThat(specs).hasSize(4);
        for (Map<String, Object> spec : specs) {
            assertThat(spec.get("selfDescribing"))
                    .as("spec '%s' must be marked selfDescribing", spec.get("name"))
                    .isEqualTo(Boolean.TRUE);
            // The marker must ALSO ride configParams: conductor-ai's ToolSpec
            // has no selfDescribing field, so the top-level key is dropped at
            // deserialization — configParams is a Map<String,Object> that
            // survives, letting OrkesLLM read it without a conductor-oss
            // release.
            assertThat(spec.get("configParams"))
                    .as("spec '%s' must carry the marker in configParams", spec.get("name"))
                    .isInstanceOfSatisfying(
                            Map.class,
                            cp -> assertThat(cp.get("selfDescribing")).isEqualTo(Boolean.TRUE));
        }
    }

    @Test
    void testCompileToolSpecs_markerMergesIntoExistingConfigParams() {
        // MCP tools already populate configParams (mcpServer/headers) — the
        // marker must merge in, not clobber them.
        ToolConfig mcp =
                ToolConfig.builder()
                        .name("github")
                        .description("GitHub MCP")
                        .toolType("mcp")
                        .config(Map.of("server_url", "http://localhost:3001/mcp"))
                        .build();

        Map<String, Object> spec = new ToolCompiler().compileToolSpecs(List.of(mcp)).get(0);

        @SuppressWarnings("unchecked")
        Map<String, Object> cp = (Map<String, Object>) spec.get("configParams");
        assertThat(cp.get("mcpServer")).isEqualTo("http://localhost:3001/mcp");
        assertThat(cp.get("selfDescribing")).isEqualTo(Boolean.TRUE);
    }

    // ── HTTP path templating (used by OCG tools, generally available) ────

    @Test
    void testBuildEnrichTask_httpPathTemplate() {
        // An http tool may declare a pathTemplate + queryParams: the enrich
        // script builds the URI from the LLM's arguments at dispatch time
        // (URL-encoded), consumed args are excluded from the body, and
        // ${NAME} header placeholders are escaped for the credential
        // resolver. This is how OCG tools compile — plain HTTP tasks.
        ToolConfig tool =
                ToolConfig.builder()
                        .name("ocg_get_entity")
                        .description("Fetch one entity")
                        .toolType("http")
                        .config(
                                Map.of(
                                        "url", "https://us.ocg.example.com",
                                        "method", "GET",
                                        "pathTemplate", "/api/v1/entities/{entity_id}",
                                        "queryParams", List.of("depth", "limit"),
                                        "headers", Map.of("Authorization", "Bearer ${OCG_US_KEY}")))
                        .build();

        Object[] result =
                new ToolCompiler().buildEnrichTask("agent", "agent_llm", List.of(tool), "");
        String script = (String) ((WorkflowTask) result[0]).getInputParameters().get("expression");

        assertThat(script).contains("\"url\":\"https://us.ocg.example.com\"");
        assertThat(script).contains("\"pathTemplate\":\"/api/v1/entities/{entity_id}\"");
        assertThat(script).contains("\"queryParams\":[\"depth\",\"limit\"]");
        // ${OCG_US_KEY} rewritten to the inert #{OCG_US_KEY} marker in the script config. The
        // contiguous ${workflow.secrets.NAME} literal must NEVER appear in the enrich script
        // source: the script is the INLINE task's input, and conductor's substituteSecrets would
        // resolve it to plaintext at the INLINE's hand-off — persisting the secret via the
        // script's output into the forked tasks' inputs. The script converts the marker to the
        // real reference only at dynamic-task emission.
        assertThat(script).contains("Bearer #{OCG_US_KEY}");
        assertThat(script).doesNotContain("${workflow.secrets.");
        // The templating machinery itself must be in the script.
        assertThat(script).contains("pathTemplate");
        assertThat(script).contains("encodeURIComponent");
    }

    @Test
    void testBuildEnrichTask_plainHttpToolUnchanged() {
        // http tools without templating keys keep the existing static-uri,
        // args-as-body shape — no behavior change for the established path.
        ToolConfig tool =
                ToolConfig.builder()
                        .name("weather")
                        .description("Get weather")
                        .toolType("http")
                        .config(Map.of("url", "https://api.weather.com", "method", "POST"))
                        .build();

        Object[] result =
                new ToolCompiler().buildEnrichTask("agent", "agent_llm", List.of(tool), "");
        String script = (String) ((WorkflowTask) result[0]).getInputParameters().get("expression");

        assertThat(script).contains("\"url\":\"https://api.weather.com\"");
        assertThat(script).doesNotContain("\"weather\":{\"pathTemplate\"");
    }

    // ── Tool guardrail gate: the calls that run come from the guardrail verdicts ──

    private static ToolConfig guardedTool(boolean approval, GuardrailConfig... guards) {
        return ToolConfig.builder()
                .name("run_command")
                .description("Run a CLI command")
                .inputSchema(Map.of("type", "object"))
                .toolType("worker")
                .guardrails(List.of(guards))
                .approvalRequired(approval)
                .build();
    }

    private static GuardrailConfig customGuardrail(String name, String onFail) {
        return GuardrailConfig.builder()
                .name(name)
                .guardrailType("custom")
                .taskName(name + "_worker")
                .position("input")
                .onFail(onFail)
                .build();
    }

    /** All tasks of a task list, with the tasks nested in SWITCH cases and loops. */
    private static List<WorkflowTask> flatten(List<WorkflowTask> tasks) {
        List<WorkflowTask> all = new ArrayList<>();
        for (WorkflowTask t : tasks) {
            all.add(t);
            if (t.getDecisionCases() != null) {
                t.getDecisionCases().values().forEach(c -> all.addAll(flatten(c)));
            }
            if (t.getDefaultCase() != null) {
                all.addAll(flatten(t.getDefaultCase()));
            }
            if (t.getLoopOver() != null) {
                all.addAll(flatten(t.getLoopOver()));
            }
        }
        return all;
    }

    @Test
    void guardedToolCallsReachTheForkAndTheApprovalOnlyThroughTheResolveStep() {
        GuardrailConfig guard = customGuardrail("no_sql", "retry");
        ToolCompiler tc = new ToolCompiler();
        for (ToolCompiler.ToolCallRoutingResult result :
                List.of(
                        tc.buildToolCallRoutingWithResult(
                                "agent",
                                "agent_llm",
                                List.of(guardedTool(true, guard)),
                                true,
                                "openai/gpt-4o"),
                        tc.buildToolCallRoutingDynamicWithResult(
                                "agent",
                                "agent_llm",
                                List.of(guardedTool(true, guard)),
                                true,
                                "openai/gpt-4o",
                                "${mcp.output}",
                                null))) {
            List<WorkflowTask> all =
                    flatten(result.getRouterTask().getDecisionCases().get("tool_call"));
            // CCOR-13900: the fork inputs and the approval read the calls that the resolve step
            // decided by reference, from what it reads; the check reads the names it gives.
            Object decision =
                    findTaskByRef(all, "agent_resolve_tool_calls")
                            .getInputParameters()
                            .get(ToolCallDecisionTask.DECISION);

            List<WorkflowTask> enrich =
                    all.stream()
                            .filter(t -> t.getTaskReferenceName().endsWith("enrich_tools"))
                            .toList();
            assertThat(enrich).hasSize(2);
            assertThat(enrich)
                    .allSatisfy(
                            t -> {
                                assertThat(t.getType()).isEqualTo(ToolForkInputTask.TASK_TYPE);
                                assertThat(t.getInputParameters())
                                        .doesNotContainKey("toolCalls")
                                        .containsEntry(ToolForkInputTask.DECISION, decision);
                            });
            assertThat(findTaskByRef(all, "agent_check_approval").getInputParameters())
                    .containsEntry("tool_calls", "${agent_resolve_tool_calls.output.result.calls}");
            WorkflowTask approval = findTaskByRef(all, "agent_approval_human");
            assertThat(approval.getType()).isEqualTo(ToolCallApprovalTaskMapper.TASK_TYPE);
            assertThat(approval.getInputParameters())
                    .doesNotContainKey(ToolCallApprovalTaskMapper.TOOL_CALLS)
                    .containsEntry(ToolCallApprovalTaskMapper.DECISION, decision);
            assertThat(
                            all.stream()
                                    .filter(t -> t.getTaskReferenceName().contains("approval"))
                                    .map(t -> String.valueOf(t.getInputParameters())))
                    .allMatch(input -> !input.contains("agent_llm.output.toolCalls"));
        }
    }

    @Test
    void blockedToolCallsDoNotRunAndAddNoMessageTask() {
        ToolCompiler tc = new ToolCompiler();
        ToolCompiler.ToolCallRoutingResult result =
                tc.buildToolCallRoutingWithResult(
                        "agent",
                        "agent_llm",
                        List.of(guardedTool(false, customGuardrail("no_sql", "retry"))),
                        false,
                        "openai/gpt-4o");

        List<WorkflowTask> caseTasks = result.getRouterTask().getDecisionCases().get("tool_call");
        WorkflowTask runSwitch = findTaskByRef(caseTasks, "agent_run_tool_calls");
        assertThat(runSwitch.getInputParameters())
                .containsEntry("run", "${agent_resolve_tool_calls.output.result.run}");
        assertThat(runSwitch.getDefaultCase()).isEmpty();
        // The history mapper shows the model why a call was blocked, as the result of the call.
        assertThat(caseTasks)
                .extracting(WorkflowTask::getTaskReferenceName)
                .noneMatch(ref -> ref.startsWith("agent_tool_calls_blocked"));
        // The calls that are left run right after the resolution; no blocked results are kept
        // in a workflow variable.
        assertThat(caseTasks)
                .extracting(WorkflowTask::getTaskReferenceName)
                .containsSubsequence("agent_resolve_tool_calls", "agent_run_tool_calls")
                .noneMatch(ref -> ref.contains("blocked_tool_results"));
        assertThat(result.getExecutionTasks()).isSameAs(runSwitch.getDecisionCases().get("run"));
    }

    @Test
    void toolGuardrailsNeverWriteTheAgentsFinalAnswer() {
        ToolCompiler tc = new ToolCompiler();
        ToolCompiler.ToolCallRoutingResult result =
                tc.buildToolCallRoutingWithResult(
                        "agent",
                        "agent_llm",
                        List.of(
                                guardedTool(
                                        false,
                                        customGuardrail("cleaner", "fix"),
                                        customGuardrail("review", "human"))),
                        false,
                        "openai/gpt-4o");

        List<WorkflowTask> all =
                flatten(result.getRouterTask().getDecisionCases().get("tool_call"));
        assertThat(all)
                .filteredOn(t -> "SET_VARIABLE".equals(t.getType()))
                .noneMatch(
                        t ->
                                t.getInputParameters().containsKey("_fixed_output")
                                        || t.getInputParameters()
                                                .containsKey("_human_edited_output"));
        // The decision reads the human review of the human guardrail only.
        List<Pipeline> pipelines = readDecisionInput(all).pipelines();
        assertThat(pipelines).hasSize(1);
        List<Check> checks = pipelines.get(0).checks();
        assertThat(checks).hasSize(2);
        assertThat(checks.get(0).review()).isNull();
        assertThat(checks.get(1).review().task()).contains("human");
    }

    @Test
    void withoutToolGuardrailsTheToolsRunTheModelsCalls() {
        ToolConfig tool =
                ToolConfig.builder()
                        .name("search")
                        .description("Search")
                        .inputSchema(Map.of("type", "object"))
                        .toolType("worker")
                        .build();
        ToolCompiler tc = new ToolCompiler();
        ToolCompiler.ToolCallRoutingResult result =
                tc.buildToolCallRoutingWithResult(
                        "agent", "agent_llm", List.of(tool), false, "openai/gpt-4o");

        List<WorkflowTask> toolCall = result.getRouterTask().getDecisionCases().get("tool_call");
        assertThat(result.getExecutionTasks()).isSameAs(toolCall);
        assertThat(findTaskByRef(toolCall, "agent_enrich_tools").getInputParameters())
                .containsEntry("toolCalls", "${agent_llm.output.toolCalls}");
        assertThat(findTaskByRef(toolCall, "agent_resolve_tool_calls")).isNull();
    }

    @Test
    void eachToolGuardrailChecksOnlyTheCallsOfItsOwnTool() {
        GuardrailConfig pii = customGuardrail("pii", "retry");
        ToolConfig mail =
                ToolConfig.builder()
                        .name("mail")
                        .description("Send mail")
                        .inputSchema(Map.of("type", "object"))
                        .toolType("worker")
                        .guardrails(List.of(pii))
                        .build();
        ToolConfig db =
                ToolConfig.builder()
                        .name("db")
                        .description("Query")
                        .inputSchema(Map.of("type", "object"))
                        .toolType("worker")
                        .guardrails(List.of(pii, customGuardrail("no_sql", "retry")))
                        .build();
        ToolConfig search =
                ToolConfig.builder()
                        .name("search")
                        .description("Search")
                        .inputSchema(Map.of("type", "object"))
                        .toolType("worker")
                        .build();
        ToolCompiler tc = new ToolCompiler();
        ToolCompiler.ToolCallRoutingResult result =
                tc.buildToolCallRoutingWithResult(
                        "agent", "agent_llm", List.of(mail, db, search), false, "openai/gpt-4o");
        List<WorkflowTask> toolCall = result.getRouterTask().getDecisionCases().get("tool_call");

        // One block for each tool with guardrails, in tool order, then resolve
        assertThat(toolCall)
                .extracting(WorkflowTask::getTaskReferenceName)
                .startsWith("agent_mail_guard", "agent_db_guard", "agent_resolve_tool_calls");
        for (String tool : List.of("mail", "db")) {
            WorkflowTask block = findTaskByRef(toolCall, "agent_" + tool + "_guard");
            assertThat(block.getExpression()).contains("\"" + tool + "\"");
            assertThat(block.getDefaultCase()).isEmpty();
            // Each guardrail worker of the tool reads the calls of that tool (CCOR-13900: by
            // reference, so the block formats nothing).
            assertThat(flatten(block.getDecisionCases().get("called")))
                    .filteredOn(t -> ToolGuardrailWorkerTaskMapper.TASK_TYPE.equals(t.getType()))
                    .isNotEmpty()
                    .allSatisfy(
                            worker ->
                                    assertThat(
                                                    Pipeline.fromInput(
                                                                    worker.getInputParameters()
                                                                            .get(
                                                                                    ToolGuardrailWorkerTaskMapper
                                                                                            .PIPELINE))
                                                            .tool())
                                            .isEqualTo(tool));
            assertThat(findTaskByRef(List.of(block), "agent_" + tool + "_format_calls")).isNull();
        }

        // The same guardrail on two tools: unique task refs, and a retry counter for the guardrail
        // of each tool (#1993 counts the retries of each guardrail, not the turns of the loop)
        List<WorkflowTask> all = flatten(toolCall);
        List<String> refs = all.stream().map(WorkflowTask::getTaskReferenceName).toList();
        assertThat(refs).doesNotHaveDuplicates();
        List<WorkflowTask> piiWorkers =
                all.stream().filter(t -> "pii_worker".equals(t.getName())).toList();
        assertThat(piiWorkers).hasSize(2);
        assertThat(piiWorkers)
                .extracting(t -> t.getInputParameters().get("iteration"))
                .containsExactly(
                        "${agent_mail_tool_output_guardrail_pii_retries.output.result}",
                        "${agent_db_tool_output_guardrail_pii_retries.output.result}");

        // The decision gets one pipeline for each tool with guardrails
        List<Pipeline> pipelines = readDecisionInput(toolCall).pipelines();
        assertThat(pipelines).extracting(Pipeline::tool).containsExactly("mail", "db");
        assertThat(pipelines.get(0).checks()).hasSize(1);
        assertThat(pipelines.get(1).checks()).hasSize(2);
    }

    // ── Tool result guardrails (position "output") ───────────────────────────

    private static GuardrailConfig guardrailAt(String name, String position, String onFail) {
        return GuardrailConfig.builder()
                .name(name)
                .guardrailType("custom")
                .taskName(name + "_worker")
                .position(position)
                .onFail(onFail)
                .build();
    }

    private static ToolConfig workerTool(String name, GuardrailConfig... guards) {
        return ToolConfig.builder()
                .name(name)
                .description("Tool " + name)
                .inputSchema(Map.of("type", "object"))
                .toolType("worker")
                .guardrails(List.of(guards))
                .build();
    }

    @Test
    void resultGuardrailsRunAfterTheJoinAndFeedTheStateMerge() {
        ToolCompiler tc = new ToolCompiler();
        ToolCompiler.ToolCallRoutingResult result =
                tc.buildToolCallRoutingWithResult(
                        "agent",
                        "agent_llm",
                        List.of(
                                workerTool("customers", guardrailAt("redact", "output", "fix")),
                                workerTool("stock")),
                        false,
                        "openai/gpt-4o");
        List<WorkflowTask> toolCall = result.getRouterTask().getDecisionCases().get("tool_call");
        List<String> order = toolCall.stream().map(WorkflowTask::getTaskReferenceName).toList();

        // No call checks: the only guardrail checks results.
        assertThat(findTaskByRef(toolCall, "agent_resolve_tool_calls")).isNull();
        WorkflowTask join =
                toolCall.stream().filter(t -> "JOIN".equals(t.getType())).findFirst().orElseThrow();
        assertThat(order)
                .containsSubsequence(
                        join.getTaskReferenceName(),
                        "agent_customers_result_guard",
                        "agent_apply_tool_results",
                        "agent_merge_state");

        WorkflowTask block = findTaskByRef(toolCall, "agent_customers_result_guard");
        assertThat(block.getExpression()).contains("\"customers\"");
        assertThat(block.getInputParameters())
                .containsEntry("toolNames", "${agent_llm.output.toolCalls[*].name}");
        // The guardrail worker reads the results of customers in this turn's JOIN output, by
        // reference (CCOR-13900).
        WorkflowTask worker =
                flatten(block.getDecisionCases().get("ran")).stream()
                        .filter(t -> ToolGuardrailWorkerTaskMapper.TASK_TYPE.equals(t.getType()))
                        .findFirst()
                        .orElseThrow();
        Pipeline checked =
                Pipeline.fromInput(
                        worker.getInputParameters().get(ToolGuardrailWorkerTaskMapper.PIPELINE));
        assertThat(checked.tool()).isEqualTo("customers");
        assertThat(checked.results())
                .isEqualTo(new Location(join.getTaskReferenceName(), "").withIdExpression());
        // The decision and the state merge read the results after the guardrails by reference,
        // from the same description; neither gets a copy of the results (CCOR-13900).
        WorkflowTask decisionTask = findTaskByRef(toolCall, "agent_apply_tool_results");
        assertThat(decisionTask.getType()).isEqualTo(ToolResultDecisionTask.TASK_TYPE);
        WorkflowTask merge = findTaskByRef(toolCall, "agent_merge_state");
        assertThat(merge.getType()).isEqualTo(ToolStateMergeTask.TASK_TYPE);
        assertThat(merge.getInputParameters())
                .doesNotContainKey("joinOutput")
                .containsEntry(
                        ToolStateMergeTask.DECISION,
                        decisionTask.getInputParameters().get(ToolResultDecisionTask.DECISION));
        ToolResultDecision.Input decision =
                ToolResultDecision.Input.fromInput(
                        decisionTask.getInputParameters().get(ToolResultDecisionTask.DECISION));
        assertThat(decision.results())
                .isEqualTo(new Location(join.getTaskReferenceName(), "").withIdExpression());
        assertThat(decision.pipelines()).extracting(Pipeline::tool).containsExactly("customers");
    }

    @Test
    void callChecksAndResultChecksOfOneToolRunAtTheirOwnPoint() {
        ToolCompiler tc = new ToolCompiler();
        ToolCompiler.ToolCallRoutingResult result =
                tc.buildToolCallRoutingWithResult(
                        "agent",
                        "agent_llm",
                        List.of(
                                workerTool(
                                        "db",
                                        guardrailAt("no_sql", "input", "retry"),
                                        guardrailAt("default_pos", null, "retry"),
                                        guardrailAt("redact", "output", "fix"))),
                        false,
                        "openai/gpt-4o");
        List<WorkflowTask> toolCall = result.getRouterTask().getDecisionCases().get("tool_call");

        List<String> callWorkers =
                flatten(List.of(findTaskByRef(toolCall, "agent_db_guard"))).stream()
                        .filter(t -> ToolGuardrailWorkerTaskMapper.TASK_TYPE.equals(t.getType()))
                        .map(WorkflowTask::getName)
                        .toList();
        assertThat(callWorkers).containsExactly("no_sql_worker", "default_pos_worker");
        List<String> resultWorkers =
                flatten(List.of(findTaskByRef(toolCall, "agent_db_result_guard"))).stream()
                        .filter(t -> ToolGuardrailWorkerTaskMapper.TASK_TYPE.equals(t.getType()))
                        .map(WorkflowTask::getName)
                        .toList();
        assertThat(resultWorkers).containsExactly("redact_worker");
        // The result checks read which calls ran, as the decision task names them: without their
        // arguments (CCOR-13900).
        assertThat(findTaskByRef(toolCall, "agent_db_result_guard").getInputParameters())
                .containsEntry(
                        "toolNames", "${agent_resolve_tool_calls.output.result.calls[*].name}");
    }

    @Test
    void everyForkChainGetsItsOwnResultChecks() {
        ToolConfig tool =
                ToolConfig.builder()
                        .name("mailer")
                        .description("Send mail")
                        .inputSchema(Map.of("type", "object"))
                        .toolType("worker")
                        .approvalRequired(true)
                        .guardrails(List.of(guardrailAt("redact", "output", "fix")))
                        .build();
        ToolCompiler tc = new ToolCompiler();
        for (ToolCompiler.ToolCallRoutingResult result :
                List.of(
                        tc.buildToolCallRoutingWithResult(
                                "agent", "agent_llm", List.of(tool), true, "openai/gpt-4o"),
                        tc.buildToolCallRoutingDynamicWithResult(
                                "agent",
                                "agent_llm",
                                List.of(tool),
                                true,
                                "openai/gpt-4o",
                                "${mcp.output}",
                                null))) {
            List<WorkflowTask> all =
                    flatten(result.getRouterTask().getDecisionCases().get("tool_call"));
            List<String> refs = all.stream().map(WorkflowTask::getTaskReferenceName).toList();
            assertThat(refs).doesNotHaveDuplicates();
            assertThat(refs)
                    .contains(
                            "agent_approved_mailer_result_guard",
                            "agent_approved_apply_tool_results",
                            "agent_direct_mailer_result_guard",
                            "agent_direct_apply_tool_results");
        }
    }

    // ── Pipeline: the guardrails of one tool check the content in order ────────

    @Test
    void eachGuardrailOfAToolChecksTheContentThatTheOneBeforeItLeft() {
        ToolCompiler tc = new ToolCompiler();
        ToolCompiler.ToolCallRoutingResult result =
                tc.buildToolCallRoutingWithResult(
                        "agent",
                        "agent_llm",
                        List.of(
                                workerTool(
                                        "mailer",
                                        guardrailAt("pii", "input", "fix"),
                                        guardrailAt("polite", "input", "fix"))),
                        false,
                        "openai/gpt-4o");
        List<WorkflowTask> toolCall = result.getRouterTask().getDecisionCases().get("tool_call");
        List<WorkflowTask> all = flatten(toolCall);

        WorkflowTask pii =
                all.stream()
                        .filter(t -> "pii_worker".equals(t.getName()))
                        .findFirst()
                        .orElseThrow();
        WorkflowTask polite =
                all.stream()
                        .filter(t -> "polite_worker".equals(t.getName()))
                        .findFirst()
                        .orElseThrow();
        // pii checks the calls; polite checks them as pii left them: its content goes through the
        // verdict and the fix of pii. Both work it out by reference, so no task formats or passes
        // on the content (CCOR-13900).
        Location piiVerdict =
                new Location("agent_mailer_tool_output_guardrail_pii", "result").withIdExpression();
        Location piiFix =
                new Location("agent_mailer_tool_output_guardrail_pii_worker", "")
                        .withIdExpression();
        assertThat(readWorkerPipeline(pii).checks()).isEmpty();
        assertThat(readWorkerPipeline(polite).checks())
                .containsExactly(new Check(piiVerdict, null, piiFix, "pii"));
        assertThat(findTaskByRef(toolCall, "agent_mailer_format_calls")).isNull();
        assertThat(findTaskByRef(toolCall, "agent_mailer_tool_carry_0")).isNull();
        assertThat(findTaskByRef(toolCall, "agent_mailer_tool_carry_1")).isNull();
        assertThat(readDecisionInput(toolCall).pipelines().get(0).checks())
                .extracting(check -> check.verdict().task())
                .containsExactly(
                        "agent_mailer_tool_output_guardrail_pii",
                        "agent_mailer_tool_output_guardrail_polite");
    }

    @Test
    void aGuardrailWithoutAKnownTypeDoesNotShiftTheRoutingOfTheNextOne() {
        GuardrailConfig untyped =
                GuardrailConfig.builder().name("untyped").position("input").onFail("raise").build();
        ToolCompiler tc = new ToolCompiler();
        ToolCompiler.ToolCallRoutingResult result =
                tc.buildToolCallRoutingWithResult(
                        "agent",
                        "agent_llm",
                        List.of(workerTool("db", untyped, guardrailAt("no_sql", "input", "retry"))),
                        false,
                        "openai/gpt-4o");
        List<WorkflowTask> all =
                flatten(result.getRouterTask().getDecisionCases().get("tool_call"));

        // The routing of no_sql reads the verdict of no_sql and has its retry case.
        WorkflowTask routing =
                all.stream()
                        .filter(t -> "SWITCH".equals(t.getType()))
                        .filter(t -> String.valueOf(t.getInputParameters()).contains("no_sql"))
                        .findFirst()
                        .orElseThrow();
        assertThat(routing.getDecisionCases()).containsKey("retry");
        assertThat(readDecisionInput(all).pipelines().get(0).checks()).hasSize(1);
    }

    // ── CCOR-13900: the calls are read by reference ────────────────────────────

    /**
     * Without an approval gate, the task that builds the fork input works out the calls that run
     * from what the decision reads; the decision task names the calls only.
     */
    @Test
    void forkInputReadsTheDecidedCallsByReference() {
        ToolCompiler tc = new ToolCompiler();
        for (ToolCompiler.ToolCallRoutingResult result :
                List.of(
                        tc.buildToolCallRoutingWithResult(
                                "agent",
                                "agent_llm",
                                List.of(workerTool("db", guardrailAt("no_sql", "input", "retry"))),
                                false,
                                "openai/gpt-4o"),
                        tc.buildToolCallRoutingDynamicWithResult(
                                "agent",
                                "agent_llm",
                                List.of(workerTool("db", guardrailAt("no_sql", "input", "retry"))),
                                false,
                                "openai/gpt-4o",
                                "${mcp.output}",
                                null))) {
            List<WorkflowTask> toolCall =
                    result.getRouterTask().getDecisionCases().get("tool_call");

            WorkflowTask decision = findTaskByRef(toolCall, "agent_resolve_tool_calls");
            assertThat(decision.getType()).isEqualTo(ToolCallDecisionTask.TASK_TYPE);
            WorkflowTask forkInput = findTaskByRef(toolCall, "agent_enrich_tools");
            assertThat(forkInput.getType()).isEqualTo(ToolForkInputTask.TASK_TYPE);
            assertThat(forkInput.getInputParameters())
                    .doesNotContainKey("toolCalls")
                    .containsEntry(
                            ToolForkInputTask.DECISION,
                            decision.getInputParameters().get(ToolCallDecisionTask.DECISION));
            assertOnlyTaskIdExpressions(decision.getInputParameters());
        }
    }

    /** The retry case of a tool guardrail gives the model the message only, so it gets no copy. */
    @Test
    void retryCaseOfAToolGuardrailGetsNoContent() {
        List<WorkflowTask> all =
                flatten(
                        new ToolCompiler()
                                .buildToolCallRoutingWithResult(
                                        "agent",
                                        "agent_llm",
                                        List.of(
                                                workerTool(
                                                        "db",
                                                        guardrailAt("no_sql", "input", "retry"),
                                                        guardrailAt("redact", "output", "retry"))),
                                        false,
                                        "openai/gpt-4o")
                                .getRouterTask()
                                .getDecisionCases()
                                .get("tool_call"));

        assertThat(all)
                .filteredOn(t -> t.getTaskReferenceName().contains("_guardrail_retry_"))
                .filteredOn(t -> "INLINE".equals(t.getType()))
                .filteredOn(t -> t.getInputParameters().containsKey("guardrail_message"))
                .hasSize(2)
                .allSatisfy(
                        t -> assertThat(t.getInputParameters()).doesNotContainKey("llm_output"));
    }

    /**
     * A custom guardrail of a tool is a worker whose mapper builds the content input, and a task
     * that normalizes the worker output; an external guardrail is a worker. Neither gets the
     * content in its input parameters, and the fix case schedules nothing: the decision applies the
     * fix.
     */
    @Test
    void customAndExternalToolGuardrailsGetReferencesInsteadOfTheContent() {
        GuardrailConfig external =
                GuardrailConfig.builder()
                        .name("remote_check")
                        .guardrailType("external")
                        .position("input")
                        .onFail("retry")
                        .build();
        List<WorkflowTask> all =
                flatten(
                        new ToolCompiler()
                                .buildToolCallRoutingWithResult(
                                        "agent",
                                        "agent_llm",
                                        List.of(
                                                workerTool(
                                                        "db",
                                                        guardrailAt("pii", "input", "fix"),
                                                        external)),
                                        false,
                                        "openai/gpt-4o")
                                .getRouterTask()
                                .getDecisionCases()
                                .get("tool_call"));

        List<WorkflowTask> workers =
                all.stream()
                        .filter(t -> ToolGuardrailWorkerTaskMapper.TASK_TYPE.equals(t.getType()))
                        .toList();
        assertThat(workers)
                .extracting(WorkflowTask::getName)
                .containsExactly("pii_worker", "remote_check");
        assertThat(workers)
                .allSatisfy(
                        worker -> {
                            assertThat(worker.getInputParameters())
                                    .containsOnlyKeys(
                                            ToolGuardrailWorkerTaskMapper.PIPELINE, "iteration");
                            assertOnlyTaskIdExpressions(
                                    worker.getInputParameters()
                                            .get(ToolGuardrailWorkerTaskMapper.PIPELINE));
                        });
        WorkflowTask verdict = findTaskByRef(all, "agent_db_tool_output_guardrail_pii");
        assertThat(verdict.getType()).isEqualTo(ToolGuardrailVerdictTask.TASK_TYPE);
        assertThat(verdict.getInputParameters())
                .containsEntry(
                        ToolGuardrailVerdictTask.WORKER,
                        new Location("agent_db_tool_output_guardrail_pii_worker", "").toInput());
        assertThat(all)
                .filteredOn(t -> "SWITCH".equals(t.getType()))
                .filteredOn(t -> t.getDecisionCases().containsKey("fix"))
                .isNotEmpty()
                .allSatisfy(t -> assertThat(t.getDecisionCases().get("fix")).isEmpty());
        assertThat(all).noneMatch(t -> t.getTaskReferenceName().contains("format_calls"));
    }

    /**
     * The switch of the guardrail block of a tool gets the tool names of the calls of the turn, not
     * their arguments, and runs the block only in a turn that calls the tool. Checked with the
     * parameter resolution and the script evaluation of the server, in turn 2 of the agent loop.
     */
    @Test
    void toolBlockSwitchGetsTheToolNamesOfTheCallsOnly() {
        WorkflowTask block =
                new ToolCompiler()
                        .buildToolCallRoutingWithResult(
                                "agent",
                                "agent_llm",
                                List.of(workerTool("db", guardrailAt("no_sql", "input", "retry"))),
                                false,
                                "openai/gpt-4o")
                        .getRouterTask()
                        .getDecisionCases()
                        .get("tool_call")
                        .get(0);
        assertThat(block.getInputParameters())
                .containsOnlyKeys("toolNames")
                .containsEntry("toolNames", "${agent_llm.output.toolCalls[*].name}");

        Map<String, String> expected =
                Map.of("db", "called", "mail", "not_called", "", "not_called");
        expected.forEach(
                (calledTool, choice) -> {
                    Map<String, Object> output =
                            calledTool.isEmpty()
                                    ? Map.of("result", "no calls")
                                    : Map.of(
                                            "toolCalls",
                                            List.of(
                                                    Map.of(
                                                            "name",
                                                            calledTool,
                                                            "taskReferenceName",
                                                            "call_1",
                                                            "inputParameters",
                                                            Map.of("q", "SECRET-ARG"))));
                    TaskModel llm = new TaskModel();
                    llm.setReferenceTaskName("agent_llm__2");
                    llm.setIteration(2);
                    llm.setOutputData(output);
                    WorkflowModel workflow = new WorkflowModel();
                    workflow.setWorkflowDefinition(new WorkflowDef());
                    workflow.getTasks().add(llm);

                    Map<String, Object> input =
                            new ParametersUtils(new ObjectMapperProvider().getObjectMapper())
                                    .getTaskInput(block.getInputParameters(), workflow, null, "t1");

                    assertThat(String.valueOf(input)).doesNotContain("SECRET-ARG");
                    assertThat(new GraalJSEvaluator().evaluate(block.getExpression(), input))
                            .as("a turn that calls '%s'", calledTool)
                            .isEqualTo(choice);
                });
    }

    /**
     * An LLM guardrail judge and a human review of a tool get the content by reference: the judge's
     * call names where it comes from, and the review is a task that its mapper maps as a HUMAN task
     * with the content. So no tool guardrail needs a task that formats or passes on the content,
     * and the review's process step gets no copy.
     */
    @Test
    void llmJudgeAndHumanReviewOfAToolGetReferencesInsteadOfTheContent() {
        GuardrailConfig judge =
                GuardrailConfig.builder()
                        .name("polite")
                        .guardrailType("llm")
                        .model("openai/gpt-4o-mini")
                        .policy("Be polite.")
                        .position("input")
                        .onFail("retry")
                        .build();
        GuardrailConfig review =
                GuardrailConfig.builder()
                        .name("no_sql")
                        .guardrailType("regex")
                        .patterns(List.of("DROP"))
                        .position("output")
                        .onFail("human")
                        .build();
        List<WorkflowTask> all =
                flatten(
                        new ToolCompiler()
                                .buildToolCallRoutingWithResult(
                                        "agent",
                                        "agent_llm",
                                        List.of(workerTool("db", judge, review)),
                                        false,
                                        "openai/gpt-4o")
                                .getRouterTask()
                                .getDecisionCases()
                                .get("tool_call"));

        assertThat(all)
                .extracting(WorkflowTask::getTaskReferenceName)
                .noneMatch(ref -> ref.contains("_format_") || ref.contains("_carry_"));

        WorkflowTask judgeCall = findTaskByRef(all, "agent_db_tool_llm_guardrail_polite_llm");
        assertThat((List<?>) judgeCall.getInputParameters().get("messages")).hasSize(1);
        assertThat(
                        Pipeline.fromInput(
                                        judgeCall
                                                .getInputParameters()
                                                .get(ToolGuardrailContent.JUDGE_CONTENT_SOURCE))
                                .point())
                .isEqualTo(CheckPoint.CALLS);

        WorkflowTask reviewTask =
                all.stream()
                        .filter(t -> ToolGuardrailReviewTaskMapper.TASK_TYPE.equals(t.getType()))
                        .findFirst()
                        .orElseThrow();
        assertThat(reviewTask.getInputParameters())
                .doesNotContainKey(ToolGuardrailReviewTaskMapper.REVIEWED)
                .containsKey(ToolGuardrailReviewTaskMapper.PIPELINE);
        assertThat(
                        Pipeline.fromInput(
                                        reviewTask
                                                .getInputParameters()
                                                .get(ToolGuardrailReviewTaskMapper.PIPELINE))
                                .point())
                .isEqualTo(CheckPoint.RESULTS);
        assertThat(findTaskByRef(all, reviewTask.getTaskReferenceName() + "_process"))
                .satisfies(
                        process ->
                                assertThat(process.getInputParameters())
                                        .doesNotContainKey("llm_output"));
    }

    /**
     * The steps after the human review of a tool guardrail get the reference names of the review
     * and of the normalizer, not the answer: the validate and process steps read it by reference,
     * and the LLM task mapper adds it to the call of the normalizer. So no step stores a copy of an
     * edit.
     */
    @Test
    void stepsAfterTheReviewOfAToolGetReferencesInsteadOfTheAnswer() {
        GuardrailConfig review =
                GuardrailConfig.builder()
                        .name("no_sql")
                        .guardrailType("regex")
                        .patterns(List.of("DROP"))
                        .position("input")
                        .onFail("human")
                        .model("openai/gpt-4o-mini")
                        .build();
        List<WorkflowTask> all =
                flatten(
                        new ToolCompiler()
                                .buildToolCallRoutingWithResult(
                                        "agent",
                                        "agent_llm",
                                        List.of(workerTool("db", review)),
                                        false,
                                        "openai/gpt-4o")
                                .getRouterTask()
                                .getDecisionCases()
                                .get("tool_call"));
        String reviewRef =
                all.stream()
                        .filter(t -> ToolGuardrailReviewTaskMapper.TASK_TYPE.equals(t.getType()))
                        .findFirst()
                        .orElseThrow()
                        .getTaskReferenceName();

        assertThat(findTaskByRef(all, reviewRef + "_validate"))
                .satisfies(
                        validate -> {
                            assertThat(validate.getType())
                                    .isEqualTo(ToolGuardrailReviewValidateTask.TASK_TYPE);
                            assertThat(validate.getInputParameters())
                                    .isEqualTo(
                                            Map.of(
                                                    ToolGuardrailReview.REVIEW,
                                                    new Location(reviewRef, "").toInput()));
                        });
        assertThat(findTaskByRef(all, reviewRef + "_normalizer"))
                .satisfies(
                        normalizer -> {
                            assertThat(normalizer.getInputParameters())
                                    .containsEntry(
                                            ToolGuardrailReview.ANSWER_SOURCE,
                                            new Location(reviewRef, "").toInput());
                            assertThat((List<?>) normalizer.getInputParameters().get("messages"))
                                    .hasSize(1);
                        });
        assertThat(findTaskByRef(all, reviewRef + "_process"))
                .satisfies(
                        process -> {
                            assertThat(process.getType())
                                    .isEqualTo(ToolGuardrailReviewProcessTask.TASK_TYPE);
                            assertThat(process.getInputParameters())
                                    .isEqualTo(
                                            Map.of(
                                                    ToolGuardrailReview.REVIEW,
                                                    new Location(reviewRef, "").toInput(),
                                                    ToolGuardrailReview.NORMALIZER,
                                                    new Location(reviewRef + "_normalizer", "")
                                                            .toInput()));
                        });
        Matcher reads =
                Pattern.compile("\\$\\{(" + Pattern.quote(reviewRef) + "[^}]*)}")
                        .matcher(
                                all.stream()
                                        .map(t -> String.valueOf(t.getInputParameters()))
                                        .collect(Collectors.joining("\n")));
        Set<String> expressions = new TreeSet<>();
        while (reads.find()) {
            expressions.add(reads.group(1));
        }
        assertThat(expressions.stream().filter(e -> !e.endsWith(".taskId")))
                .as("the steps after the review are read for the action only, not for the answer")
                .containsExactlyInAnyOrder(
                        reviewRef + "_validate.output.result.needs_normalize",
                        reviewRef + "_process.output.result.action",
                        reviewRef + "_process.output.result.reason");
        // The readers name the review, the normalizer and the process step by the ids of their
        // tasks, which are not data (CCOR-13900).
        assertThat(expressions.stream().filter(e -> e.endsWith(".taskId")))
                .containsExactlyInAnyOrder(
                        reviewRef + ".taskId",
                        reviewRef + "_normalizer.taskId",
                        reviewRef + "_process.taskId");
    }

    /**
     * {@code value}, part of a task input, holds no {@code ${...}} expression but the id of a task
     * ({@code ${ref.taskId}}): the readers of a tool guardrail block name the tasks they read, and
     * an expression for the data of a task would make Conductor copy the data (CCOR-13900).
     */
    private static void assertOnlyTaskIdExpressions(Object value) {
        Matcher expressions = Pattern.compile("\\$\\{[^}]*}").matcher(String.valueOf(value));
        while (expressions.find()) {
            assertThat(expressions.group())
                    .as("an expression in %s", value)
                    .matches("\\$\\{[A-Za-z0-9_]+\\.taskId}");
        }
    }

    /**
     * No reader of a tool guardrail block gets the calls or the results of the turn, or any other
     * data of the turn, as an input expression, whatever builds the reader (CCOR-13900): Conductor
     * would store a copy. The per-task payload tests cannot catch a new copy that a run without
     * guardrails has too. A reader may get the ids of the tasks it reads, workflow variables and
     * input (agent state, prompt, retry counts), the count of a retry task, the name and message of
     * a guardrail (the review form shows them), and the dynamic tool config.
     */
    @Test
    void readersOfAGuardedBlockGetNoExpressionForTheDataOfTheTurn() {
        Pattern allowed =
                Pattern.compile(
                        "\\$\\{("
                                + "[A-Za-z0-9_]+\\.taskId"
                                + "|workflow\\.(variables|input)\\.[A-Za-z0-9_.]+"
                                + "|[A-Za-z0-9_]+_retries\\.output\\.result"
                                + "|[A-Za-z0-9_]+\\.output\\.result\\.(guardrail_name|message)"
                                + "|mcp\\.output|api\\.output"
                                + ")}");
        List<WorkflowTask> readers =
                compileEveryGuardedShape().stream()
                        .filter(ToolCompilerTest::readsByReference)
                        .toList();

        assertThat(readers)
                .extracting(WorkflowTask::getType)
                .as("every kind of reader is in the scenarios")
                .containsAll(ToolGuardrailTaskTypes.SYSTEM_TASK_TYPES)
                .contains(
                        ToolGuardrailWorkerTaskMapper.TASK_TYPE,
                        ToolGuardrailReviewTaskMapper.TASK_TYPE,
                        ToolCallApprovalTaskMapper.TASK_TYPE,
                        "LLM_CHAT_COMPLETE");
        for (WorkflowTask reader : readers) {
            Matcher expressions =
                    Pattern.compile("\\$\\{[^}]*}")
                            .matcher(String.valueOf(reader.getInputParameters()));
            while (expressions.find()) {
                assertThat(expressions.group())
                        .as("an input expression of %s", reader.getTaskReferenceName())
                        .matches(allowed);
            }
        }
    }

    /**
     * The tasks of the tool call routing for each shape of tool guardrail: a call and a result
     * guardrail of each type (regex, custom, external, LLM judge, human review), with and without
     * an approval gate, in the static and the dynamic routing.
     */
    private static List<WorkflowTask> compileEveryGuardedShape() {
        GuardrailConfig regexCall =
                GuardrailConfig.builder()
                        .name("no_drop")
                        .guardrailType("regex")
                        .position("input")
                        .patterns(List.of("DROP"))
                        .mode("block")
                        .onFail("retry")
                        .build();
        GuardrailConfig customCall = guardrailAt("pii", "input", "fix");
        GuardrailConfig llmCall =
                GuardrailConfig.builder()
                        .name("policy")
                        .guardrailType("llm")
                        .position("input")
                        .model("openai/gpt-4o-mini")
                        .policy("No secrets.")
                        .onFail("human")
                        .build();
        GuardrailConfig externalResult =
                GuardrailConfig.builder()
                        .name("remote")
                        .guardrailType("external")
                        .taskName("remote_check")
                        .position("output")
                        .onFail("retry")
                        .build();
        GuardrailConfig customResult = guardrailAt("redact", "output", "fix");
        GuardrailConfig regexResultHuman =
                GuardrailConfig.builder()
                        .name("no_ssn")
                        .guardrailType("regex")
                        .position("output")
                        .patterns(List.of("SSN"))
                        .mode("block")
                        .onFail("human")
                        .model("openai/gpt-4o-mini")
                        .build();
        List<ToolConfig> tools =
                List.of(
                        workerTool("db", regexCall, customCall, customResult),
                        workerTool("mail", llmCall, externalResult, regexResultHuman));
        List<ToolConfig> approvalTools =
                tools.stream()
                        .map(
                                tool ->
                                        ToolConfig.builder()
                                                .name(tool.getName())
                                                .description(tool.getDescription())
                                                .inputSchema(tool.getInputSchema())
                                                .toolType("worker")
                                                .guardrails(tool.getGuardrails())
                                                .approvalRequired(true)
                                                .build())
                        .toList();
        ToolCompiler tc = new ToolCompiler();
        List<WorkflowTask> all = new ArrayList<>();
        for (List<ToolConfig> set : List.of(tools, approvalTools)) {
            boolean approval = set == approvalTools;
            all.addAll(
                    flatten(
                            List.of(
                                    tc.buildToolCallRoutingWithResult(
                                                    "agent",
                                                    "agent_llm",
                                                    set,
                                                    approval,
                                                    "openai/gpt-4o")
                                            .getRouterTask())));
            all.addAll(
                    flatten(
                            List.of(
                                    tc.buildToolCallRoutingDynamicWithResult(
                                                    "agent",
                                                    "agent_llm",
                                                    set,
                                                    approval,
                                                    "openai/gpt-4o",
                                                    "${mcp.output}",
                                                    "${api.output}")
                                            .getRouterTask())));
        }
        return all;
    }

    /** Whether {@code task} is one that reads the data of the turn by reference (CCOR-13900). */
    private static boolean readsByReference(WorkflowTask task) {
        Map<String, Object> input = task.getInputParameters();
        return ToolGuardrailTaskTypes.SYSTEM_TASK_TYPES.contains(task.getType())
                || ToolGuardrailWorkerTaskMapper.TASK_TYPE.equals(task.getType())
                || ToolGuardrailReviewTaskMapper.TASK_TYPE.equals(task.getType())
                || ToolCallApprovalTaskMapper.TASK_TYPE.equals(task.getType())
                || (input != null
                        && (input.containsKey(ToolGuardrailContent.JUDGE_CONTENT_SOURCE)
                                || input.containsKey(ToolGuardrailReview.ANSWER_SOURCE)));
    }

    /** Where the worker of a guardrail reads its content. */
    private static Pipeline readWorkerPipeline(WorkflowTask worker) {
        return Pipeline.fromInput(
                worker.getInputParameters().get(ToolGuardrailWorkerTaskMapper.PIPELINE));
    }

    /** What the decision task of the tool calls reads. */
    private ToolCallDecision.Input readDecisionInput(List<WorkflowTask> tasks) {
        return ToolCallDecision.Input.fromInput(
                findTaskByRef(tasks, "agent_resolve_tool_calls")
                        .getInputParameters()
                        .get(ToolCallDecisionTask.DECISION));
    }
}
