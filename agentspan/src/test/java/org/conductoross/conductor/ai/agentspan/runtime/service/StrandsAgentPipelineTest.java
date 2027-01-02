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
package org.conductoross.conductor.ai.agentspan.runtime.service;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.agentspan.runtime.compiler.AgentCompiler;
import org.conductoross.conductor.ai.agentspan.runtime.normalizer.NormalizerRegistry;
import org.conductoross.conductor.ai.agentspan.runtime.normalizer.StrandsNormalizer;
import org.conductoross.conductor.ai.agentspan.runtime.util.AgentExecutionTokenUsageAggregator;
import org.conductoross.conductor.ai.agentspan.runtime.workflowtool.WorkflowToolResolver;
import org.conductoross.conductor.common.metadata.agent.AgentConfig;
import org.conductoross.conductor.common.metadata.agent.AgentStartRequest;
import org.conductoross.conductor.common.metadata.agent.AgentStartResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;
import org.sqlite.SQLiteDataSource;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.core.events.ScriptEvaluator;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.core.execution.evaluators.GraalJSEvaluator;
import com.netflix.conductor.core.utils.ParametersUtils;
import com.netflix.conductor.dao.ExecutionDAO;
import com.netflix.conductor.service.MetadataService;
import com.netflix.conductor.service.TaskService;
import com.netflix.conductor.service.WorkflowService;
import com.netflix.conductor.sqlite.dao.metadata.SqliteEventHandlerMetadataDAO;
import com.netflix.conductor.sqlite.dao.metadata.SqliteMetadataDAO;
import com.netflix.conductor.sqlite.dao.metadata.SqliteTaskMetadataDAO;
import com.netflix.conductor.sqlite.dao.metadata.SqliteWorkflowMetadataDAO;

import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Follows a Strands agent through the server as a chain of segments, without Docker.
 *
 * <p>Each segment's output is the next segment's input. Segments that need something outside this
 * JVM are left out and their output is generated instead:
 *
 * <ul>
 *   <li><b>Generated:</b> the SDK request body, the model's reply, the worker's result.
 *   <li><b>Left out:</b> the execution engine (Redis queues and the decider). The test captures
 *       exactly what {@link AgentService} hands to it.
 *   <li><b>Real:</b> request deserialization, {@link AgentService} deploy and run-by-name, the
 *       {@link StrandsNormalizer}, the {@link AgentCompiler}, a SQLite metadata store, the engine's
 *       {@code ${...}} resolution ({@link ParametersUtils}), and the engine's JavaScript evaluator
 *       running the scripts compiled into the workflow.
 * </ul>
 */
class StrandsAgentPipelineTest {

    private static final ObjectMapper JSON = new ObjectMapperProvider().getObjectMapper();

    @TempDir Path tempDir;

    private SqliteMetadataDAO metadataStore;
    private WorkflowExecutor engine;
    private AgentService agentService;
    private final ParametersUtils parameters = new ParametersUtils(JSON);
    private final GraalJSEvaluator javascript = new GraalJSEvaluator();

    @BeforeEach
    void wireTheServer() throws Exception {
        SQLiteDataSource dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + tempDir.resolve("conductor.db"));
        applySqliteSchema(dataSource);

        RetryTemplate retry = new RetryTemplate(RetryPolicy.withMaxRetries(0));
        metadataStore =
                new SqliteMetadataDAO(
                        new SqliteTaskMetadataDAO(retry, JSON, dataSource),
                        new SqliteWorkflowMetadataDAO(retry, JSON, dataSource),
                        new SqliteEventHandlerMetadataDAO(retry, JSON, dataSource));

        engine = mock(WorkflowExecutor.class);
        when(engine.startAgentExecution(any(), any(), any(), any()))
                .thenReturn(AgentStartResponse.builder().executionId("execution-1").build());

