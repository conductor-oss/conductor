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

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.conductoross.conductor.ai.agentspan.runtime.compiler.AgentCompiler;
import org.conductoross.conductor.common.metadata.agent.AgentConfig;
import org.conductoross.conductor.common.metadata.agent.GuardrailConfig;
import org.conductoross.conductor.common.metadata.agent.ToolConfig;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.core.execution.tasks.DoWhile;
import com.netflix.conductor.core.utils.ParametersUtils;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Agent guardrail defects found by the JavaScript SDK guardrail suite (suite 17), and the rules of
 * specs/agent-guardrails/tool-guardrails.md that they break.
 *
 * <p>Each test asserts the correct behavior. They use only the public compile and task APIs, so the
 * same tests run against any implementation. #1978 keeps the full list, which fails on {@code
 * main}; each fix brings the tests that it turns green.
 */
class AgentGuardrailDefectsTest {

    private static final Pattern TASK_REF = Pattern.compile("\\$\\{([A-Za-z0-9_\\-]+)[.}]");

    private final AgentCompiler compiler = new AgentCompiler();
    private final ParametersUtils parametersUtils =
            new ParametersUtils(new ObjectMapperProvider().getObjectMapper());

    // ── Tool-result guardrails ───────────────────────────────────────────────

    /**
     * A tool guardrail with position {@code output} must check what the tool returned. It can only
     * do that if it runs after the tool, on data that comes from the tool's JOIN. Position {@code
     * input}, and a tool guardrail without a position, check the call before the tool runs (see
     * specs/agent-guardrails/tool-guardrails.md, decision D1).
     */
    @Test
    void toolResultGuardrailChecksTheToolResult() {
        WorkflowDef wf = compile(agentWithToolGuardrail(regex("no_secret", "output", "fix")));
        List<WorkflowTask> branch = toolCallBranch(wf);

        WorkflowTask check = guardrailCheck(branch, "no_secret");
        WorkflowTask join = toolJoin(branch);

        assertThat(dependsOn(check, join.getTaskReferenceName(), byRef(wf)))
                .as(
                        "the guardrail input %s must come from the tool results (%s)",
                        check.getInputParameters(), join.getTaskReferenceName())
                .isTrue();
    }

    // ── Tool-input guardrail, on_fail=retry ──────────────────────────────────

    /**
     * When a tool-input guardrail rejects a call with retry, the tool must not run. So the tool
     * execution must sit in a branch that the guardrail verdict can skip.
     */
    @Test
    void toolInputRetryCanSkipTheTool() {
        WorkflowDef wf = compile(agentWithToolGuardrail(regex("no_sql", "input", "retry")));
        List<WorkflowTask> branch = toolCallBranch(wf);
        Map<String, WorkflowTask> byRef = byRef(wf);

        String checkRef = guardrailCheck(branch, "no_sql").getTaskReferenceName();
        String forkRef = toolFork(branch).getTaskReferenceName();

        boolean gated =
                flatten(branch).stream()
                        .filter(t -> "SWITCH".equals(t.getType()))
                        .anyMatch(
                                s ->
                                        branches(s).stream().anyMatch(b -> contains(b, forkRef))
                                                && branches(s).stream()
                                                        .anyMatch(b -> !contains(b, forkRef))
                                                && dependsOn(s, checkRef, byRef));
        assertThat(gated)
                .as("no SWITCH on the verdict of %s can skip the tool fork %s", checkRef, forkRef)
                .isTrue();
    }

    // ── Tool-input guardrail, on_fail=fix ────────────────────────────────────

    /** On fix, the tool must run with the arguments that the guardrail fixed. */
    @Test
    void toolInputFixRunsTheToolWithTheFixedArguments() {
        WorkflowDef wf = compile(agentWithToolGuardrail(regex("no_sql", "input", "fix")));
        List<WorkflowTask> branch = toolCallBranch(wf);

        String checkRef = guardrailCheck(branch, "no_sql").getTaskReferenceName();
        WorkflowTask fork = toolFork(branch);

        assertThat(dependsOn(fork, checkRef, byRef(wf)))
                .as("the tool calls that %s runs must come from %s", fork, checkRef)
                .isTrue();
    }

    /**
     * {@code _fixed_output} replaces the agent's final answer. A tool guardrail fixes a tool call,
     * so it must not write the final answer.
     */
    @Test
    void toolInputFixDoesNotReplaceTheAgentsFinalAnswer() {
        WorkflowDef wf = compile(agentWithToolGuardrail(regex("no_sql", "input", "fix")));

        List<WorkflowTask> writes =
                flatten(toolCallBranch(wf)).stream()
                        .filter(t -> "SET_VARIABLE".equals(t.getType()))
                        .filter(t -> t.getInputParameters().containsKey("_fixed_output"))
                        .toList();
        assertThat(writes).as("tool guardrail tasks that set _fixed_output").isEmpty();
    }

