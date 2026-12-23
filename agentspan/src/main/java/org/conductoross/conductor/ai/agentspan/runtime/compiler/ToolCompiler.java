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
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolCallDecision;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolCallDecisionTask;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolForkInputTask;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Check;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.CheckPoint;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Location;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Pipeline;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolResultDecision;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolResultDecisionTask;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolStateMergeTask;
import org.conductoross.conductor.ai.agentspan.runtime.util.JavaScriptBuilder;
import org.conductoross.conductor.ai.agentspan.runtime.workflowtool.WorkflowToolInputs;
import org.conductoross.conductor.common.metadata.agent.GuardrailConfig;
import org.conductoross.conductor.common.metadata.agent.ModelParser;
import org.conductoross.conductor.common.metadata.agent.ToolConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.netflix.conductor.common.metadata.workflow.WorkflowTask;

import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * Compiles tool definitions into Conductor workflow task structures.
 *
 * <p>Mirrors the Python {@code tool_compiler.py}. Produces raw Conductor {@link WorkflowTask}
 * objects for tool routing, dynamic forking, enrichment, and tool filtering.
 */
public class ToolCompiler {

    private static final Logger logger = LoggerFactory.getLogger(ToolCompiler.class);

    /** Result of building tool call routing, including any tool-level guardrail metadata. */
    @Data
    @AllArgsConstructor
    public static class ToolCallRoutingResult {
        private WorkflowTask routerTask;

        private List<String[]> toolGuardrailRefs; // [refName, isInline]

        /**
         * The mutable task list that runs the tool calls. It is the {@code tool_call} case of the
         * router, or, when the tools have guardrails, the case that runs the calls the guardrails
         * let through. A callback that must run only after tools ran goes at its end.
         */
        private List<WorkflowTask> executionTasks;
    }

    /** The expression for the tool calls that an LLM task returned. */
    private static String toolCallsOf(String llmRef) {
        return "${" + llmRef + ".output.toolCalls}";
    }

