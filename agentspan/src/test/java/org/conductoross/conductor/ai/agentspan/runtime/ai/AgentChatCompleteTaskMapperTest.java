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
package org.conductoross.conductor.ai.agentspan.runtime.ai;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.conductoross.conductor.ai.AIModel;
import org.conductoross.conductor.ai.AIModelProvider;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ResolvedInputs;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolCallDecision;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolCallDecisionTask;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Check;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.CheckPoint;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Location;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolGuardrailContent.Pipeline;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolResultDecision;
import org.conductoross.conductor.ai.agentspan.runtime.guardrail.ToolResultDecisionTask;
import org.conductoross.conductor.ai.model.ChatCompletion;
import org.conductoross.conductor.ai.model.ChatMessage;
import org.conductoross.conductor.ai.model.ToolCall;
import org.conductoross.conductor.ai.providers.anthropic.AnthropicConfiguration;
import org.conductoross.conductor.ai.providers.openai.OpenAIConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import okhttp3.OkHttpClient;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Tests for AgentChatCompleteTaskMapper. */
class AgentChatCompleteTaskMapperTest {

    private final AgentChatCompleteTaskMapper mapper =
            new AgentChatCompleteTaskMapper(Optional.empty());

    @TempDir static Path payloadDir;

    /** Uses the real Anthropic (no assistant prefill) and OpenAI models, with test keys. */
    private AgentChatCompleteTaskMapper providerMapper;

    @BeforeEach
    void setUp() {
        // @Value("${...}") is not injected outside of Spring; the constructor already sets 5,
        // but be explicit so tests are self-documenting.
        mapper.setRecentExchangesToKeep(5);
        providerMapper = new AgentChatCompleteTaskMapper(Optional.of(realProviders()));
    }

    @Test
    void testExtractSubWorkflowResult_extractsResultField() throws Exception {
        Map<String, Object> outputData = new HashMap<>();
        outputData.put("subWorkflowId", "abc-123");
        outputData.put("result", "Afghanistan has a GDP of $20B and a population of 40M.");
        outputData.put("finishReason", "STOP");
        outputData.put("rejectionReason", null);

        Map<String, Object> result = invokeExtractResult(outputData);

        assertThat(result).containsOnlyKeys("result");
        assertThat(result.get("result"))
                .isEqualTo("Afghanistan has a GDP of $20B and a population of 40M.");
    }

    @Test
    void testExtractSubWorkflowResult_nullOutput() throws Exception {
        Map<String, Object> result = invokeExtractResult(null);
        assertThat(result).containsEntry("result", "");
    }

    @Test
    void testExtractSubWorkflowResult_noResultField() throws Exception {
        Map<String, Object> outputData = Map.of("subWorkflowId", "abc-123");
        Map<String, Object> result = invokeExtractResult(outputData);
        // Falls back to full output
        assertThat(result).containsKey("subWorkflowId");
    }

    @Test
    void testExtractSubWorkflowInput_extractsWorkflowInput() throws Exception {
        Map<String, Object> inputData = new HashMap<>();
        inputData.put("subWorkflowDefinition", Map.of("name", "researcher_wf", "tasks", "..."));
        inputData.put("workflowInput", Map.of("prompt", "Afghanistan", "session_id", ""));

        Map<String, Object> result = invokeExtractInput(inputData);

        assertThat(result).containsEntry("prompt", "Afghanistan");
        assertThat(result).containsEntry("session_id", "");
        assertThat(result).doesNotContainKey("subWorkflowDefinition");
    }

    @Test
    void testExtractSubWorkflowInput_nullInput() throws Exception {
        Map<String, Object> result = invokeExtractInput(null);
        assertThat(result).isEmpty();
    }

    @Test
    void testExtractSubWorkflowInput_noWorkflowInput_removesDefinition() throws Exception {
        Map<String, Object> inputData = new HashMap<>();
        inputData.put("subWorkflowDefinition", Map.of("name", "some_wf"));
        inputData.put("otherField", "value");

        Map<String, Object> result = invokeExtractInput(inputData);

        assertThat(result).doesNotContainKey("subWorkflowDefinition");
        assertThat(result).containsEntry("otherField", "value");
    }

    @Test
    void dynamicForkToolResultIsRestoredIntoTheNextModelTurn() throws Exception {
        String llmRef = "agent_llm";
        String logicalToolRef = "toolu_abc";

        TaskModel priorLlm = new TaskModel();
        WorkflowTask priorLlmTask = workflowTask(llmRef);
        priorLlmTask.setType("LLM_CHAT_COMPLETE");
        priorLlm.setWorkflowTask(priorLlmTask);
        priorLlm.setTaskType("LLM_CHAT_COMPLETE");
        priorLlm.setStatus(TaskModel.Status.COMPLETED);
        priorLlm.setIteration(1);
        priorLlm.setOutputData(
                Map.of(
                        "toolCalls",
                        List.of(
                                Map.of(
                                        "name",
                                        "ask_question",
                                        "taskReferenceName",
                                        logicalToolRef,
                                        "type",
                                        "HUMAN",
                                        "inputParameters",
                                        Map.of("question", "What is your name?")))));

        TaskModel dynamicHuman = new TaskModel();
        dynamicHuman.setWorkflowTask(workflowTask(logicalToolRef + "_0"));
        dynamicHuman.setTaskType("HUMAN");
        dynamicHuman.setTaskDefName("ask_question");
        dynamicHuman.setStatus(TaskModel.Status.COMPLETED);
        dynamicHuman.setInputData(Map.of("_agent_tool_name", "ask_question"));
        dynamicHuman.setOutputData(Map.of("result", "Alice"));

        WorkflowModel workflow = new WorkflowModel();
        workflow.setTasks(List.of(priorLlm, dynamicHuman));
        TaskModel currentLlm = new TaskModel();
        currentLlm.setWorkflowTask(workflowTask(llmRef));

        ChatCompletion completion = new ChatCompletion();
        invokeGetHistory(workflow, currentLlm, completion);

        assertThat(completion.getMessages()).hasSize(2);
        ChatMessage toolCall = completion.getMessages().get(0);
        assertThat(toolCall.getRole()).isEqualTo(ChatMessage.Role.tool_call);
        assertThat(toolCall.getToolCalls())
                .singleElement()
                .satisfies(
                        call -> {
                            assertThat(call.getName()).isEqualTo("ask_question");
                            assertThat(call.getTaskReferenceName())
                                    .isEqualTo(logicalToolRef + "_0");
                        });
        ChatMessage result = completion.getMessages().get(1);
        assertThat(result.getRole()).isEqualTo(ChatMessage.Role.tool);
        assertThat(readToolResult(result)).isEqualTo("Alice");
    }

    // ── Providers without assistant prefill (Anthropic) ─────────────

    @Test
    void providerWithoutPrefillKeepsTheTurnsThatCalledTools() throws Exception {
        useProviderWithoutAssistantPrefill();
        WorkflowModel workflow = new WorkflowModel();
        workflow.setTasks(List.of(priorLlmTurnThatCalledATool(), completedLookupTool()));

        ChatCompletion completion = new ChatCompletion();
        completion.setLlmProvider("anthropic");
        invokeGetHistory(workflow, currentLlmTurn(), completion);

        assertThat(completion.getMessages()).hasSize(2);
        assertThat(completion.getMessages().get(0).getRole()).isEqualTo(ChatMessage.Role.tool_call);
        assertThat(completion.getMessages().get(0).getToolCalls())
                .singleElement()
                .satisfies(call -> assertThat(call.getName()).isEqualTo("lookup"));
        ChatMessage result = completion.getMessages().get(1);
        assertThat(result.getRole()).isEqualTo(ChatMessage.Role.tool);
        assertThat(readToolResult(result)).isEqualTo("42");
    }