    // ── Loop condition ───────────────────────────────────────────────────────

    /**
     * A tool guardrail runs only on tool-call turns. On a later turn where the LLM answers with
     * text, the loop must stop, even though the guardrail's last (stale) result was a retry.
     * Evaluated with Conductor's own DO_WHILE condition code.
     */
    @Test
    void agentLoopStopsOnATextTurnAfterAToolGuardrailRetry() throws Exception {
        WorkflowDef wf = compile(agentWithToolGuardrail(regex("no_sql", "input", "retry")));
        WorkflowTask loop =
                wf.collectTasks().stream()
                        .filter(t -> "DO_WHILE".equals(t.getType()))
                        .findFirst()
                        .orElseThrow();
        WorkflowTask llm =
                loop.getLoopOver().stream()
                        .filter(t -> "LLM_CHAT_COMPLETE".equals(t.getType()))
                        .findFirst()
                        .orElseThrow();
        String checkRef = guardrailCheck(toolCallBranch(wf), "no_sql").getTaskReferenceName();

        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(wf);
        workflow.setWorkflowId("wf");

        TaskModel loopTask = task(loop.getTaskReferenceName(), loop, Map.of("iteration", 2));
        loopTask.setIteration(2);
        // Turn 1: the LLM called the tool and the guardrail asked for a retry.
        Map<String, Object> retryVerdict = new HashMap<>();
        retryVerdict.put("passed", false);
        retryVerdict.put("on_fail", "retry");
        retryVerdict.put("should_continue", true);
        retryVerdict.put("message", "blocked");
        Map<String, Object> staleCheckOutput = new HashMap<>(retryVerdict);
        staleCheckOutput.put("result", retryVerdict);
        TaskModel llm1 =
                task(
                        llm.getTaskReferenceName() + "__1",
                        llm,
                        Map.of("toolCalls", List.of(Map.of("name", "db")), "finishReason", "STOP"));
        TaskModel check1 = task(checkRef + "__1", null, staleCheckOutput);
        // Turn 2: the LLM answered with text. No tool call, so no guardrail ran.
        TaskModel llm2 =
                task(
                        llm.getTaskReferenceName() + "__2",
                        llm,
                        Map.of(
                                "toolCalls", List.of(),
                                "finishReason", "STOP",
                                "result", "I cannot run that query."));
        workflow.setTasks(new ArrayList<>(List.of(loopTask, llm1, check1, llm2)));

        DoWhile doWhile = new DoWhile(parametersUtils, null);
        Method evaluate =
                DoWhile.class.getDeclaredMethod(
                        "evaluateCondition", WorkflowModel.class, TaskModel.class);
        evaluate.setAccessible(true);
        boolean continues = (boolean) evaluate.invoke(doWhile, workflow, loopTask);

        assertThat(continues)
                .as("loop condition %s continues on a text turn", loop.getLoopCondition())
                .isFalse();
    }

    // ── Agent and workflow builders ──────────────────────────────────────────

    private static GuardrailConfig regex(String name, String position, String onFail) {
        return GuardrailConfig.builder()
                .name(name)
                .guardrailType("regex")
                .position(position)
                .onFail(onFail)
                .patterns(List.of("DROP\\s+TABLE|SECRET"))
                .mode("block")
                .build();
    }

    private static AgentConfig agentWithToolGuardrail(GuardrailConfig guard) {
        return AgentConfig.builder()
                .name("agent")
                .model("openai/gpt-4o")
                .tools(
                        List.of(
                                ToolConfig.builder()
                                        .name("db")
                                        .description("Query the database")
                                        .inputSchema(Map.of("type", "object"))
                                        .toolType("worker")
                                        .guardrails(guard == null ? null : List.of(guard))
                                        .build()))
                .build();
    }

    private WorkflowDef compile(AgentConfig config) {
        return compiler.compile(config);
    }

    private static TaskModel task(String ref, WorkflowTask wt, Map<String, Object> output) {
        TaskModel t = new TaskModel();
        t.setTaskId(ref + "_id");
        t.setReferenceTaskName(ref);
        t.setWorkflowTask(wt);
        t.setStatus(TaskModel.Status.COMPLETED);
        t.setOutputData(new HashMap<>(output));
        return t;
    }

    // ── Workflow graph helpers ───────────────────────────────────────────────

