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
package org.conductoross.conductor.ai.agentspan.runtime;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import org.conductoross.conductor.ai.AIModelProvider;
import org.conductoross.conductor.ai.agentspan.runtime.ai.AgentChatCompleteTaskMapper;
import org.conductoross.conductor.ai.model.ChatCompletion;
import org.conductoross.conductor.ai.model.ChatMessage;
import org.conductoross.conductor.ai.providers.anthropic.AnthropicConfiguration;
import org.conductoross.conductor.ai.providers.openai.OpenAIConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.core.execution.evaluators.GraalJSEvaluator;
import com.netflix.conductor.core.utils.ParametersUtils;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import okhttp3.OkHttpClient;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs agent definitions that an earlier server compiled and stored at deploy time on the current
 * server code. A deployed agent keeps its stored definition, with the INLINE scripts of the old
 * compiler, until it is deployed again; see {@code deployed-definitions/README.md}.
 *
 * <p>Task inputs are resolved with the server's {@link ParametersUtils} and INLINE scripts run on
 * its {@link GraalJSEvaluator}, so each step sees what it would see in a real execution.
 */
class DeployedDefinitionCompatibilityTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final GraalJSEvaluator JS = new GraalJSEvaluator();
    private static final ParametersUtils PARAMETERS = new ParametersUtils(MAPPER);
    private static final String BEFORE_METADATA_ONLY = "517f9aaa4";

    @TempDir static Path payloadDir;

    @Test
    void storedSingleAgentStillShowsEarlierToolResultsToTheModel() {
        Execution run = new Execution(load(BEFORE_METADATA_ONLY, "single-agent-with-tool.json"));
        assertThat(run.inputsOf("lookup_agent_merge_state"))
                .as("the fixture holds the old state merge")
                .containsKey("previousToolResults")
                .doesNotContainKey("toolResultRules");

        run.inline("lookup_agent_ctx_resolve");
        run.setVariables("lookup_agent_init_state");
        assertThat(run.inline("lookup_agent_ctx_inject")).isEqualTo("");

        run.complete("lookup_agent_fork_join", toolOutput("toolu_1_0", "lookup", "code-17"));
        run.inline("lookup_agent_merge_state");
        run.setVariables("lookup_agent_set_state");

        assertThat((String) run.inline("lookup_agent_ctx_inject"))
                .contains("[TOOL RESULTS]")
                .contains("code-17");
    }

    @Test
    void storedSingleAgentGetsItsToolTurnsFromTheCurrentMapper() throws Exception {
        WorkflowDef definition = load(BEFORE_METADATA_ONLY, "single-agent-with-tool.json");
        String llmRef = "lookup_agent_llm";
        assertThat(Execution.find(definition, llmRef).getType()).isEqualTo("LLM_CHAT_COMPLETE");

        TaskModel priorTurn = llmTurn(llmRef, 1);
        priorTurn.setStatus(TaskModel.Status.COMPLETED);
        priorTurn.setOutputData(
                Map.of(
                        "toolCalls",
                        List.of(
                                Map.of(
                                        "name",
                                        "lookup",
                                        "taskReferenceName",
                                        "toolu_1",
                                        "type",
                                        "SIMPLE",
                                        "inputParameters",
                                        Map.of("key", "alpha")))));
        TaskModel tool = new TaskModel();
        WorkflowTask toolTask = new WorkflowTask();
        toolTask.setTaskReferenceName("toolu_1_0");
        tool.setWorkflowTask(toolTask);
        tool.setTaskType("SIMPLE");
        tool.setTaskDefName("lookup");
        tool.setIteration(1);
        tool.setStatus(TaskModel.Status.COMPLETED);
        tool.setOutputData(Map.of("result", "code-17"));
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(definition);
        workflow.setTasks(List.of(priorTurn, tool));

        ChatCompletion completion = new ChatCompletion();
        completion.setLlmProvider("anthropic");
        Method getHistory =
                AgentChatCompleteTaskMapper.class.getDeclaredMethod(
                        "getHistory", WorkflowModel.class, TaskModel.class, ChatCompletion.class);
        getHistory.setAccessible(true);
        getHistory.invoke(
                new AgentChatCompleteTaskMapper(Optional.of(realProviders())),
                workflow,
                llmTurn(llmRef, 2),
                completion);

        assertThat(completion.getMessages())
                .extracting(ChatMessage::getRole)
                .containsExactly(ChatMessage.Role.tool_call, ChatMessage.Role.tool);
        // The provider gets a tool result from the output of the tool call (LLMHelper).
        assertThat(completion.getMessages().get(1).getToolCalls().get(0).getOutput())
                .containsEntry("result", "code-17");
    }

    @Test
    void storedSwarmStillHandsOffOnALargeToolResult() {
        Execution run = new Execution(load(BEFORE_METADATA_ONLY, "swarm-on-tool-result.json"));
        assertThat(run.inputsOf("team_merge_state"))
                .as("the fixture holds the old state merge")
                .containsKey("previousToolResults")
                .doesNotContainKey("toolResultRules");

        run.inline("team_ctx_resolve");
        run.setVariables("team_init_state");
        String large = "x".repeat(5000) + " reviewer says APPROVED";
        run.complete("team_fork_join", toolOutput("lookup_0", "lookup", large));
        run.inline("team_merge_state");
        run.setVariables("team_set_state");
        run.variables().putAll(Map.of("active_agent", "0", "is_transfer", false));

        assertThat(run.inline("team_handoff_check"))
                .isEqualTo(Map.of("handoff", true, "active_agent", "1"));
    }

    private static Map<String, Object> toolOutput(String ref, String tool, Object result) {
        return Map.of(ref, Map.of("_agent_tool_name", tool, "_agent_tool_output", result));
    }

    private static TaskModel llmTurn(String llmRef, int iteration) {
        TaskModel llm = new TaskModel();
        WorkflowTask task = new WorkflowTask();
        task.setTaskReferenceName(llmRef);
        task.setType("LLM_CHAT_COMPLETE");
        llm.setWorkflowTask(task);
        llm.setTaskType("LLM_CHAT_COMPLETE");
        llm.setIteration(iteration);
        return llm;
    }

    private static WorkflowDef load(String folder, String file) {
        String path = "/deployed-definitions/%s/%s".formatted(folder, file);
        try (InputStream in = DeployedDefinitionCompatibilityTest.class.getResourceAsStream(path)) {
            assertThat(in).as(path).isNotNull();
            return MAPPER.readValue(in, WorkflowDef.class);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(path, e);
        }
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

    /**
     * One execution of a stored definition: tasks run in the order the test calls them, and every
     * value is persisted as JSON in between, as the server does.
     */
    private static final class Execution {

        private final WorkflowModel workflow = new WorkflowModel();

        Execution(WorkflowDef definition) {
            workflow.setWorkflowDefinition(definition);
            workflow.setInput(new LinkedHashMap<>());
            workflow.setVariables(new LinkedHashMap<>());
            workflow.setTasks(new ArrayList<>());
        }

        Map<String, Object> variables() {
            return workflow.getVariables();
        }

        Map<String, Object> inputsOf(String ref) {
            return find(workflow.getWorkflowDefinition(), ref).getInputParameters();
        }

        /** Runs an INLINE task and records its output as {@code {result: ...}}. */
        Object inline(String ref) {
            WorkflowTask task = find(workflow.getWorkflowDefinition(), ref);
            Map<String, Object> input = resolve(task);
            Object result = roundTrip(JS.evaluate((String) input.get("expression"), input));
            Map<String, Object> output = new LinkedHashMap<>();
            output.put("result", result);
            complete(ref, output);
            return result;
        }

        /** Runs a SET_VARIABLE task. */
        void setVariables(String ref) {
            resolve(find(workflow.getWorkflowDefinition(), ref))
                    .forEach((name, value) -> variables().put(name, roundTrip(value)));
        }

        void complete(String ref, Map<String, Object> output) {
            workflow.getTasks().removeIf(task -> ref.equals(task.getReferenceTaskName()));
            TaskModel task = new TaskModel();
            task.setReferenceTaskName(ref);
            task.setStatus(TaskModel.Status.COMPLETED);
            task.setOutputData(MAPPER.convertValue(roundTrip(output), Map.class));
            workflow.getTasks().add(task);
        }

        private Map<String, Object> resolve(WorkflowTask task) {
            return PARAMETERS.getTaskInputV2(
                    task.getInputParameters(), workflow, task.getTaskReferenceName(), null);
        }

        static WorkflowTask find(WorkflowDef definition, String ref) {
            return tasks(definition.getTasks())
                    .filter(task -> ref.equals(task.getTaskReferenceName()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("no task " + ref));
        }

        private static Stream<WorkflowTask> tasks(List<WorkflowTask> tasks) {
            if (tasks == null) {
                return Stream.empty();
            }
            return tasks.stream()
                    .flatMap(
                            task -> {
                                Stream<WorkflowTask> nested =
                                        Stream.of(
                                                        tasks(task.getLoopOver()),
                                                        tasks(task.getDefaultCase()),
                                                        task.getDecisionCases().values().stream()
                                                                .flatMap(Execution::tasks),
                                                        task.getForkTasks().stream()
                                                                .flatMap(Execution::tasks),
                                                        subWorkflowTasks(task))
                                                .flatMap(s -> s);
                                return Stream.concat(Stream.of(task), nested);
                            });
        }

        private static Stream<WorkflowTask> subWorkflowTasks(WorkflowTask task) {
            Object child =
                    task.getSubWorkflowParam() == null
                            ? null
                            : task.getSubWorkflowParam().getWorkflowDefinition();
            if (child == null) {
                return Stream.empty();
            }
            // An inline sub-workflow read back from JSON may still be a map.
            return tasks(MAPPER.convertValue(child, WorkflowDef.class).getTasks());
        }

        private static Object roundTrip(Object value) {
            return MAPPER.readValue(MAPPER.writeValueAsString(value), Object.class);
        }
    }
}