    @Test
    void providerWithoutPrefillStillDropsEarlierTextTurns() throws Exception {
        useProviderWithoutAssistantPrefill();
        TaskModel textTurn = priorLlmTurn(Map.of("result", "An earlier answer."));
        WorkflowModel workflow = new WorkflowModel();
        workflow.setTasks(List.of(textTurn));

        ChatCompletion completion = new ChatCompletion();
        completion.setLlmProvider("anthropic");
        invokeGetHistory(workflow, currentLlmTurn(), completion);

        assertThat(completion.getMessages()).isEmpty();
    }

    @Test
    void chainedByPreviousResponseIdStillDropsTheTurnsThatCalledTools() throws Exception {
        WorkflowModel workflow = new WorkflowModel();
        workflow.setTasks(List.of(priorLlmTurnThatCalledATool(), completedLookupTool()));

        ChatCompletion completion = new ChatCompletion();
        completion.setPreviousResponseId("resp_123");
        invokeGetHistory(workflow, currentLlmTurn(), completion);

        assertThat(completion.getMessages()).isEmpty();
    }

    private void useProviderWithoutAssistantPrefill() throws Exception {
        AIModel model = mock(AIModel.class);
        when(model.supportsAssistantPrefill()).thenReturn(false);
        AIModelProvider provider = mock(AIModelProvider.class);
        when(provider.getModel(any())).thenReturn(model);
        Field field = AgentChatCompleteTaskMapper.class.getDeclaredField("aiModelProvider");
        field.setAccessible(true);
        field.set(mapper, provider);
    }

    private TaskModel priorLlmTurnThatCalledATool() {
        return priorLlmTurn(
                Map.of(
                        "toolCalls",
                        List.of(
                                Map.of(
                                        "name",
                                        "lookup",
                                        "taskReferenceName",
                                        "call_lookup",
                                        "type",
                                        "SIMPLE",
                                        "inputParameters",
                                        Map.of("key", "answer")))));
    }

    private TaskModel priorLlmTurn(Map<String, Object> output) {
        TaskModel priorLlm = new TaskModel();
        WorkflowTask task = workflowTask("agent_llm");
        task.setType("LLM_CHAT_COMPLETE");
        priorLlm.setWorkflowTask(task);
        priorLlm.setTaskType("LLM_CHAT_COMPLETE");
        priorLlm.setStatus(TaskModel.Status.COMPLETED);
        priorLlm.setIteration(1);
        priorLlm.setOutputData(output);
        return priorLlm;
    }

    private TaskModel completedLookupTool() {
        TaskModel tool = new TaskModel();
        tool.setWorkflowTask(workflowTask("call_lookup"));
        tool.setTaskType("SIMPLE");
        tool.setTaskDefName("lookup");
        tool.setStatus(TaskModel.Status.COMPLETED);
        tool.setInputData(Map.of("key", "answer"));
        tool.setOutputData(Map.of("result", "42"));
        return tool;
    }

    private TaskModel currentLlmTurn() {
        TaskModel currentLlm = new TaskModel();
        currentLlm.setWorkflowTask(workflowTask("agent_llm"));
        return currentLlm;
    }

    /**
     * The text of a tool result as the provider gets it: the {@code result} of the output of the
     * tool call ({@code LLMHelper} sends the output; a tool message has no text of its own).
     */
    static String readToolResult(ChatMessage message) {
        Map<String, Object> output = message.getToolCalls().get(0).getOutput();
        Object result = output.get("result");
        return String.valueOf(result != null ? result : output);
    }

    @Test
    void noPrefillProviderStillSeesPriorToolTurns() throws Exception {
        String llmRef = "agent_llm";
        WorkflowModel workflow = loopWithOneToolTurn(llmRef, "alpha", "code-17");
        TaskModel currentLlm = loopIteration(llmRef, 2);

        ChatCompletion completion = new ChatCompletion();
        completion.setLlmProvider("anthropic");
        invokeGetHistory(providerMapper, workflow, currentLlm, completion);

        assertThat(completion.getMessages())
                .extracting(ChatMessage::getRole)
                .containsExactly(ChatMessage.Role.tool_call, ChatMessage.Role.tool);
        assertThat(readToolResult(completion.getMessages().get(1))).isEqualTo("code-17");
    }

    @Test
    void noPrefillProviderDropsTextOnlyPriorTurns() throws Exception {
        String llmRef = "agent_llm";
        TaskModel priorLlm = loopIteration(llmRef, 1);
        priorLlm.setStatus(TaskModel.Status.COMPLETED);
        priorLlm.setOutputData(Map.of("result", "I am done"));
        WorkflowModel workflow = new WorkflowModel();
        workflow.setTasks(List.of(priorLlm));

        ChatCompletion completion = new ChatCompletion();
        completion.setLlmProvider("anthropic");
        invokeGetHistory(providerMapper, workflow, loopIteration(llmRef, 2), completion);

        assertThat(completion.getMessages()).isEmpty();
    }

    @Test
    void noPrefillProviderKeepsEveryToolTurnInOrder() throws Exception {
        String llmRef = "agent_llm";
        TaskModel textReply = loopIteration(llmRef, 2);
        textReply.setStatus(TaskModel.Status.COMPLETED);
        textReply.setOutputData(Map.of("result", "Reading the next chunk"));
        List<TaskModel> tasks = new ArrayList<>(toolTurn(llmRef, 1, "chunk-1", "revenue 10"));
        tasks.add(textReply);
        tasks.addAll(toolTurn(llmRef, 3, "chunk-2", "revenue 12"));
        WorkflowModel workflow = new WorkflowModel();
        workflow.setTasks(tasks);

        ChatCompletion completion = new ChatCompletion();
        completion.setLlmProvider("anthropic");
        invokeGetHistory(providerMapper, workflow, loopIteration(llmRef, 4), completion);

        assertThat(completion.getMessages())
                .extracting(ChatMessage::getRole)
                .containsExactly(
                        ChatMessage.Role.tool_call,
                        ChatMessage.Role.tool,
                        ChatMessage.Role.tool_call,
                        ChatMessage.Role.tool);
        assertThat(readToolResult(completion.getMessages().get(1))).isEqualTo("revenue 10");
        assertThat(readToolResult(completion.getMessages().get(3))).isEqualTo("revenue 12");
    }

    @Test
    void priorTurnWhoseOutputIsNotAnLlmResponseBecomesPlainText() throws Exception {
        String llmRef = "agent_llm";
        TaskModel brokenTurn = brokenLoopTurn(llmRef);
        WorkflowModel workflow = new WorkflowModel();
        workflow.setTasks(List.of(brokenTurn));

        ChatCompletion completion = new ChatCompletion();
        completion.setLlmProvider("openai");
        invokeGetHistory(providerMapper, workflow, loopIteration(llmRef, 2), completion);

        assertThat(completion.getMessages()).hasSize(1);
        ChatMessage message = completion.getMessages().get(0);
        assertThat(message.getRole()).isEqualTo(ChatMessage.Role.assistant);
        assertThat(message.getMessage()).isEqualTo(String.valueOf(brokenTurn.getOutputData()));
    }

    @Test
    void noPrefillProviderDropsPriorTurnWhoseOutputIsNotAnLlmResponse() throws Exception {
        String llmRef = "agent_llm";
        WorkflowModel workflow = new WorkflowModel();
        workflow.setTasks(List.of(brokenLoopTurn(llmRef)));

        ChatCompletion completion = new ChatCompletion();
        completion.setLlmProvider("anthropic");
        invokeGetHistory(providerMapper, workflow, loopIteration(llmRef, 2), completion);

        assertThat(completion.getMessages()).isEmpty();
    }