    /** The tasks that run when the LLM returns tool calls. */
    private static List<WorkflowTask> toolCallBranch(WorkflowDef wf) {
        return wf.collectTasks().stream()
                .filter(t -> "SWITCH".equals(t.getType()))
                .filter(t -> t.getDecisionCases().containsKey("tool_call"))
                .findFirst()
                .orElseThrow()
                .getDecisionCases()
                .get("tool_call");
    }

    /** The task that evaluates the guardrail {@code name} (not its routing). */
    private static WorkflowTask guardrailCheck(List<WorkflowTask> branch, String name) {
        return flatten(branch).stream()
                .filter(t -> t.getTaskReferenceName().contains("guardrail_" + name))
                .filter(t -> !"SWITCH".equals(t.getType()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no check task for guardrail " + name));
    }

    private static WorkflowTask toolFork(List<WorkflowTask> branch) {
        return flatten(branch).stream()
                .filter(t -> "FORK_JOIN_DYNAMIC".equals(t.getType()))
                .findFirst()
                .orElseThrow();
    }

    /** The JOIN that waits for the tool fork. */
    private static WorkflowTask toolJoin(List<WorkflowTask> branch) {
        String forkRef = toolFork(branch).getTaskReferenceName();
        List<WorkflowTask> list = listContaining(branch, forkRef);
        for (int i = 0; i < list.size() - 1; i++) {
            if (list.get(i).getTaskReferenceName().equals(forkRef)) return list.get(i + 1);
        }
        throw new AssertionError("no JOIN after " + forkRef);
    }

    private static List<WorkflowTask> listContaining(List<WorkflowTask> tasks, String ref) {
        for (WorkflowTask t : tasks) {
            if (t.getTaskReferenceName().equals(ref)) return tasks;
            for (List<WorkflowTask> b : branches(t)) {
                List<WorkflowTask> found = listContaining(b, ref);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static List<List<WorkflowTask>> branches(WorkflowTask t) {
        List<List<WorkflowTask>> out = new ArrayList<>();
        if (t.getDecisionCases() != null) out.addAll(t.getDecisionCases().values());
        if ("SWITCH".equals(t.getType()) || "DECISION".equals(t.getType())) {
            out.add(t.getDefaultCase() == null ? List.of() : t.getDefaultCase());
        }
        if (t.getLoopOver() != null && !t.getLoopOver().isEmpty()) out.add(t.getLoopOver());
        if (t.getForkTasks() != null) out.addAll(t.getForkTasks());
        return out;
    }

    private static boolean contains(List<WorkflowTask> tasks, String ref) {
        return flatten(tasks).stream().anyMatch(t -> t.getTaskReferenceName().equals(ref));
    }

    private static List<WorkflowTask> flatten(List<WorkflowTask> tasks) {
        return tasks.stream().flatMap(t -> t.collectTasks().stream()).toList();
    }

    private static Map<String, WorkflowTask> byRef(WorkflowDef wf) {
        Map<String, WorkflowTask> map = new HashMap<>();
        for (WorkflowTask t : wf.collectTasks()) map.put(t.getTaskReferenceName(), t);
        return map;
    }

    /**
     * True if {@code task}'s inputs reference {@code target}, directly or through other tasks. An
     * input references a task with a {@code ${ref...}} expression, or with its reference name
     * alone: a task that reads the stored output of another task gets its name (CCOR-13900).
     */
    private static boolean dependsOn(
            WorkflowTask task, String target, Map<String, WorkflowTask> byRef) {
        Set<String> seen = new HashSet<>();
        Deque<WorkflowTask> todo = new ArrayDeque<>(List.of(task));
        while (!todo.isEmpty()) {
            WorkflowTask t = todo.pop();
            for (String ref : findReferencedTasks(t, byRef)) {
                if (ref.equals(target)) return true;
                if (seen.add(ref) && byRef.containsKey(ref)) todo.push(byRef.get(ref));
            }
        }
        return false;
    }

    private static List<String> findReferencedTasks(
            WorkflowTask task, Map<String, WorkflowTask> byRef) {
        List<String> refs = new ArrayList<>();
        Matcher m = TASK_REF.matcher(task.getInputParameters() + " " + task.getExpression());
        while (m.find()) {
            refs.add(m.group(1));
        }
        addNamedTasks(task.getInputParameters(), byRef, refs);
        return refs;
    }

    /** Adds each string in {@code value} that is the reference name of a task of the workflow. */
    private static void addNamedTasks(
            Object value, Map<String, WorkflowTask> byRef, List<String> refs) {
        if (value instanceof String name && byRef.containsKey(name)) {
            refs.add(name);
        } else if (value instanceof Map<?, ?> map) {
            map.values().forEach(v -> addNamedTasks(v, byRef, refs));
        } else if (value instanceof Collection<?> values) {
            values.forEach(v -> addNamedTasks(v, byRef, refs));
        }
    }
}
