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
package io.conductor.e2e.task;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import com.netflix.conductor.client.http.MetadataClient;
import com.netflix.conductor.client.http.WorkflowClient;
import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.workflow.StartWorkflowRequest;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.common.run.Workflow;

import io.conductor.e2e.util.ApiUtil;
import lombok.extern.slf4j.Slf4j;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Live end-to-end coverage for {@code reasoningEffort: "none"} on {@code LLM_CHAT_COMPLETE}.
 *
 * <p>Each workflow has one {@code LLM_CHAT_COMPLETE} task with {@code "reasoningEffort": "none"}
 * and must reach COMPLETED with a non-empty {@code result}. At base commit {@code 1f0dfa96d} the
 * OpenAI case failed with HTTP 400 (gpt-5-mini rejects effort {@code "none"}; its lowest is {@code
 * "minimal"}) and the Anthropic case thought anyway (no {@code thinking.type=disabled} was ever
 * sent). The per-provider wire mapping is proved offline by the {@code thinkingoff} wire tests; see
 * {@code ai/THINKING_OFF_PROOF.md}.
 *
 * <p>Every workflow also sends {@code "reasoningSummary": "auto"}: without it no provider copies
 * thinking into the task output, so the assertions on {@code reasoning} and {@code reasoningTokens}
 * could not tell a thinking model from a non-thinking one.
 *
 * <p>Each test is gated on the provider key, which the e2e compose files forward to the server
 * ({@code ANTHROPIC_API_KEY}, {@code OPENAI_API_KEY}, {@code GEMINI_API_KEY}). Models default to
 * pinned values and can be overridden with {@code E2E_ANTHROPIC_MODEL}, {@code E2E_OPENAI_MODEL}
 * and {@code E2E_GEMINI_MODEL}.
 */
@Slf4j
public class LLMThinkingOffTests {

    private static final String ANTHROPIC_MODEL = env("E2E_ANTHROPIC_MODEL", "claude-sonnet-5");
    private static final String OPENAI_MODEL = env("E2E_OPENAI_MODEL", "gpt-5-mini");
    private static final String GEMINI_MODEL = env("E2E_GEMINI_MODEL", "gemini-2.5-flash");

