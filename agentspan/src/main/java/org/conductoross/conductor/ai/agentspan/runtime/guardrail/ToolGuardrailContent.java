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
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.conductoross.conductor.ai.agentspan.runtime.util.JavaScriptBuilder;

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
 *
 * <p>It finds those tasks by the ids that the engine resolves into the input of each reader ({@link
 * Location#id()}), and takes a task for the current turn only when it ran after the calls of the
 * turn ({@link TurnOutputs#of(WorkflowModel, Location, java.util.Collection)}). It makes no name of
 * its own for a task of a loop.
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
     *
     * @param id the id of that task. In a task input it is {@code ${task.taskId}} ({@link
     *     #withIdExpression()}): when the engine schedules the task that reads, it resolves it to
     *     the task of that reference that ran last, as for any expression. The readers find the
     *     task by this id, not by a name of their own, so they do not depend on how the engine
     *     names the tasks of a loop (CCOR-13900). {@code null} before the input is resolved, and
     *     when no task of that reference ran.
     */
    public record Location(String task, String path, String id) {

        public Location(String task, String path) {
            this(task, path, null);
        }

        /** This location with {@code ${task.taskId}} as its id, for a task input. */
        public Location withIdExpression() {
            return new Location(task, path, "${" + task + ".taskId}");
        }

        /** This location as the value of a task input, with the expression for its id. */
        public Map<String, Object> toInput() {
            return MAPPER.convertValue(
                    withIdExpression(), new TypeReference<Map<String, Object>>() {});
        }

        /** The location in a task input value that {@link #toInput()} made. */
        public static Location fromInput(Object input) {
            return input == null ? null : MAPPER.convertValue(input, Location.class);
        }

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
     * @param name the name of the guardrail, for the summary of a decision: a passing verdict does
     *     not name its guardrail. May be {@code null}.
     */
    public record Check(Location verdict, Location review, Location fix, String name) {

        public Check(Location verdict, Location review) {
            this(verdict, review, null, null);
        }

        public Check(Location verdict, Location review, Location fix) {
            this(verdict, review, fix, null);
        }

        /** This check with the expression for the id of each of its locations. */
        Check withIdExpressions() {
            return new Check(withId(verdict), withId(review), withId(fix), name);
        }
    }

    /** {@code location} with the expression for its id; {@code null} stays {@code null}. */
    static Location withId(Location location) {
        return location == null ? null : location.withIdExpression();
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

        /** This pipeline with the expression for the id of each of its locations. */
        public Pipeline withIdExpressions() {
            return new Pipeline(
                    point,
                    tool,
                    withId(calls),
                    withId(results),
                    checks.stream().map(Check::withIdExpressions).toList());
        }

        /** Every location that this pipeline reads: the calls, the results and each check. */
        public List<Location> locations() {
            List<Location> locations = new ArrayList<>();
            locations.add(calls);
            locations.add(results);
            for (Check check : checks) {
                locations.add(check.verdict());
                locations.add(check.review());
                locations.add(check.fix());
            }
            locations.removeIf(location -> location == null);
            return locations;
        }

        /**
         * This pipeline as the value of a task input: maps and lists of task names and paths, and
         * an expression for the id of each task ({@link Location#withIdExpression()}). It holds no
         * expression for the data of a task: Conductor would resolve one into a copy of the data.
         */
        public Map<String, Object> toInput() {
            return MAPPER.convertValue(
                    withIdExpressions(), new TypeReference<Map<String, Object>>() {});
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

        /**
         * The output of the task {@code id}, of reference {@code ref}, when it ran in this turn;
         * {@code null} otherwise. Without its own lookup by id, as {@link #outputOf(String)}.
         */
        default Map<String, Object> outputOf(String ref, String id) {
            return outputOf(ref);
        }

        /** The turn of these outputs, for messages: 0 outside the agent loop or when unknown. */
        default int turn() {
            return 0;
        }

        /**
         * The reference name under which the task {@code id}, of reference {@code ref}, shows in
         * the execution, for the summary of a decision: in a loop, the engine adds the iteration.
         * Without its own lookup by id, {@code ref}.
         */
        default String referenceNameOf(String ref, String id) {
            return ref;
        }

        /**
         * The outputs that a reader of a tool guardrail block reads: the tasks of {@code
         * locations}, found by their ids ({@link Location#id()}), which the engine resolved when it
         * scheduled the reader (CCOR-13900).
         *
         * <p>A task counts for this turn only when it ran after the task of {@code anchor}: the
         * calls of the model that started the turn, or the review whose answer the reader reads.
         * The engine resolves an id to the task of that reference that ran last, which can be the
         * task of an earlier turn when the task did not run in this one: for example the guardrail
         * of a tool that this turn does not call (T8). The order of scheduling ({@code seq}) tells
         * them apart, with no assumption about how the engine names the tasks of a loop.
         */
        static TurnOutputs of(
                WorkflowModel workflow, Location anchor, Collection<Location> locations) {
            Map<String, TaskModel> tasksById = new HashMap<>();
            for (TaskModel task : workflow.getTasks()) {
                tasksById.put(task.getTaskId(), task);
            }
            Map<String, String> idsByRef = new HashMap<>();
            for (Location location : locations) {
                if (location != null && location.id() != null) {
                    idsByRef.putIfAbsent(location.task(), location.id());
                }
            }
            TaskModel anchorTask =
                    anchor == null || anchor.id() == null ? null : tasksById.get(anchor.id());
            return new TurnOutputs() {
                @Override
                public Map<String, Object> outputOf(String ref) {
                    return outputOf(ref, null);
                }

                @Override
                public Map<String, Object> outputOf(String ref, String id) {
                    TaskModel task = find(ref, id);
                    return task == null ? null : task.getOutputData();
                }

                @Override
                public String referenceNameOf(String ref, String id) {
                    TaskModel task = find(ref, id);
                    return task == null ? ref : task.getReferenceTaskName();
                }

                /** The task {@code id}, of reference {@code ref}, when it ran in this turn. */
                private TaskModel find(String ref, String id) {
                    String taskId = id != null ? id : idsByRef.get(ref);
                    TaskModel task = taskId == null ? null : tasksById.get(taskId);
                    if (task == null
                            || (anchorTask != null
                                    && task != anchorTask
                                    && task.getSeq() < anchorTask.getSeq())) {
                        return null;
                    }
                    return task;
                }

                @Override
                public int turn() {
                    return anchorTask == null ? 0 : anchorTask.getIteration();
                }
            };
        }

        /** The outputs that the guardrails of {@code pipeline} read, from its calls on. */
        static TurnOutputs of(WorkflowModel workflow, Pipeline pipeline) {
            return of(workflow, pipeline.calls(), pipeline.locations());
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
                            + " found no calls of the tool"
                            + inTurn(outputs)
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
     * Output key of the call and the result decision: the summary of the decision (CCOR-13900). One
     * entry for each call of the turn, or for each result of a tool with result guardrails: {@code
     * ref} (the call reference, or the key in the JOIN output), {@code tool}, {@code outcome}
     * ({@code ran}, {@code fixed} or {@code blocked} for a call; {@code kept}, {@code fixed} or
     * {@code blocked} for a result; {@code no_result}, with the call reference, for a call of such
     * a tool that ran with no result in the JOIN output: it failed or returned nothing, and
     * CCOR-13881 is to tell the two apart) and, for a fix or a block, {@code by}: the {@code
     * guardrail} that fixed or blocked it, and the {@code task} that holds its verdict or the
     * reviewer's edit. It holds no arguments, results or messages: they stay in the tasks that it
     * names.
     */
    public static final String DECISIONS = "decisions";

    /**
     * The content that the guardrail of a task that a mapper is building checks: the content after
     * the guardrails of {@code contentSource}, a pipeline in a resolved task input ({@link
     * Pipeline#toInput()}).
     */
    public static String computeContentForMappedTask(Object contentSource, WorkflowModel workflow) {
        Pipeline pipeline = Pipeline.fromInput(contentSource);
        return computeCheckedContent(pipeline, TurnOutputs.of(workflow, pipeline));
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
        Object value = outputs.outputOf(location.task(), location.id());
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
                            + inTurn(outputs)
                            + " ("
                            + describe(location)
                            + "); the run fails so that unchecked data does not pass");
        }
        return value;
    }

    /** " in turn N", or " in this turn" when the turn is not known. */
    private static String inTurn(TurnOutputs outputs) {
        return outputs.turn() > 0 ? " in turn " + outputs.turn() : " in this turn";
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
                                + " has no verdict"
                                + inTurn(outputs)
                                + " ("
                                + describe(pipeline.checks().get(i).verdict())
                                + "); the run fails so that no unchecked data passes");
            }
        }
        return group;
    }

    /**
     * The summary of a decision ({@link #DECISIONS}) from the entries of the resolve or apply
     * script: each entry names the guardrails that fixed or blocked its call or result, and the
     * task that holds the verdict of each, or the reviewer's edit. The script gives them as their
     * group (the index of the pipeline) and their index in it.
     */
    static List<Map<String, Object>> nameDecisions(
            Object entries, List<Pipeline> pipelines, TurnOutputs outputs) {
        List<Map<String, Object>> decisions = new ArrayList<>();
        if (!(entries instanceof List<?> list)) {
            return decisions;
        }
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> entry)) {
                continue;
            }
            Map<String, Object> decision = new LinkedHashMap<>();
            decision.put("ref", entry.get("ref"));
            decision.put("tool", entry.get("tool"));
            decision.put("outcome", entry.get("outcome"));
            List<Map<String, Object>> by = new ArrayList<>();
            if (entry.get("group") instanceof Number group
                    && entry.get("by") instanceof List<?> guardrails) {
                Pipeline pipeline = pipelines.get(group.intValue());
                for (Object guardrail : guardrails) {
                    if (guardrail instanceof Map<?, ?> at && at.get("index") instanceof Number i) {
                        by.add(
                                nameGuardrail(
                                        pipeline,
                                        i.intValue(),
                                        Boolean.TRUE.equals(at.get("human")),
                                        outputs));
                    }
                }
            }
            if (!by.isEmpty()) {
                decision.put("by", by);
            }
            decisions.add(decision);
        }
        return decisions;
    }

    /**
     * The guardrail {@code index} of {@code pipeline} and the task that holds its verdict, or for a
     * reviewer's edit ({@code human}) the task that holds the edit: the review, or the normalizer
     * of a free-text answer.
     */
    private static Map<String, Object> nameGuardrail(
            Pipeline pipeline, int index, boolean human, TurnOutputs outputs) {
        Check check = pipeline.checks().get(index);
        Location task = check.verdict();
        if (human && check.review() != null) {
            Location edit = ToolGuardrailReview.readEdit(check.review(), outputs);
            if (edit != null) {
                task = edit;
            }
        }
        Map<String, Object> named = new LinkedHashMap<>();
        named.put("guardrail", check.name() != null ? check.name() : "guardrail " + (index + 1));
        named.put("task", outputs.referenceNameOf(task.task(), task.id()));
        return named;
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