    @Test
    void previousResponseIdDropsPriorToolTurns() throws Exception {
        String llmRef = "agent_llm";
        WorkflowModel workflow = loopWithOneToolTurn(llmRef, "alpha", "code-17");

        ChatCompletion completion = new ChatCompletion();
        completion.setLlmProvider("openai");
        completion.setPreviousResponseId("resp_123");
        invokeGetHistory(providerMapper, workflow, loopIteration(llmRef, 2), completion);

        assertThat(completion.getMessages()).isEmpty();
    }

    // ── Context condensation tests ─────────────────────────────────

    @Test
    void testCondenseHistory_belowThreshold_noOp() {
        List<ChatMessage> history = new ArrayList<>();
        history.add(new ChatMessage(ChatMessage.Role.assistant, "Hello"));
        history.add(new ChatMessage(ChatMessage.Role.assistant, "World"));

        List<ChatMessage> result = mapper.condenseHistory(history);

        assertThat(result).hasSize(2);
        assertThat(result).isEqualTo(history);
    }

    @Test
    void testCondenseHistory_aboveThreshold_condensed() {
        // Create 12 exchanges (well above RECENT_EXCHANGES_TO_KEEP=5)
        List<ChatMessage> history = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            history.add(new ChatMessage(ChatMessage.Role.assistant, "Response " + i));
        }

        List<ChatMessage> result = mapper.condenseHistory(history);