    private final WorkflowClient workflowClient = ApiUtil.WORKFLOW_CLIENT;
    private final MetadataClient metadataClient = ApiUtil.METADATA_CLIENT;

    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v;
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "ANTHROPIC_API_KEY", matches = ".+")
    public void anthropic_reasoningEffortNone_completesWithoutThinking() {
        Task chat = runNone("ai_e2e_thinking_off_anthropic", "anthropic", ANTHROPIC_MODEL);
        // Anthropic never reports a reasoning token count, so the thinking block text is the
        // signal: with reasoningSummary set it lands in `reasoning`; thinking off leaves it blank.
        assertNoThinking(chat, true);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
    public void openai_reasoningEffortNone_completes() {
        Task chat = runNone("ai_e2e_thinking_off_openai", "openai", OPENAI_MODEL);
        // gpt-5 family maps "none" to effort "minimal", the lowest level it accepts, which is not
        // strictly zero reasoning. The summary text must still be blank; the token count is
        // checked only when the model really accepts "none" (gpt-5.1 and later).
        assertNoThinking(chat, OPENAI_MODEL.matches("gpt-5\\.\\d.*"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "GEMINI_API_KEY", matches = ".+")
    public void gemini_reasoningEffortNone_completes() {
        Task chat = runNone("ai_e2e_thinking_off_gemini", "gemini", GEMINI_MODEL);
        // thoughtsTokenCount is surfaced as reasoningTokens; a zero budget (2.5 Flash) means 0.
        // Models that cannot turn thinking off (2.5 Pro, Gemini 3) send the lowest setting, so
        // only the summary text is asserted for them.
        assertNoThinking(chat, GEMINI_MODEL.startsWith("gemini-2.5-flash"));
    }

    /**
     * Asserts the task output carries no thinking: {@code reasoning} blank and, when {@code
     * tokensMustBeZero}, {@code reasoningTokens} null or 0.
     */
    private static void assertNoThinking(Task chat, boolean tokensMustBeZero) {
        Object reasoning = chat.getOutputData().get("reasoning");
        assertTrue(
                reasoning == null || reasoning.toString().isBlank(),
                "thinking must be off but task output carried reasoning: " + reasoning);
        if (tokensMustBeZero) {
            Object tokens = chat.getOutputData().get("reasoningTokens");
            assertTrue(
                    tokens == null || ((Number) tokens).intValue() == 0,
                    "thinking must be off but reasoningTokens was: " + tokens);
        }
    }

    /** Registers and runs a one-task workflow with reasoningEffort none; returns the chat task. */
    private Task runNone(String wfName, String provider, String model) {
        TaskDef taskDef = new TaskDef();
        taskDef.setName("LLM_CHAT_COMPLETE");
        taskDef.setRetryCount(0);
        taskDef.setTimeoutSeconds(180);
        taskDef.setOwnerEmail("ai-e2e@conductor.test");
        try {
            metadataClient.registerTaskDefs(List.of(taskDef));
        } catch (Exception ignore) {
            // already registered by a prior run
        }

        WorkflowTask chat = new WorkflowTask();
        chat.setName("LLM_CHAT_COMPLETE");
        chat.setTaskReferenceName("chat");
        chat.setType("LLM_CHAT_COMPLETE");
        Map<String, Object> in = new HashMap<>();
        in.put("llmProvider", provider);
        in.put("model", model);
        in.put("instructions", "You are a helpful math assistant. Be concise.");
        in.put("userInput", "What is 5 + 6? Reply with just the number.");
        in.put("reasoningEffort", "none");
        // Without a reasoningSummary no provider copies thinking into the task output, so a model
        // that kept thinking would look identical to one that did not. Any non-blank value opts
        // Anthropic and Gemini in; "auto" is a value OpenAI accepts. The assertions below then
        // fail whenever thinking text or a reasoning token count reaches the output.
        in.put("reasoningSummary", "auto");
        chat.setInputParameters(in);

        WorkflowDef def = new WorkflowDef();
        def.setName(wfName);
        def.setVersion(1);
        def.setOwnerEmail("ai-e2e@conductor.test");
        def.setTasks(List.of(chat));
        metadataClient.updateWorkflowDefs(List.of(def));

        StartWorkflowRequest req = new StartWorkflowRequest();
        req.setName(wfName);
        req.setVersion(1);
        String workflowId = workflowClient.startWorkflow(req);
        log.info("Started workflow name={} id={}", wfName, workflowId);

        await().pollInterval(2, TimeUnit.SECONDS)
                .atMost(120, TimeUnit.SECONDS)
                .untilAsserted(
                        () -> {
                            Workflow wf = workflowClient.getWorkflow(workflowId, true);
                            assertNotNull(wf.getStatus());
                            assertTrue(
                                    wf.getStatus().isTerminal(),
                                    "workflow not terminal yet: " + wf.getStatus());
                        });

        Workflow wf = workflowClient.getWorkflow(workflowId, true);
        assertEquals(
                Workflow.WorkflowStatus.COMPLETED,
                wf.getStatus(),
                "workflow must complete; reason: " + wf.getReasonForIncompletion());
        Task task =
                wf.getTasks().stream()
                        .filter(t -> "LLM_CHAT_COMPLETE".equals(t.getTaskType()))
                        .findFirst()
                        .orElseThrow(() -> new AssertionError("no LLM_CHAT_COMPLETE in " + wf));
        assertEquals(Task.Status.COMPLETED, task.getStatus(), task.getReasonForIncompletion());
        Object result = task.getOutputData().get("result");
        assertNotNull(result, "expected `result` on task output");
        assertTrue(!result.toString().isBlank(), "result must be non-empty");
        return task;
    }
}