    /**
     * Matches a {@code ${IDENTIFIER}} credential placeholder (dots allowed — {@code
     * ${GCP_SVC.project_id}} addresses a JSON path inside a JSON-valued secret, which conductor's
     * secret resolution supports).
     */
    private static final Pattern CREDENTIAL_PLACEHOLDER =
            Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_.]*)\\}");

    /**
     * Matches the inert {@code #{NAME}} marker form (see {@link #rewriteCredentialPlaceholders}).
     */
    private static final Pattern CREDENTIAL_MARKER =
            Pattern.compile("#\\{([A-Za-z_][A-Za-z0-9_.]*)\\}");

    private static Map<String, Object> escapeCredentialPlaceholders(Map<?, ?> headers) {
        Map<String, Object> escaped = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : headers.entrySet()) {
            String v = String.valueOf(e.getValue());
            escaped.put(String.valueOf(e.getKey()), rewriteCredentialPlaceholders(v));
        }
        return escaped;
    }

    /**
     * Rewrite a {@code ${NAME}} credential placeholder to the inert transport form {@code #{NAME}}.
     *
     * <p>Two-form design: header configs travel through INLINE enrich/prepare scripts (as script
     * text or structured INLINE input), and conductor's {@code ParametersUtils} substitutes any
     * contiguous {@code ${workflow.secrets.NAME}} in an INLINE task's input to PLAINTEXT at that
     * task's hand-off — which would persist the secret via the script's output into the forked
     * tasks' inputs. The {@code #{NAME}} marker is invisible to both ParametersUtils passes, so it
     * rides safely through every hop; it is converted to the real {@code ${workflow.secrets.NAME}}
     * reference only at final placement into a real task's {@code inputParameters} — {@link
     * #secretRefHeaders} for statically-built tasks, and the {@code _sec()} helper inside the
     * enrich scripts for dynamically forked tasks. There conductor defers it at binding and
     * resolves it wire-only at the task's own hand-off.
     */
    private static String rewriteCredentialPlaceholders(String value) {
        return CREDENTIAL_PLACEHOLDER.matcher(value).replaceAll("#{$1}");
    }

    /**
     * Convert {@code #{NAME}} markers in a headers map to {@code ${workflow.secrets.NAME}}
     * references. Apply ONLY when placing headers directly into a real (non-INLINE) task's {@code
     * inputParameters} — conductor defers the reference at input binding and resolves it wire-only
     * at the task's own hand-off, so plaintext is never persisted.
     */
    private static Object secretRefHeaders(Object headers) {
        if (!(headers instanceof Map<?, ?> m)) {
            return headers;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            String v = String.valueOf(e.getValue());
            out.put(
                    String.valueOf(e.getKey()),
                    CREDENTIAL_MARKER.matcher(v).replaceAll("\\${workflow.secrets.$1}"));
        }
        return out;
    }

    /**
     * Return a copy of {@code cfg} with credential placeholders in its {@code headers} entry
     * rewritten from {@code ${NAME}} to {@code ${workflow.secrets.NAME}}.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> escapeHeadersInConfig(Map<String, Object> cfg) {
        Object headers = cfg.get("headers");
        if (!(headers instanceof Map<?, ?>)) {
            return cfg;
        }
        Map<String, Object> result = new LinkedHashMap<>(cfg);
        result.put("headers", escapeCredentialPlaceholders((Map<?, ?>) headers));
        return result;
    }

    /** Tool types whose execution is handled server-side (not by a worker). */
    private static final Set<String> MEDIA_TOOL_TYPES =
            Set.of("generate_image", "generate_audio", "generate_video", "generate_pdf");

    /** RAG tool types that map to Conductor RAG system tasks. */
    private static final Set<String> RAG_TOOL_TYPES = Set.of("rag_index", "rag_search");

    /** Maps SDK tool type strings to Conductor task type strings. */
    private static final Map<String, String> TYPE_MAP =
            Map.ofEntries(
                    Map.entry("worker", "SIMPLE"),
                    Map.entry("http", "HTTP"),
                    Map.entry("api", "HTTP"), // API tools execute as HTTP tasks
                    Map.entry("mcp", "CALL_MCP_TOOL"),
                    Map.entry("agent_tool", "SUB_WORKFLOW"),
                    Map.entry("decision", "SWITCH"),
                    Map.entry("human", "HUMAN"),
                    Map.entry("generate_image", "GENERATE_IMAGE"),
                    Map.entry("generate_audio", "GENERATE_AUDIO"),
                    Map.entry("generate_video", "GENERATE_VIDEO"),
                    Map.entry("rag_index", "LLM_INDEX_TEXT"),
                    Map.entry("rag_search", "LLM_SEARCH_INDEX"),
                    Map.entry("web_search", "WEB_SEARCH"),
                    Map.entry("web_fetch", "WEB_FETCH"),
                    Map.entry("pull_workflow_messages", "PULL_WORKFLOW_MESSAGES"),
                    Map.entry("workflow", "AGENT_WORKFLOW_TOOL"),
                    Map.entry("workflow_status", "AGENT_WORKFLOW_STATUS"),
                    Map.entry("workflow_wait", "AGENT_WORKFLOW_WAIT"),
                    Map.entry("workflow_cancel", "AGENT_WORKFLOW_CANCEL"),
                    Map.entry("workflow_retry", "AGENT_WORKFLOW_RETRY"));

    /** A workflow tool and its companion tools; each runs as its own system task. */
    private static final Set<String> WORKFLOW_TOOL_TYPES =
            Set.of(
                    "workflow",
                    "workflow_status",
                    "workflow_wait",
                    "workflow_cancel",
                    "workflow_retry");

    /**
     * Task types counted as tool calls for the purpose of emitting tool call and tool result
     * events. SIMPLE uses the worker's name as its type. SWITCH can also be a router, so decision
     * tool calls use an explicit marker. Custom media and RAG task types are detected separately.
     */
    public static final Set<String> COMPILED_TOOL_TASK_TYPES =
            Stream.concat(
                            TYPE_MAP.values().stream(),
                            MEDIA_TOOL_TYPES.stream().map(t -> t.toUpperCase(Locale.ROOT)))
                    .filter(taskType -> !"SIMPLE".equals(taskType) && !"SWITCH".equals(taskType))
                    .collect(Collectors.toUnmodifiableSet());

    /**
     * Dispatch entry of a workflow tool or a companion tool. It is kept in the agent tool config
     * with its task type; the dispatch script builds these tasks in their own branch, and an {@code
     * agent_tool} entry (which has no task type) keeps its own.
     */
    private static Map<String, Object> workflowToolEntry(String toolType, Map<String, Object> cfg) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("taskType", TYPE_MAP.get(toolType));
        if ("workflow".equals(toolType)) {
            entry.putAll(WorkflowToolInputs.callInputs(cfg));
        }
        return entry;
    }

    /** The Conductor task type of a tool type, or null when the tool type has no fixed one. */
    public static String taskTypeOf(String toolType) {
        return TYPE_MAP.get(toolType);
    }

    // ── Public API ───────────────────────────────────────────────────────

    /**
     * Compile a list of {@link ToolConfig} definitions into tool spec maps suitable for passing to
     * the LLM's {@code tools} parameter.
     *
     * <p>Each returned map contains: {@code name}, {@code type}, {@code description}, {@code
     * inputSchema}, {@code outputSchema}, and optionally {@code configParams} (for MCP tools).
     *
     * @param tools the tool definitions to compile
     * @return list of tool spec maps
     */
    public List<Map<String, Object>> compileToolSpecs(List<ToolConfig> tools) {
        List<Map<String, Object>> specs = new ArrayList<>();

        for (ToolConfig tool : tools) {
            String toolType = tool.getToolType() != null ? tool.getToolType() : "worker";
            String conductorType = TYPE_MAP.getOrDefault(toolType, "SIMPLE");

            Map<String, Object> spec = new LinkedHashMap<>();
            spec.put("name", tool.getName());
            spec.put("type", conductorType);
            spec.put("description", tool.getDescription());
            // Every Conductor-Agents spec is complete as compiled (name + description
            // + inputSchema inline). The marker tells spec consumers — notably
            // orkes-conductor's OrkesLLM — to hand it to the LLM as-is and
            // never resolve/replace it by name against integration stores.
            // Kept top-level for a future first-class ToolSpec field, and
            // duplicated into configParams at the end of this loop — that
            // copy is the one that survives today: conductor-ai's ToolSpec
            // has no selfDescribing field, so this top-level key is dropped
            // at deserialization, while configParams (Map<String,Object>)
            // rides through intact.
            spec.put("selfDescribing", true);

            if (tool.getInputSchema() != null) {
                spec.put("inputSchema", tool.getInputSchema());
            }
            if (tool.getOutputSchema() != null) {
                spec.put("outputSchema", tool.getOutputSchema());
            }
            if (tool.getMaxCalls() != null) {
                spec.put("maxCalls", tool.getMaxCalls());
            }

            // MCP tools need configParams with server info
            if ("mcp".equals(toolType) && tool.getConfig() != null) {
                Map<String, Object> configParams = new LinkedHashMap<>();
                configParams.put("mcpServer", tool.getConfig().getOrDefault("server_url", ""));
                Object headers = tool.getConfig().get("headers");
                if (headers != null) {
                    configParams.put("headers", headers);
                }
                spec.put("configParams", configParams);
            }

            // API tools need configParams with base URL and routing info
            if ("api".equals(toolType) && tool.getConfig() != null) {
                Map<String, Object> configParams = new LinkedHashMap<>();
                configParams.put("baseUrl", tool.getConfig().getOrDefault("base_url", ""));
                configParams.put("method", tool.getConfig().getOrDefault("method", "POST"));
                configParams.put("path", tool.getConfig().getOrDefault("path", ""));
                Object headers = tool.getConfig().get("headers");
                if (headers != null) {
                    configParams.put("headers", headers);
                }
                spec.put("configParams", configParams);
            }

            // Merge (never clobber — the MCP/API blocks above populate it
            // first) the selfDescribing marker into configParams; see the
            // top-level marker comment for why this copy is the one that
            // survives deserialization.
            @SuppressWarnings("unchecked")
            Map<String, Object> markerParams = (Map<String, Object>) spec.get("configParams");
            if (markerParams == null) {
                markerParams = new LinkedHashMap<>();
                spec.put("configParams", markerParams);
            }
            markerParams.put("selfDescribing", true);

            specs.add(spec);
        }

        logger.debug("Compiled {} tool specs", specs.size());
        return specs;
    }

    /**
     * Build a SwitchTask that routes based on the LLM's native {@code toolCalls} output.
     *
     * <p>The switch has two paths:
     *
     * <ul>
     *   <li>{@code "tool_call"} — tool calls present: enrich + dynamic fork
     *   <li><em>default</em> — no tool calls (final answer): no-op
     * </ul>
     *
     * @param agentName name of the owning agent (used for task reference names)
     * @param llmRef task reference name of the LLM_CHAT_COMPLETE task
     * @param hasApproval if true, an approval check is inserted before tool execution
     * @param model model string (e.g. "openai/gpt-4o") for approval normalization
     * @return the configured SwitchTask
     */
    public WorkflowTask buildToolCallRouting(
            String agentName, String llmRef, boolean hasApproval, String model) {
        return buildToolCallRouting(agentName, llmRef, null, hasApproval, model);
    }

    /**
     * Build a SwitchTask that routes based on the LLM's native {@code toolCalls} output.
     *
     * <p>Overload that accepts tool definitions for enrichment.
     *
     * @param agentName name of the owning agent
     * @param llmRef task reference name of the LLM_CHAT_COMPLETE task
     * @param tools tool definitions (used for enrichment config); may be null
     * @param hasApproval if true, an approval check is inserted before tool execution
     * @param model model string for approval normalization
     * @return the configured SwitchTask
     */
    public WorkflowTask buildToolCallRouting(
            String agentName,
            String llmRef,
            List<ToolConfig> tools,
            boolean hasApproval,
            String model) {
        return buildToolCallRoutingWithResult(agentName, llmRef, tools, hasApproval, model)
                .getRouterTask();
    }

    /**
     * Build a SwitchTask that routes based on the LLM's native {@code toolCalls} output, including
     * tool-level guardrails if any tools define them.
     *
     * @return A {@link ToolCallRoutingResult} containing the router task and any tool guardrail
     *     metadata for wiring into the DoWhile loop.
     */
    public ToolCallRoutingResult buildToolCallRoutingWithResult(
            String agentName,
            String llmRef,
            List<ToolConfig> tools,
            boolean hasApproval,
            String model) {
        agentName = AgentCompiler.toRef(agentName);
        List<String[]> guardrailRefs = new ArrayList<>();

        String switchExpr =
                "$.toolCalls != null && $.toolCalls.length > 0 " + "? 'tool_call' : 'none'";

        WorkflowTask switchTask = new WorkflowTask();
        switchTask.setName("SWITCH");
        switchTask.setTaskReferenceName(agentName + "_tool_router");
        switchTask.setType("SWITCH");
        switchTask.setExpression(switchExpr);
        switchTask.setEvaluatorType("graaljs");

        Map<String, Object> switchInput = new LinkedHashMap<>();
        switchInput.put("toolCalls", "${" + llmRef + ".output.toolCalls}");
        switchTask.setInputParameters(switchInput);

        // "tool_call" case: tool guardrails (if any), then the approval gate (if any) and the
        // fork chain, on the calls the guardrails let through.
        List<ToolConfig> effectiveTools = tools != null ? tools : Collections.emptyList();
        String agentRef = agentName;
        GuardedToolCalls toolCallCase =
                guardToolCalls(
                        agentRef,
                        llmRef,
                        effectiveTools,
                        guardrailRefs,
                        hasApproval,
                        calls ->
                                hasApproval
                                        ? buildToolCallWithApproval(
                                                agentRef, calls.expression(), model, effectiveTools)
                                        : buildForkChainForCalls(
                                                agentRef, calls, effectiveTools, ""));
        Map<String, List<WorkflowTask>> decisionCases = new LinkedHashMap<>();
        decisionCases.put("tool_call", toolCallCase.caseTasks());
        switchTask.setDecisionCases(decisionCases);

        // default case: empty (final answer, no-op)
        switchTask.setDefaultCase(Collections.emptyList());

        logger.debug(
                "Built tool call routing switch for agent '{}' (toolGuardrails={})",
                agentName,
                guardrailRefs.size());
        return new ToolCallRoutingResult(switchTask, guardrailRefs, toolCallCase.executionTasks());
    }

    /**
     * Build an InlineTask that enriches HTTP/MCP/media tool calls with server-side configuration
     * baked in at compile time.
     *
     * <p>Returns a two-element array: {@code [enrichTask, outputRef]} where {@code outputRef} is
     * the expression string pointing to the enriched dynamic tasks list.
     *
     * @param agentName name of the owning agent
     * @param llmRef task reference name of the LLM task
     * @param tools the tool definitions (used to build config maps)
     * @param prefix optional prefix for task reference names
     * @return {@code Object[]{WorkflowTask enrichTask, String outputRef}}
     */
    public Object[] buildEnrichTask(
            String agentName, String llmRef, List<ToolConfig> tools, String prefix) {
        return buildEnrichTaskForCalls(agentName, toolCallsOf(llmRef), tools, prefix);
    }

    /**
     * Same as {@link #buildEnrichTask}, for the tool calls at {@code toolCallsRef} (a {@code
     * ${...}} expression).
     */
    private Object[] buildEnrichTaskForCalls(
            String agentName, String toolCallsRef, List<ToolConfig> tools, String prefix) {
        agentName = AgentCompiler.toRef(agentName);
        String p = (prefix != null && !prefix.isEmpty()) ? prefix : "";

        // Build config maps from tool definitions at compile time
        Map<String, Object> httpConfig = new LinkedHashMap<>();
        Map<String, Object> mcpConfig = new LinkedHashMap<>();
        Map<String, Object> mediaConfig = new LinkedHashMap<>();
        Map<String, Object> agentToolConfig = new LinkedHashMap<>();
        Map<String, Object> ragConfig = new LinkedHashMap<>();
        Map<String, Object> cliConfig = new LinkedHashMap<>();
        Map<String, Object> humanConfig = new LinkedHashMap<>();
        Map<String, Object> wmqConfig = new LinkedHashMap<>();
        Map<String, Object> decisionConfig = new LinkedHashMap<>();

        if (tools != null) {
            Set<String> serverSideTypes =
                    new HashSet<>(
                            Set.of(
                                    "http",
                                    "mcp",
                                    "agent_tool",
                                    "cli",
                                    "generate_image",
                                    "generate_audio",
                                    "generate_video",
                                    "generate_pdf",
                                    "rag_index",
                                    "rag_search",
                                    "web_search",
                                    "web_fetch",
                                    "human",
                                    "pull_workflow_messages",
                                    "decision"));
            serverSideTypes.addAll(WORKFLOW_TOOL_TYPES);

            for (ToolConfig tool : tools) {
                String toolType = tool.getToolType() != null ? tool.getToolType() : "worker";
                if (!serverSideTypes.contains(toolType)) {
                    continue;
                }

                Map<String, Object> cfg =
                        tool.getConfig() != null ? tool.getConfig() : Collections.emptyMap();

                if ("http".equals(toolType)) {
                    httpConfig.put(tool.getName(), escapeHeadersInConfig(cfg));
                } else if ("cli".equals(toolType)) {
                    Map<String, Object> cliEntry = new LinkedHashMap<>();
                    cliEntry.put(
                            "allowedCommands",
                            cfg.getOrDefault("allowedCommands", Collections.emptyList()));
                    cliConfig.put(tool.getName(), cliEntry);
                } else if ("mcp".equals(toolType)) {
                    Map<String, Object> mcpEntry = new LinkedHashMap<>();
                    mcpEntry.put("mcpServer", cfg.getOrDefault("server_url", ""));
                    Object mcpHeaders = cfg.getOrDefault("headers", Collections.emptyMap());
                    mcpEntry.put(
                            "headers",
                            mcpHeaders instanceof Map<?, ?>
                                    ? escapeCredentialPlaceholders((Map<?, ?>) mcpHeaders)
                                    : mcpHeaders);
                    mcpConfig.put(tool.getName(), mcpEntry);
                } else if (WORKFLOW_TOOL_TYPES.contains(toolType)) {
                    agentToolConfig.put(tool.getName(), workflowToolEntry(toolType, cfg));
                } else if ("agent_tool".equals(toolType)) {
                    // workflowName is set by AgentService.registerAgentToolWorkflows()
                    String workflowName =
                            (String) cfg.getOrDefault("workflowName", tool.getName() + "_agent_wf");
                    Map<String, Object> atEntry = new LinkedHashMap<>();
                    atEntry.put("workflowName", workflowName);
                    // Pass through retry/resilience overrides from SDK config
                    if (cfg.containsKey("retryCount"))
                        atEntry.put("retryCount", cfg.get("retryCount"));
                    if (cfg.containsKey("retryDelaySeconds"))
                        atEntry.put("retryDelaySeconds", cfg.get("retryDelaySeconds"));
                    if (cfg.containsKey("optional")) atEntry.put("optional", cfg.get("optional"));
                    agentToolConfig.put(tool.getName(), atEntry);
                } else if (MEDIA_TOOL_TYPES.contains(toolType)) {
                    Map<String, Object> cfgCopy = new LinkedHashMap<>(cfg);
                    String taskType =
                            cfgCopy.containsKey("taskType")
                                    ? (String) cfgCopy.remove("taskType")
                                    : toolType.toUpperCase();
                    Map<String, Object> mediaEntry = new LinkedHashMap<>();
                    mediaEntry.put("taskType", taskType);
                    mediaEntry.put("defaults", cfgCopy);
                    mediaConfig.put(tool.getName(), mediaEntry);
                } else if (RAG_TOOL_TYPES.contains(toolType)
                        || "web_search".equals(toolType)
                        || "web_fetch".equals(toolType)) {
                    Map<String, Object> cfgCopy = new LinkedHashMap<>(cfg);
                    String taskType =
                            cfgCopy.containsKey("taskType")
                                    ? (String) cfgCopy.remove("taskType")
                                    : TYPE_MAP.getOrDefault(toolType, toolType.toUpperCase());
                    Map<String, Object> ragEntry = new LinkedHashMap<>();
                    ragEntry.put("taskType", taskType);
                    ragEntry.put("defaults", cfgCopy);
                    ragConfig.put(tool.getName(), ragEntry);
                } else if ("human".equals(toolType)) {
                    Map<String, Object> humanEntry = new LinkedHashMap<>();
                    humanEntry.put("displayName", agentName + " — " + tool.getName());
                    humanEntry.put("description", tool.getDescription());
                    humanConfig.put(tool.getName(), humanEntry);
                } else if ("pull_workflow_messages".equals(toolType)) {
                    Map<String, Object> wmqEntry = new LinkedHashMap<>();
                    wmqEntry.put("batchSize", cfg.getOrDefault("batchSize", 1));
                    wmqConfig.put(tool.getName(), wmqEntry);
                } else if ("decision".equals(toolType)) {
                    decisionConfig.put(tool.getName(), cfg);
                }
            }
        }

        String httpJson = JavaScriptBuilder.toJson(httpConfig);
        String mcpJson = JavaScriptBuilder.toJson(mcpConfig);
        String mediaJson = JavaScriptBuilder.toJson(mediaConfig);
        String agentToolJson = JavaScriptBuilder.toJson(agentToolConfig);
        String ragJson = JavaScriptBuilder.toJson(ragConfig);
        String cliJson = JavaScriptBuilder.toJson(cliConfig);
        String humanJson = JavaScriptBuilder.toJson(humanConfig);
        String wmqJson = JavaScriptBuilder.toJson(wmqConfig);
        String decisionJson = JavaScriptBuilder.toJson(decisionConfig);

        // Build the set of all known tool names so the enrich script can
        // catch hallucinated tool names (LLM emits e.g. "find" when only
        // "shell" + "list_files" are exposed) and turn them into INLINE
        // error tasks instead of SCHEDULED-with-no-poller hangs.
        Map<String, Object> knownToolNames = new LinkedHashMap<>();
        if (tools != null) {
            for (ToolConfig t : tools) {
                if (t.getName() != null) knownToolNames.put(t.getName(), Boolean.TRUE);
            }
        }
        String knownToolNamesJson = JavaScriptBuilder.toJson(knownToolNames);

        String script =
                JavaScriptBuilder.enrichToolsScript(
                        httpJson,
                        mcpJson,
                        mediaJson,
                        agentToolJson,
                        ragJson,
                        cliJson,
                        humanJson,
                        wmqJson,
                        decisionJson,
                        knownToolNamesJson);

        String enrichRef = agentName + "_" + p + "enrich_tools";

        WorkflowTask enrichTask = new WorkflowTask();
        enrichTask.setTaskReferenceName(enrichRef);
        enrichTask.setType("INLINE");

        Map<String, Object> enrichInput = new LinkedHashMap<>();
        enrichInput.put("evaluatorType", "graaljs");
        enrichInput.put("expression", script);
        enrichInput.put("toolCalls", toolCallsRef);
        enrichInput.put("agentState", "${workflow.variables._agent_state}");
        enrichInput.put("userPrompt", "${workflow.input.prompt}");
        enrichTask.setInputParameters(enrichInput);

        // InlineTask output is at output.result.*
        String outputRef = "${" + enrichRef + ".output.result.dynamicTasks}";

        return new Object[] {enrichTask, outputRef};
    }

    /**
     * Build a FORK_JOIN_DYNAMIC task wired to the given tool calls reference.
     *
     * <p>Uses the new-style {@code dynamicForkTasksParam} so the server reads {@code
     * inputParameters} directly from each task object. Each dynamic task carries its own input, so
     * no separate inputs map is needed.
     *
     * @param agentName name of the owning agent
     * @param toolCallsRef expression string pointing to the enriched dynamic tasks list
     * @param prefix optional prefix for task reference names
     * @return the configured FORK_JOIN_DYNAMIC WorkflowTask (with JOIN as a child)
     */
    public WorkflowTask buildDynamicFork(String agentName, String toolCallsRef, String prefix) {
        agentName = AgentCompiler.toRef(agentName);
        String p = (prefix != null && !prefix.isEmpty()) ? prefix : "";

        // Fork task
        WorkflowTask fork = new WorkflowTask();
        fork.setName("FORK_JOIN_DYNAMIC");
        fork.setTaskReferenceName(agentName + "_" + p + "fork");
        fork.setType("FORK_JOIN_DYNAMIC");
        fork.setDynamicForkTasksParam("dynamicTasks");
        fork.setDynamicForkTasksInputParamName("dynamicTasksInputs");

        Map<String, Object> forkInput = new LinkedHashMap<>();
        forkInput.put("dynamicTasks", toolCallsRef);
        forkInput.put("dynamicTasksInputs", new HashMap<>());
        fork.setInputParameters(forkInput);

        // Join task
        WorkflowTask join = new WorkflowTask();
        join.setName("JOIN");
        join.setTaskReferenceName(agentName + "_" + p + "fork_join");
        join.setType("JOIN");

        // Wire join as the join task for the fork
        fork.getDefaultCase(); // ensure initialized
        // The fork and join are returned together; caller adds both to the task list.
        // By convention, Conductor expects fork followed by join in the task list.
        // We set the join on the fork so the server knows the join reference.

        logger.debug(
                "Built dynamic fork '{}' with join '{}'",
                fork.getTaskReferenceName(),
                join.getTaskReferenceName());

        // Return both fork and join as a single fork task with defaultCase containing join
        // Actually, for FORK_JOIN_DYNAMIC, fork and join must be sequential in the parent list.
        // We return the fork; the caller should also add the join.
        // Store the join reference so callers can retrieve it.
        // Use a wrapper approach: return fork, and add join to fork's output via convention.

        // Per Conductor convention, we embed the join in fork's defaultCase or
        // return it separately. The simplest pattern: return the fork and let
        // buildForkChain append the join.
        // Store the join in a temporary holder.
        fork.setDefaultCase(List.of(join));

        return fork;
    }

    /**
     * Build the complete chain of tasks for executing tool calls: enrich + dynamic fork + join.
     *
     * @param agentName name of the owning agent
     * @param llmRef task reference name of the LLM task
     * @param tools the tool definitions
     * @param prefix optional prefix for task reference names
     * @return ordered list of WorkflowTasks (enrich, fork, join)
     */
    public List<WorkflowTask> buildForkChain(
            String agentName, String llmRef, List<ToolConfig> tools, String prefix) {
        return buildForkChainForCalls(agentName, toolCallsOf(llmRef), tools, prefix);
    }

    /**
     * Same as {@link #buildForkChain}, for the tool calls at {@code toolCallsRef} (a {@code ${...}}
     * expression).
     */
    private List<WorkflowTask> buildForkChainForCalls(
            String agentName, String toolCallsRef, List<ToolConfig> tools, String prefix) {
        return buildForkChainForCalls(agentName, new ForkCalls(toolCallsRef, null), tools, prefix);
    }

    /** Same as {@link #buildForkChain}, for the tool calls of {@code calls}. */
    private List<WorkflowTask> buildForkChainForCalls(
            String agentName, ForkCalls calls, List<ToolConfig> tools, String prefix) {
        String p = (prefix != null && !prefix.isEmpty()) ? prefix + "_" : "";
        String toolCallsRef = calls.expression();

        Object[] enrichResult = buildEnrichTaskForCalls(agentName, toolCallsRef, tools, p);
        WorkflowTask enrichTask = readDecidedCalls((WorkflowTask) enrichResult[0], calls);
        String dynamicTasksRef = (String) enrichResult[1];

        WorkflowTask forkTask = buildDynamicFork(agentName, dynamicTasksRef, p);

        // Extract the join from the fork's defaultCase
        List<WorkflowTask> joinList = forkTask.getDefaultCase();
        WorkflowTask joinTask = (joinList != null && !joinList.isEmpty()) ? joinList.get(0) : null;
        forkTask.setDefaultCase(Collections.emptyList());

        List<WorkflowTask> chain = new ArrayList<>();
        chain.add(enrichTask);
        chain.add(forkTask);
        if (joinTask != null) {
            chain.add(joinTask);
            // Merge _state_updates from tool outputs and persist to workflow variable
            chain.addAll(
                    buildToolResultTasks(
                            agentName, joinTask.getTaskReferenceName(), p, tools, toolCallsRef));
        }

        return chain;
    }

    /**
     * Build runtime LLM filtering tasks for large tool sets.
     *
     * <p>When an MCP server exposes more tools than {@code maxTools}, this creates a two-task
     * pre-loop sequence:
     *
     * <ol>
     *   <li><b>FilterLLM</b> — asks a lightweight LLM to select the most relevant tools given the
     *       user's prompt.
     *   <li><b>FilterInline</b> — filters the full tool spec list by the selected names
     *       (server-side JavaScript).
     * </ol>
     *
     * @param agentName name of the owning agent
     * @param toolSpecs the full list of tool spec maps
     * @param provider LLM provider name (e.g. "openai")
     * @param model LLM model name (e.g. "gpt-4o")
     * @param maxTools maximum number of tools to select
     * @return {@code Object[]{List<WorkflowTask> tasks, String toolsRef}}
     */
    public Object[] buildToolFilter(
            String agentName,
            List<Map<String, Object>> toolSpecs,
            String provider,
            String model,
            int maxTools) {
        agentName = AgentCompiler.toRef(agentName);
        // Build tool catalog for the FilterLLM prompt
        StringBuilder catalogBuilder = new StringBuilder();
        for (Map<String, Object> spec : toolSpecs) {
            String name = (String) spec.get("name");
            String desc = spec.get("description") != null ? spec.get("description").toString() : "";
            catalogBuilder.append("- ").append(name).append(": ").append(desc).append("\n");
        }
        String catalogText = catalogBuilder.toString();

        String systemPrompt =
                "You are a tool selection assistant. Given a user query and a catalog "
                        + "of available tools, select the most relevant tools the AI agent will "
                        + "need.  Select at most "
                        + maxTools
                        + " tools.\n\n"
                        + "TOOL CATALOG:\n"
                        + catalogText
                        + "\n"
                        + "Respond with ONLY a JSON object: {\"selected_tools\": [\"tool_name_1\", \"tool_name_2\", ...]}";

        // ── FilterLLM: LLM_CHAT_COMPLETE task ────────────────────────────
        String filterLlmRef = agentName + "_filter_llm";

        WorkflowTask filterLlm = new WorkflowTask();
        filterLlm.setName("LLM_CHAT_COMPLETE");
        filterLlm.setTaskReferenceName(filterLlmRef);
        filterLlm.setType("LLM_CHAT_COMPLETE");

        Map<String, Object> systemMsg = new LinkedHashMap<>();
        systemMsg.put("role", "system");
        systemMsg.put("message", systemPrompt);

        Map<String, Object> userMsg = new LinkedHashMap<>();
        userMsg.put("role", "user");
        userMsg.put("message", "${workflow.input.prompt}\n\nRespond in json format.");

        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(systemMsg);
        messages.add(userMsg);

        Map<String, Object> filterLlmInput = new LinkedHashMap<>();
        filterLlmInput.put("llmProvider", provider);
        filterLlmInput.put("model", model);
        filterLlmInput.put("maxTokens", 4096);
        filterLlmInput.put("messages", messages);
        filterLlmInput.put("temperature", 0);
        filterLlmInput.put("jsonOutput", true);
        filterLlm.setInputParameters(filterLlmInput);

        // ── FilterInline: InlineTask to filter specs by selected names ───
        String allSpecsJson = JavaScriptBuilder.toJson(toolSpecs);
        String filterScript = JavaScriptBuilder.filterToolsScript(allSpecsJson);

        String filterInlineRef = agentName + "_filter_inline";

        WorkflowTask filterInline = new WorkflowTask();
        filterInline.setTaskReferenceName(filterInlineRef);
        filterInline.setType("INLINE");

        Map<String, Object> filterInlineInput = new LinkedHashMap<>();
        filterInlineInput.put("evaluatorType", "graaljs");
        filterInlineInput.put("expression", filterScript);
        filterInlineInput.put("selectedNames", "${" + filterLlmRef + ".output.result}");
        filterInline.setInputParameters(filterInlineInput);

        // InlineTask output is at output.result.*
        String toolsRef = "${" + filterInlineRef + ".output.result.tools}";

        List<WorkflowTask> tasks = new ArrayList<>();
        tasks.add(filterLlm);
        tasks.add(filterInline);

        return new Object[] {tasks, toolsRef};
    }

    // ── MCP Discovery ────────────────────────────────────────────────────

    /** Result of building discovery tasks (MCP, API, or combined). */
    public static class DiscoveryResult {
        private final List<WorkflowTask> preTasks;
        private final String toolsRef;
        private final String mcpConfigRef;
        private final String apiConfigRef;

        public DiscoveryResult(
                List<WorkflowTask> preTasks,
                String toolsRef,
                String mcpConfigRef,
                String apiConfigRef) {
            this.preTasks = preTasks;
            this.toolsRef = toolsRef;
            this.mcpConfigRef = mcpConfigRef;
            this.apiConfigRef = apiConfigRef;
        }

        /** Convenience constructor for MCP-only discovery (no apiConfigRef). */
        public DiscoveryResult(List<WorkflowTask> preTasks, String toolsRef, String mcpConfigRef) {
            this(preTasks, toolsRef, mcpConfigRef, null);
        }

        public List<WorkflowTask> getPreTasks() {
            return preTasks;
        }

        public String getToolsRef() {
            return toolsRef;
        }

        public String getMcpConfigRef() {
            return mcpConfigRef;
        }

        public String getApiConfigRef() {
            return apiConfigRef;
        }
    }

    /**
     * @deprecated Use {@link DiscoveryResult} instead.
     */
    @Deprecated
    public static class McpDiscoveryResult extends DiscoveryResult {
        public McpDiscoveryResult(
                List<WorkflowTask> preTasks, String toolsRef, String mcpConfigRef) {
            super(preTasks, toolsRef, mcpConfigRef, null);
        }
    }

    /**
     * Build pre-loop workflow tasks for MCP tool discovery.
     *
     * <p>Creates:
     *
     * <ol>
     *   <li>One {@code LIST_MCP_TOOLS} task per unique MCP server
     *   <li>An {@code INLINE} prepare task that merges static specs with discovered MCP tools
     *   <li>A {@code SWITCH} task for threshold-based LLM filtering
     *   <li>An {@code INLINE} resolve task that normalizes the final tools reference
     * </ol>
     *
     * @param agentName agent name for task reference prefixes
     * @param mcpTools MCP tool configs (toolType="mcp")
     * @param staticToolSpecs compiled specs for non-MCP tools (baked into prepare script)
     * @param model model string for the filter LLM (e.g. "openai/gpt-4o")
     * @return discovery result with pre-tasks, tools ref, and mcpConfig ref
     */
    public DiscoveryResult buildMcpDiscoveryTasks(
            String agentName,
            List<ToolConfig> mcpTools,
            List<Map<String, Object>> staticToolSpecs,
            String model) {
        agentName = AgentCompiler.toRef(agentName);
        List<WorkflowTask> preTasks = new ArrayList<>();

        // ── 1. LIST_MCP_TOOLS tasks (one per unique server) ──────────
        // Deduplicate by server_url
        Map<String, Map<String, Object>> serverMap = new LinkedHashMap<>();
        int maxTools = 32; // default threshold
        for (ToolConfig tool : mcpTools) {
            Map<String, Object> cfg =
                    tool.getConfig() != null ? tool.getConfig() : Collections.emptyMap();
            String serverUrl = (String) cfg.getOrDefault("server_url", "");
            if (!serverUrl.isEmpty() && !serverMap.containsKey(serverUrl)) {
                Map<String, Object> serverInfo = new LinkedHashMap<>();
                serverInfo.put("serverUrl", serverUrl);
                Object mcpDiscH = cfg.getOrDefault("headers", Collections.emptyMap());
                serverInfo.put(
                        "headers",
                        mcpDiscH instanceof Map<?, ?>
                                ? escapeCredentialPlaceholders((Map<?, ?>) mcpDiscH)
                                : mcpDiscH);
                serverMap.put(serverUrl, serverInfo);
            }
            Object mt = cfg.get("max_tools");
            if (mt instanceof Number) {
                maxTools = ((Number) mt).intValue();
            }
        }

        List<Map<String, Object>> servers = new ArrayList<>(serverMap.values());
        List<String> listTaskRefs = new ArrayList<>();

        for (int i = 0; i < servers.size(); i++) {
            Map<String, Object> server = servers.get(i);
            String listRef = agentName + "_list_mcp_" + i;
            listTaskRefs.add(listRef);

            WorkflowTask listTask = new WorkflowTask();
            listTask.setName("LIST_MCP_TOOLS");
            listTask.setTaskReferenceName(listRef);
            listTask.setType("LIST_MCP_TOOLS");

            Map<String, Object> listInputs = new LinkedHashMap<>();
            listInputs.put("mcpServer", server.get("serverUrl"));
            // Direct task input — convert #{NAME} markers to wire-only-resolved secret refs.
            Object headers = secretRefHeaders(server.get("headers"));
            if (headers != null && !((Map<?, ?>) headers).isEmpty()) {
                listInputs.put("headers", headers);
            }
            listTask.setInputParameters(listInputs);
            preTasks.add(listTask);
        }

        // ── 2. INLINE prepare task ───────────────────────────────────
        String prepareRef = agentName + "_mcp_prepare";
        String staticSpecsJson = JavaScriptBuilder.toJson(staticToolSpecs);
        String serversJson = JavaScriptBuilder.toJson(servers);
        String prepareScript =
                JavaScriptBuilder.mcpPrepareScript(
                        staticSpecsJson, servers.size(), serversJson, maxTools);

        WorkflowTask prepareTask = new WorkflowTask();
        prepareTask.setTaskReferenceName(prepareRef);
        prepareTask.setType("INLINE");

        Map<String, Object> prepareInputs = new LinkedHashMap<>();
        prepareInputs.put("evaluatorType", "graaljs");
        prepareInputs.put("expression", prepareScript);
        for (int i = 0; i < listTaskRefs.size(); i++) {
            prepareInputs.put("discovered_" + i, "${" + listTaskRefs.get(i) + ".output.tools}");
        }
        prepareTask.setInputParameters(prepareInputs);
        preTasks.add(prepareTask);

        // ── 3. SWITCH task for threshold check ───────────────────────
        String switchRef = agentName + "_mcp_threshold";
        WorkflowTask thresholdSwitch = new WorkflowTask();
        thresholdSwitch.setType("SWITCH");
        thresholdSwitch.setTaskReferenceName(switchRef);
        thresholdSwitch.setEvaluatorType("graaljs");
        thresholdSwitch.setExpression("$.needsFilter == true ? 'filter' : 'direct'");

        Map<String, Object> switchInputs = new LinkedHashMap<>();
        switchInputs.put("needsFilter", "${" + prepareRef + ".output.result.needsFilter}");
        thresholdSwitch.setInputParameters(switchInputs);

        // "filter" case: catalog → filter LLM → filter inline
        List<WorkflowTask> filterTasks =
                buildDynamicFilterChain(agentName, prepareRef, model, maxTools);

        Map<String, List<WorkflowTask>> switchCases = new LinkedHashMap<>();
        switchCases.put("filter", filterTasks);
        thresholdSwitch.setDecisionCases(switchCases);

        // default: noop
        WorkflowTask noop = new WorkflowTask();
        noop.setType("SET_VARIABLE");
        noop.setTaskReferenceName(agentName + "_mcp_direct_noop");
        noop.setInputParameters(Map.of("_mcp_direct", true));
        thresholdSwitch.setDefaultCase(List.of(noop));

        preTasks.add(thresholdSwitch);

        // ── 4. INLINE resolve task ───────────────────────────────────
        String resolveRef = agentName + "_mcp_resolve";
        WorkflowTask resolveTask = new WorkflowTask();
        resolveTask.setTaskReferenceName(resolveRef);
        resolveTask.setType("INLINE");

        String filterInlineRef = agentName + "_mcp_filter_inline";
        Map<String, Object> resolveInputs = new LinkedHashMap<>();
        resolveInputs.put("evaluatorType", "graaljs");
        resolveInputs.put("expression", JavaScriptBuilder.mcpResolveScript());
        resolveInputs.put("filtered_tools", "${" + filterInlineRef + ".output.result.tools}");
        resolveInputs.put("prepared_tools", "${" + prepareRef + ".output.result.tools}");
        resolveInputs.put("mcpConfig", "${" + prepareRef + ".output.result.mcpConfig}");
        resolveInputs.put("apiConfig", "${" + prepareRef + ".output.result.apiConfig}");
        resolveTask.setInputParameters(resolveInputs);
        preTasks.add(resolveTask);

        String toolsRef = "${" + resolveRef + ".output.result.tools}";
        String mcpConfigRef = "${" + resolveRef + ".output.result.mcpConfig}";
        String apiConfigRef = "${" + resolveRef + ".output.result.apiConfig}";

        logger.debug(
                "Built MCP discovery tasks for agent '{}': {} servers, threshold={}",
                agentName,
                servers.size(),
                maxTools);

        return new DiscoveryResult(preTasks, toolsRef, mcpConfigRef, apiConfigRef);
    }

    // ── API Discovery ─────────────────────────────────────────────────────

    /**
     * Build pre-loop workflow tasks for API tool discovery.
     *
     * <p>Creates:
     *
     * <ol>
     *   <li>One {@code LIST_API_TOOLS} task per unique spec URL
     *   <li>An {@code INLINE} prepare task that merges static specs with discovered API tools
     *   <li>A {@code SWITCH} task for threshold-based LLM filtering
     *   <li>An {@code INLINE} resolve task that normalizes the final tools reference
     * </ol>
     *
     * @param agentName agent name for task reference prefixes
     * @param apiTools API tool configs (toolType="api")
     * @param staticToolSpecs compiled specs for non-API tools (baked into prepare script)
     * @param model model string for the filter LLM (e.g. "openai/gpt-4o")
     * @return discovery result with pre-tasks, tools ref, and apiConfig ref
     */
    public DiscoveryResult buildApiDiscoveryTasks(
            String agentName,
            List<ToolConfig> apiTools,
            List<Map<String, Object>> staticToolSpecs,
            String model) {
        agentName = AgentCompiler.toRef(agentName);
        List<WorkflowTask> preTasks = new ArrayList<>();

        // ── 1. LIST_API_TOOLS tasks (one per unique spec_url) ──────────
        // Deduplicate by spec_url
        Map<String, Map<String, Object>> specMap = new LinkedHashMap<>();
        int maxTools = 32; // default threshold
        for (ToolConfig tool : apiTools) {
            Map<String, Object> cfg =
                    tool.getConfig() != null ? tool.getConfig() : Collections.emptyMap();
            String specUrl = (String) cfg.getOrDefault("url", cfg.getOrDefault("spec_url", ""));
            if (!specUrl.isEmpty() && !specMap.containsKey(specUrl)) {
                Map<String, Object> specInfo = new LinkedHashMap<>();
                specInfo.put("specUrl", specUrl);
                Object apiHeaders = cfg.getOrDefault("headers", Collections.emptyMap());
                specInfo.put(
                        "headers",
                        apiHeaders instanceof Map<?, ?>
                                ? escapeCredentialPlaceholders((Map<?, ?>) apiHeaders)
                                : apiHeaders);
                specMap.put(specUrl, specInfo);
            }
            Object mt = cfg.get("max_tools");
            if (mt instanceof Number) {
                maxTools = ((Number) mt).intValue();
            }
        }

        List<Map<String, Object>> apiServers = new ArrayList<>(specMap.values());
        List<String> listTaskRefs = new ArrayList<>();

        for (int i = 0; i < apiServers.size(); i++) {
            Map<String, Object> server = apiServers.get(i);
            String listRef = agentName + "_list_api_" + i;
            listTaskRefs.add(listRef);

            WorkflowTask listTask = new WorkflowTask();
            listTask.setName("LIST_API_TOOLS");
            listTask.setTaskReferenceName(listRef);
            listTask.setType("LIST_API_TOOLS");

            Map<String, Object> listInputs = new LinkedHashMap<>();
            listInputs.put("specUrl", server.get("specUrl"));
            Object headers = secretRefHeaders(server.get("headers"));
            if (headers != null && !((Map<?, ?>) headers).isEmpty()) {
                listInputs.put("headers", headers);
            }
            listTask.setInputParameters(listInputs);
            preTasks.add(listTask);
        }

        // ── 2. INLINE prepare task ───────────────────────────────────
        String prepareRef = agentName + "_api_prepare";
        String staticSpecsJson = JavaScriptBuilder.toJson(staticToolSpecs);
        String apiServersJson = JavaScriptBuilder.toJson(apiServers);
        // Use apiPrepareScript with 0 MCP servers — API-only discovery
        String prepareScript =
                JavaScriptBuilder.apiPrepareScript(
                        staticSpecsJson, 0, "[]", apiServers.size(), apiServersJson, maxTools);

        WorkflowTask prepareTask = new WorkflowTask();
        prepareTask.setTaskReferenceName(prepareRef);
        prepareTask.setType("INLINE");

        Map<String, Object> prepareInputs = new LinkedHashMap<>();
        prepareInputs.put("evaluatorType", "graaljs");
        prepareInputs.put("expression", prepareScript);
        for (int i = 0; i < listTaskRefs.size(); i++) {
            prepareInputs.put("api_discovered_" + i, "${" + listTaskRefs.get(i) + ".output}");
        }
        prepareTask.setInputParameters(prepareInputs);
        preTasks.add(prepareTask);

        // ── 3. SWITCH task for threshold check ───────────────────────
        String switchRef = agentName + "_api_threshold";
        WorkflowTask thresholdSwitch = new WorkflowTask();
        thresholdSwitch.setType("SWITCH");
        thresholdSwitch.setTaskReferenceName(switchRef);
        thresholdSwitch.setEvaluatorType("graaljs");
        thresholdSwitch.setExpression("$.needsFilter == true ? 'filter' : 'direct'");

        Map<String, Object> switchInputs = new LinkedHashMap<>();
        switchInputs.put("needsFilter", "${" + prepareRef + ".output.result.needsFilter}");
        thresholdSwitch.setInputParameters(switchInputs);

        // "filter" case: catalog → filter LLM → filter inline
        List<WorkflowTask> filterTasks =
                buildApiDynamicFilterChain(agentName, prepareRef, model, maxTools);

        Map<String, List<WorkflowTask>> switchCases = new LinkedHashMap<>();
        switchCases.put("filter", filterTasks);
        thresholdSwitch.setDecisionCases(switchCases);

        // default: noop
        WorkflowTask noop = new WorkflowTask();
        noop.setType("SET_VARIABLE");
        noop.setTaskReferenceName(agentName + "_api_direct_noop");
        noop.setInputParameters(Map.of("_api_direct", true));
        thresholdSwitch.setDefaultCase(List.of(noop));

        preTasks.add(thresholdSwitch);

        // ── 4. INLINE resolve task ───────────────────────────────────
        String resolveRef = agentName + "_api_resolve";
        WorkflowTask resolveTask = new WorkflowTask();
        resolveTask.setTaskReferenceName(resolveRef);
        resolveTask.setType("INLINE");

        String filterInlineRef = agentName + "_api_filter_inline";
        Map<String, Object> resolveInputs = new LinkedHashMap<>();
        resolveInputs.put("evaluatorType", "graaljs");
        resolveInputs.put("expression", JavaScriptBuilder.mcpResolveScript());
        resolveInputs.put("filtered_tools", "${" + filterInlineRef + ".output.result.tools}");
        resolveInputs.put("prepared_tools", "${" + prepareRef + ".output.result.tools}");
        resolveInputs.put("mcpConfig", "${" + prepareRef + ".output.result.mcpConfig}");
        resolveInputs.put("apiConfig", "${" + prepareRef + ".output.result.apiConfig}");
        resolveTask.setInputParameters(resolveInputs);
        preTasks.add(resolveTask);

        String toolsRef = "${" + resolveRef + ".output.result.tools}";
        String apiConfigRef = "${" + resolveRef + ".output.result.apiConfig}";

        logger.debug(
                "Built API discovery tasks for agent '{}': {} spec URLs, threshold={}",
                agentName,
                apiServers.size(),
                maxTools);

        return new DiscoveryResult(preTasks, toolsRef, null, apiConfigRef);
    }

    /**
     * Build pre-loop workflow tasks for combined MCP + API tool discovery.
     *
     * <p>When an agent has both MCP and API tools, this method creates a unified discovery pipeline
     * that discovers tools from both MCP servers and API specs, merges them together with static
     * tools, and applies a single threshold filter.
     *
     * @param agentName agent name for task reference prefixes
     * @param mcpTools MCP tool configs (toolType="mcp")
     * @param apiTools API tool configs (toolType="api")
     * @param staticToolSpecs compiled specs for static tools (baked into prepare script)
     * @param model model string for the filter LLM
     * @return discovery result with pre-tasks, tools ref, mcpConfig ref, and apiConfig ref
     */
    public DiscoveryResult buildDiscoveryTasks(
            String agentName,
            List<ToolConfig> mcpTools,
            List<ToolConfig> apiTools,
            List<Map<String, Object>> staticToolSpecs,
            String model) {

        agentName = AgentCompiler.toRef(agentName);
        List<WorkflowTask> preTasks = new ArrayList<>();
        int maxTools = 32;

        // ── 1a. LIST_MCP_TOOLS tasks (one per unique MCP server) ─────
        Map<String, Map<String, Object>> mcpServerMap = new LinkedHashMap<>();
        for (ToolConfig tool : mcpTools) {
            Map<String, Object> cfg =
                    tool.getConfig() != null ? tool.getConfig() : Collections.emptyMap();
            String serverUrl = (String) cfg.getOrDefault("server_url", "");
            if (!serverUrl.isEmpty() && !mcpServerMap.containsKey(serverUrl)) {
                Map<String, Object> serverInfo = new LinkedHashMap<>();
                serverInfo.put("serverUrl", serverUrl);
                Object mcpH = cfg.getOrDefault("headers", Collections.emptyMap());
                serverInfo.put(
                        "headers",
                        mcpH instanceof Map<?, ?>
                                ? escapeCredentialPlaceholders((Map<?, ?>) mcpH)
                                : mcpH);
                mcpServerMap.put(serverUrl, serverInfo);
            }
            Object mt = cfg.get("max_tools");
            if (mt instanceof Number) maxTools = ((Number) mt).intValue();
        }

        List<Map<String, Object>> mcpServers = new ArrayList<>(mcpServerMap.values());
        List<String> mcpListRefs = new ArrayList<>();

        for (int i = 0; i < mcpServers.size(); i++) {
            Map<String, Object> server = mcpServers.get(i);
            String listRef = agentName + "_list_mcp_" + i;
            mcpListRefs.add(listRef);

            WorkflowTask listTask = new WorkflowTask();
            listTask.setName("LIST_MCP_TOOLS");
            listTask.setTaskReferenceName(listRef);
            listTask.setType("LIST_MCP_TOOLS");

            Map<String, Object> listInputs = new LinkedHashMap<>();
            listInputs.put("mcpServer", server.get("serverUrl"));
            // Direct task input — convert #{NAME} markers to wire-only-resolved secret refs.
            Object headers = secretRefHeaders(server.get("headers"));
            if (headers != null && !((Map<?, ?>) headers).isEmpty()) {
                listInputs.put("headers", headers);
            }
            listTask.setInputParameters(listInputs);
            preTasks.add(listTask);
        }

        // ── 1b. LIST_API_TOOLS tasks (one per unique spec URL) ───────
        Map<String, Map<String, Object>> apiSpecMap = new LinkedHashMap<>();
        for (ToolConfig tool : apiTools) {
            Map<String, Object> cfg =
                    tool.getConfig() != null ? tool.getConfig() : Collections.emptyMap();
            String specUrl = (String) cfg.getOrDefault("url", cfg.getOrDefault("spec_url", ""));
            if (!specUrl.isEmpty() && !apiSpecMap.containsKey(specUrl)) {
                Map<String, Object> specInfo = new LinkedHashMap<>();
                specInfo.put("specUrl", specUrl);
                Object apiH = cfg.getOrDefault("headers", Collections.emptyMap());
                specInfo.put(
                        "headers",
                        apiH instanceof Map<?, ?>
                                ? escapeCredentialPlaceholders((Map<?, ?>) apiH)
                                : apiH);
                apiSpecMap.put(specUrl, specInfo);
            }
            Object mt = cfg.get("max_tools");
            if (mt instanceof Number) maxTools = ((Number) mt).intValue();
        }

        List<Map<String, Object>> apiServers = new ArrayList<>(apiSpecMap.values());
        List<String> apiListRefs = new ArrayList<>();

        for (int i = 0; i < apiServers.size(); i++) {
            Map<String, Object> server = apiServers.get(i);
            String listRef = agentName + "_list_api_" + i;
            apiListRefs.add(listRef);

            WorkflowTask listTask = new WorkflowTask();
            listTask.setName("LIST_API_TOOLS");
            listTask.setTaskReferenceName(listRef);
            listTask.setType("LIST_API_TOOLS");

            Map<String, Object> listInputs = new LinkedHashMap<>();
            listInputs.put("specUrl", server.get("specUrl"));
            Object headers = secretRefHeaders(server.get("headers"));
            if (headers != null && !((Map<?, ?>) headers).isEmpty()) {
                listInputs.put("headers", headers);
            }
            listTask.setInputParameters(listInputs);
            preTasks.add(listTask);
        }

        // ── 2. INLINE prepare task (combined MCP + API) ─────────────
        String prepareRef = agentName + "_discovery_prepare";
        String staticSpecsJson = JavaScriptBuilder.toJson(staticToolSpecs);
        String mcpServersJson = JavaScriptBuilder.toJson(mcpServers);
        String apiServersJson = JavaScriptBuilder.toJson(apiServers);
        String prepareScript =
                JavaScriptBuilder.apiPrepareScript(
                        staticSpecsJson,
                        mcpServers.size(),
                        mcpServersJson,
                        apiServers.size(),
                        apiServersJson,
                        maxTools);

        WorkflowTask prepareTask = new WorkflowTask();
        prepareTask.setTaskReferenceName(prepareRef);
        prepareTask.setType("INLINE");

        Map<String, Object> prepareInputs = new LinkedHashMap<>();
        prepareInputs.put("evaluatorType", "graaljs");
        prepareInputs.put("expression", prepareScript);
        for (int i = 0; i < mcpListRefs.size(); i++) {
            prepareInputs.put("mcp_discovered_" + i, "${" + mcpListRefs.get(i) + ".output.tools}");
        }
        for (int i = 0; i < apiListRefs.size(); i++) {
            prepareInputs.put("api_discovered_" + i, "${" + apiListRefs.get(i) + ".output}");
        }
        prepareTask.setInputParameters(prepareInputs);
        preTasks.add(prepareTask);

        // ── 3. SWITCH task for threshold check ───────────────────────
        String switchRef = agentName + "_discovery_threshold";
        WorkflowTask thresholdSwitch = new WorkflowTask();
        thresholdSwitch.setType("SWITCH");
        thresholdSwitch.setTaskReferenceName(switchRef);
        thresholdSwitch.setEvaluatorType("graaljs");
        thresholdSwitch.setExpression("$.needsFilter == true ? 'filter' : 'direct'");

        Map<String, Object> switchInputs = new LinkedHashMap<>();
        switchInputs.put("needsFilter", "${" + prepareRef + ".output.result.needsFilter}");
        thresholdSwitch.setInputParameters(switchInputs);

        List<WorkflowTask> filterTasks =
                buildDynamicFilterChain(agentName, prepareRef, model, maxTools);

        Map<String, List<WorkflowTask>> switchCases = new LinkedHashMap<>();
        switchCases.put("filter", filterTasks);
        thresholdSwitch.setDecisionCases(switchCases);

        WorkflowTask noop = new WorkflowTask();
        noop.setType("SET_VARIABLE");
        noop.setTaskReferenceName(agentName + "_discovery_direct_noop");
        noop.setInputParameters(Map.of("_discovery_direct", true));
        thresholdSwitch.setDefaultCase(List.of(noop));

        preTasks.add(thresholdSwitch);

        // ── 4. INLINE resolve task ───────────────────────────────────
        String resolveRef = agentName + "_discovery_resolve";
        WorkflowTask resolveTask = new WorkflowTask();
        resolveTask.setTaskReferenceName(resolveRef);
        resolveTask.setType("INLINE");

        String filterInlineRef = agentName + "_mcp_filter_inline";
        Map<String, Object> resolveInputs = new LinkedHashMap<>();
        resolveInputs.put("evaluatorType", "graaljs");
        resolveInputs.put("expression", JavaScriptBuilder.mcpResolveScript());
        resolveInputs.put("filtered_tools", "${" + filterInlineRef + ".output.result.tools}");
        resolveInputs.put("prepared_tools", "${" + prepareRef + ".output.result.tools}");
        resolveInputs.put("mcpConfig", "${" + prepareRef + ".output.result.mcpConfig}");
        resolveInputs.put("apiConfig", "${" + prepareRef + ".output.result.apiConfig}");
        resolveTask.setInputParameters(resolveInputs);
        preTasks.add(resolveTask);

        String toolsRef = "${" + resolveRef + ".output.result.tools}";
        String mcpConfigRef = "${" + resolveRef + ".output.result.mcpConfig}";
        String apiConfigRef = "${" + resolveRef + ".output.result.apiConfig}";

        logger.debug(
                "Built combined discovery tasks for agent '{}': {} MCP servers, {} API specs, threshold={}",
                agentName,
                mcpServers.size(),
                apiServers.size(),
                maxTools);

        return new DiscoveryResult(preTasks, toolsRef, mcpConfigRef, apiConfigRef);
    }

    /** Build a dynamic filter chain for API discovery (uses _api_ prefixed task refs). */
    private List<WorkflowTask> buildApiDynamicFilterChain(
            String agentName, String prepareRef, String model, int maxTools) {

        List<WorkflowTask> tasks = new ArrayList<>();

        // 1. Catalog inline
        String catalogRef = agentName + "_api_filter_catalog";
        WorkflowTask catalogTask = new WorkflowTask();
        catalogTask.setTaskReferenceName(catalogRef);
        catalogTask.setType("INLINE");
        Map<String, Object> catalogInputs = new LinkedHashMap<>();
        catalogInputs.put("evaluatorType", "graaljs");
        catalogInputs.put("expression", JavaScriptBuilder.filterCatalogScript(maxTools));
        catalogInputs.put("tools", "${" + prepareRef + ".output.result.tools}");
        catalogTask.setInputParameters(catalogInputs);
        tasks.add(catalogTask);

        // 2. Filter LLM
        String filterLlmRef = agentName + "_api_filter_llm";
        WorkflowTask filterLlm = new WorkflowTask();
        filterLlm.setName("LLM_CHAT_COMPLETE");
        filterLlm.setTaskReferenceName(filterLlmRef);
        filterLlm.setType("LLM_CHAT_COMPLETE");

        Map<String, Object> filterLlmInputs = new LinkedHashMap<>();
        if (model != null && !model.isEmpty()) {
            ModelParser.ParsedModel parsed = ModelParser.parse(model);
            filterLlmInputs.put("llmProvider", parsed.getProvider());
            filterLlmInputs.put("model", parsed.getModel());
        }

        String systemPrompt =
                "You are a tool selection assistant. Given a user query and a catalog "
                        + "of available tools, select the most relevant tools the AI agent will "
                        + "need. Select at most "
                        + maxTools
                        + " tools.\n\n"
                        + "TOOL CATALOG:\n${"
                        + catalogRef
                        + ".output.result.catalog}\n\n"
                        + "Respond with ONLY a JSON object: {\"selected_tools\": [\"tool_name_1\", \"tool_name_2\", ...]}";

        filterLlmInputs.put("maxTokens", 4096);
        filterLlmInputs.put(
                "messages",
                List.of(
                        Map.of("role", "system", "message", systemPrompt),
                        Map.of(
                                "role",
                                "user",
                                "message",
                                "${workflow.input.prompt}\n\nRespond in json format.")));
        filterLlmInputs.put("temperature", 0);
        filterLlmInputs.put("jsonOutput", true);
        filterLlm.setInputParameters(filterLlmInputs);
        tasks.add(filterLlm);

        // 3. Filter inline
        String filterInlineRef = agentName + "_api_filter_inline";
        WorkflowTask filterInline = new WorkflowTask();
        filterInline.setTaskReferenceName(filterInlineRef);
        filterInline.setType("INLINE");
        Map<String, Object> filterInlineInputs = new LinkedHashMap<>();
        filterInlineInputs.put("evaluatorType", "graaljs");
        filterInlineInputs.put("expression", JavaScriptBuilder.filterToolsScriptDynamic());
        filterInlineInputs.put("selectedNames", "${" + filterLlmRef + ".output.result}");
        filterInlineInputs.put("allTools", "${" + prepareRef + ".output.result.tools}");
        filterInline.setInputParameters(filterInlineInputs);
        tasks.add(filterInline);

        return tasks;
    }

    /** Build a dynamic filter chain that reads tools from a runtime reference. */
    private List<WorkflowTask> buildDynamicFilterChain(
            String agentName, String prepareRef, String model, int maxTools) {

        List<WorkflowTask> tasks = new ArrayList<>();

        // 1. Catalog inline: build catalog text from runtime tools
        String catalogRef = agentName + "_mcp_filter_catalog";
        WorkflowTask catalogTask = new WorkflowTask();
        catalogTask.setTaskReferenceName(catalogRef);
        catalogTask.setType("INLINE");
        Map<String, Object> catalogInputs = new LinkedHashMap<>();
        catalogInputs.put("evaluatorType", "graaljs");
        catalogInputs.put("expression", JavaScriptBuilder.filterCatalogScript(maxTools));
        catalogInputs.put("tools", "${" + prepareRef + ".output.result.tools}");
        catalogTask.setInputParameters(catalogInputs);
        tasks.add(catalogTask);

        // 2. Filter LLM
        String filterLlmRef = agentName + "_mcp_filter_llm";
        WorkflowTask filterLlm = new WorkflowTask();
        filterLlm.setName("LLM_CHAT_COMPLETE");
        filterLlm.setTaskReferenceName(filterLlmRef);
        filterLlm.setType("LLM_CHAT_COMPLETE");

        Map<String, Object> filterLlmInputs = new LinkedHashMap<>();
        if (model != null && !model.isEmpty()) {
            ModelParser.ParsedModel parsed = ModelParser.parse(model);
            filterLlmInputs.put("llmProvider", parsed.getProvider());
            filterLlmInputs.put("model", parsed.getModel());
        }

        String systemPrompt =
                "You are a tool selection assistant. Given a user query and a catalog "
                        + "of available tools, select the most relevant tools the AI agent will "
                        + "need. Select at most "
                        + maxTools
                        + " tools.\n\n"
                        + "TOOL CATALOG:\n${"
                        + catalogRef
                        + ".output.result.catalog}\n\n"
                        + "Respond with ONLY a JSON object: {\"selected_tools\": [\"tool_name_1\", \"tool_name_2\", ...]}";

        filterLlmInputs.put("maxTokens", 4096);
        filterLlmInputs.put(
                "messages",
                List.of(
                        Map.of("role", "system", "message", systemPrompt),
                        Map.of(
                                "role",
                                "user",
                                "message",
                                "${workflow.input.prompt}\n\nRespond in json format.")));
        filterLlmInputs.put("temperature", 0);
        filterLlmInputs.put("jsonOutput", true);
        filterLlm.setInputParameters(filterLlmInputs);
        tasks.add(filterLlm);

        // 3. Filter inline: filter tools by selected names
        String filterInlineRef = agentName + "_mcp_filter_inline";
        WorkflowTask filterInline = new WorkflowTask();
        filterInline.setTaskReferenceName(filterInlineRef);
        filterInline.setType("INLINE");
        Map<String, Object> filterInlineInputs = new LinkedHashMap<>();
        filterInlineInputs.put("evaluatorType", "graaljs");
        filterInlineInputs.put("expression", JavaScriptBuilder.filterToolsScriptDynamic());
        filterInlineInputs.put("selectedNames", "${" + filterLlmRef + ".output.result}");
        filterInlineInputs.put("allTools", "${" + prepareRef + ".output.result.tools}");
        filterInline.setInputParameters(filterInlineInputs);
        tasks.add(filterInline);

        return tasks;
    }

    /**
     * Build tool call routing with dynamic MCP config from a runtime reference.
     *
     * <p>Like {@link #buildToolCallRouting} but the enrichment task reads {@code mcpConfig} from a
     * runtime reference instead of baking it in.
     */
    public WorkflowTask buildToolCallRoutingDynamic(
            String agentName,
            String llmRef,
            List<ToolConfig> tools,
            boolean hasApproval,
            String model,
            String mcpConfigRef) {
        return buildToolCallRoutingDynamicWithResult(
                        agentName, llmRef, tools, hasApproval, model, mcpConfigRef, null)
                .getRouterTask();
    }

    /** Build tool call routing with dynamic MCP and API config. */
    public WorkflowTask buildToolCallRoutingDynamic(
            String agentName,
            String llmRef,
            List<ToolConfig> tools,
            boolean hasApproval,
            String model,
            String mcpConfigRef,
            String apiConfigRef) {
        return buildToolCallRoutingDynamicWithResult(
                        agentName, llmRef, tools, hasApproval, model, mcpConfigRef, apiConfigRef)
                .getRouterTask();
    }

    /**
     * Build tool call routing with dynamic MCP config, returning guardrail metadata.
     *
     * @deprecated Use {@link #buildToolCallRoutingDynamicWithResult(String, String, List, boolean,
     *     String, String, String)} instead.
     */
    @Deprecated
    public ToolCallRoutingResult buildToolCallRoutingDynamicWithResult(
            String agentName,
            String llmRef,
            List<ToolConfig> tools,
            boolean hasApproval,
            String model,
            String mcpConfigRef) {
        return buildToolCallRoutingDynamicWithResult(
                agentName, llmRef, tools, hasApproval, model, mcpConfigRef, null);
    }

    /** Build tool call routing with dynamic MCP and API config, returning guardrail metadata. */
    public ToolCallRoutingResult buildToolCallRoutingDynamicWithResult(
            String agentName,
            String llmRef,
            List<ToolConfig> tools,
            boolean hasApproval,
            String model,
            String mcpConfigRef,
            String apiConfigRef) {
        agentName = AgentCompiler.toRef(agentName);
        List<String[]> guardrailRefs = new ArrayList<>();

        String switchExpr =
                "$.toolCalls != null && $.toolCalls.length > 0 " + "? 'tool_call' : 'none'";

        WorkflowTask switchTask = new WorkflowTask();
        switchTask.setName("SWITCH");
        switchTask.setTaskReferenceName(agentName + "_tool_router");
        switchTask.setType("SWITCH");
        switchTask.setExpression(switchExpr);
        switchTask.setEvaluatorType("graaljs");

        Map<String, Object> switchInput = new LinkedHashMap<>();
        switchInput.put("toolCalls", "${" + llmRef + ".output.toolCalls}");
        switchTask.setInputParameters(switchInput);

        // Tool guardrails (if any), then the approval gate (if any) and the fork chain, on the
        // calls the guardrails let through.
        String agentRef = agentName;
        GuardedToolCalls toolCallCase =
                guardToolCalls(
                        agentRef,
                        llmRef,
                        tools,
                        guardrailRefs,
                        hasApproval,
                        calls ->
                                hasApproval
                                        ? buildToolCallWithApprovalDynamic(
                                                agentRef,
                                                calls.expression(),
                                                model,
                                                tools,
                                                mcpConfigRef,
                                                apiConfigRef)
                                        : buildForkChainDynamicForCalls(
                                                agentRef,
                                                calls,
                                                tools,
                                                "",
                                                mcpConfigRef,
                                                apiConfigRef));

        Map<String, List<WorkflowTask>> decisionCases = new LinkedHashMap<>();
        decisionCases.put("tool_call", toolCallCase.caseTasks());
        switchTask.setDecisionCases(decisionCases);
        switchTask.setDefaultCase(Collections.emptyList());

        return new ToolCallRoutingResult(switchTask, guardrailRefs, toolCallCase.executionTasks());
    }

    /** Build fork chain with dynamic MCP config. */
    public List<WorkflowTask> buildForkChainDynamic(
            String agentName,
            String llmRef,
            List<ToolConfig> tools,
            String prefix,
            String mcpConfigRef) {
        return buildForkChainDynamic(agentName, llmRef, tools, prefix, mcpConfigRef, null);
    }

    /** Build fork chain with dynamic MCP and API config. */
    public List<WorkflowTask> buildForkChainDynamic(
            String agentName,
            String llmRef,
            List<ToolConfig> tools,
            String prefix,
            String mcpConfigRef,
            String apiConfigRef) {
        return buildForkChainDynamicForCalls(
                agentName, toolCallsOf(llmRef), tools, prefix, mcpConfigRef, apiConfigRef);
    }

    /**
     * Same as {@link #buildForkChainDynamic(String, String, List, String, String, String)}, for the
     * tool calls at {@code toolCallsRef} (a {@code ${...}} expression).
     */
    private List<WorkflowTask> buildForkChainDynamicForCalls(
            String agentName,
            String toolCallsRef,
            List<ToolConfig> tools,
            String prefix,
            String mcpConfigRef,
            String apiConfigRef) {
        return buildForkChainDynamicForCalls(
                agentName,
                new ForkCalls(toolCallsRef, null),
                tools,
                prefix,
                mcpConfigRef,
                apiConfigRef);
    }

    /**
     * Same as {@link #buildForkChainDynamic(String, String, List, String, String, String)}, for the
     * tool calls of {@code calls}.
     */
    private List<WorkflowTask> buildForkChainDynamicForCalls(
            String agentName,
            ForkCalls calls,
            List<ToolConfig> tools,
            String prefix,
            String mcpConfigRef,
            String apiConfigRef) {
        String p = (prefix != null && !prefix.isEmpty()) ? prefix + "_" : "";
        String toolCallsRef = calls.expression();

        Object[] enrichResult =
                buildEnrichTaskDynamicForCalls(
                        agentName, toolCallsRef, tools, p, mcpConfigRef, apiConfigRef);
        WorkflowTask enrichTask = readDecidedCalls((WorkflowTask) enrichResult[0], calls);
        String dynamicTasksRef = (String) enrichResult[1];

        WorkflowTask forkTask = buildDynamicFork(agentName, dynamicTasksRef, p);

        List<WorkflowTask> joinList = forkTask.getDefaultCase();
        WorkflowTask joinTask = (joinList != null && !joinList.isEmpty()) ? joinList.get(0) : null;
        forkTask.setDefaultCase(Collections.emptyList());

        List<WorkflowTask> chain = new ArrayList<>();
        chain.add(enrichTask);
        chain.add(forkTask);
        if (joinTask != null) {
            chain.add(joinTask);
            chain.addAll(
                    buildToolResultTasks(
                            agentName, joinTask.getTaskReferenceName(), p, tools, toolCallsRef));
        }
        return chain;
    }

    /** Build enrich task with dynamic MCP config from a runtime reference. */
    public Object[] buildEnrichTaskDynamic(
            String agentName,
            String llmRef,
            List<ToolConfig> tools,
            String p,
            String mcpConfigRef) {
        return buildEnrichTaskDynamic(agentName, llmRef, tools, p, mcpConfigRef, null);
    }

    /** Build enrich task with dynamic MCP and API config from runtime references. */
    public Object[] buildEnrichTaskDynamic(
            String agentName,
            String llmRef,
            List<ToolConfig> tools,
            String p,
            String mcpConfigRef,
            String apiConfigRef) {
        return buildEnrichTaskDynamicForCalls(
                agentName, toolCallsOf(llmRef), tools, p, mcpConfigRef, apiConfigRef);
    }

    /**
     * Same as {@link #buildEnrichTaskDynamic(String, String, List, String, String, String)}, for
     * the tool calls at {@code toolCallsRef} (a {@code ${...}} expression).
     */
    private Object[] buildEnrichTaskDynamicForCalls(
            String agentName,
            String toolCallsRef,
            List<ToolConfig> tools,
            String p,
            String mcpConfigRef,
            String apiConfigRef) {
        agentName = AgentCompiler.toRef(agentName);
        // Build static configs (HTTP, media, agent_tool, RAG) at compile time — same as
        // buildEnrichTask
        Map<String, Object> httpConfig = new LinkedHashMap<>();
        Map<String, Object> mediaConfig = new LinkedHashMap<>();
        Map<String, Object> agentToolConfig = new LinkedHashMap<>();
        Map<String, Object> ragConfig = new LinkedHashMap<>();
        Map<String, Object> humanConfig = new LinkedHashMap<>();
        Map<String, Object> wmqConfig = new LinkedHashMap<>();
        Map<String, Object> decisionConfig = new LinkedHashMap<>();

        if (tools != null) {
            for (ToolConfig tool : tools) {
                String toolType = tool.getToolType() != null ? tool.getToolType() : "worker";
                Map<String, Object> cfg =
                        tool.getConfig() != null ? tool.getConfig() : Collections.emptyMap();

                if ("http".equals(toolType)) {
                    httpConfig.put(tool.getName(), escapeHeadersInConfig(cfg));
                } else if (WORKFLOW_TOOL_TYPES.contains(toolType)) {
                    agentToolConfig.put(tool.getName(), workflowToolEntry(toolType, cfg));
                } else if ("agent_tool".equals(toolType)) {
                    String workflowName =
                            (String) cfg.getOrDefault("workflowName", tool.getName() + "_agent_wf");
                    Map<String, Object> atEntry = new LinkedHashMap<>();
                    atEntry.put("workflowName", workflowName);
                    // Pass through retry/resilience overrides from SDK config
                    if (cfg.containsKey("retryCount"))
                        atEntry.put("retryCount", cfg.get("retryCount"));
                    if (cfg.containsKey("retryDelaySeconds"))
                        atEntry.put("retryDelaySeconds", cfg.get("retryDelaySeconds"));
                    if (cfg.containsKey("optional")) atEntry.put("optional", cfg.get("optional"));
                    agentToolConfig.put(tool.getName(), atEntry);
                } else if (MEDIA_TOOL_TYPES.contains(toolType)) {
                    Map<String, Object> cfgCopy = new LinkedHashMap<>(cfg);
                    String taskType =
                            cfgCopy.containsKey("taskType")
                                    ? (String) cfgCopy.remove("taskType")
                                    : toolType.toUpperCase();
                    Map<String, Object> mediaEntry = new LinkedHashMap<>();
                    mediaEntry.put("taskType", taskType);
                    mediaEntry.put("defaults", cfgCopy);
                    mediaConfig.put(tool.getName(), mediaEntry);
                } else if (RAG_TOOL_TYPES.contains(toolType)
                        || "web_search".equals(toolType)
                        || "web_fetch".equals(toolType)) {
                    Map<String, Object> cfgCopy = new LinkedHashMap<>(cfg);
                    String taskType =
                            cfgCopy.containsKey("taskType")
                                    ? (String) cfgCopy.remove("taskType")
                                    : TYPE_MAP.getOrDefault(toolType, toolType.toUpperCase());
                    Map<String, Object> ragEntry = new LinkedHashMap<>();
                    ragEntry.put("taskType", taskType);
                    ragEntry.put("defaults", cfgCopy);
                    ragConfig.put(tool.getName(), ragEntry);
                } else if ("human".equals(toolType)) {
                    Map<String, Object> humanEntry = new LinkedHashMap<>();
                    humanEntry.put("displayName", agentName + " — " + tool.getName());
                    humanEntry.put("description", tool.getDescription());
                    humanConfig.put(tool.getName(), humanEntry);
                } else if ("pull_workflow_messages".equals(toolType)) {
                    Map<String, Object> wmqEntry = new LinkedHashMap<>();
                    wmqEntry.put("batchSize", cfg.getOrDefault("batchSize", 1));
                    wmqConfig.put(tool.getName(), wmqEntry);
                } else if ("decision".equals(toolType)) {
                    decisionConfig.put(tool.getName(), cfg);
                }
                // MCP config comes from runtime — skip here
            }
        }

        String httpJson = JavaScriptBuilder.toJson(httpConfig);
        String mediaJson = JavaScriptBuilder.toJson(mediaConfig);
        String agentToolJson = JavaScriptBuilder.toJson(agentToolConfig);
        String ragJson = JavaScriptBuilder.toJson(ragConfig);
        String humanJson = JavaScriptBuilder.toJson(humanConfig);
        String wmqJson = JavaScriptBuilder.toJson(wmqConfig);
        String decisionJson = JavaScriptBuilder.toJson(decisionConfig);
        Map<String, Object> knownToolNames = new LinkedHashMap<>();
        if (tools != null) {
            for (ToolConfig t : tools) {
                if (t.getName() != null) knownToolNames.put(t.getName(), Boolean.TRUE);
            }
        }
        String knownToolNamesJson = JavaScriptBuilder.toJson(knownToolNames);
        String script =
                JavaScriptBuilder.enrichToolsScriptDynamic(
                        httpJson,
                        mediaJson,
                        agentToolJson,
                        ragJson,
                        humanJson,
                        wmqJson,
                        decisionJson,
                        knownToolNamesJson);

        String enrichRef = agentName + "_" + p + "enrich_tools";

        WorkflowTask enrichTask = new WorkflowTask();
        enrichTask.setTaskReferenceName(enrichRef);
        enrichTask.setType("INLINE");

        Map<String, Object> enrichInput = new LinkedHashMap<>();
        enrichInput.put("evaluatorType", "graaljs");
        enrichInput.put("expression", script);
        enrichInput.put("toolCalls", toolCallsRef);
        enrichInput.put("mcpConfig", mcpConfigRef);
        if (apiConfigRef != null) {
            enrichInput.put("apiConfig", apiConfigRef);
        }
        enrichInput.put("agentState", "${workflow.variables._agent_state}");
        enrichInput.put("userPrompt", "${workflow.input.prompt}");
        enrichTask.setInputParameters(enrichInput);

        String outputRef = "${" + enrichRef + ".output.result.dynamicTasks}";
        return new Object[] {enrichTask, outputRef};
    }

    /** Build tool-call case with approval gate using dynamic MCP and API config. */
    private List<WorkflowTask> buildToolCallWithApprovalDynamic(
            String agentName,
            String toolCallsRef,
            String model,
            List<ToolConfig> tools,
            String mcpConfigRef,
            String apiConfigRef) {
        // Reuse the same approval logic but with dynamic fork chains
        // (simplified: delegate to existing approval logic, replacing fork chain builders)

        StringBuilder approvalJson = new StringBuilder("{");
        boolean first = true;
        for (ToolConfig tool : tools) {
            if (tool.isApprovalRequired()) {
                if (!first) approvalJson.append(",");
                approvalJson.append("\"").append(tool.getName()).append("\":true");
                first = false;
            }
        }
        approvalJson.append("}");

        String checkRef = agentName + "_check_approval";
        WorkflowTask checkTask = new WorkflowTask();
        checkTask.setTaskReferenceName(checkRef);
        checkTask.setType("INLINE");
        Map<String, Object> checkInputs = new LinkedHashMap<>();
        checkInputs.put("evaluatorType", "graaljs");
        checkInputs.put(
                "expression",
                "(function() {"
                        + "var approvalTools = "
                        + approvalJson
                        + ";"
                        + "var tcs = $.tool_calls || [];"
                        + "for (var i = 0; i < tcs.length; i++) {"
                        + "  if (approvalTools[tcs[i].name]) return {needs_approval: true};"
                        + "}"
                        + "return {needs_approval: false};"
                        + "})()");
        checkInputs.put("tool_calls", toolCallsRef);
        checkTask.setInputParameters(checkInputs);

        WorkflowTask approvalSwitch = new WorkflowTask();
        approvalSwitch.setType("SWITCH");
        approvalSwitch.setTaskReferenceName(agentName + "_approval_gate");
        approvalSwitch.setEvaluatorType("graaljs");
        approvalSwitch.setExpression("$.needs_approval == true ? 'needs_approval' : 'direct'");
        Map<String, Object> gateInputs = new LinkedHashMap<>();
        gateInputs.put("needs_approval", "${" + checkRef + ".output.result.needs_approval}");
        approvalSwitch.setInputParameters(gateInputs);

        Map<String, List<WorkflowTask>> gateCases = new LinkedHashMap<>();

        // needs_approval case: same as buildToolCallWithApproval but with dynamic fork chains
        List<WorkflowTask> approvalCaseTasks =
                buildApprovalCaseTasksDynamic(
                        agentName, toolCallsRef, model, tools, mcpConfigRef, apiConfigRef);
        gateCases.put("needs_approval", approvalCaseTasks);
        approvalSwitch.setDecisionCases(gateCases);

        List<WorkflowTask> directChain =
                buildForkChainDynamicForCalls(
                        agentName, toolCallsRef, tools, "direct", mcpConfigRef, apiConfigRef);
        approvalSwitch.setDefaultCase(directChain);

        return List.of(checkTask, approvalSwitch);
    }

    /**
     * Build the approval case tasks with dynamic MCP and API config (human task -> validate ->
     * normalize -> check -> route).
     */
    private List<WorkflowTask> buildApprovalCaseTasksDynamic(
            String agentName,
            String toolCallsRef,
            String model,
            List<ToolConfig> tools,
            String mcpConfigRef,
            String apiConfigRef) {
        String humanRef = agentName + "_approval_human";
        HumanTaskBuilder.Pipeline pipeline =
                HumanTaskBuilder.create(humanRef, agentName + " Tool Approval")
                        .contextInput("tool_calls", toolCallsRef)
                        .approvalValidation(model)
                        .build();

        List<WorkflowTask> tasks = new ArrayList<>(pipeline.getTasks());

        // Approval routing SWITCH (approve → execute tools, reject → terminate)
        String outputRef = pipeline.getOutputRef();
        WorkflowTask approvalRoute = new WorkflowTask();
        approvalRoute.setType("SWITCH");
        approvalRoute.setTaskReferenceName(agentName + "_approval_route");
        approvalRoute.setEvaluatorType("graaljs");
        approvalRoute.setExpression("$.approved == true ? 'approved' : 'rejected'");
        approvalRoute.setInputParameters(Map.of("approved", "${" + outputRef + ".approved}"));

        List<WorkflowTask> approvedChain =
                buildForkChainDynamicForCalls(
                        agentName, toolCallsRef, tools, "approved", mcpConfigRef, apiConfigRef);
        approvalRoute.setDecisionCases(Map.of("approved", approvedChain));

        WorkflowTask setRejectionOutput = new WorkflowTask();
        setRejectionOutput.setType("SET_VARIABLE");
        setRejectionOutput.setTaskReferenceName(agentName + "_approval_reject_output");
        setRejectionOutput.setInputParameters(
                Map.of(
                        "rejectedToolCall", "${" + outputRef + ".rejected_tool}",
                        "rejectionReason", "${" + outputRef + ".reason}",
                        "finishReason", "rejected"));

        WorkflowTask rejectTerminate = new WorkflowTask();
        rejectTerminate.setType("TERMINATE");
        rejectTerminate.setTaskReferenceName(agentName + "_approval_reject");
        rejectTerminate.setInputParameters(
                Map.of(
                        "terminationReason",
                        "${" + outputRef + ".reason}",
                        "terminationStatus",
                        "COMPLETED"));
        approvalRoute.setDefaultCase(List.of(setRejectionOutput, rejectTerminate));
        tasks.add(approvalRoute);

        return tasks;
    }

    // ── State merge helpers ─────────────────────────────────────────────

    /**
     * Build merge + persist tasks for ToolContext.state.
     *
     * <p>After a FORK_JOIN_DYNAMIC + JOIN, this creates:
     *
     * <ol>
     *   <li>An INLINE task that merges {@code _state_updates} from all forked tool outputs and
     *       describes each tool result ({@code name}, {@code taskReferenceName}, {@code size}),
     *       copying the result itself when it fits {@link
     *       JavaScriptBuilder#TOOL_RESULT_INLINE_LIMIT}, and listing which of the {@code
     *       _tool_result_rules} (a swarm parent's {@code on_tool_result} rules for this agent's
     *       tools; empty outside a swarm) each full result matches
     *   <li>A SET_VARIABLE task that persists the merged state to {@code
     *       workflow.variables._agent_state} and the descriptions to {@code
     *       workflow.variables._last_tool_results}
     * </ol>
     *
     * @param agentName name of the owning agent
     * @param joinRef task reference name of the JOIN task
     * @param prefix optional prefix for task reference names
     * @return list of two tasks: [mergeInline, setVariable]
     */
    public List<WorkflowTask> buildStateMergeTasks(
            String agentName, String joinRef, String prefix) {
        return buildStateMergeTasksFor(agentName, "${" + joinRef + ".output}", null, prefix);
    }

    /**
     * Same as {@link #buildStateMergeTasks}, for the tool results at {@code joinOutputRef} (a
     * {@code ${...}} expression for a JOIN output), or, with {@code decision}, for the results
     * after the result guardrails, which the merge task works out by reference (see {@link
     * ToolStateMergeTask}; CCOR-13900).
     */
    private List<WorkflowTask> buildStateMergeTasksFor(
            String agentName,
            String joinOutputRef,
            ToolResultDecision.Input decision,
            String prefix) {
        agentName = AgentCompiler.toRef(agentName);
        String p = (prefix != null && !prefix.isEmpty()) ? prefix : "";

        // 1. INLINE merge task
        String mergeRef = agentName + "_" + p + "merge_state";
        WorkflowTask mergeTask = new WorkflowTask();
        mergeTask.setTaskReferenceName(mergeRef);
        mergeTask.setType("INLINE");

        Map<String, Object> mergeInput = new LinkedHashMap<>();
        mergeInput.put("evaluatorType", "graaljs");
        mergeInput.put("expression", JavaScriptBuilder.stateMergeScript());
        mergeInput.put("currentState", "${workflow.variables._agent_state}");
        // The results after the result guardrails: state, swarm handoff rules and
        // _last_tool_results never see a result that a guardrail rejected or replaced.
        mergeInput.put("joinOutput", joinOutputRef);
        mergeInput.put("toolResultRules", "${workflow.variables._tool_result_rules}");
        if (decision != null) {
            mergeTask.setName(ToolStateMergeTask.TASK_TYPE);
            mergeTask.setType(ToolStateMergeTask.TASK_TYPE);
            mergeInput.remove("evaluatorType");
            mergeInput.remove("joinOutput");
            mergeInput.put(ToolStateMergeTask.DECISION, decision.toInput());
        }
        mergeTask.setInputParameters(mergeInput);

        // 2. SET_VARIABLE to persist merged state
        String setRef = agentName + "_" + p + "set_state";
        WorkflowTask setTask = new WorkflowTask();
        setTask.setType("SET_VARIABLE");
        setTask.setTaskReferenceName(setRef);
        setTask.setInputParameters(
                Map.of(
                        "_agent_state", "${" + mergeRef + ".output.result.mergedState}",
                        "_last_tool_results", "${" + mergeRef + ".output.result.toolResults}"));

        return List.of(mergeTask, setTask);
    }

    // ── Private helpers ──────────────────────────────────────────────────

    /**
     * Add the guardrails of one tool to {@code block} as a pipeline: each guardrail checks the
     * content as the guardrails before it left it (rule T3 of
     * specs/agent-guardrails/tool-guardrails.md). After each guardrail and its routing, a carry
     * task passes on the fixed or edited content, or the content unchanged (see {@link
     * JavaScriptBuilder#carryGuardrailContentScript()}).
     *
     * <p>A carry task is there only for a later guardrail that gets the content as input (see
     * {@link #getsContentAsInput}). The other guardrails, and the decision tasks, read the content
     * by reference (CCOR-13900).
     *
     * @param firstContentRef {@code ${...}} expression for the content that the first guardrail
     *     checks, or null when no guardrail of the tool gets the content as input
     * @param source where the calls or the results of the tool are, for the guardrails that read
     *     their content from the data of the turn instead of getting a copy
     * @param outGuardrailRefs mutable: {@code [refName, isInline]} of each guardrail is added; may
     *     be null
     * @return {@code source} with the verdict and the human review of each guardrail
     */
    private Pipeline addGuardrailPipeline(
            String agentRef,
            List<GuardrailConfig> guardrails,
            String firstContentRef,
            Pipeline source,
            String refPrefix,
            String suffixBase,
            GuardrailCompiler gc,
            List<WorkflowTask> block,
            List<String[]> outGuardrailRefs) {
        String contentRef = firstContentRef;
        Object changed = Boolean.FALSE;
        Pipeline pipeline = source;
        int lastContentReader = -1;
        for (int idx = 0; idx < guardrails.size(); idx++) {
            if (getsContentAsInput(guardrails.get(idx))) {
                lastContentReader = idx;
            }
        }
        for (int idx = 0; idx < guardrails.size(); idx++) {
            GuardrailConfig guardrail = guardrails.get(idx);
            // Compile one guardrail at a time: each one checks its own content. A guardrail with
            // no known type compiles to no task, so it does not run. A regex, custom or external
            // guardrail reads its content from the data of the turn; an LLM guardrail still gets
            // it as input.
            List<GuardrailCompiler.GuardrailTaskResult> compiled =
                    switch (String.valueOf(guardrail.getGuardrailType())) {
                        case "regex" ->
                                List.of(
                                        gc.compileToolRegexGuardrail(
                                                guardrail, refPrefix, pipeline));
                        case "custom" ->
                                List.of(
                                        gc.compileToolCustomGuardrail(
                                                guardrail, refPrefix, pipeline));
                        case "external" ->
                                List.of(
                                        gc.compileToolExternalGuardrail(
                                                guardrail, refPrefix, pipeline));
                        default ->
                                gc.compileToolGuardrailTasks(
                                        List.of(guardrail), agentRef, contentRef, refPrefix);
                    };
            if (compiled.isEmpty()) {
                logger.warn(
                        "Tool guardrail '{}' has no known type ({}); it does not run",
                        guardrail.getName(),
                        guardrail.getGuardrailType());
                continue;
            }
            GuardrailCompiler.GuardrailTaskResult gr = compiled.get(0);
            String suffix = suffixBase + (guardrails.size() > 1 ? "_" + idx : "");
            GuardrailCompiler.GuardrailRoutingResult routing =
                    gc.compileToolGuardrailRouting(
                            guardrail,
                            gr.getRefName(),
                            contentRef,
                            agentRef,
                            suffix,
                            gr.isInline());
            block.addAll(gr.getTasks());
            block.add(routing.getSwitchTask());
            if (outGuardrailRefs != null) {
                outGuardrailRefs.add(new String[] {gr.getRefName(), String.valueOf(gr.isInline())});
            }
            String verdict =
                    "${" + gr.getRefName() + (gr.isInline() ? ".output.result}" : ".output}");
            // The decision and carry scripts read a human review only when this turn's verdict is
            // "human", that is, when the review ran in this turn.
            String human =
                    routing.getHumanOutputRef() != null
                            ? "${" + routing.getHumanOutputRef() + "}"
                            : "";
            pipeline =
                    pipeline.withCheck(
                            new Check(
                                    Location.parseOutputExpression(verdict),
                                    human.isEmpty() ? null : Location.parseOutputExpression(human),
                                    gr.getFixedOutputRef() == null
                                            ? null
                                            : new Location(gr.getFixedOutputRef(), "")));

            if (contentRef == null || idx >= lastContentReader) {
                // No guardrail after this one gets the content as input.
                continue;
            }
            String carryRef = refPrefix + "_carry_" + idx;
            WorkflowTask carry = new WorkflowTask();
            carry.setTaskReferenceName(carryRef);
            carry.setType("INLINE");
            Map<String, Object> carryInputs = new LinkedHashMap<>();
            carryInputs.put("evaluatorType", "graaljs");
            carryInputs.put("expression", JavaScriptBuilder.carryGuardrailContentScript());
            carryInputs.put("content", contentRef);
            carryInputs.put("changed", changed);
            carryInputs.put("verdict", verdict);
            carryInputs.put("human", human);
            carry.setInputParameters(carryInputs);
            block.add(carry);
            contentRef = "${" + carryRef + ".output.result.content}";
            changed = "${" + carryRef + ".output.result.changed}";
        }
        return pipeline;
    }

    /**
     * Whether a tool guardrail gets the content it checks as input: an LLM guardrail does, and so
     * does a guardrail with a human review, which shows the content to the reviewer. A regex,
     * custom or external guardrail reads it by reference (CCOR-13900).
     */
    private static boolean getsContentAsInput(GuardrailConfig guardrail) {
        String type = guardrail.getGuardrailType();
        if ("llm".equals(type)) {
            return true;
        }
        boolean known = "regex".equals(type) || "custom".equals(type) || "external".equals(type);
        return known && "human".equals(guardrail.getOnFail());
    }

    /** Whether a guardrail of {@code guardrails} gets the content it checks as input. */
    private static boolean needsContentTasks(List<GuardrailConfig> guardrails) {
        return guardrails.stream().anyMatch(ToolCompiler::getsContentAsInput);
    }

    /** A tool guardrail with position {@code output} checks the result of its tool. */
    private static boolean isResultCheck(GuardrailConfig guardrail) {
        return "output".equals(guardrail.getPosition());
    }

    /**
     * The guardrails of a tool that check its calls before it runs: position {@code input} or no
     * position (decision D1 of specs/agent-guardrails/tool-guardrails.md).
     */
    private static List<GuardrailConfig> callChecksOf(ToolConfig tool) {
        if (tool.getGuardrails() == null) return List.of();
        return tool.getGuardrails().stream().filter(g -> !isResultCheck(g)).toList();
    }

    /** The guardrails of a tool with position {@code output}. */
    private static List<GuardrailConfig> resultChecksOf(ToolConfig tool) {
        if (tool.getGuardrails() == null) return List.of();
        return tool.getGuardrails().stream().filter(ToolCompiler::isResultCheck).toList();
    }

    /** The names of the tools that have a result guardrail. */
    static List<String> toolsWithResultChecks(List<ToolConfig> tools) {
        if (tools == null) return List.of();
        return tools.stream()
                .filter(t -> t.getName() != null && !resultChecksOf(t).isEmpty())
                .map(ToolConfig::getName)
                .toList();
    }

    /**
     * Build the tasks after a tool JOIN: the result guardrails, if the tools have any, then the
     * state merge.
     *
     * <p>Each tool with result guardrails gets a block that runs only in a turn whose calls ran the
     * tool, with its result guardrails. A decision task then applies their verdicts to the results
     * of those tools only (see {@link ToolResultDecisionTask}), before the state merge and the next
     * LLM call read them (rule T2 of specs/agent-guardrails/tool-guardrails.md). The decision task
     * and the state merge read the results by reference; neither stores a copy of them
     * (CCOR-13900).
     *
     * @param joinRef reference name of the JOIN task
     * @param prefix reference name prefix of the fork chain ({@code ""} or ending in {@code _})
     * @param toolCallsRef {@code ${...}} expression for the calls that the fork ran
     */
    private List<WorkflowTask> buildToolResultTasks(
            String agentName,
            String joinRef,
            String prefix,
            List<ToolConfig> tools,
            String toolCallsRef) {
        List<ToolConfig> checkedTools =
                tools == null
                        ? List.of()
                        : tools.stream().filter(t -> !resultChecksOf(t).isEmpty()).toList();
        if (checkedTools.isEmpty()) {
            return buildStateMergeTasks(agentName, joinRef, prefix);
        }
        String agentRef = AgentCompiler.toRef(agentName);
        String p = prefix != null ? prefix : "";
        String joinOutput = "${" + joinRef + ".output}";

        List<WorkflowTask> tasks = new ArrayList<>();
        List<Pipeline> pipelines = new ArrayList<>();
        GuardrailCompiler gc = new GuardrailCompiler(retriesKeyWithoutPath(agentRef, p));
        for (ToolConfig tool : checkedTools) {
            tasks.add(
                    checkOneToolResult(agentRef, p, joinOutput, toolCallsRef, tool, gc, pipelines));
        }

        ToolResultDecision.Input decision =
                new ToolResultDecision.Input(
                        Location.parseOutputExpression(toolCallsRef),
                        Location.parseOutputExpression(joinOutput),
                        pipelines);
        WorkflowTask decisionTask = new WorkflowTask();
        decisionTask.setName(ToolResultDecisionTask.TASK_TYPE);
        decisionTask.setType(ToolResultDecisionTask.TASK_TYPE);
        decisionTask.setTaskReferenceName(agentRef + "_" + p + "apply_tool_results");
        decisionTask.setInputParameters(
                new LinkedHashMap<>(Map.of(ToolResultDecisionTask.DECISION, decision.toInput())));
        tasks.add(decisionTask);

        // The state merge (and so _last_tool_results) reads the results after the guardrails.
        tasks.addAll(buildStateMergeTasksFor(agentName, joinOutput, decision, prefix));
        return tasks;
    }

    /**
     * The key of the retry count of a result guardrail, without the prefix of the path ({@code
     * direct_} or {@code approved_}). An agent with an approval tool compiles the result checks
     * once in its direct path and once in its approved path. Rule T5 gives a guardrail one count
     * for each tool and position, so both copies must count under one key.
     */
    private static UnaryOperator<String> retriesKeyWithoutPath(String agentRef, String pathPrefix) {
        if (pathPrefix.isEmpty()) {
            return UnaryOperator.identity();
        }
        String withPath = agentRef + "_" + pathPrefix;
        String withoutPath = agentRef + "_";
        return ref ->
                ref.startsWith(withPath) ? withoutPath + ref.substring(withPath.length()) : ref;
    }

    /**
     * Build the result guardrail block of one tool: a switch that runs only in a turn whose calls
     * ran the tool, with each result guardrail of the tool and its routing. Adds the guardrail
     * pipeline of the tool for the decision task.
     *
     * <p>When a guardrail of the tool gets its content as input, the block also formats the results
     * of the tool, and passes the content on after each guardrail (see {@link #needsContentTasks}).
     * Otherwise each guardrail reads it by reference (CCOR-13900).
     */
    private WorkflowTask checkOneToolResult(
            String agentRef,
            String p,
            String joinOutput,
            String toolCallsRef,
            ToolConfig tool,
            GuardrailCompiler gc,
            List<Pipeline> outPipelines) {
        String toolRef = AgentCompiler.toRef(tool.getName());
        String blockRef = agentRef + "_" + p + toolRef;
        List<WorkflowTask> block = new ArrayList<>();

        String firstContentRef = null;
        if (needsContentTasks(resultChecksOf(tool))) {
            String formatRef = blockRef + "_format_results";
            WorkflowTask formatTask = new WorkflowTask();
            formatTask.setTaskReferenceName(formatRef);
            formatTask.setType("INLINE");
            Map<String, Object> formatInputs = new LinkedHashMap<>();
            formatInputs.put("evaluatorType", "graaljs");
            formatInputs.put("expression", JavaScriptBuilder.formatToolResultsScript());
            formatInputs.put("joinOutput", joinOutput);
            formatInputs.put("toolCalls", toolCallsRef);
            formatInputs.put("tool", tool.getName());
            formatTask.setInputParameters(formatInputs);
            block.add(formatTask);
            firstContentRef = "${" + formatRef + ".output.result.formatted}";
        }

        // The result checks of this tool, as a pipeline. raise and a human reject end the run;
        // the tool already ran.
        outPipelines.add(
                addGuardrailPipeline(
                        agentRef,
                        resultChecksOf(tool),
                        firstContentRef,
                        new Pipeline(
                                CheckPoint.RESULTS,
                                tool.getName(),
                                Location.parseOutputExpression(toolCallsRef),
                                Location.parseOutputExpression(joinOutput),
                                List.of()),
                        blockRef + "_result",
                        "_tr_" + p + toolRef,
                        gc,
                        block,
                        null));

        return buildToolBlockSwitch(
                blockRef + "_result_guard", "ran", toolCallsRef, tool.getName(), block);
    }

    /**
     * Build the switch around the guardrail block of one tool (see {@link #guardOneTool} and {@link
     * #checkOneToolResult}). The switch runs {@code block} only in a turn whose calls include the
     * tool; in other turns it runs nothing. It gets the tool names of the calls only, not their
     * arguments (CCOR-13900).
     *
     * @param caseLabel the case that runs {@code block}; the other case is {@code "not_" +
     *     caseLabel}
     * @param toolCallsRef {@code ${...}} expression for the calls of the turn
     */
    private static WorkflowTask buildToolBlockSwitch(
            String switchRef,
            String caseLabel,
            String toolCallsRef,
            String toolName,
            List<WorkflowTask> block) {
        WorkflowTask toolSwitch = new WorkflowTask();
        toolSwitch.setName("SWITCH");
        toolSwitch.setType("SWITCH");
        toolSwitch.setTaskReferenceName(switchRef);
        toolSwitch.setEvaluatorType("graaljs");
        toolSwitch.setExpression(
                "(function() { var names = $.toolNames || [];"
                        + " for (var i = 0; i < names.length; i++) {"
                        + " if (names[i] == "
                        + JavaScriptBuilder.toJson(toolName)
                        + ") return '"
                        + caseLabel
                        + "'; }"
                        + " return 'not_"
                        + caseLabel
                        + "'; })()");
        Map<String, Object> switchInputs = new LinkedHashMap<>();
        switchInputs.put("toolNames", toolNamesOf(toolCallsRef));
        toolSwitch.setInputParameters(switchInputs);
        Map<String, List<WorkflowTask>> cases = new LinkedHashMap<>();
        cases.put(caseLabel, block);
        toolSwitch.setDecisionCases(cases);
        toolSwitch.setDefaultCase(new ArrayList<>());
        return toolSwitch;
    }

    /**
     * A {@code ${...}} expression for the tool names of the calls at {@code toolCallsRef}: a
     * JSONPath wildcard, so that Conductor resolves it into the names only.
     */
    static String toolNamesOf(String toolCallsRef) {
        if (!toolCallsRef.startsWith("${") || !toolCallsRef.endsWith("}")) {
            throw new IllegalArgumentException("not a ${...} expression: " + toolCallsRef);
        }
        return toolCallsRef.substring(0, toolCallsRef.length() - 1) + "[*].name}";
    }

    /**
     * The tasks of the {@code tool_call} case, and the list in it that runs the tool calls (see
     * {@link ToolCallRoutingResult#getExecutionTasks()}).
     */
    private record GuardedToolCalls(
            List<WorkflowTask> caseTasks, List<WorkflowTask> executionTasks) {}

    /**
     * The calls that a fork chain runs.
     *
     * @param expression a {@code ${...}} expression for the calls: the task that builds the fork
     *     input gets them as input. The tasks after the fork read the reference names and tool
     *     names of the calls in it.
     * @param decision when the call guardrails decided which calls run: what the decision reads.
     *     The task that builds the fork input then works out the calls by reference instead (see
     *     {@link ToolForkInputTask}), and {@code expression} names the calls only (CCOR-13900).
     */
    private record ForkCalls(String expression, ToolCallDecision.Input decision) {}

    /**
     * The task that builds the fork input for {@code calls}: {@code enrichTask} as built, or, when
     * the call guardrails decided which calls run, the same task as a {@link ToolForkInputTask},
     * which works out the calls by reference (CCOR-13900).
     */
    private static WorkflowTask readDecidedCalls(WorkflowTask enrichTask, ForkCalls calls) {
        if (calls.decision() == null) {
            return enrichTask;
        }
        enrichTask.setName(ToolForkInputTask.TASK_TYPE);
        enrichTask.setType(ToolForkInputTask.TASK_TYPE);
        Map<String, Object> inputs = new LinkedHashMap<>(enrichTask.getInputParameters());
        inputs.remove("evaluatorType");
        inputs.remove("toolCalls");
        inputs.put(ToolForkInputTask.DECISION, calls.decision().toInput());
        enrichTask.setInputParameters(inputs);
        return enrichTask;
    }

    /**
     * Build the {@code tool_call} case: the tool guardrails, if the tools have any, in front of the
     * chain that runs the calls (approval gate and fork).
     *
     * <p>With guardrails, each tool with guardrails gets its own block. The block runs only in a
     * turn that calls the tool, and its guardrails see only the calls of that tool (rule T1 of
     * specs/agent-guardrails/tool-guardrails.md). A decision task then decides which calls run (see
     * {@link ToolCallDecisionTask}): the verdicts of a tool decide only about the calls of that
     * tool. For each blocked call it records why; the history mapper shows the model that message
     * as the result of the call (rule T6). A run switch runs the calls that are left.
     *
     * <p>The execution chain is built for the decided calls, so the approval gate and the fork only
     * see calls that the guardrails let through. Without an approval gate, the task that builds the
     * fork input reads them by reference; the decision task does not copy them (CCOR-13900).
     *
     * @param keepCalls true when the execution chain has an approval gate: it gets the decided
     *     calls as input, so the decision task gives them in its output
     * @param buildExecutionChain builds the approval gate and fork chain for the calls
     * @param outGuardrailRefs mutable: {@code [refName, isInline]} of each guardrail is added
     */
    private GuardedToolCalls guardToolCalls(
            String agentName,
            String llmRef,
            List<ToolConfig> tools,
            List<String[]> outGuardrailRefs,
            boolean keepCalls,
            Function<ForkCalls, List<WorkflowTask>> buildExecutionChain) {
        List<ToolConfig> guardedTools =
                tools == null
                        ? List.of()
                        : tools.stream().filter(t -> !callChecksOf(t).isEmpty()).toList();
        if (guardedTools.isEmpty()) {
            // Mutable: callbacks are added to the case later.
            List<WorkflowTask> chain =
                    new ArrayList<>(
                            buildExecutionChain.apply(new ForkCalls(toolCallsOf(llmRef), null)));
            return new GuardedToolCalls(chain, chain);
        }

        // 1. One block for each tool with guardrails
        List<WorkflowTask> tasks = new ArrayList<>();
        List<Pipeline> pipelines = new ArrayList<>();
        GuardrailCompiler gc = new GuardrailCompiler();
        for (ToolConfig tool : guardedTools) {
            tasks.add(guardOneTool(agentName, llmRef, tool, gc, pipelines, outGuardrailRefs));
        }

        // 2. Decide which calls run
        String resolveRef = agentName + "_resolve_tool_calls";
        ToolCallDecision.Input decision =
                new ToolCallDecision.Input(
                        Location.parseOutputExpression(toolCallsOf(llmRef)), pipelines);
        WorkflowTask decisionTask = new WorkflowTask();
        decisionTask.setName(ToolCallDecisionTask.TASK_TYPE);
        decisionTask.setType(ToolCallDecisionTask.TASK_TYPE);
        decisionTask.setTaskReferenceName(resolveRef);
        Map<String, Object> decisionInputs = new LinkedHashMap<>();
        decisionInputs.put(ToolCallDecisionTask.DECISION, decision.toInput());
        decisionInputs.put(ToolCallDecisionTask.KEEP_CALLS, keepCalls);
        decisionTask.setInputParameters(decisionInputs);
        tasks.add(decisionTask);

        // 3. Run the calls that are left
        ForkCalls calls =
                keepCalls
                        ? new ForkCalls("${" + resolveRef + ".output.result.toolCalls}", null)
                        : new ForkCalls(
                                "${"
                                        + resolveRef
                                        + ".output.result."
                                        + ToolCallDecisionTask.CALLS
                                        + "}",
                                decision);
        List<WorkflowTask> executionTasks = new ArrayList<>(buildExecutionChain.apply(calls));
        WorkflowTask runSwitch = new WorkflowTask();
        runSwitch.setName("SWITCH");
        runSwitch.setType("SWITCH");
        runSwitch.setTaskReferenceName(agentName + "_run_tool_calls");
        runSwitch.setEvaluatorType("graaljs");
        runSwitch.setExpression("$.run == true ? 'run' : 'skip'");
        Map<String, Object> runInputs = new LinkedHashMap<>();
        runInputs.put("run", "${" + resolveRef + ".output.result.run}");
        runSwitch.setInputParameters(runInputs);
        Map<String, List<WorkflowTask>> runCases = new LinkedHashMap<>();
        runCases.put("run", executionTasks);
        runSwitch.setDecisionCases(runCases);
        runSwitch.setDefaultCase(new ArrayList<>());
        tasks.add(runSwitch);

        logger.debug(
                "Built tool guardrail gate for agent '{}' with {} guarded tools",
                agentName,
                guardedTools.size());
        return new GuardedToolCalls(tasks, executionTasks);
    }

    /**
     * Build the guardrail block of one tool: a switch that runs only in a turn that calls the tool,
     * with each guardrail of the tool and its routing. Adds the guardrail pipeline of the tool for
     * the decision task.
     *
     * <p>When a guardrail of the tool gets its content as input, the block also formats the calls
     * of the tool, and passes the content on after each guardrail (see {@link #needsContentTasks}).
     * Otherwise each guardrail reads it by reference (CCOR-13900).
     */
    private WorkflowTask guardOneTool(
            String agentName,
            String llmRef,
            ToolConfig tool,
            GuardrailCompiler gc,
            List<Pipeline> outPipelines,
            List<String[]> outGuardrailRefs) {
        String toolRef = AgentCompiler.toRef(tool.getName());
        String blockRef = agentName + "_" + toolRef;
        List<WorkflowTask> block = new ArrayList<>();

        String firstContentRef = null;
        if (needsContentTasks(callChecksOf(tool))) {
            // Format the calls of this tool for its guardrails
            String formatRef = blockRef + "_format_calls";
            WorkflowTask formatTask = new WorkflowTask();
            formatTask.setTaskReferenceName(formatRef);
            formatTask.setType("INLINE");
            Map<String, Object> formatInputs = new LinkedHashMap<>();
            formatInputs.put("evaluatorType", "graaljs");
            formatInputs.put("expression", JavaScriptBuilder.formatToolCallsScript());
            formatInputs.put("tool_calls", toolCallsOf(llmRef));
            formatInputs.put("tool", tool.getName());
            formatTask.setInputParameters(formatInputs);
            block.add(formatTask);
            firstContentRef = "${" + formatRef + ".output.result.formatted}";
        }

        // The call checks of this tool, as a pipeline. raise and a human reject end the run.
        outPipelines.add(
                addGuardrailPipeline(
                        agentName,
                        callChecksOf(tool),
                        firstContentRef,
                        new Pipeline(
                                CheckPoint.CALLS,
                                tool.getName(),
                                Location.parseOutputExpression(toolCallsOf(llmRef)),
                                null,
                                List.of()),
                        blockRef + "_tool",
                        "_tg_" + toolRef,
                        gc,
                        block,
                        outGuardrailRefs));

        // Run the block only in a turn that calls this tool
        return buildToolBlockSwitch(
                blockRef + "_guard", "called", toolCallsOf(llmRef), tool.getName(), block);
    }

    /**
     * Build tool-call case with an approval gate. Flow: check_approval → SwitchTask:
     * "needs_approval": HumanTask → validate → normalize → approval_check → route default: enrich →
     * DynamicFork+Join
     */
    private List<WorkflowTask> buildToolCallWithApproval(
            String agentName, String toolCallsRef, String model, List<ToolConfig> tools) {
        // 1. check_approval INLINE task (server-side JS)
        StringBuilder approvalJson = new StringBuilder("{");
        boolean first = true;
        for (ToolConfig tool : tools) {
            if (tool.isApprovalRequired()) {
                if (!first) approvalJson.append(",");
                approvalJson.append("\"").append(tool.getName()).append("\":true");
                first = false;
            }
        }
        approvalJson.append("}");

        String checkRef = agentName + "_check_approval";
        WorkflowTask checkTask = new WorkflowTask();
        checkTask.setTaskReferenceName(checkRef);
        checkTask.setType("INLINE");
        Map<String, Object> checkInputs = new LinkedHashMap<>();
        checkInputs.put("evaluatorType", "graaljs");
        checkInputs.put(
                "expression",
                "(function() {"
                        + "var approvalTools = "
                        + approvalJson
                        + ";"
                        + "var tcs = $.tool_calls || [];"
                        + "for (var i = 0; i < tcs.length; i++) {"
                        + "  if (approvalTools[tcs[i].name]) return {needs_approval: true};"
                        + "}"
                        + "return {needs_approval: false};"
                        + "})()");
        checkInputs.put("tool_calls", toolCallsRef);
        checkTask.setInputParameters(checkInputs);

        // 2. Outer SwitchTask: needs_approval vs direct execution
        WorkflowTask approvalSwitch = new WorkflowTask();
        approvalSwitch.setType("SWITCH");
        approvalSwitch.setTaskReferenceName(agentName + "_approval_gate");
        approvalSwitch.setEvaluatorType("graaljs");
        approvalSwitch.setExpression("$.needs_approval == true ? 'needs_approval' : 'direct'");
        Map<String, Object> gateInputs = new LinkedHashMap<>();
        gateInputs.put("needs_approval", "${" + checkRef + ".output.result.needs_approval}");
        approvalSwitch.setInputParameters(gateInputs);

        Map<String, List<WorkflowTask>> gateCases = new LinkedHashMap<>();

        // ── "needs_approval" case ──
        String humanRef = agentName + "_approval_human";
        HumanTaskBuilder.Pipeline pipeline =
                HumanTaskBuilder.create(humanRef, agentName + " Tool Approval")
                        .responseSchema(HumanTaskBuilder.approvalResponseSchema())
                        .responseUiSchema(HumanTaskBuilder.approvalResponseUiSchema())
                        .contextInput("tool_calls", toolCallsRef)
                        .approvalValidation(model)
                        .build();

        List<WorkflowTask> approvalCaseTasks = new ArrayList<>(pipeline.getTasks());
        String outputRef = pipeline.getOutputRef();

        // Approval routing SwitchTask
        WorkflowTask approvalRoute = new WorkflowTask();
        approvalRoute.setType("SWITCH");
        approvalRoute.setTaskReferenceName(agentName + "_approval_route");
        approvalRoute.setEvaluatorType("graaljs");
        approvalRoute.setExpression("$.approved == true ? 'approved' : 'rejected'");
        approvalRoute.setInputParameters(Map.of("approved", "${" + outputRef + ".approved}"));

        // "approved" case: store human feedback, then execute tools
        List<WorkflowTask> approvedTasks = new ArrayList<>();

        // Format and store custom data from human response in workflow variable.
        String formatFeedbackRef = agentName + "_approval_format_feedback";
        WorkflowTask formatFeedback = new WorkflowTask();
        formatFeedback.setTaskReferenceName(formatFeedbackRef);
        formatFeedback.setType("INLINE");
        Map<String, Object> formatInputs = new LinkedHashMap<>();
        formatInputs.put("evaluatorType", "graaljs");
        formatInputs.put("expression", JavaScriptBuilder.formatHumanFeedbackScript());
        formatInputs.put("extra", "${" + outputRef + ".extra}");
        formatInputs.put("reason", "${" + outputRef + ".reason}");
        formatFeedback.setInputParameters(formatInputs);
        approvedTasks.add(formatFeedback);

        WorkflowTask storeHumanFeedback = new WorkflowTask();
        storeHumanFeedback.setType("SET_VARIABLE");
        storeHumanFeedback.setTaskReferenceName(agentName + "_approval_store_feedback");
        storeHumanFeedback.setInputParameters(
                Map.of("_human_feedback", "${" + formatFeedbackRef + ".output.result}"));
        approvedTasks.add(storeHumanFeedback);

        approvedTasks.addAll(buildForkChainForCalls(agentName, toolCallsRef, tools, "approved"));
        Map<String, List<WorkflowTask>> routeCases = new LinkedHashMap<>();
        routeCases.put("approved", approvedTasks);
        approvalRoute.setDecisionCases(routeCases);

        // default (rejected): set rejection output then terminate as COMPLETED
        WorkflowTask setRejectionOutput2 = new WorkflowTask();
        setRejectionOutput2.setType("SET_VARIABLE");
        setRejectionOutput2.setTaskReferenceName(agentName + "_approval_reject_output");
        setRejectionOutput2.setInputParameters(
                Map.of(
                        "rejectedToolCall", "${" + outputRef + ".rejected_tool}",
                        "rejectionReason", "${" + outputRef + ".reason}",
                        "finishReason", "rejected"));

        WorkflowTask rejectTerminate = new WorkflowTask();
        rejectTerminate.setType("TERMINATE");
        rejectTerminate.setTaskReferenceName(agentName + "_approval_reject");
        rejectTerminate.setInputParameters(
                Map.of(
                        "terminationReason",
                        "${" + outputRef + ".reason}",
                        "terminationStatus",
                        "COMPLETED"));
        approvalRoute.setDefaultCase(List.of(setRejectionOutput2, rejectTerminate));
        approvalCaseTasks.add(approvalRoute);

        gateCases.put("needs_approval", approvalCaseTasks);
        approvalSwitch.setDecisionCases(gateCases);

        // ── default (no approval needed) case: direct execution ──
        List<WorkflowTask> directChain =
                buildForkChainForCalls(agentName, toolCallsRef, tools, "direct");
        approvalSwitch.setDefaultCase(directChain);

        return List.of(checkTask, approvalSwitch);
    }
}