        // Should have: 1 summary + 5 recent exchanges
        assertThat(result).hasSize(6);
        // First message is the summary
        assertThat(result.get(0).getRole()).isEqualTo(ChatMessage.Role.assistant);
        assertThat(result.get(0).getMessage()).contains("[Earlier conversation condensed]");
        // Last 5 are the recent messages
        assertThat(result.get(1).getMessage()).isEqualTo("Response 7");
        assertThat(result.get(5).getMessage()).isEqualTo("Response 11");
    }

    @Test
    void testGroupExchanges_toolCallWithResponses() {
        List<ChatMessage> history = new ArrayList<>();

        // tool_call message
        ChatMessage toolCallMsg = new ChatMessage();
        toolCallMsg.setRole(ChatMessage.Role.tool_call);
        toolCallMsg.setToolCalls(
                List.of(ToolCall.builder().name("search").taskReferenceName("ref1").build()));
        history.add(toolCallMsg);

        // tool response
        history.add(
                new ChatMessage(
                        ChatMessage.Role.tool,
                        ToolCall.builder()
                                .name("search")
                                .output(Map.of("result", "found"))
                                .build()));

        // assistant text
        history.add(new ChatMessage(ChatMessage.Role.assistant, "Based on the search..."));

        var exchanges = mapper.groupExchanges(history);

        assertThat(exchanges).hasSize(2);
        assertThat(exchanges.get(0).type())
                .isEqualTo(AgentChatCompleteTaskMapper.ExchangeType.TOOL_EXCHANGE);
        assertThat(exchanges.get(0).messages()).hasSize(2); // tool_call + tool
        assertThat(exchanges.get(1).type())
                .isEqualTo(AgentChatCompleteTaskMapper.ExchangeType.ASSISTANT_TEXT);
        assertThat(exchanges.get(1).messages()).hasSize(1);
    }

    @Test
    void testGroupExchanges_toolCallResponsePairsNeverSplit() {
        List<ChatMessage> history = new ArrayList<>();

        // tool_call with 3 parallel tool calls
        ChatMessage toolCallMsg = new ChatMessage();
        toolCallMsg.setRole(ChatMessage.Role.tool_call);
        toolCallMsg.setToolCalls(
                List.of(
                        ToolCall.builder().name("tool_a").taskReferenceName("ref1").build(),
                        ToolCall.builder().name("tool_b").taskReferenceName("ref2").build(),
                        ToolCall.builder().name("tool_c").taskReferenceName("ref3").build()));
        history.add(toolCallMsg);

        // 3 tool responses
        history.add(
                new ChatMessage(
                        ChatMessage.Role.tool,
                        ToolCall.builder().name("tool_a").output(Map.of("r", "a")).build()));
        history.add(
                new ChatMessage(
                        ChatMessage.Role.tool,
                        ToolCall.builder().name("tool_b").output(Map.of("r", "b")).build()));
        history.add(
                new ChatMessage(
                        ChatMessage.Role.tool,
                        ToolCall.builder().name("tool_c").output(Map.of("r", "c")).build()));

        var exchanges = mapper.groupExchanges(history);

        // All 4 messages should be in ONE exchange
        assertThat(exchanges).hasSize(1);
        assertThat(exchanges.get(0).messages()).hasSize(4);
        assertThat(exchanges.get(0).type())
                .isEqualTo(AgentChatCompleteTaskMapper.ExchangeType.TOOL_EXCHANGE);
    }

    @Test
    void testBuildSummary_format() {
        List<AgentChatCompleteTaskMapper.Exchange> exchanges = new ArrayList<>();

        // A tool exchange
        ChatMessage toolCallMsg = new ChatMessage();
        toolCallMsg.setRole(ChatMessage.Role.tool_call);
        toolCallMsg.setToolCalls(
                List.of(ToolCall.builder().name("run_command").taskReferenceName("ref1").build()));
        ChatMessage toolResp =
                new ChatMessage(
                        ChatMessage.Role.tool,
                        ToolCall.builder()
                                .name("run_command")
                                .output(Map.of("status", "success"))
                                .build());
        exchanges.add(
                new AgentChatCompleteTaskMapper.Exchange(
                        List.of(toolCallMsg, toolResp),
                        AgentChatCompleteTaskMapper.ExchangeType.TOOL_EXCHANGE));

        // An assistant text exchange
        exchanges.add(
                new AgentChatCompleteTaskMapper.Exchange(
                        List.of(
                                new ChatMessage(
                                        ChatMessage.Role.assistant,
                                        "Task completed successfully.")),
                        AgentChatCompleteTaskMapper.ExchangeType.ASSISTANT_TEXT));

        String summary = mapper.buildSummary(exchanges);

        assertThat(summary).contains("[Earlier conversation condensed]");
        assertThat(summary).contains("run_command");
        assertThat(summary).contains("Task completed successfully.");
        assertThat(summary).contains("1 tool exchange(s)");
        assertThat(summary).contains("1 assistant response(s)");
    }

    @Test
    void testCondenseHistory_emptyHistory_noOp() {
        List<ChatMessage> result = mapper.condenseHistory(new ArrayList<>());
        assertThat(result).isEmpty();
    }

    @Test
    void testCondenseHistory_fewExchanges_noCondensation() {
        // Only 3 exchanges — below RECENT_EXCHANGES_TO_KEEP (5)
        List<ChatMessage> history = new ArrayList<>();
        history.add(new ChatMessage(ChatMessage.Role.assistant, "One"));
        history.add(new ChatMessage(ChatMessage.Role.assistant, "Two"));
        history.add(new ChatMessage(ChatMessage.Role.assistant, "Three"));

        List<ChatMessage> result = mapper.condenseHistory(history);

        assertThat(result).hasSize(3);
    }

    @Test
    void testTruncate() {
        assertThat(AgentChatCompleteTaskMapper.truncate("short", 10)).isEqualTo("short");
        assertThat(AgentChatCompleteTaskMapper.truncate("a long string here", 6))
                .isEqualTo("a long...");
        assertThat(AgentChatCompleteTaskMapper.truncate(null, 10)).isEqualTo("");
    }

    @Test
    void testSanitizeMessages_dropsBlankTextOnlyMessages() {
        ChatCompletion cc = new ChatCompletion();
        cc.getMessages().add(new ChatMessage(ChatMessage.Role.system, "You are helpful."));
        cc.getMessages().add(new ChatMessage(ChatMessage.Role.user, "   "));

        mapper.sanitizeMessages(cc);

        assertThat(cc.getMessages()).hasSize(1);
        assertThat(cc.getMessages().get(0).getRole()).isEqualTo(ChatMessage.Role.system);
    }

    @Test
    void testSanitizeMessages_keepsMediaOnlyUserMessage() {
        ChatCompletion cc = new ChatCompletion();
        ChatMessage user = new ChatMessage(ChatMessage.Role.user, "   ");
        user.setMedia(List.of("https://example.com/cat.png"));
        cc.getMessages().add(user);

        mapper.sanitizeMessages(cc);

        assertThat(cc.getMessages()).hasSize(1);
        assertThat(cc.getMessages().get(0).getRole()).isEqualTo(ChatMessage.Role.user);
        assertThat(cc.getMessages().get(0).getMessage()).isNull();
        assertThat(cc.getMessages().get(0).getMedia())
                .containsExactly("https://example.com/cat.png");
    }

    @Test
    void testValidateRunnableConversation_rejectsMissingUserInput() {
        ChatCompletion cc = new ChatCompletion();
        cc.getMessages().add(new ChatMessage(ChatMessage.Role.system, "You are helpful."));

        assertThatThrownBy(() -> mapper.validateRunnableConversation(cc))
                .isInstanceOf(com.netflix.conductor.core.exception.TerminateWorkflowException.class)
                .hasMessageContaining("No non-empty user prompt or media");
    }

    @Test
    void testValidateRunnableConversation_acceptsMediaOnlyUserInput() {
        ChatCompletion cc = new ChatCompletion();
        ChatMessage user = new ChatMessage(ChatMessage.Role.user, "");
        user.setMedia(List.of("https://example.com/cat.png"));
        cc.getMessages().add(user);

        assertThatCode(() -> mapper.validateRunnableConversation(cc)).doesNotThrowAnyException();
    }

    // ── Token limit detection tests ─────────────────────────────────

    @Test
    void testPreviousIterationHitTokenLimit_maxTokens() {
        WorkflowModel workflow = new WorkflowModel();
        List<TaskModel> tasks = new ArrayList<>();

        // Previous iteration completed with MAX_TOKENS
        TaskModel prevTask = new TaskModel();
        prevTask.setStatus(TaskModel.Status.COMPLETED);
        prevTask.setOutputData(Map.of("finishReason", "MAX_TOKENS"));
        WorkflowTask prevWfTask = new WorkflowTask();
        prevWfTask.setTaskReferenceName("llm_call");
        prevTask.setWorkflowTask(prevWfTask);
        tasks.add(prevTask);

        // Current task (being mapped, not yet terminal)
        TaskModel currentTask = new TaskModel();
        currentTask.setStatus(TaskModel.Status.SCHEDULED);
        WorkflowTask currentWfTask = new WorkflowTask();
        currentWfTask.setTaskReferenceName("llm_call");
        currentTask.setWorkflowTask(currentWfTask);
        tasks.add(currentTask);

        workflow.setTasks(tasks);

        assertThat(mapper.previousIterationHitTokenLimit(currentTask, workflow)).isTrue();
    }

    @Test
    void testPreviousIterationHitTokenLimit_skipsAFailedAttempt() {
        // On a retry, the failed attempt is the most recent task with the same reference.
        WorkflowModel workflow = new WorkflowModel();
        List<TaskModel> tasks = new ArrayList<>();

        TaskModel prevTask = new TaskModel();
        prevTask.setStatus(TaskModel.Status.COMPLETED);
        prevTask.setOutputData(Map.of("finishReason", "LENGTH"));
        WorkflowTask prevWfTask = new WorkflowTask();
        prevWfTask.setTaskReferenceName("llm_call");
        prevTask.setWorkflowTask(prevWfTask);
        tasks.add(prevTask);

        TaskModel failedAttempt = new TaskModel();
        failedAttempt.setStatus(TaskModel.Status.FAILED);
        failedAttempt.setOutputData(Map.of());
        WorkflowTask failedWfTask = new WorkflowTask();
        failedWfTask.setTaskReferenceName("llm_call");
        failedAttempt.setWorkflowTask(failedWfTask);
        tasks.add(failedAttempt);

        TaskModel currentTask = new TaskModel();
        currentTask.setStatus(TaskModel.Status.SCHEDULED);
        WorkflowTask currentWfTask = new WorkflowTask();
        currentWfTask.setTaskReferenceName("llm_call");
        currentTask.setWorkflowTask(currentWfTask);
        tasks.add(currentTask);

        workflow.setTasks(tasks);

        assertThat(mapper.previousIterationHitTokenLimit(currentTask, workflow)).isTrue();
    }

    @Test
    void testPreviousIterationHitTokenLimit_length() {
        WorkflowModel workflow = new WorkflowModel();
        List<TaskModel> tasks = new ArrayList<>();

        TaskModel prevTask = new TaskModel();
        prevTask.setStatus(TaskModel.Status.COMPLETED);
        prevTask.setOutputData(Map.of("finishReason", "LENGTH"));
        WorkflowTask prevWfTask = new WorkflowTask();
        prevWfTask.setTaskReferenceName("llm_call");
        prevTask.setWorkflowTask(prevWfTask);
        tasks.add(prevTask);

        TaskModel currentTask = new TaskModel();
        currentTask.setStatus(TaskModel.Status.SCHEDULED);
        WorkflowTask currentWfTask = new WorkflowTask();
        currentWfTask.setTaskReferenceName("llm_call");
        currentTask.setWorkflowTask(currentWfTask);
        tasks.add(currentTask);

        workflow.setTasks(tasks);

        assertThat(mapper.previousIterationHitTokenLimit(currentTask, workflow)).isTrue();
    }

    @Test
    void testPreviousIterationHitTokenLimit_normalStop() {
        WorkflowModel workflow = new WorkflowModel();
        List<TaskModel> tasks = new ArrayList<>();

        TaskModel prevTask = new TaskModel();
        prevTask.setStatus(TaskModel.Status.COMPLETED);
        prevTask.setOutputData(Map.of("finishReason", "STOP"));
        WorkflowTask prevWfTask = new WorkflowTask();
        prevWfTask.setTaskReferenceName("llm_call");
        prevTask.setWorkflowTask(prevWfTask);
        tasks.add(prevTask);

        TaskModel currentTask = new TaskModel();
        currentTask.setStatus(TaskModel.Status.SCHEDULED);
        WorkflowTask currentWfTask = new WorkflowTask();
        currentWfTask.setTaskReferenceName("llm_call");
        currentTask.setWorkflowTask(currentWfTask);
        tasks.add(currentTask);

        workflow.setTasks(tasks);

        assertThat(mapper.previousIterationHitTokenLimit(currentTask, workflow)).isFalse();
    }

    @Test
    void testPreviousIterationHitTokenLimit_firstIteration() {
        WorkflowModel workflow = new WorkflowModel();
        workflow.setTasks(new ArrayList<>());

        TaskModel currentTask = new TaskModel();
        currentTask.setStatus(TaskModel.Status.SCHEDULED);
        WorkflowTask currentWfTask = new WorkflowTask();
        currentWfTask.setTaskReferenceName("llm_call");
        currentTask.setWorkflowTask(currentWfTask);

        assertThat(mapper.previousIterationHitTokenLimit(currentTask, workflow)).isFalse();
    }

    @Test
    void testPreviousIterationHitTokenLimit_checksOnlyMostRecent() {
        WorkflowModel workflow = new WorkflowModel();
        List<TaskModel> tasks = new ArrayList<>();

        // Older iteration hit MAX_TOKENS
        TaskModel oldTask = new TaskModel();
        oldTask.setStatus(TaskModel.Status.COMPLETED);
        oldTask.setOutputData(Map.of("finishReason", "MAX_TOKENS"));
        WorkflowTask oldWfTask = new WorkflowTask();
        oldWfTask.setTaskReferenceName("llm_call");
        oldTask.setWorkflowTask(oldWfTask);
        tasks.add(oldTask);

        // Most recent iteration completed normally
        TaskModel recentTask = new TaskModel();
        recentTask.setStatus(TaskModel.Status.COMPLETED);
        recentTask.setOutputData(Map.of("finishReason", "STOP"));
        WorkflowTask recentWfTask = new WorkflowTask();
        recentWfTask.setTaskReferenceName("llm_call");
        recentTask.setWorkflowTask(recentWfTask);
        tasks.add(recentTask);

        // Current task
        TaskModel currentTask = new TaskModel();
        currentTask.setStatus(TaskModel.Status.SCHEDULED);
        WorkflowTask currentWfTask = new WorkflowTask();
        currentWfTask.setTaskReferenceName("llm_call");
        currentTask.setWorkflowTask(currentWfTask);
        tasks.add(currentTask);

        workflow.setTasks(tasks);

        // Most recent was STOP, not MAX_TOKENS — should be false
        assertThat(mapper.previousIterationHitTokenLimit(currentTask, workflow)).isFalse();
    }

    // ── Token estimation / proactive condensation tests ─────────────

    @Test
    void testEstimateTokenCount_messagesOnly() {
        ChatCompletion cc = new ChatCompletion();
        // 350 chars / 3.5 = 100 tokens
        cc.getMessages().add(new ChatMessage(ChatMessage.Role.assistant, "x".repeat(350)));

        int estimate = mapper.estimateTokenCount(cc);
        assertThat(estimate).isEqualTo(100);
    }

    @Test
    void testEstimateTokenCount_withInstructions() {
        ChatCompletion cc = new ChatCompletion();
        cc.setInstructions("y".repeat(175)); // 175 chars / 3.5 = 50 tokens
        cc.getMessages()
                .add(new ChatMessage(ChatMessage.Role.assistant, "x".repeat(350))); // 100 tokens

        int estimate = mapper.estimateTokenCount(cc);
        assertThat(estimate).isEqualTo(150);
    }

    @Test
    void testEstimateTokenCount_empty() {
        ChatCompletion cc = new ChatCompletion();
        assertThat(mapper.estimateTokenCount(cc)).isEqualTo(0);
    }

    @Test
    void testShouldCondenseProactively_belowThreshold() {
        ChatCompletion cc = new ChatCompletion();
        cc.getMessages()
                .add(
                        new ChatMessage(
                                ChatMessage.Role.assistant,
                                "x".repeat(400))); // ~114 tokens at 3.5 c/t
        // 128K context window, 0 maxTokens, 75% threshold = 96K. 114 tokens << 96K
        assertThat(mapper.shouldCondenseProactively(cc, 128_000, 0)).isFalse();
    }

    @Test
    void testShouldCondenseProactively_aboveThreshold() {
        ChatCompletion cc = new ChatCompletion();
        // 500K chars / 3.5 = ~142K tokens. Input budget = 128K. 142K > 128K → should condense
        cc.getMessages().add(new ChatMessage(ChatMessage.Role.assistant, "x".repeat(500_000)));
        assertThat(mapper.shouldCondenseProactively(cc, 128_000, 0)).isTrue();
    }

    @Test
    void testShouldCondenseProactively_exactlyAtBudget() {
        ChatCompletion cc = new ChatCompletion();
        // 128K tokens * 3.5 chars/token = 448K chars. Exactly at budget → should NOT condense
        // (strict >)
        cc.getMessages().add(new ChatMessage(ChatMessage.Role.assistant, "x".repeat(448_000)));
        assertThat(mapper.shouldCondenseProactively(cc, 128_000, 0)).isFalse();

        // One token over budget → should condense
        ChatCompletion cc2 = new ChatCompletion();
        cc2.getMessages()
                .add(
                        new ChatMessage(
                                ChatMessage.Role.assistant,
                                "x".repeat(448_004))); // +4 chars = +1 token
        assertThat(mapper.shouldCondenseProactively(cc2, 128_000, 0)).isTrue();
    }

    @Test
    void testShouldCondenseProactively_accountsForMaxTokens() {
        ChatCompletion cc = new ChatCompletion();
        // 200K chars / 3.5 = ~57K tokens. Input budget = 200K - 60K = 140K.
        // 57K < 140K → should NOT condense
        cc.getMessages().add(new ChatMessage(ChatMessage.Role.assistant, "x".repeat(200_000)));
        assertThat(mapper.shouldCondenseProactively(cc, 200_000, 60_000)).isFalse();

        // 600K chars / 3.5 = ~171K tokens. Input budget = 200K - 60K = 140K.
        // 171K > 140K → should condense
        ChatCompletion cc2 = new ChatCompletion();
        cc2.getMessages().add(new ChatMessage(ChatMessage.Role.assistant, "x".repeat(600_000)));
        assertThat(mapper.shouldCondenseProactively(cc2, 200_000, 60_000)).isTrue();
    }

    // ── Multi-round condensation tests ───────────────────────────────

    /**
     * Verifies that condensation can be applied three times in succession.
     *
     * <p>Simulates the server-side loop: 1. Agent accumulates many exchanges → condensation 1 fires
     * 2. Agent continues, accumulates more → condensation 2 fires 3. Agent continues again →
     * condensation 3 fires
     *
     * <p>Each round: feed condensed output + 10 new messages back into condenseHistory().
     */
    @Test
    void testCondensation_threeCycles() {
        // ── Round 1: 12 exchanges ──────────────────────────────────────────────
        List<ChatMessage> history1 = buildToolExchanges(12);
        List<ChatMessage> after1 = mapper.condenseHistory(history1);

        // 1 summary + 5 recent exchanges (2 msgs each) = 11
        assertThat(after1.get(0).getMessage()).contains("[Earlier conversation condensed]");
        assertThat(after1.get(0).getMessage()).contains("7 tool exchange(s)"); // 12 - 5 condensed
        int sizeAfter1 = after1.size();
        assertThat(sizeAfter1).isLessThan(history1.size());

        // ── Round 2: condensed output + 10 new exchanges ──────────────────────
        List<ChatMessage> history2 = new ArrayList<>(after1);
        history2.addAll(buildToolExchanges(10));
        List<ChatMessage> after2 = mapper.condenseHistory(history2);

        assertThat(after2.get(0).getMessage()).contains("[Earlier conversation condensed]");
        assertThat(after2.size()).isLessThan(history2.size());

        // ── Round 3: condensed output + 10 more new exchanges ─────────────────
        List<ChatMessage> history3 = new ArrayList<>(after2);
        history3.addAll(buildToolExchanges(10));
        List<ChatMessage> after3 = mapper.condenseHistory(history3);

        assertThat(after3.get(0).getMessage()).contains("[Earlier conversation condensed]");
        assertThat(after3.size()).isLessThan(history3.size());
        // Three consecutive condensation cycles must always converge to ≤ keepRecent exchanges +
        // summary
        assertThat(after3.size())
                .isLessThanOrEqualTo(1 + 5 * 2); // summary + 5 tool exchanges (2 msgs each)
    }

    @Test
    void testCondensation_recentExchangesConfigurable() {
        // Reconfigure to keep only 2 exchanges instead of 5
        mapper.setRecentExchangesToKeep(2);

        List<ChatMessage> history = buildToolExchanges(10); // 10 exchanges
        List<ChatMessage> result = mapper.condenseHistory(history);

        // Should keep: 1 summary + 2 recent exchanges (2 msgs each) = 5
        assertThat(result.get(0).getMessage()).contains("[Earlier conversation condensed]");
        assertThat(result.get(0).getMessage()).contains("8 tool exchange(s)"); // 10 - 2 condensed
        assertThat(result.size()).isEqualTo(5); // 1 summary + 2 * 2
    }

    @Test
    void testCondensation_stillOverBudgetAfterCondensation() {
        // Even after condensing to 5 recent exchanges, a tiny context window
        // may still be over budget. shouldCondenseProactively returns true for both
        // the large and the condensed version — the post-condensation warning path.
        ChatCompletion large = new ChatCompletion();
        large.getMessages().addAll(buildToolExchanges(30)); // very large history

        // Extremely small context window — 200 tokens
        assertThat(mapper.shouldCondenseProactively(large, 200, 0)).isTrue();

        // Even after condensation, the 5 kept exchanges would still exceed 200 tokens
        List<ChatMessage> condensed = mapper.condenseHistory(large.getMessages());
        ChatCompletion afterCondensation = new ChatCompletion();
        afterCondensation.getMessages().addAll(condensed);
        assertThat(mapper.shouldCondenseProactively(afterCondensation, 200, 0)).isTrue();
    }

    // ── Helpers ──────────────────────────────────────────────────────

    /**
     * Build {@code n} tool exchanges (tool_call + tool_result message pairs), each with a ~300-char
     * tool output to simulate realistic context growth.
     */
    private List<ChatMessage> buildToolExchanges(int n) {
        List<ChatMessage> messages = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            ChatMessage toolCallMsg = new ChatMessage();
            toolCallMsg.setRole(ChatMessage.Role.tool_call);
            toolCallMsg.setToolCalls(
                    List.of(
                            ToolCall.builder()
                                    .name("search")
                                    .taskReferenceName("search_" + i)
                                    .build()));
            messages.add(toolCallMsg);

            String output =
                    "Search result for query " + i + ": " + "x".repeat(280); // ~300 chars total
            messages.add(
                    new ChatMessage(
                            ChatMessage.Role.tool,
                            ToolCall.builder()
                                    .name("search")
                                    .output(Map.of("result", output))
                                    .build()));
        }
        return messages;
    }

    private WorkflowTask workflowTask(String referenceName) {
        WorkflowTask task = new WorkflowTask();
        task.setTaskReferenceName(referenceName);
        return task;
    }

    // Use reflection to test private methods
    @SuppressWarnings("unchecked")
    private Map<String, Object> invokeExtractResult(Map<String, Object> outputData)
            throws Exception {
        Method method =
                AgentChatCompleteTaskMapper.class.getDeclaredMethod(
                        "extractSubWorkflowResult", Map.class);
        method.setAccessible(true);
        return (Map<String, Object>) method.invoke(mapper, outputData);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> invokeExtractInput(Map<String, Object> inputData) throws Exception {
        Method method =
                AgentChatCompleteTaskMapper.class.getDeclaredMethod(
                        "extractSubWorkflowInput", Map.class);
        method.setAccessible(true);
        return (Map<String, Object>) method.invoke(mapper, inputData);
    }

    /** One DO_WHILE iteration of the agent's LLM task. */
    private TaskModel loopIteration(String llmRef, int iteration) {
        TaskModel llm = new TaskModel();
        WorkflowTask task = workflowTask(llmRef);
        task.setType("LLM_CHAT_COMPLETE");
        llm.setWorkflowTask(task);
        llm.setTaskType("LLM_CHAT_COMPLETE");
        llm.setIteration(iteration);
        return llm;
    }

    /** Iteration 1 of the LLM task, with an output that does not convert to an LLM response. */
    private TaskModel brokenLoopTurn(String llmRef) {
        TaskModel turn = loopIteration(llmRef, 1);
        turn.setStatus(TaskModel.Status.COMPLETED);
        turn.setOutputData(Map.of("toolCalls", "not a list of tool calls"));
        return turn;
    }

    /** Iteration 1 called {@code lookup(key)} through a dynamic fork and got {@code result}. */
    private WorkflowModel loopWithOneToolTurn(String llmRef, String key, String result) {
        WorkflowModel workflow = new WorkflowModel();
        workflow.setTasks(toolTurn(llmRef, 1, key, result));
        return workflow;
    }

    /** The LLM task of {@code iteration} and the dynamic-fork tool task it dispatched. */
    private List<TaskModel> toolTurn(String llmRef, int iteration, String key, String result) {
        String callRef = "toolu_" + iteration;
        TaskModel priorLlm = loopIteration(llmRef, iteration);
        priorLlm.setStatus(TaskModel.Status.COMPLETED);
        priorLlm.setOutputData(
                Map.of(
                        "toolCalls",
                        List.of(
                                Map.of(
                                        "name",
                                        "lookup",
                                        "taskReferenceName",
                                        callRef,
                                        "type",
                                        "SIMPLE",
                                        "inputParameters",
                                        Map.of("key", key)))));

        TaskModel tool = new TaskModel();
        tool.setWorkflowTask(workflowTask(callRef + "_0"));
        tool.setTaskType("SIMPLE");
        tool.setTaskDefName("lookup");
        tool.setIteration(iteration);
        tool.setStatus(TaskModel.Status.COMPLETED);
        tool.setInputData(Map.of("key", key));
        tool.setOutputData(Map.of("result", result));
        return List.of(priorLlm, tool);
    }

    private static AIModelProvider realProviders() {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources()
                .addFirst(
                        new MapPropertySource(
                                "test",
                                Map.of("conductor.file-storage.parentDir", payloadDir.toString())));
        OkHttpClient httpClient = new OkHttpClient();
        return new AIModelProvider(
                List.of(
                        new AnthropicConfiguration("test-key", null, null, null, null, httpClient),
                        new OpenAIConfiguration("test-key", null, null, httpClient)),
                env);
    }

    private void invokeGetHistory(
            WorkflowModel workflow, TaskModel currentLlm, ChatCompletion completion)
            throws Exception {
        invokeGetHistory(mapper, workflow, currentLlm, completion);
    }

    private static void invokeGetHistory(
            AgentChatCompleteTaskMapper mapper,
            WorkflowModel workflow,
            TaskModel currentLlm,
            ChatCompletion completion)
            throws Exception {
        Method method =
                AgentChatCompleteTaskMapper.class.getDeclaredMethod(
                        "getHistory", WorkflowModel.class, TaskModel.class, ChatCompletion.class);
        method.setAccessible(true);
        method.invoke(mapper, workflow, currentLlm, completion);
    }

    /** A tool result that a tool result guardrail replaced reaches the model as the replacement. */
    @Test
    void replacedToolResultReachesTheModelInsteadOfTheToolOutput() throws Exception {
        TaskModel priorLlm = new TaskModel();
        WorkflowTask priorLlmTask = workflowTask("agent_llm");
        priorLlmTask.setType("LLM_CHAT_COMPLETE");
        priorLlm.setWorkflowTask(priorLlmTask);
        priorLlm.setTaskType("LLM_CHAT_COMPLETE");
        priorLlm.setStatus(TaskModel.Status.COMPLETED);
        priorLlm.setIteration(1);
        priorLlm.setOutputData(
                Map.of(
                        "toolCalls",
                        List.of(
                                Map.of(
                                        "name",
                                        "customers",
                                        "taskReferenceName",
                                        "toolu_abc",
                                        "type",
                                        "SIMPLE",
                                        "inputParameters",
                                        Map.of("id", "c1")))));

        TaskModel tool = new TaskModel();
        tool.setWorkflowTask(workflowTask("toolu_abc_0"));
        tool.setReferenceTaskName("toolu_abc_0__1");
        tool.setTaskType("SIMPLE");
        tool.setTaskDefName("customers");
        tool.setStatus(TaskModel.Status.COMPLETED);
        tool.setOutputData(Map.of("result", "customer ssn 123-45-6789"));

        // The decision task names the replaced result. The mapper works out the text that replaced
        // it by reference: from the JOIN output and the verdict of the guardrail (CCOR-13900).
        priorLlm.setReferenceTaskName("agent_llm__1");
        TaskModel join =
                completedTask(
                        "agent_fork_join__1",
                        Map.of("toolu_abc_0__1", Map.of("result", "customer ssn 123-45-6789")));
        TaskModel verdict =
                completedTask(
                        "agent_customers_result_regex_guardrail_redact__1",
                        Map.of("result", fix("customer ssn [REDACTED]")));
        Location calls = new Location("agent_llm", "toolCalls");
        Location results = new Location("agent_fork_join", "");
        TaskModel apply =
                completedTask(
                        "agent_apply_tool_results__1",
                        Map.of(
                                "result",
                                Map.of(
                                        ToolResultDecisionTask.REPLACED_RESULTS,
                                        List.of("toolu_abc_0__1"))));
        apply.setTaskType(ToolResultDecisionTask.TASK_TYPE);
        apply.setInputData(
                Map.of(
                        ToolResultDecisionTask.DECISION,
                        new ToolResultDecision.Input(
                                        calls,
                                        results,
                                        List.of(
                                                new Pipeline(
                                                        CheckPoint.RESULTS,
                                                        "customers",
                                                        calls,
                                                        results,
                                                        List.of(
                                                                new Check(
                                                                        new Location(
                                                                                "agent_customers_result_regex_guardrail_redact",
                                                                                "result"),
                                                                        null)))))
                                .toInput()));

        WorkflowModel workflow = new WorkflowModel();
        workflow.setTasks(List.of(priorLlm, tool, join, verdict, apply));
        // As the engine resolved the input of the decision task when it scheduled it.
        apply.setInputData(ResolvedInputs.resolve(apply.getInputData(), workflow));
        TaskModel currentLlm = new TaskModel();
        currentLlm.setWorkflowTask(workflowTask("agent_llm"));

        ChatCompletion completion = new ChatCompletion();
        invokeGetHistory(workflow, currentLlm, completion);

        assertThat(completion.getMessages())
                .filteredOn(m -> m.getRole() == ChatMessage.Role.tool)
                .singleElement()
                .satisfies(m -> assertThat(readToolResult(m)).isEqualTo("customer ssn [REDACTED]"));
        assertThat(String.valueOf(completion.getMessages())).doesNotContain("123-45-6789");
    }

    /** After a guardrail fixed a call, the model sees the arguments that ran, not its own. */
    @Test
    void fixedToolCallShowsTheArgumentsThatRan() throws Exception {
        TaskModel priorLlm = new TaskModel();
        WorkflowTask priorLlmTask = workflowTask("agent_llm");
        priorLlmTask.setType("LLM_CHAT_COMPLETE");
        priorLlm.setWorkflowTask(priorLlmTask);
        priorLlm.setTaskType("LLM_CHAT_COMPLETE");
        priorLlm.setStatus(TaskModel.Status.COMPLETED);
        priorLlm.setIteration(1);
        priorLlm.setOutputData(
                Map.of(
                        "toolCalls",
                        List.of(
                                Map.of(
                                        "name",
                                        "mailer",
                                        "taskReferenceName",
                                        "toolu_abc",
                                        "type",
                                        "SIMPLE",
                                        "inputParameters",
                                        Map.of("body", "ssn 123-45-6789")))));

        // The decision task names the fixed call. The mapper works out the arguments that ran by
        // reference: from the calls of the model and the verdict of the guardrail (CCOR-13900).
        priorLlm.setReferenceTaskName("agent_llm__1");
        TaskModel verdict =
                completedTask(
                        "agent_mailer_tool_regex_guardrail_pii__1",
                        Map.of(
                                "result",
                                fix("Tool: mailer\nArguments: {\"body\":\"ssn [SSN]\"}\n---")));
        Location calls = new Location("agent_llm", "toolCalls");
        TaskModel resolve =
                completedTask(
                        "agent_resolve_tool_calls__1",
                        Map.of(
                                "result",
                                Map.of(
                                        "run",
                                        true,
                                        ToolCallDecisionTask.FIXED_CALLS,
                                        List.of("toolu_abc"))));
        resolve.setTaskType(ToolCallDecisionTask.TASK_TYPE);
        resolve.setInputData(
                Map.of(
                        ToolCallDecisionTask.DECISION,
                        new ToolCallDecision.Input(
                                        calls,
                                        List.of(
                                                new Pipeline(
                                                        CheckPoint.CALLS,
                                                        "mailer",
                                                        calls,
                                                        null,
                                                        List.of(
                                                                new Check(
                                                                        new Location(
                                                                                "agent_mailer_tool_regex_guardrail_pii",
                                                                                "result"),
                                                                        null)))))
                                .toInput()));

        TaskModel tool = new TaskModel();
        tool.setWorkflowTask(workflowTask("toolu_abc_0"));
        tool.setReferenceTaskName("toolu_abc_0__1");
        tool.setTaskType("SIMPLE");
        tool.setTaskDefName("mailer");
        tool.setStatus(TaskModel.Status.COMPLETED);
        tool.setIteration(1);
        tool.setInputData(Map.of("body", "ssn [SSN]"));
        tool.setOutputData(Map.of("result", "sent"));

        WorkflowModel workflow = new WorkflowModel();
        workflow.setTasks(List.of(priorLlm, verdict, resolve, tool));
        // As the engine resolved the input of the decision task when it scheduled it.
        resolve.setInputData(ResolvedInputs.resolve(resolve.getInputData(), workflow));
        TaskModel currentLlm = new TaskModel();
        currentLlm.setWorkflowTask(workflowTask("agent_llm"));

        ChatCompletion completion = new ChatCompletion();
        invokeGetHistory(workflow, currentLlm, completion);

        ChatMessage call =
                completion.getMessages().stream()
                        .filter(m -> m.getRole() == ChatMessage.Role.tool_call)
                        .findFirst()
                        .orElseThrow();
        assertThat(call.getToolCalls())
                .singleElement()
                .satisfies(
                        c -> assertThat(c.getInputParameters()).containsEntry("body", "ssn [SSN]"));
        String noted = "[A guardrail changed the arguments of this call before it ran.]\nsent";
        assertThat(completion.getMessages())
                .filteredOn(m -> m.getRole() == ChatMessage.Role.tool)
                .singleElement()
                .satisfies(
                        m -> {
                            assertThat(readToolResult(m)).isEqualTo(noted);
                            // The provider gets the output of the tool call, not the message
                            // text (LLMHelper), so the note must be in the output.
                            assertThat(m.getToolCalls())
                                    .singleElement()
                                    .satisfies(
                                            c ->
                                                    assertThat(c.getOutput())
                                                            .containsEntry("result", noted));
                        });
        assertThat(String.valueOf(completion.getMessages())).doesNotContain("123-45-6789");
    }

    /** A blocked call shows as a call without its arguments, with a result that says why. */
    @Test
    void blockedToolCallShowsAsAToolResultWithoutItsArguments() throws Exception {
        String blockedText =
                "[A guardrail blocked this call, so it did not run: no_sql: no destructive SQL."
                        + " Call the tool again with arguments that comply, or answer without it.]";
        TaskModel priorLlm =
                llmTurn(
                        1,
                        toolCallOf("db", "toolu_db", Map.of("q", "DROP TABLE users")),
                        toolCallOf("search", "toolu_search", Map.of("q", "news")));
        TaskModel resolve = resolveTurn(1, Map.of("toolu_db", blockedText));
        TaskModel search = toolTask("toolu_search", "search", 1, Map.of("q", "news"), "3 stories");

        WorkflowModel workflow = new WorkflowModel();
        workflow.setTasks(List.of(priorLlm, resolve, search));
        TaskModel currentLlm = new TaskModel();
        currentLlm.setWorkflowTask(workflowTask("agent_llm"));

        ChatCompletion completion = new ChatCompletion();
        invokeGetHistory(workflow, currentLlm, completion);

        ChatMessage calls =
                completion.getMessages().stream()
                        .filter(m -> m.getRole() == ChatMessage.Role.tool_call)
                        .findFirst()
                        .orElseThrow();
        assertThat(calls.getToolCalls())
                .extracting(ToolCall::getName)
                .containsExactly("db", "search");
        assertThat(calls.getToolCalls().get(0).getInputParameters()).isEmpty();
        assertThat(completion.getMessages())
                .filteredOn(m -> m.getRole() == ChatMessage.Role.tool)
                .extracting(AgentChatCompleteTaskMapperTest::readToolResult)
                .containsExactly(blockedText, "3 stories");
        assertThat(completion.getMessages()).noneMatch(m -> m.getRole() == ChatMessage.Role.user);
        assertThat(String.valueOf(completion.getMessages())).doesNotContain("DROP TABLE");
    }

    /**
     * A blocked call is not answered by the task of an earlier call with the same reference: no
     * task ran for it in its own turn.
     */
    @Test
    void blockedToolCallIsNotAnsweredByATaskOfAnEarlierTurn() throws Exception {
        String blockedText = "[A guardrail blocked this call, so it did not run: no_sql.]";
        TaskModel firstTurn = llmTurn(1, toolCallOf("db", "call_1", Map.of("q", "SELECT 1")));
        TaskModel firstRun = toolTask("call_1", "db", 1, Map.of("q", "SELECT 1"), "1 row");
        TaskModel secondTurn =
                llmTurn(2, toolCallOf("db", "call_1", Map.of("q", "DROP TABLE users")));
        TaskModel secondResolve = resolveTurn(2, Map.of("call_1", blockedText));

        WorkflowModel workflow = new WorkflowModel();
        workflow.setTasks(List.of(firstTurn, firstRun, secondTurn, secondResolve));
        TaskModel currentLlm = new TaskModel();
        currentLlm.setWorkflowTask(workflowTask("agent_llm"));

        ChatCompletion completion = new ChatCompletion();
        invokeGetHistory(workflow, currentLlm, completion);

        assertThat(completion.getMessages())
                .filteredOn(m -> m.getRole() == ChatMessage.Role.tool)
                .extracting(AgentChatCompleteTaskMapperTest::readToolResult)
                .containsExactly("1 row", blockedText);
    }

    /** A completed turn of the agent's LLM task with these tool calls. */
    @SafeVarargs
    private TaskModel llmTurn(int iteration, Map<String, Object>... toolCalls) {
        WorkflowTask llm = workflowTask("agent_llm");
        llm.setType("LLM_CHAT_COMPLETE");
        TaskModel task = new TaskModel();
        task.setWorkflowTask(llm);
        task.setTaskType("LLM_CHAT_COMPLETE");
        task.setStatus(TaskModel.Status.COMPLETED);
        task.setIteration(iteration);
        task.setOutputData(Map.of("toolCalls", List.of(toolCalls)));
        return task;
    }

    private static Map<String, Object> toolCallOf(
            String name, String reference, Map<String, Object> arguments) {
        return Map.of(
                "name", name,
                "taskReferenceName", reference,
                "type", "SIMPLE",
                "inputParameters", arguments);
    }

    /**
     * A result that the decision task replaced never reaches the model as it was, also when its
     * replacement cannot be worked out (here: the verdict of the guardrail is gone).
     */
    @Test
    void replacedResultWithoutItsReplacementNeverShowsAsItWas() throws Exception {
        TaskModel priorLlm =
                completedTask(
                        "agent_llm__1",
                        Map.of(
                                "toolCalls",
                                List.of(toolCallOf("customers", "toolu_abc", Map.of("id", "c1")))));
        priorLlm.setWorkflowTask(workflowTask("agent_llm"));
        priorLlm.getWorkflowTask().setType("LLM_CHAT_COMPLETE");
        priorLlm.setTaskType("LLM_CHAT_COMPLETE");
        TaskModel tool = completedTask("toolu_abc_0__1", Map.of("result", "ssn 123-45-6789"));
        tool.setWorkflowTask(workflowTask("toolu_abc_0"));
        tool.setTaskType("SIMPLE");
        tool.setTaskDefName("customers");
        TaskModel apply =
                completedTask(
                        "agent_apply_tool_results__1",
                        Map.of(
                                "result",
                                Map.of(
                                        ToolResultDecisionTask.REPLACED_RESULTS,
                                        List.of("toolu_abc_0__1"))));
        apply.setTaskType(ToolResultDecisionTask.TASK_TYPE);
        apply.setInputData(Map.of(ToolResultDecisionTask.DECISION, Map.of()));

        WorkflowModel workflow = new WorkflowModel();
        workflow.setTasks(List.of(priorLlm, tool, apply));
        TaskModel currentLlm = new TaskModel();
        currentLlm.setWorkflowTask(workflowTask("agent_llm"));

        ChatCompletion completion = new ChatCompletion();
        invokeGetHistory(workflow, currentLlm, completion);

        assertThat(String.valueOf(completion.getMessages()))
                .doesNotContain("123-45-6789")
                .contains("[A guardrail replaced this result.]");
    }

    /** A completed task of loop iteration 1 with the reference name {@code ref}. */
    private TaskModel completedTask(String ref, Map<String, Object> output) {
        TaskModel task = new TaskModel();
        task.setWorkflowTask(workflowTask(ref.replaceAll("__[0-9]+$", "")));
        task.setReferenceTaskName(ref);
        task.setTaskType("INLINE");
        task.setStatus(TaskModel.Status.COMPLETED);
        task.setIteration(1);
        task.setOutputData(new HashMap<>(output));
        return task;
    }

    /** The verdict of a guardrail that fixed its content. */
    private static Map<String, Object> fix(String fixedOutput) {
        return Map.of("passed", false, "on_fail", "fix", "fixed_output", fixedOutput);
    }

    /** The task that resolves the tool calls of a turn, with the calls a guardrail blocked. */
    private TaskModel resolveTurn(int iteration, Map<String, Object> blockedCalls) {
        TaskModel task = new TaskModel();
        task.setWorkflowTask(workflowTask("agent_resolve_tool_calls"));
        task.setTaskType(ToolCallDecisionTask.TASK_TYPE);
        task.setStatus(TaskModel.Status.COMPLETED);
        task.setIteration(iteration);
        task.setOutputData(Map.of("result", Map.of("_blocked_calls", blockedCalls)));
        return task;
    }

    /** The dynamic fork task of the call {@code reference} in loop iteration {@code iteration}. */
    private TaskModel toolTask(
            String reference,
            String tool,
            int iteration,
            Map<String, Object> input,
            String result) {
        TaskModel task = new TaskModel();
        task.setWorkflowTask(workflowTask(reference + "_0"));
        task.setReferenceTaskName(reference + "_0__" + iteration);
        task.setTaskType("SIMPLE");
        task.setTaskDefName(tool);
        task.setStatus(TaskModel.Status.COMPLETED);
        task.setIteration(iteration);
        task.setInputData(input);
        task.setOutputData(Map.of("result", result));
        return task;
    }

    @Test
    void fixedCallNoteGoesInFrontOfATextResult() {
        assertThat(AgentChatCompleteTaskMapper.withFixedCallNote(Map.of("result", "sent", "id", 7)))
                .containsExactly(
                        Map.entry("result", AgentChatCompleteTaskMapper.FIXED_CALL_NOTE + "sent"),
                        Map.entry("id", 7));
    }

    @Test
    void fixedCallNoteKeepsAResultThatIsNotText() {
        assertThat(
                        AgentChatCompleteTaskMapper.withFixedCallNote(
                                Map.of("result", Map.of("rows", 2))))
                .containsExactly(
                        Map.entry(
                                "guardrail_note",
                                "[A guardrail changed the arguments of this call before it ran.]"),
                        Map.entry("result", Map.of("rows", 2)));
    }

    @Test
    void fixedCallNoteIsTheResultOfAnEmptyOutput() {
        assertThat(AgentChatCompleteTaskMapper.withFixedCallNote(Map.of()))
                .containsExactly(
                        Map.entry(
                                "result",
                                "[A guardrail changed the arguments of this call before it ran.]"));
    }
}
