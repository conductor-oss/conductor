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
package org.conductoross.conductor.ai;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.conductoross.conductor.ai.model.ChatCompletion;
import org.conductoross.conductor.ai.model.ChatMessage;
import org.conductoross.conductor.ai.model.LLMResponse;
import org.conductoross.conductor.ai.tasks.mapper.ChatCompleteTaskMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.core.execution.mapper.TaskMapperContext;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * LLM-layer defects found while running the JavaScript SDK guardrail suite (suite 17) against a
 * local server. Each test asserts the correct behavior. On {@code main} every test here fails; with
 * #2049 every test passes.
 */
class LLMDefectsTest {

    /**
     * #2007: a tool result is a valid last message for every provider. A "Please continue where you
     * left off." prompt after it reads as a new user request, and models then call the tool again
     * with that text.
     */
    @Test
    void nothingIsAppendedAfterAToolResult() {
        List<Message> messages = new ArrayList<>();
        messages.add(new UserMessage("Fetch the order"));
        messages.add(
                ToolResponseMessage.builder()
                        .responses(
                                List.of(
                                        new ToolResponseMessage.ToolResponse(
                                                "call_1", "fetch", "ORDER-42")))
                        .build());

        LLMHelper.ensureLastMessageIsFromUser(messages);

        assertThat(messages).hasSize(2);
        assertThat(messages.getLast()).isInstanceOf(ToolResponseMessage.class);
    }

    /**
     * #2024: a JSON-output call whose messages do not ask for JSON, as the input of a retried task
     * is (it comes from the workflow definition, without the message that the history mapper
     * added). The request to the provider must still ask for JSON: OpenAI's JSON mode rejects a
     * request without the word "json" (HTTP 400).
     */
    @Test
    void jsonOutputCallWithoutJsonInItsMessagesStillAsksForJson() {
        LLMHelperChatCompleteTest.StagedChatModel model =
                new LLMHelperChatCompleteTest.StagedChatModel();
        model.stage(
                new ChatResponse(
                        List.of(
                                new Generation(
                                        new AssistantMessage("{\"passed\": true}"),
                                        ChatGenerationMetadata.builder()
                                                .finishReason("stop")
                                                .build())),
                        ChatResponseMetadata.builder().usage(new DefaultUsage(1, 1, 2)).build()));
        ChatCompletion call = new ChatCompletion();
        call.setLlmProvider("fake");
        call.setModel("fake-1");
        call.setJsonOutput(true);
        call.getMessages()
                .add(
                        new ChatMessage(
                                ChatMessage.Role.system,
                                "Decide if the content follows the policy."));
        call.getMessages().add(new ChatMessage(ChatMessage.Role.user, "Content: hello"));
        Task task = new Task();
        task.setTaskId("t-json-1");

        new LLMHelper(null, new ArrayList<>())
                .chatComplete(
                        task,
                        new LLMHelperChatCompleteTest.FakeAIModel(model),
                        call,
                        null,
                        x -> {});

        List<Message> sent = model.lastPrompt.getInstructions();
        assertThat(sent)
                .as("the request must ask for JSON")
                .anyMatch(
                        m ->
                                m.getText() != null
                                        && m.getText().toLowerCase(Locale.ROOT).contains("json"));
    }

