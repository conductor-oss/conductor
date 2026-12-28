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
package org.conductoross.conductor.ai.agentspan.runtime.guardrail;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.conductoross.conductor.ai.agentspan.runtime.util.JavaScriptBuilder;

import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.common.utils.TaskUtils;
import com.netflix.conductor.core.exception.TerminateWorkflowException;
import com.netflix.conductor.core.execution.evaluators.GraalJSEvaluator;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * The content that each tool guardrail checks, worked out from the data that the turn already
 * stored (CCOR-13900).
 *
 * <p>The guardrails of a tool run as a pipeline (rule T3 of
 * specs/agent-guardrails/tool-guardrails.md): the first one checks the formatted calls or results
 * of the tool, and each next one checks the content as the guardrails before it left it. The
 * compiled workflow passes that content from task to task, and Conductor stores the input and the
 * output of each task, so each of those tasks stores a copy of it.
 *
 * <p>This class reads the calls, the results and the verdicts in the outputs of the tasks that made
 * them, and runs the scripts of the format and carry tasks in memory: {@link
 * JavaScriptBuilder#formatToolCallsScript()}, {@link JavaScriptBuilder#formatToolResultsScript()}
 * and {@link JavaScriptBuilder#carryGuardrailContentScript()}. So it gets the same content as those
 * tasks, and no task stores it.
 */
public final class ToolGuardrailContent {

    private static final String FORMAT_CALLS = JavaScriptBuilder.formatToolCallsScript();
    private static final String FORMAT_RESULTS = JavaScriptBuilder.formatToolResultsScript();
    private static final String CARRY = JavaScriptBuilder.carryGuardrailContentScript();
    static final String NORMALIZE = JavaScriptBuilder.customGuardrailNormalizeScript();

    /** The evaluator of the INLINE tasks: it copies the input before the script runs. */
    private static final GraalJSEvaluator EVALUATOR = new GraalJSEvaluator();

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Pattern OUTPUT_EXPRESSION =
            Pattern.compile("\\$\\{([^.{}]+)\\.output(?:\\.([^{}]+))?}");

    private ToolGuardrailContent() {}

    /** Where the guardrails of a tool check its data. */
    public enum CheckPoint {
        /** Before the tool runs: the guardrails check the calls of the model. */
        CALLS,
        /** After the tool ran: the guardrails check its results. */
        RESULTS
    }

    /**
     * Where a value is: in the output of the task with the reference name {@code task}, at {@code
     * path} ({@code a.b} for a nested value; empty for the whole output).
     */
    public record Location(String task, String path) {

        /**
         * The location that a {@code ${task.output}} or {@code ${task.output.a.b}} expression
         * points at.
         *
         * @throws IllegalArgumentException for any other expression
         */
        public static Location parseOutputExpression(String expression) {
            Matcher matcher = OUTPUT_EXPRESSION.matcher(expression == null ? "" : expression);
            if (!matcher.matches()) {
                throw new IllegalArgumentException(
                        "not an expression for a task output: " + expression);
            }
            return new Location(matcher.group(1), matcher.group(2) == null ? "" : matcher.group(2));
        }
    }

    /**
     * One guardrail of a pipeline: where its verdict is, where its human review is ({@code null}
     * when the guardrail has no human review), and where its fix is when the verdict does not hold
     * it ({@code null} otherwise).
     *
     * @param fix the output of the worker of a custom guardrail. Its verdict task stores the
     *     verdict without the fix, which stays in the worker output, its one copy. The fix is the
     *     {@code fixed_output} that {@link JavaScriptBuilder#customGuardrailNormalizeScript()}
     *     reads in that output (CCOR-13900).
     */
    public record Check(Location verdict, Location review, Location fix) {

        public Check(Location verdict, Location review) {
            this(verdict, review, null);
        }
    }

    /**
     * The guardrails of one tool at one check point, in order.
     *
     * @param calls where the calls of the model are
     * @param results where the results of the turn are (the JOIN output); {@code null} at {@link
     *     CheckPoint#CALLS}
     */
    public record Pipeline(
            CheckPoint point, String tool, Location calls, Location results, List<Check> checks) {

        public Pipeline {
            checks = checks == null ? List.of() : List.copyOf(checks);
        }

        /** This pipeline with {@code check} after its guardrails. */
        public Pipeline withCheck(Check check) {
            List<Check> more = new ArrayList<>(checks);
            more.add(check);
            return new Pipeline(point, tool, calls, results, more);
        }

        /**
         * This pipeline as the value of a task input: maps and lists of task names and paths. It
         * holds no {@code ${...}} expression: Conductor would resolve one into a copy of the data.
         */
        public Map<String, Object> toInput() {
            return MAPPER.convertValue(this, new TypeReference<Map<String, Object>>() {});
        }

        /** The pipeline in a task input value that {@link #toInput()} made. */
        public static Pipeline fromInput(Object input) {
            return MAPPER.convertValue(input, Pipeline.class);
        }
    }

    /** The content that a guardrail checks, and whether a guardrail before it changed it. */
    public record Content(String text, boolean changed) {}

    /** The outputs of the tasks of one turn. */
    @FunctionalInterface
    public interface TurnOutputs {

        /**
         * The output of the task with the reference name {@code ref} in this turn, or {@code null}
         * when it did not run in this turn.
         */
        Map<String, Object> outputOf(String ref);

        /** The turn of these outputs, for messages: 0 outside the agent loop or when unknown. */
        default int turn() {
            return 0;
        }

        /**
         * The outputs of the turn of {@code task}. In the agent loop, a reference name finds the
         * task of the same iteration only, never the task of an earlier turn.
         */
        static TurnOutputs of(WorkflowModel workflow, TaskModel task) {
            return of(workflow, task.getIteration());
        }

        /**
         * The outputs of turn {@code iteration} of the agent loop (0: a workflow without a loop),
         * for a task that has no iteration yet: one that a task mapper is building.
         */
        static TurnOutputs of(WorkflowModel workflow, int iteration) {
            return new TurnOutputs() {
                @Override
                public Map<String, Object> outputOf(String ref) {
                    TaskModel found =
                            workflow.getTaskByRefName(
                                    iteration > 0
                                            ? TaskUtils.appendIteration(ref, iteration)
                                            : ref);
                    return found == null ? null : found.getOutputData();
                }

                @Override
                public int turn() {
                    return iteration;
                }
            };
        }
    }

    /**
     * The content that guardrail {@code index} of {@code pipeline} checks. With {@code index} equal
     * to the number of guardrails: the content after the last guardrail, which replaces the calls
     * or the results when a guardrail changed it.
     */
    public static Content computeContentBefore(Pipeline pipeline, int index, TurnOutputs outputs) {
        if (index < 0 || index > pipeline.checks().size()) {
            throw new IllegalArgumentException(
                    "guardrail "
                            + index
                            + " is not in the pipeline of "
                            + pipeline.tool()
                            + ", which has "
                            + pipeline.checks().size());
        }
        return carryContent(pipeline, index, formatContent(pipeline, outputs).text(), outputs);
    }

    /**
     * The content that the guardrail after the checks of {@code pipeline} checks, for that
     * guardrail itself: its regex task, its worker, its LLM judge or its human review.
     *
     * <p>It fails closed (CCOR-13900). The block of a tool runs only in a turn that calls the tool,
     * so a guardrail that finds no call of its tool read the wrong data: the run ends instead of
     * passing content that no guardrail saw. A result guardrail may find no result: a call that
     * failed without an output leaves none in the JOIN, and there is nothing to check.
     *
     * @throws TerminateWorkflowException when the calls or the results of the turn are not there,
     *     or a call guardrail finds no call of its tool
     */
    public static String computeCheckedContent(Pipeline pipeline, TurnOutputs outputs) {
        Formatted formatted = formatContent(pipeline, outputs);
        if (pipeline.point() == CheckPoint.CALLS && formatted.count() == 0) {
            throw new TerminateWorkflowException(
                    "The guardrails of tool "
                            + pipeline.tool()
                            + " found no calls of the tool in turn "
                            + outputs.turn()
                            + " ("
                            + describe(pipeline.calls())
                            + "); the run fails so that no unchecked call runs");
        }
        return carryContent(pipeline, pipeline.checks().size(), formatted.text(), outputs).text();
    }

    /**
     * The content after the first {@code index} guardrails, from the formatted calls or results.
     */
    private static Content carryContent(
            Pipeline pipeline, int index, String formatted, TurnOutputs outputs) {
        Content content = new Content(formatted, false);
        for (Check check : pipeline.checks().subList(0, index)) {
            content =
                    carryContent(
                            content,
                            readVerdict(check, outputs),
                            ToolGuardrailReview.readReview(check.review(), outputs));
        }
        return content;
    }

    /**
     * Input key of the LLM call of a tool guardrail judge: where the content that it judges comes
     * from ({@link Pipeline#toInput()}). The LLM task mapper adds that content as the user message,
     * so no task before the judge stores a copy (CCOR-13900).
     */
    public static final String JUDGE_CONTENT_SOURCE = "_guardrail_content_source";

    /**
     * The content that the guardrail of a task that a mapper is building checks: the content after
     * the guardrails of {@code contentSource} ({@link Pipeline#toInput()}), in the current turn of
     * the agent loop that runs the task {@code taskRef}.
     */
    public static String computeContentForMappedTask(
            Object contentSource, WorkflowModel workflow, String taskRef) {
        return computeCheckedContent(
                Pipeline.fromInput(contentSource),
                TurnOutputs.of(workflow, findTurn(workflow, taskRef)));
    }

    /**
     * The current turn of the agent loop that runs the task {@code ref}, or 0 when no loop runs it.
     * Conductor gives a task of a loop its iteration only after the mapper built the task.
     */
    static int findTurn(WorkflowModel workflow, String ref) {
        int turn = 0;
        for (TaskModel task : workflow.getTasks()) {
            if (TaskType.TASK_TYPE_DO_WHILE.equals(task.getTaskType())
                    && task.getWorkflowTask() != null
                    && task.getWorkflowTask().has(ref)) {
                turn = task.getIteration();
            }
        }
        return turn;
    }

    /**
     * The verdict of a guardrail, with its fix. When the verdict task does not store the fix, it is
     * read in the output of the worker (see {@link Check#fix()}).
     */
    static Object readVerdict(Check check, TurnOutputs outputs) {
        Object verdict = readValue(check.verdict(), outputs);
        if (check.fix() == null || !(verdict instanceof Map<?, ?> stored)) {
            return verdict;
        }
        Map<String, Object> input = new HashMap<>();
        input.put("worker_output", readValue(check.fix(), outputs));
        Map<?, ?> normalized = (Map<?, ?>) EVALUATOR.evaluate(NORMALIZE, input);
        Map<String, Object> withFix = new HashMap<>();
        stored.forEach((key, value) -> withFix.put(String.valueOf(key), value));
        withFix.put("fixed_output", normalized.get("fixed_output"));
        return withFix;
    }

    /** The value at {@code location} in the turn, or {@code null} when it is not there. */
    static Object readValue(Location location, TurnOutputs outputs) {
        if (location == null) {
            return null;
        }
        Object value = outputs.outputOf(location.task());
        if (location.path() == null || location.path().isEmpty()) {
            return value;
        }
        for (String key : location.path().split("\\.")) {
            if (!(value instanceof Map<?, ?> map)) {
                return null;
            }
            value = map.get(key);
        }
        return value;
    }

    /** The formatted calls or results of the tool, and how many there are. */
    private record Formatted(String text, int count) {}

    /** The formatted calls or results of the tool: the content that the first guardrail checks. */
    private static Formatted formatContent(Pipeline pipeline, TurnOutputs outputs) {
        Map<String, Object> input = new HashMap<>();
        input.put("tool", pipeline.tool());
        Object formatted;
        if (pipeline.point() == CheckPoint.CALLS) {
            input.put("tool_calls", readSource(pipeline, pipeline.calls(), "calls", outputs));
            formatted = EVALUATOR.evaluate(FORMAT_CALLS, input);
        } else {
            input.put("joinOutput", readSource(pipeline, pipeline.results(), "results", outputs));
            input.put("toolCalls", readSource(pipeline, pipeline.calls(), "calls", outputs));
            formatted = EVALUATOR.evaluate(FORMAT_RESULTS, input);
        }
        Map<?, ?> map = (Map<?, ?>) formatted;
        return new Formatted(
                readText(map.get("formatted")), ((Number) map.get("count")).intValue());
    }

    /**
     * The calls or the results of the turn, where {@code location} says they are. A block or a
     * decision of a tool runs only after the model's call and, for results, after the JOIN of the
     * turn, so they are always there: a miss means that the lookup failed, and the run ends so that
     * unchecked data does not pass (CCOR-13900).
     */
    private static Object readSource(
            Pipeline pipeline, Location location, String what, TurnOutputs outputs) {
        Object value = readValue(location, outputs);
        if (value == null) {
            throw new TerminateWorkflowException(
                    "The guardrails of tool "
                            + pipeline.tool()
                            + " found no "
                            + what
                            + " in turn "
                            + outputs.turn()
                            + " ("
                            + describe(location)
                            + "); the run fails so that unchecked data does not pass");
        }
        return value;
    }

    private static String describe(Location location) {
        return location.path() == null || location.path().isEmpty()
                ? location.task()
                : location.task() + "." + location.path();
    }

    /** The content after one guardrail: its fix, its human edit, or the content unchanged. */
    private static Content carryContent(Content content, Object verdict, Object review) {
        Map<String, Object> input = new HashMap<>();
        input.put("content", content.text());
        input.put("changed", content.changed());
        input.put("verdict", verdict);
        input.put("human", review);
        Map<?, ?> carried = (Map<?, ?>) EVALUATOR.evaluate(CARRY, input);
        return new Content(
                readText(carried.get("content")), Boolean.TRUE.equals(carried.get("changed")));
    }

    private static String readText(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /**
     * The group of a tool as the resolve and apply scripts read it: {@code tool}, {@code guards}
     * and {@code humans} (the verdict and the human review of each guardrail; an empty value for a
     * guardrail without human review, as the INLINE task got it), and {@code content} and {@code
     * changed} (the content after the last guardrail).
     */
    static Map<String, Object> readGroup(Pipeline pipeline, TurnOutputs outputs) {
        Content content = computeContentBefore(pipeline, pipeline.checks().size(), outputs);
        List<Object> guards = new ArrayList<>();
        List<Object> humans = new ArrayList<>();
        for (Check check : pipeline.checks()) {
            guards.add(readVerdict(check, outputs));
            humans.add(
                    check.review() == null
                            ? ""
                            : ToolGuardrailReview.readReview(check.review(), outputs));
        }
        Map<String, Object> group = new HashMap<>();
        group.put("tool", pipeline.tool());
        group.put("guards", guards);
        group.put("humans", humans);
        group.put("content", content.text());
        group.put("changed", content.changed());
        return group;
    }

    /**
     * The group of a tool for a decision, as {@link #readGroup}, with one more rule: when {@code
     * calls}, the calls of the turn, include a call of the tool, each guardrail of the tool must
     * have a verdict (CCOR-13900). The block of a tool runs all its guardrails in order, and only a
     * TERMINATE skips the rest, so a missing verdict means that the lookup failed: the run ends,
     * and no call or result of the tool passes unchecked. A tool that the turn does not call has no
     * verdict in this turn and needs none (T8).
     *
     * @throws TerminateWorkflowException when a guardrail of a called tool has no verdict
     */
    static Map<String, Object> readGroupForDecision(
            Pipeline pipeline, Object calls, TurnOutputs outputs) {
        Map<String, Object> group = readGroup(pipeline, outputs);
        if (!callsTool(calls, pipeline.tool())) {
            return group;
        }
        List<?> guards = (List<?>) group.get("guards");
        for (int i = 0; i < guards.size(); i++) {
            if (guards.get(i) == null) {
                throw new TerminateWorkflowException(
                        "Guardrail "
                                + (i + 1)
                                + " of tool "
                                + pipeline.tool()
                                + " has no verdict in turn "
                                + outputs.turn()
                                + " ("
                                + describe(pipeline.checks().get(i).verdict())
                                + "); the run fails so that no unchecked data passes");
            }
        }
        return group;
    }

    /** Whether {@code calls}, the calls of a turn, include a call of {@code tool}. */
    private static boolean callsTool(Object calls, String tool) {
        if (calls instanceof List<?> list) {
            for (Object call : list) {
                if (call instanceof Map<?, ?> map && tool.equals(map.get("name"))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Runs {@code script} on {@code input} as an INLINE task with the {@code graaljs} evaluator
     * does: on a copy of the input, so that the script cannot change the stored data it reads.
     */
    static Object evaluate(String script, Map<String, Object> input) {
        return EVALUATOR.evaluate(script, input);
    }
}