        WorkflowService workflowService = mock(WorkflowService.class);
        agentService =
                new AgentService(
                        new AgentCompiler(),
                        new NormalizerRegistry(List.of(new StrandsNormalizer())),
                        mock(ExecutionDAO.class),
                        metadataStore,
                        workflowService,
                        new AgentExecutionTokenUsageAggregator(workflowService),
                        mock(TaskService.class),
                        engine,
                        mock(AgentStreamRegistry.class),
                        mock(SkillRegistryService.class),
                        writesStraightTo(metadataStore),
                        mock(WorkflowToolResolver.class));
    }

    /**
     * Left out: MetadataServiceImpl's bean validation and change listeners (its Jakarta Validation
     * dependency is not on this module's test classpath). The four calls AgentService makes go
     * straight to the real SQLite store.
     */
    @SuppressWarnings("unchecked")
    private static MetadataService writesStraightTo(SqliteMetadataDAO store) {
        MetadataService service = mock(MetadataService.class);
        doAnswer(
                        call -> {
                            store.createWorkflowDef(call.getArgument(0));
                            return null;
                        })
                .when(service)
                .registerWorkflowDef(any(WorkflowDef.class));
        doAnswer(
                        call -> {
                            store.updateWorkflowDef(call.getArgument(0));
                            return null;
                        })
                .when(service)
                .updateWorkflowDef(any(WorkflowDef.class));
        doAnswer(
                        call -> {
                            ((List<TaskDef>) call.getArgument(0)).forEach(store::createTaskDef);
                            return null;
                        })
                .when(service)
                .registerTaskDef(any());
        doAnswer(call -> store.updateTaskDef(call.getArgument(0)))
                .when(service)
                .updateTaskDef(any(TaskDef.class));
        return service;
    }

    @Test
    void translatedAgentDeploysRunsByNameAndDispatchesItsToolToTheSdkWorker() throws Exception {
        // 1. Generated: the body the SDK posts to /api/agent/deploy.
        String deployBody =
                "{\"framework\": \"strands\", \"rawConfig\": " + fixture("translate-bedrock") + "}";

        // 2. Real: deserialize the request, then deploy (normalize, compile, store in SQLite).
        AgentStartResponse deployed =
                agentService.deploy(JSON.readValue(deployBody, AgentStartRequest.class));

        // The worker the SDK must poll is the tool's _worker_ref, and its TaskDef is stored.
        assertThat(deployed.getRequiredWorkers()).containsExactly("lookup");
        assertThat(metadataStore.getTaskDef("lookup"))
                .extracting(TaskDef::getName)
                .isEqualTo("lookup");
        WorkflowDef stored = metadataStore.getLatestWorkflowDef("research_assistant").orElseThrow();
        assertThat(stored.getMetadata()).containsEntry("agent_sdk", "strands");

        // 3. Real: run by name. The stored payload is read back from SQLite and re-normalized.
        Captured run = runByName("research_assistant", "What is Conductor?");
        assertThat(run.config().getModel()).isEqualTo("bedrock/global.anthropic.claude-sonnet-4-6");
        WorkflowTask llm = task(run.def(), "research_assistant_llm");
        assertThat(llm.getInputParameters())
                .containsEntry("llmProvider", "bedrock")
                .containsEntry("model", "global.anthropic.claude-sonnet-4-6");

        // 4. Generated: the model's reply, asking for the lookup tool.
        Map<String, Object> llmReply =
                Map.of(
                        "toolCalls",
                        List.of(
                                Map.of(
                                        "taskReferenceName", "call_lookup_1",
                                        "name", "lookup",
                                        "type", "SIMPLE",
                                        "inputParameters", Map.of("term", "Conductor"))));
        Map<String, Object> execution =
                executionState(
                        Map.of("prompt", "What is Conductor?"),
                        Map.of("research_assistant_llm", Map.of("output", llmReply)));

        // 5. Real: the router's SWITCH takes the tool_call branch.
        WorkflowTask router = task(run.def(), "research_assistant_tool_router");
        assertThat(runSwitch(router, execution)).isEqualTo("tool_call");

        // 6. Real: the compiled enrich script turns the tool call into the task the engine forks.
        List<Map<String, Object>> scheduled =
                dynamicTasks(task(run.def(), "research_assistant_enrich_tools"), execution);
        assertThat(scheduled).hasSize(1);
        assertThat(scheduled.get(0))
                .containsEntry("name", "lookup")
                .containsEntry("type", "SIMPLE")
                .containsEntry("optional", true);
        assertThat(inputOf(scheduled.get(0))).containsEntry("term", "Conductor");

        // The link: the task the server schedules is the worker the SDK was told to run.
        assertThat(deployed.getRequiredWorkers()).contains((String) scheduled.get(0).get("name"));
    }

    @Test
    void passthroughAgentDeploysRunsByNameAndReturnsTheWorkersResult() throws Exception {
        // 1. Generated: the SDK's deploy body. 2. Real: deserialize, deploy, store.
        String deployBody =
                "{\"framework\": \"strands\", \"rawConfig\": " + fixture("passthrough") + "}";
        AgentStartResponse deployed =
                agentService.deploy(JSON.readValue(deployBody, AgentStartRequest.class));

        assertThat(deployed.getRequiredWorkers()).containsExactly("research_worker");
        assertThat(metadataStore.getTaskDef("research_worker")).isNotNull();

        // 3. Real: run by name, re-normalized from SQLite.
        Captured run = runByName("research_assistant", "Summarize the release notes", "user-42");
        WorkflowTask fwTask = task(run.def(), "_fw_task");
        assertThat(fwTask.getName()).isEqualTo("research_worker");

        // 4. Real: the engine's input resolution gives the worker the prompt and session.
        //    (Generated: the workflow input the engine builds from the captured start request.)
        Map<String, Object> workflowInput = engineWorkflowInput(run.request());
        Map<String, Object> workerInput =
                parameters.replace(
                        fwTask.getInputParameters(), executionState(workflowInput, Map.of()));
        assertThat(workerInput)
                .containsEntry("prompt", "Summarize the release notes")
                .containsEntry("session_id", "user-42")
                .containsEntry("cwd", ".")
                .containsEntry("media", List.of());

        // 5. Generated: what the Strands passthrough worker returns.
        Map<String, Object> workerResult =
                Map.of(
                        "result", "Three fixes and one new feature.",
                        "stop_reason", "end_turn",
                        "usage", Map.of("inputTokens", 120, "outputTokens", 18));

        // 6. Real: the workflow output mapping, which is what the SDK receives as the answer.
        Map<String, Object> output =
                parameters.replace(
                        run.def().getOutputParameters(),
                        executionState(
                                workflowInput, Map.of("_fw_task", Map.of("output", workerResult))));
        assertThat(output).containsEntry("result", "Three fixes and one new feature.");
    }

    @Test
    void interruptedPassthroughAgentWaitsForAPersonAndGetsTheAnswerBack() throws Exception {
        String deployBody =
                "{\"framework\": \"strands\", \"rawConfig\": " + fixture("passthrough") + "}";
        AgentStartResponse deployed =
                agentService.deploy(JSON.readValue(deployBody, AgentStartRequest.class));
        assertThat(deployed.getRequiredWorkers()).containsExactly("research_worker");
        Captured run = runByName("research_assistant", "Refund order A1", "user-42");
        Map<String, Object> workflowInput = engineWorkflowInput(run.request());
        WorkflowTask fwTask = task(run.def(), "_fw_task");
        WorkflowTask gate = task(run.def(), "_fw_interrupt_gate");
        WorkflowTask human = task(run.def(), "_fw_human");
        WorkflowTask loop = task(run.def(), "_fw_loop");

        // First iteration: nothing to resume, and the worker is told that it may be interrupted.
        Map<String, Object> firstInput =
                parameters.replace(
                        fwTask.getInputParameters(), executionState(workflowInput, Map.of()));
        assertThat(firstInput).containsEntry("supports_interrupts", true);
        assertThat(firstInput.get("snapshot")).isNull();
        assertThat(firstInput.get("interrupts")).isNull();
        assertThat(firstInput.get("human_response")).isNull();

        // Generated: what the worker returns for an agent that stopped on an interrupt.
        Map<String, Object> pending =
                Map.of("name", "approve_refund", "parameters", Map.of("reason", "Refund $50?"));
        Map<String, Object> paused =
                Map.of(
                        "interrupted", true,
                        "interrupts", List.of(Map.of("id", "i-1", "name", "approve_refund")),
                        "snapshot", Map.of("data", Map.of("messages", List.of("..."))),
                        "pending_tool", pending,
                        "tool_calls",
                                List.of(
                                        Map.of(
                                                "name",
                                                "approve_refund",
                                                "input",
                                                Map.of("reason", "Refund $50?"))));
        Map<String, Object> pausedState =
                executionState(workflowInput, Map.of("_fw_task", Map.of("output", paused)));

        // Real: the gate opens the HUMAN task, which shows what is waiting, and the loop goes on.
        assertThat(runSwitch(gate, pausedState)).isEqualTo("interrupted");
        assertThat(parameters.replace(human.getInputParameters(), pausedState))
                .containsEntry("tool_name", "approve_refund")
                .containsEntry("parameters", Map.of("reason", "Refund $50?"))
                .containsEntry("tool_calls", paused.get("tool_calls"));
        assertThat(loopsAgain(loop, paused)).isTrue();

        // Real: the next iteration gives the worker the snapshot, the interrupts and the answer,
        // also on a retry, when _fw_task is the failed attempt and has no output.
        Map<String, Object> answered =
                Map.of(
                        "input", parameters.replace(human.getInputParameters(), pausedState),
                        "output", Map.of("approved", true));
        Map<String, Object> resumeInput =
                parameters.replace(
                        fwTask.getInputParameters(),
                        executionState(
                                workflowInput,
                                Map.of(
                                        "_fw_task",
                                        Map.of("output", Map.of()),
                                        "_fw_human",
                                        answered)));
        assertThat(resumeInput)
                .containsEntry("snapshot", paused.get("snapshot"))
                .containsEntry("interrupts", paused.get("interrupts"))
                .containsEntry("human_response", Map.of("approved", true));

        // Real: a finished run skips the HUMAN task and ends the loop.
        Map<String, Object> finished = Map.of("result", "Refunded.", "stop_reason", "end_turn");
        assertThat(
                        runSwitch(
                                gate,
                                executionState(
                                        workflowInput,
                                        Map.of("_fw_task", Map.of("output", finished)))))
                .isEqualTo("done");
        assertThat(loopsAgain(loop, finished)).isFalse();
    }

    /** Real: evaluate the loop condition on the worker's output, as the engine does. */
    private static boolean loopsAgain(WorkflowTask loop, Map<String, Object> workerOutput) {
        return ScriptEvaluator.evalBool(
                loop.getLoopCondition(), new LinkedHashMap<>(Map.of("_fw_task", workerOutput)));
    }

    @Test
    void nativeParentDelegatesToAStrandsChildWhichDispatchesItsOwnTool() throws Exception {
        // 1. Generated: a native Conductor agent whose tool is a Strands agent, as an SDK sends it.
        Map<String, Object> strandsChild = JSON.readValue(fixture("translate-bedrock"), Map.class);
        strandsChild.put("_framework", "strands");
        Map<String, Object> parent = new LinkedHashMap<>();
        parent.put("name", "manager");
        parent.put("model", "openai/gpt-4o");
        parent.put("instructions", "Delegate research questions.");
        parent.put(
                "tools",
                List.of(
                        Map.of(
                                "name", "ask_researcher",
                                "description", "Ask the research assistant.",
                                "toolType", "agent_tool",
                                "inputSchema",
                                        Map.of(
                                                "type", "object",
                                                "properties",
                                                        Map.of("request", Map.of("type", "string")),
                                                "required", List.of("request")),
                                "config", Map.of("agentConfig", strandsChild))));
        String deployBody = JSON.writeValueAsString(Map.of("agentConfig", parent));

        // 2. Real: deploy. AgentService normalizes the child through StrandsNormalizer (via its
        //    _framework key), compiles it as its own workflow, and stores both in SQLite.
        agentService.deploy(JSON.readValue(deployBody, AgentStartRequest.class));

        WorkflowDef storedChild =
                metadataStore.getLatestWorkflowDef("research_assistant").orElseThrow();
        assertThat(task(storedChild, "research_assistant_llm").getInputParameters())
                .containsEntry("llmProvider", "bedrock");
        assertThat(metadataStore.getTaskDef("lookup")).isNotNull();

        // 3. Real: run the parent by name.
        Captured run = runByName("manager", "What does Conductor do?");

        // 4. Generated: the parent model decides to delegate.
        Map<String, Object> parentReply =
                Map.of(
                        "toolCalls",
                        List.of(
                                Map.of(
                                        "taskReferenceName", "call_researcher_1",
                                        "name", "ask_researcher",
                                        "type", "SUB_WORKFLOW",
                                        "inputParameters",
                                                Map.of("request", "Look up Conductor"))));
        Map<String, Object> parentExecution =
                executionState(
                        Map.of("prompt", "What does Conductor do?"),
                        Map.of("manager_llm", Map.of("output", parentReply)));

        // 5. Real: the parent's router and enrich script start the stored Strands child workflow.
        assertThat(runSwitch(task(run.def(), "manager_tool_router"), parentExecution))
                .isEqualTo("tool_call");
        List<Map<String, Object>> parentScheduled =
                dynamicTasks(task(run.def(), "manager_enrich_tools"), parentExecution);
        assertThat(parentScheduled).hasSize(1);
        Map<String, Object> delegation = parentScheduled.get(0);
        assertThat(delegation).containsEntry("type", "SUB_WORKFLOW");
        @SuppressWarnings("unchecked")
        Map<String, Object> subWorkflowParam =
                (Map<String, Object>) delegation.get("subWorkflowParam");
        assertThat(subWorkflowParam).containsEntry("name", storedChild.getName());

        // 6. Generated: the child's model asks for its own tool.
        Map<String, Object> childReply =
                Map.of(
                        "toolCalls",
                        List.of(
                                Map.of(
                                        "taskReferenceName", "call_lookup_1",
                                        "name", "lookup",
                                        "type", "SIMPLE",
                                        "inputParameters", Map.of("term", "Conductor"))));
        Map<String, Object> childExecution =
                executionState(
                        Map.of("prompt", "Look up Conductor"),
                        Map.of("research_assistant_llm", Map.of("output", childReply)));

        // 7. Real: the stored child's enrich script dispatches the SDK's lookup worker.
        List<Map<String, Object>> childScheduled =
                dynamicTasks(task(storedChild, "research_assistant_enrich_tools"), childExecution);
        assertThat(childScheduled).extracting(t -> t.get("name")).containsExactly("lookup");
    }

    // ── segment helpers ─────────────────────────────────────────────

    private record Captured(AgentStartRequest request, AgentConfig config, WorkflowDef def) {}

    private Captured runByName(String name, String prompt) throws Exception {
        return runByName(name, prompt, null);
    }

    /** Real run-by-name; captures what AgentService hands to the (left-out) engine. */
    private Captured runByName(String name, String prompt, String sessionId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("name", name, "prompt", prompt));
        if (sessionId != null) {
            body.put("sessionId", sessionId);
        }
        agentService.start(JSON.readValue(JSON.writeValueAsString(body), AgentStartRequest.class));

        ArgumentCaptor<AgentStartRequest> request =
                ArgumentCaptor.forClass(AgentStartRequest.class);
        ArgumentCaptor<AgentConfig> config = ArgumentCaptor.forClass(AgentConfig.class);
        ArgumentCaptor<WorkflowDef> def = ArgumentCaptor.forClass(WorkflowDef.class);
        verify(engine)
                .startAgentExecution(request.capture(), config.capture(), def.capture(), any());
        return new Captured(request.getValue(), config.getValue(), def.getValue());
    }

    /**
     * Generated: the workflow input the left-out engine builds from the start request. Mirrors
     * WorkflowExecutorOps.startAgentExecution, which always sets these five keys.
     */
    private static Map<String, Object> engineWorkflowInput(AgentStartRequest request) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("prompt", request.getPrompt());
        input.put("media", request.getMedia() != null ? request.getMedia() : List.of());
        input.put("context", request.getContext() != null ? request.getContext() : Map.of());
        input.put("session_id", request.getSessionId() != null ? request.getSessionId() : "");
        input.put("cwd", ".");
        return input;
    }

    /** The document the engine resolves ${...} against: workflow input, variables, task outputs. */
    private static Map<String, Object> executionState(
            Map<String, Object> workflowInput, Map<String, Object> taskOutputs) {
        Map<String, Object> state = new LinkedHashMap<>(taskOutputs);
        state.put("workflow", Map.of("input", workflowInput, "variables", Map.of()));
        return state;
    }

    /** Real: resolve a SWITCH's inputs and evaluate its expression, as the engine does. */
    private Object runSwitch(WorkflowTask switchTask, Map<String, Object> execution) {
        Map<String, Object> input = parameters.replace(switchTask.getInputParameters(), execution);
        return javascript.evaluate(switchTask.getExpression(), input);
    }

    /**
     * Real: resolve an INLINE task's inputs and run its compiled expression, as the engine does.
     */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> dynamicTasks(
            WorkflowTask inline, Map<String, Object> execution) {
        Map<String, Object> input = parameters.replace(inline.getInputParameters(), execution);
        Object result = javascript.evaluate((String) input.get("expression"), input);
        Map<String, Object> plain = JSON.convertValue(result, Map.class);
        return (List<Map<String, Object>>) plain.get("dynamicTasks");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> inputOf(Map<String, Object> scheduledTask) {
        return (Map<String, Object>) scheduledTask.get("inputParameters");
    }

    private static WorkflowTask task(WorkflowDef def, String referenceName) {
        List<WorkflowTask> all = new ArrayList<>();
        collect(def.getTasks(), all);
        return all.stream()
                .filter(t -> referenceName.equals(t.getTaskReferenceName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no task " + referenceName));
    }

    private static void collect(List<WorkflowTask> tasks, List<WorkflowTask> out) {
        if (tasks == null) {
            return;
        }
        for (WorkflowTask t : tasks) {
            out.add(t);
            collect(t.getLoopOver(), out);
            collect(t.getDefaultCase(), out);
            if (t.getDecisionCases() != null) {
                t.getDecisionCases().values().forEach(branch -> collect(branch, out));
            }
        }
    }

    private String fixture(String name) throws Exception {
        try (InputStream is = getClass().getResourceAsStream("/strands/" + name + ".json")) {
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** Applies the SQLite module's own first migration, which creates the metadata tables. */
    private static void applySqliteSchema(SQLiteDataSource dataSource) throws Exception {
        String sql;
        try (InputStream is =
                StrandsAgentPipelineTest.class.getResourceAsStream(
                        "/db/migration_sqlite/V1__initial_schema.sql")) {
            sql = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            for (String part : sql.replaceAll("(?m)^\\s*--.*$", "").split(";")) {
                if (!part.isBlank()) {
                    statement.execute(part);
                }
            }
        }
    }
}