    /**
     * A JSON-output reply with the JSON in a code fence and text after the fence must parse.
     * claude-haiku-4-5 writes such replies as an LLM guardrail judge.
     */
    @Test
    void chatComplete_jsonOutputInAFenceFollowedByText_parsesTheFencedJson() {
        LLMResponse out =
                chatCompleteJson(
                        "```json\n{\n  \"passed\": false,\n  \"reason\": \"states a price\"\n}\n```"
                                + "\n\n**Note on your meta-question:** I appreciate you"
                                + " highlighting the apparent conflict.",
                        "Judge this, as json.");

        assertThat(out.getResult())
                .as("the JSON in the fence must parse; result was: %s", out.getResult())
                .isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) out.getResult()).get("passed")).isEqualTo(false);
    }

    /** A JSON-output reply in a code fence without a language tag must parse. */
    @Test
    void chatComplete_jsonOutputInAFenceWithoutALanguage_parsesIt() {
        LLMResponse out = chatCompleteJson("```\n{\"k\":2}\n```", "Return json in a fence.");

        assertThat(out.getResult())
                .as("fenced JSON must parse; result was: %s", out.getResult())
                .isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) out.getResult()).get("k")).isEqualTo(2);
    }

    /**
     * Review of #2049, item 13: a model can write a sentence before the fence. The call fails on
     * that sentence, and a retry gets the same reply. Fixed in #2076.
     */
    @Test
    void chatComplete_jsonOutputWithTextBeforeTheFence_parsesTheFencedJson() {
        LLMResponse out =
                chatCompleteJson(
                        "Sure.\n```json\n{\"passed\":false,\"reason\":\"x\"}\n```",
                        "Judge this, as json.");

        assertThat(out.getResult())
                .as("fenced JSON must parse; result was: %s", out.getResult())
                .isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) out.getResult()).get("passed")).isEqualTo(false);
    }

    /** As above, with a note after the fence too. Fixed in #2076. */
    @Test
    void chatComplete_jsonOutputWithTextBeforeAndAfterTheFence_parsesTheFencedJson() {
        LLMResponse out =
                chatCompleteJson(
                        "Here is my verdict:\n```\n{\"passed\":true}\n```\nI hope this helps.",
                        "Judge this, as json.");

        assertThat(out.getResult())
                .as("fenced JSON must parse; result was: %s", out.getResult())
                .isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) out.getResult()).get("passed")).isEqualTo(true);
    }

    /**
     * E2 (fixed by #2049, from #2054): an LLM attempt that failed is not a turn. When the server
     * maps the retry, the history has the earlier answer and not the text of the failed attempt.
     */
    @Test
    void aFailedAttemptIsNotATurn() {
        WorkflowTask chat = new WorkflowTask();
        chat.setName("LLM_CHAT_COMPLETE");
        chat.setType("LLM_CHAT_COMPLETE");
        chat.setTaskReferenceName("chat");
        chat.setInputParameters(
                new HashMap<>(
                        Map.of(
                                "llmProvider",
                                "openai",
                                "model",
                                "gpt-4o",
                                "messages",
                                List.of(Map.of("role", "user", "message", "Say hi.")))));

        TaskModel turn1 = loopTurn(chat, 1, TaskModel.Status.COMPLETED, "FIRST ANSWER");
        // The provider returned some text before the second turn failed; a retry follows.
        TaskModel failed = loopTurn(chat, 2, TaskModel.Status.FAILED, "HALF-WRITTEN ANSWER");

        WorkflowDef def = new WorkflowDef();
        def.setName("wf");
        def.setTasks(List.of(chat));
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(def);
        workflow.setWorkflowId("wf");
        workflow.setTasks(new ArrayList<>(List.of(turn1, failed)));

        TaskMapperContext context =
                TaskMapperContext.newBuilder()
                        .withWorkflowModel(workflow)
                        .withTaskDefinition(new TaskDef())
                        .withWorkflowTask(chat)
                        .withTaskInput(new HashMap<>(chat.getInputParameters()))
                        .withRetryCount(1)
                        .withRetryTaskId(failed.getTaskId())
                        .withTaskId("retry")
                        .build();
        TaskModel retried = new ChatCompleteTaskMapper().getMappedTasks(context).get(0);

        assertThat(String.valueOf(retried.getInputData().get("messages")))
                .contains("FIRST ANSWER")
                .doesNotContain("HALF-WRITTEN ANSWER");
    }

    private static LLMResponse chatCompleteJson(String reply, String userMessage) {
        LLMHelperChatCompleteTest.StagedChatModel model =
                new LLMHelperChatCompleteTest.StagedChatModel();
        model.stage(
                new ChatResponse(
                        List.of(
                                new Generation(
                                        new AssistantMessage(reply),
                                        ChatGenerationMetadata.builder()
                                                .finishReason("stop")
                                                .build())),
                        ChatResponseMetadata.builder().usage(new DefaultUsage(1, 5, 6)).build()));
        ChatCompletion call = new ChatCompletion();
        call.setLlmProvider("fake");
        call.setModel("fake-1");
        call.setJsonOutput(true);
        call.getMessages().add(new ChatMessage(ChatMessage.Role.user, userMessage));
        Task task = new Task();
        task.setTaskId("t-fence");
        return new LLMHelper(null, new ArrayList<>())
                .chatComplete(
                        task,
                        new LLMHelperChatCompleteTest.FakeAIModel(model),
                        call,
                        null,
                        x -> {});
    }

    private static TaskModel loopTurn(
            WorkflowTask chat, int iteration, TaskModel.Status status, String result) {
        TaskModel task = new TaskModel();
        task.setTaskId("chat_" + iteration);
        task.setReferenceTaskName("chat__" + iteration);
        task.setWorkflowTask(chat);
        task.setTaskType("LLM_CHAT_COMPLETE");
        task.setIteration(iteration);
        task.setStatus(status);
        task.setOutputData(new HashMap<>(Map.of("result", result)));
        return task;
    }
}
