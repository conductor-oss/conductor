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
package com.netflix.conductor.test.integration.agent;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.conductoross.conductor.ai.agentspan.runtime.service.AgentService;
import org.conductoross.conductor.common.metadata.agent.AgentConfig;
import org.conductoross.conductor.common.metadata.agent.AgentStartRequest;
import org.conductoross.conductor.common.metadata.agent.GuardrailConfig;
import org.conductoross.conductor.common.metadata.agent.ToolConfig;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.util.ClassUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import com.netflix.conductor.ConductorTestApp;
import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskResult;
import com.netflix.conductor.common.run.Workflow;
import com.netflix.conductor.common.utils.ExternalPayloadStorage;
import com.netflix.conductor.core.execution.AsyncSystemTaskExecutor;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.core.execution.tasks.SystemTaskRegistry;
import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask;
import com.netflix.conductor.core.utils.ExternalPayloadStorageUtils;
import com.netflix.conductor.dao.ExecutionDAO;
import com.netflix.conductor.dao.QueueDAO;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.service.ExecutionService;

import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * Measures what an agent run with tool guardrails stores, reads and writes (CCOR-13900). It is a
 * measurement, not a check: it writes a report. A run that ends early is in the report with its
 * status and the turns it reached.
 *
 * <p>The same file runs on {@code main} and on a branch, so that the two reports compare. It uses
 * only APIs that exist on both. It runs only with {@code AGENTSPAN_MEASURE=true}:
 *
 * <pre>
 * AGENTSPAN_MEASURE=true AGENTSPAN_MEASURE_LABEL=main ./gradlew :conductor-test-harness:test \
 *     --tests '*AgentStorageMeasurementEndToEndTest' --rerun
 * </pre>
 *
 * <p>The reports are in {@code test-harness/build/agent-storage-measurement/}: {@code
 * <label>-<size>kb.json} for each measured size, {@code <label>-limit-<size>kb.json} for each run
 * to the limit. {@code AGENTSPAN_MEASURE_KB} lists the measured sizes (default {@code 2,24}) and
 * {@code AGENTSPAN_MEASURE_LIMIT_KB} the sizes of the runs to the limit (default {@code
 * 128,256,512,768}); an empty list skips them. A run near the limit holds a large workflow in the
 * heap of the test JVM (2 GB), as the server does on each decision: run those sizes one JVM at a
 * time, for example {@code AGENTSPAN_MEASURE_KB= AGENTSPAN_MEASURE_LIMIT_KB=512}.
 *
 * <p>The scenario: one agent, 8 turns, four tools. {@code db} has call guardrails (a regex that
 * blocks, a custom fix). {@code lookup} has result guardrails (a regex that blocks, a custom fix,
 * an LLM judge, a human review). {@code mail} needs approval and has an LLM judge on its call.
 * {@code report} has no guardrails. The turns make each guardrail act: a fix of a call and of a
 * result, a blocked call and a blocked result, two calls of one tool, an approval, a reviewer's
 * edit. The model, the judges and the reviewers are scripted, so the run needs no provider key and
 * gives the same data each time. It runs once for each result size: {@code lookup} results of 2 KB
 * stay in the task data; results of 24 KB are above the payload threshold of the test (10 KB), so
 * they go to external payload storage.
 *
 * <p>What it measures:
 *
 * <ul>
 *   <li>The stored data at the end of the run: the bytes of the input and output of each task, in
 *       the task data and in external storage, and the workflow's variables, input and output.
 *   <li>Copies: each call argument and each tool result holds a unique marker; the report counts
 *       the markers in the stored data.
 *   <li>Input and output of the server: the calls and bytes through the execution DAO and the
 *       external payload storage, counted by proxies around the two beans. The test's own reads
 *       (status checks, the downloads of a worker's input) are not counted. Bytes are the JSON size
 *       of the task or workflow that the server writes or reads; a workflow is written without its
 *       tasks, as the Redis DAO stores it.
 *   <li>Time: three more runs of the scenario without byte counting: the wall-clock time, and the
 *       CPU time of the thread that runs the engine (the test drives the engine in its own thread).
 *       The driver of the test runs in that thread too, so the times are indicative only.
 *   <li>The payload limit: one more run for each larger result size, with the default limit of 10
 *       MB for a task's input and output. It reports how far the run got, why it ended, and the
 *       largest task input and output. A run that fails in the test JVM (for example out of heap)
 *       is reported as {@code TEST-ERROR}, and the runs to the limit stop.
 * </ul>
 */
@Tag("agentspan-deterministic-e2e")
@EnabledIfEnvironmentVariable(named = "AGENTSPAN_MEASURE", matches = "true")
@SpringBootTest(classes = ConductorTestApp.class)
@Import(AgentStorageMeasurementEndToEndTest.CountServerIo.class)
@TestPropertySource(
        locations = "classpath:application-integrationtest.properties",
        properties = {
            "conductor.db.type=redis_standalone",
            "conductor.queue.type=redis_standalone",
            "conductor.app.sweeperThreadCount=1",
            "conductor.app.sweeper.sweepBatchSize=10",
            "conductor.app.sweeper.queuePopTimeout=10",
            "conductor.integrations.ai.enabled=true",
            "conductor.app.task-input-payload-size-threshold=10KB",
            "conductor.app.max-task-input-payload-size-threshold=10240KB",
            "conductor.app.task-output-payload-size-threshold=10KB",
            "conductor.app.max-task-output-payload-size-threshold=10240KB"
        })
class AgentStorageMeasurementEndToEndTest {

    private static final String MODEL = "openai/gpt-4o-mini";
    private static final String WORKER_ID = "agent-storage-measurement";
    private static final int TIMED_RUNS = 3;
    private static final int ARGUMENT_BYTES = 512;

    private static final String SSN = "123-45-6789";
    private static final String NEEDS_REVIEW = "NEEDS-REVIEW";
    private static final String PASSWORD = "password=hunter2";

    private static final Pattern ARGUMENT_MARKER = Pattern.compile("ARGS-T(\\d+)-C(\\d+)-MARK");

    private static final ObjectMapper MAPPER = new ObjectMapperProvider().getObjectMapper();

    @SuppressWarnings("resource")
    private static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:6.2-alpine"))
                    .withExposedPorts(6379);

    static {
        REDIS.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("conductor.redis.availability-zone", () -> "us-east-1c");
        registry.add("conductor.redis.data-center-region", () -> "us-east-1");
        registry.add("conductor.redis.workflow-namespace-prefix", () -> "agent-storage-measure");
        registry.add("conductor.redis.queue-namespace-prefix", () -> "agent-storage-measure");
        registry.add(
                "conductor.redis.hosts",
                () -> "localhost:" + REDIS.getFirstMappedPort() + ":us-east-1c");
        registry.add(
                "conductor.redis-lock.serverAddress",
                () -> "redis://localhost:" + REDIS.getFirstMappedPort());
    }

    /**
     * Counts the server's calls to the execution DAO and the external payload storage. Not a
     * {@code @TestConfiguration}: {@code ConductorTestApp} scans the test sources too, so it would
     * install the proxies in every test context of the harness. Only this test imports it.
     */
    static class CountServerIo {
        @Bean
        static BeanPostProcessor countServerIoProxies() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (bean instanceof ExecutionDAO) {
                        return Io.count(bean, "dao");
                    }
                    if (bean instanceof ExternalPayloadStorage) {
                        return Io.count(bean, "storage");
                    }
                    return bean;
                }
            };
        }
    }

    @Autowired private AgentService agentService;
    @Autowired private WorkflowExecutor workflowExecutor;
    @Autowired private ExecutionService executionService;
    @Autowired private QueueDAO queueDAO;
    @Autowired private AsyncSystemTaskExecutor asyncSystemTaskExecutor;
    @Autowired private ExternalPayloadStorageUtils externalPayloadStorageUtils;

    @Autowired
    @Qualifier(SystemTaskRegistry.ASYNC_SYSTEM_TASKS_QUALIFIER)
    private Set<WorkflowSystemTask> asyncSystemTasks;

    @Test
    void measureTheStorageOfAGuardedAgentRun() throws Exception {
        String label = System.getenv().getOrDefault("AGENTSPAN_MEASURE_LABEL", "run");
        File dir = new File("build/agent-storage-measurement");
        Files.createDirectories(dir.toPath());
        StringBuilder summary = new StringBuilder();
        for (int resultKb : sizes("AGENTSPAN_MEASURE_KB", "2,24")) {
            Map<String, Object> report = measure(resultKb);
            report.put("label", label);
            File file = new File(dir, label + "-" + resultKb + "kb.json");
            Files.writeString(
                    file.toPath(),
                    MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(report));
            System.out.println(summarize(label, report));
            summary.append(summarize(label, report)).append('\n');
        }
        if (summary.length() > 0) {
            Files.writeString(new File(dir, label + "-summary.txt").toPath(), summary.toString());
        }
        // Each size of the limit runs writes its own report: a run near the limit holds a large
        // workflow in memory, so each size can run in a JVM of its own.
        for (int resultKb : sizes("AGENTSPAN_MEASURE_LIMIT_KB", "128,256,512,768")) {
            Map<String, Object> run = runToTheLimit(resultKb);
            Files.writeString(
                    new File(dir, label + "-limit-" + resultKb + "kb.json").toPath(),
                    MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(run));
            System.out.println(summarizeLimit(label, run));
            if (String.valueOf(run.get("status")).startsWith("TEST-ERROR")) {
                break;
            }
        }
    }

    /** The result sizes in KB that {@code variable} lists, or {@code defaults}. */
    private static int[] sizes(String variable, String defaults) {
        return java.util.Arrays.stream(System.getenv().getOrDefault(variable, defaults).split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .mapToInt(Integer::parseInt)
                .toArray();
    }

    // ── Measuring ──────────────────────────────────────────────────────────────

    /** Runs the scenario once with byte counting, then {@link #TIMED_RUNS} times for the time. */
    private Map<String, Object> measure(int resultKb) {
        Io.countBytes = true;
        Io.reset();
        Scenario scenario = new Scenario(resultKb * 1024);
        long start = System.nanoTime();
        String status = scenario.run();
        long countedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("resultKb", resultKb);
        report.put("status", status);
        report.put("turnsReached", scenario.turnsReached);
        report.put("countedRunMs", countedMs);
        report.putAll(Io.paused(() -> measureStoredData(scenario, true)));
        report.put("serverIo", Io.snapshot());

        Io.countBytes = false;
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        List<Long> times = new ArrayList<>();
        List<Long> cpuTimes = new ArrayList<>();
        for (int i = 0; i < TIMED_RUNS; i++) {
            Io.reset();
            Scenario timed = new Scenario(resultKb * 1024);
            long t0 = System.nanoTime();
            long cpu0 = threads.getCurrentThreadCpuTime();
            timed.run();
            cpuTimes.add(TimeUnit.NANOSECONDS.toMillis(threads.getCurrentThreadCpuTime() - cpu0));
            times.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0));
        }
        report.put("timedRunsMs", times);
        report.put("timedRunsMedianMs", median(times));
        report.put("timedRunsCpuMs", cpuTimes);
        report.put("timedRunsCpuMedianMs", median(cpuTimes));
        return report;
    }

    /**
     * Runs the scenario once with results of {@code resultKb}, without byte counting: how far it
     * gets under the payload limit, why it ends, and its largest task input and output.
     */
    private Map<String, Object> runToTheLimit(int resultKb) {
        Io.countBytes = false;
        Io.reset();
        Scenario scenario = new Scenario(resultKb * 1024);
        long start = System.nanoTime();
        String status;
        Throwable error = null;
        try {
            status = scenario.run();
        } catch (Throwable e) {
            // For example the heap of the test JVM: the run is reported, and the sweep stops.
            error = e;
            status = "TEST-ERROR " + e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        Map<String, Object> run = new LinkedHashMap<>();
        run.put("resultKb", resultKb);
        run.put("status", status);
        run.put("turnsReached", scenario.turnsReached);
        run.put("runMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        if (error != null) {
            run.put("stored", Map.of());
            run.put("largest", Map.of());
            run.put("ended", Map.of("reason", status, "failedTasks", List.of()));
            return run;
        }
        Map<String, Object> stored = Io.paused(() -> measureStoredData(scenario, false));
        run.put("stored", stored.get("stored"));
        run.put("largest", stored.get("largest"));
        run.put("ended", stored.get("ended"));
        return run;
    }

    private static long median(List<Long> values) {
        return values.stream().sorted().toList().get(values.size() / 2);
    }

    /**
     * The stored data of the run: bytes and, with {@code withCopies}, copies, in total and for each
     * task.
     */
    private Map<String, Object> measureStoredData(Scenario s, boolean withCopies) {
        Workflow workflow = executionService.getExecutionStatus(s.run, true);
        Map<String, long[]> byRef = new TreeMap<>();
        Map<String, long[]> byType = new TreeMap<>();
        long inline = 0;
        long external = 0;
        long resultCopies = 0;
        long argumentCopies = 0;
        Map<String, Long> perResult = new LinkedHashMap<>();
        Map<String, Object> largestInput = Map.of("bytes", 0L);
        Map<String, Object> largestOutput = Map.of("bytes", 0L);
        List<Map<String, Object>> failed = new ArrayList<>();
        for (Task task : workflow.getTasks()) {
            Stored in =
                    stored(
                            task.getInputData(),
                            task.getExternalInputPayloadStoragePath(),
                            withCopies);
            Stored out =
                    stored(
                            task.getOutputData(),
                            task.getExternalOutputPayloadStoragePath(),
                            withCopies);
            String ref = s.normalize(task.getReferenceTaskName());
            if (in.bytes() > ((Number) largestInput.get("bytes")).longValue()) {
                largestInput = Map.of("task", ref, "bytes", in.bytes());
            }
            if (out.bytes() > ((Number) largestOutput.get("bytes")).longValue()) {
                largestOutput = Map.of("task", ref, "bytes", out.bytes());
            }
            if (task.getStatus() != null
                    && task.getStatus().isTerminal()
                    && !task.getStatus().isSuccessful()) {
                failed.add(
                        Map.of(
                                "task",
                                ref,
                                "status",
                                String.valueOf(task.getStatus()),
                                "reason",
                                String.valueOf(task.getReasonForIncompletion())));
            }
            String text = in.text + out.text;
            long results = s.countResultCopies(text);
            long arguments = s.countArgumentCopies(text);
            inline += in.inlineBytes + out.inlineBytes;
            external += in.externalBytes + out.externalBytes;
            resultCopies += results;
            if (withCopies) {
                for (String marker : s.resultMarkers) {
                    perResult.merge(marker, (long) countOccurrences(text, marker), Long::sum);
                }
            }
            argumentCopies += arguments;
            long[] row = {
                1,
                in.inlineBytes + out.inlineBytes,
                in.externalBytes + out.externalBytes,
                results,
                arguments
            };
            add(byRef, s.normalize(task.getReferenceTaskName()), row);
            add(byType, s.normalize(task.getTaskType()), row);
        }
        Stored workflowInput =
                stored(workflow.getInput(), workflow.getExternalInputPayloadStoragePath(), true);
        Stored workflowOutput =
                stored(workflow.getOutput(), workflow.getExternalOutputPayloadStoragePath(), true);
        long variables = json(workflow.getVariables());
        String workflowText =
                workflowInput.text + workflowOutput.text + String.valueOf(workflow.getVariables());

        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put("tasks", workflow.getTasks().size());
        stored.put("taskInlineBytes", inline);
        stored.put("taskExternalBytes", external);
        stored.put("workflowInputOutputBytes", workflowInput.bytes() + workflowOutput.bytes());
        stored.put("workflowVariablesBytes", variables);
        stored.put(
                "totalBytes",
                inline + external + workflowInput.bytes() + workflowOutput.bytes() + variables);
        Map<String, Object> copies = new LinkedHashMap<>();
        copies.put("resultMarkers", s.resultMarkers.size());
        copies.put("resultCopiesInTasks", resultCopies);
        copies.put("resultCopiesInWorkflow", s.countResultCopies(workflowText));
        copies.put("argumentMarkers", s.argumentMarkers.size());
        copies.put("argumentCopiesInTasks", argumentCopies);
        copies.put("argumentCopiesInWorkflow", s.countArgumentCopies(workflowText));
        // Each result on its own: "<tool> turn N call M" -> copies in the tasks.
        Map<String, Long> eachResult = new LinkedHashMap<>();
        perResult.forEach(
                (marker, n) ->
                        eachResult.put(
                                s.toolOfResult.get(marker)
                                        + " "
                                        + marker.replace("RESULT-T", "turn ")
                                                .replace("-C", " call ")
                                                .replace("-MARK", ""),
                                n));
        copies.put("eachResult", eachResult);

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("stored", stored);
        report.put("copies", copies);
        report.put("byTaskType", rows(byType));
        report.put("byReference", rows(byRef));
        report.put("largest", Map.of("input", largestInput, "output", largestOutput));
        Map<String, Object> ended = new LinkedHashMap<>();
        ended.put("reason", String.valueOf(workflow.getReasonForIncompletion()));
        ended.put("failedTasks", failed);
        report.put("ended", ended);
        return report;
    }

    /** One stored payload: its text, and its bytes in the task data or in external storage. */
    private record Stored(String text, long inlineBytes, long externalBytes) {
        long bytes() {
            return inlineBytes + externalBytes;
        }
    }

    private Stored stored(Map<String, Object> data, String externalPath, boolean withText) {
        if (externalPath != null && (data == null || data.isEmpty())) {
            Map<String, Object> payload = externalPayloadStorageUtils.downloadPayload(externalPath);
            return new Stored(withText ? String.valueOf(payload) : "", 0, json(payload));
        }
        return new Stored(withText ? String.valueOf(data) : "", json(data), 0);
    }

    private static void add(Map<String, long[]> rows, String key, long[] row) {
        long[] sum = rows.computeIfAbsent(key, k -> new long[row.length]);
        for (int i = 0; i < row.length; i++) {
            sum[i] += row[i];
        }
    }

    private static Map<String, Object> rows(Map<String, long[]> rows) {
        Map<String, Object> out = new LinkedHashMap<>();
        rows.forEach(
                (key, row) -> {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("tasks", row[0]);
                    r.put("inlineBytes", row[1]);
                    r.put("externalBytes", row[2]);
                    r.put("resultCopies", row[3]);
                    r.put("argumentCopies", row[4]);
                    out.put(key, r);
                });
        return out;
    }

    @SuppressWarnings("unchecked")
    private static String summarize(String label, Map<String, Object> report) {
        Map<String, Object> stored = (Map<String, Object>) report.get("stored");
        Map<String, Object> copies = (Map<String, Object>) report.get("copies");
        Map<String, Object> io = (Map<String, Object>) report.get("serverIo");
        Map<String, Object> calls = (Map<String, Object>) io.get("calls");
        Map<String, Object> bytes = (Map<String, Object>) io.get("bytes");
        return String.format(
                "[measure] %s, results %s KB: status %s after %s of 8 turns, %s tasks, stored %s bytes (task data %s,"
                        + " external %s, workflow %s, variables %s); copies of a result %s, of the"
                        + " arguments %s; dao calls %s, bytes written %s (data %s), read %s (data"
                        + " %s); storage uploads"
                        + " %s (%s bytes), downloads %s (%s bytes); time median %s ms %s, CPU"
                        + " median %s ms %s",
                label,
                report.get("resultKb"),
                report.get("status"),
                report.get("turnsReached"),
                stored.get("tasks"),
                stored.get("totalBytes"),
                stored.get("taskInlineBytes"),
                stored.get("taskExternalBytes"),
                stored.get("workflowInputOutputBytes"),
                stored.get("workflowVariablesBytes"),
                ratio(copies.get("resultCopiesInTasks"), copies.get("resultMarkers")),
                ratio(copies.get("argumentCopiesInTasks"), copies.get("argumentMarkers")),
                sumWhere(calls, "dao."),
                io.get("daoBytesWritten"),
                io.get("daoDataBytesWritten"),
                io.get("daoBytesRead"),
                io.get("daoDataBytesRead"),
                calls.getOrDefault("storage.upload", 0L),
                bytes.getOrDefault("storage.upload", 0L),
                calls.getOrDefault("storage.download", 0L),
                bytes.getOrDefault("storage.download", 0L),
                report.get("timedRunsMedianMs"),
                report.get("timedRunsMs"),
                report.get("timedRunsCpuMedianMs"),
                report.get("timedRunsCpuMs"));
    }

    @SuppressWarnings("unchecked")
    private static String summarizeLimit(String label, Map<String, Object> run) {
        Map<String, Object> largest = (Map<String, Object>) run.get("largest");
        Map<String, Object> ended = (Map<String, Object>) run.get("ended");
        Map<String, Object> stored = (Map<String, Object>) run.get("stored");
        return String.format(
                "[limit] %s, results %s KB: %s after %s of 8 turns in %s ms; stored %s bytes;"
                        + " largest input %s, largest output %s; ended: %s %s",
                label,
                run.get("resultKb"),
                run.get("status"),
                run.get("turnsReached"),
                run.get("runMs"),
                stored.get("totalBytes"),
                largest.get("input"),
                largest.get("output"),
                ended.get("reason"),
                ended.get("failedTasks"));
    }

    private static String ratio(Object copies, Object markers) {
        double n = ((Number) markers).doubleValue();
        return n == 0 ? "-" : String.format("%.1f", ((Number) copies).doubleValue() / n);
    }

    private static long sumWhere(Map<String, Object> counts, String prefix) {
        return counts.entrySet().stream()
                .filter(e -> e.getKey().startsWith(prefix))
                .mapToLong(e -> ((Number) e.getValue()).longValue())
                .sum();
    }

    static long json(Object value) {
        if (value == null) {
            return 0;
        }
        try {
            return MAPPER.writeValueAsBytes(value).length;
        } catch (Exception e) {
            return String.valueOf(value).getBytes(StandardCharsets.UTF_8).length;
        }
    }

    // ── The scenario ───────────────────────────────────────────────────────────

    /** One run of the scenario: its agent, its tools and their workers, and its markers. */
    private final class Scenario {

        private final int resultBytes;
        private final String agent = makeName("agent");
        private final String db = makeName("db");
        private final String lookup = makeName("lookup");
        private final String mail = makeName("mail");
        private final String report = makeName("report");
        private final String fixCall = makeName("fix_call");
        private final String fixResult = makeName("fix_result");
        private final String review = makeName("review");
        private final Map<String, String> roles = new LinkedHashMap<>();
        private final Map<String, Function<Map<String, Object>, Map<String, Object>>> workers =
                new LinkedHashMap<>();
        private final List<String> argumentMarkers = new ArrayList<>();
        private final List<String> resultMarkers = new ArrayList<>();
        private final Map<String, String> toolOfResult = new LinkedHashMap<>();
        private String run;

        Scenario(int resultBytes) {
            this.resultBytes = resultBytes;
            roles.put(agent, "<agent>");
            roles.put(db, "<db>");
            roles.put(lookup, "<lookup>");
            roles.put(mail, "<mail>");
            roles.put(report, "<report>");
            roles.put(fixCall, "<fix_call>");
            roles.put(fixResult, "<fix_result>");
            roles.put(review, "<review>");
            workers.put(db, input -> result(input, " rows: 1", 512));
            workers.put(lookup, input -> result(input, specialOf(input), resultBytes));
            workers.put(mail, input -> result(input, " sent", 0));
            workers.put(report, input -> result(input, " report", resultBytes / 2));
            workers.put(fixCall, Scenario::fixSsn);
            workers.put(fixResult, Scenario::fixSsn);
            workers.put(review, Scenario::askForAReview);
        }

        /** The turns that the agent reached, of the 8. */
        private int turnsReached;

        /** Runs the 8 turns; returns the status of the run. */
        String run() {
            agentService.deploy(
                    AgentStartRequest.builder()
                            .agentConfig(
                                    AgentConfig.builder()
                                            .name(agent)
                                            .model(MODEL)
                                            .tools(tools())
                                            .maxTurns(20)
                                            .build())
                            .build());
            run =
                    agentService
                            .start(
                                    AgentStartRequest.builder()
                                            .name(agent)
                                            .prompt("Handle the customer requests")
                                            .build())
                            .getExecutionId();
            for (List<Map<String, Object>> calls : turns()) {
                Task llm = advance();
                if (llm == null) {
                    return String.valueOf(statusOf(run));
                }
                turnsReached++;
                complete(
                        llm,
                        Map.of("finishReason", "TOOL_CALLS", "result", "", "toolCalls", calls));
            }
            Task last = advance();
            if (last == null) {
                return String.valueOf(statusOf(run));
            }
            turnsReached++;
            complete(last, Map.of("finishReason", "STOP", "result", "All requests are handled."));
            Task none = advance();
            if (none != null) {
                fail("the run must end after the answer, got " + none.getReferenceTaskName());
            }
            return String.valueOf(statusOf(run));
        }

        private List<ToolConfig> tools() {
            return List.of(
                    tool(
                            db,
                            false,
                            regex(makeName("no_drop"), "input", "DROP TABLE"),
                            custom(fixCall, "input", "fix")),
                    tool(
                            lookup,
                            false,
                            regex(makeName("no_password"), "output", "password="),
                            custom(fixResult, "output", "fix"),
                            judge("output"),
                            custom(review, "output", "human")),
                    tool(mail, true, judge("input")),
                    tool(report, false));
        }

        private List<List<Map<String, Object>>> turns() {
            return List.of(
                    List.of(
                            call(1, 1, db, "SELECT * FROM orders"),
                            call(1, 2, lookup, "customer 1"),
                            call(1, 3, report, "day 1")),
                    List.of(
                            call(2, 1, db, "SELECT * FROM users WHERE ssn = '" + SSN + "'"),
                            call(2, 2, lookup, "customer 2")),
                    List.of(
                            call(3, 1, lookup, "customer 3"),
                            call(3, 2, lookup, "customer 4"),
                            call(3, 3, report, "day 3")),
                    List.of(call(4, 1, db, "DROP TABLE users"), call(4, 2, report, "day 4")),
                    List.of(call(5, 1, mail, "to the customer"), call(5, 2, report, "day 5")),
                    List.of(call(6, 1, lookup, "customer 6")),
                    List.of(
                            call(7, 1, db, "SELECT 7"),
                            call(7, 2, lookup, "customer 7"),
                            call(7, 3, report, "day 7")));
        }

        /** A call of the model, with a unique marker and {@link #ARGUMENT_BYTES} of text. */
        private Map<String, Object> call(int turn, int n, String tool, String text) {
            String marker = "ARGS-T" + turn + "-C" + n + "-MARK";
            argumentMarkers.add(marker);
            resultMarkers.add("RESULT-T" + turn + "-C" + n + "-MARK");
            toolOfResult.put("RESULT-T" + turn + "-C" + n + "-MARK", roles.get(tool));
            return Map.of(
                    "taskReferenceName",
                    "call_" + turn + "_" + n,
                    "name",
                    tool,
                    "type",
                    "SIMPLE",
                    "inputParameters",
                    Map.of("query", marker + " " + text + " " + filler(ARGUMENT_BYTES)));
        }

        /** The result of a call: the marker of its call, {@code special}, and filler text. */
        private Map<String, Object> result(Map<String, Object> input, String special, int size) {
            Matcher m = ARGUMENT_MARKER.matcher(String.valueOf(input));
            String marker = m.find() ? "RESULT-T" + m.group(1) + "-C" + m.group(2) + "-MARK" : "?";
            return Map.of("result", marker + special + " " + filler(size));
        }

        /** The content that the guardrails of {@code lookup} act on, by turn. */
        private String specialOf(Map<String, Object> input) {
            Matcher m = ARGUMENT_MARKER.matcher(String.valueOf(input));
            String turn = m.find() ? m.group(1) : "";
            return switch (turn) {
                case "2" -> " ssn " + SSN;
                case "6" -> " " + NEEDS_REVIEW;
                case "7" -> " " + PASSWORD;
                default -> "";
            };
        }

        private static Map<String, Object> fixSsn(Map<String, Object> input) {
            String content = String.valueOf(input.get("content"));
            return content.contains(SSN)
                    ? Map.of(
                            "passed",
                            false,
                            "message",
                            "redacted",
                            "fixed_output",
                            content.replace(SSN, "[SSN]"))
                    : Map.of("passed", true);
        }

        private static Map<String, Object> askForAReview(Map<String, Object> input) {
            return String.valueOf(input.get("content")).contains(NEEDS_REVIEW)
                    ? Map.of("passed", false, "message", "needs a review")
                    : Map.of("passed", true);
        }

        long countResultCopies(String text) {
            return resultMarkers.stream().mapToLong(m -> countOccurrences(text, m)).sum();
        }

        long countArgumentCopies(String text) {
            return argumentMarkers.stream().mapToLong(m -> countOccurrences(text, m)).sum();
        }

        /** A name of the run with the generated names as roles and without loop iterations. */
        String normalize(String name) {
            if (name == null) {
                return "?";
            }
            String out = name;
            for (Map.Entry<String, String> e : roles.entrySet()) {
                out =
                        out.replace(
                                AgentStorageMeasurementEndToEndTest.toRef(e.getKey()),
                                e.getValue());
                out = out.replace(e.getKey(), e.getValue());
            }
            return out.replaceAll("__\\d+$", "").replaceAll("[0-9a-f]{8}_[0-9a-f_]{27}", "<id>");
        }

        /**
         * Runs the engine and serves the workers, judges and reviewers until the agent's next LLM
         * call. Returns that call, or null when the run ends first.
         */
        private Task advance() {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(600);
            String last = "";
            while (System.nanoTime() < deadline) {
                drainAsyncSystemTasksExceptLlm();
                serveWorkers();
                workflowExecutor.decide(run);
                Workflow workflow = Io.paused(() -> executionService.getExecutionStatus(run, true));
                boolean acted = false;
                Task agentCall = null;
                for (Task task : workflow.getTasks()) {
                    if ("HUMAN".equals(task.getTaskType())
                            && task.getStatus() == Task.Status.IN_PROGRESS) {
                        answerHuman(task);
                        acted = true;
                    } else if ("LLM_CHAT_COMPLETE".equals(task.getTaskType())
                            && task.getStatus() == Task.Status.SCHEDULED) {
                        if (task.getReferenceTaskName().contains("llm_guardrail")) {
                            complete(
                                    task,
                                    Map.of(
                                            "finishReason",
                                            "STOP",
                                            "result",
                                            Map.of("passed", true, "reason", "fine")));
                            acted = true;
                        } else {
                            agentCall = task;
                        }
                    }
                }
                if (acted) {
                    continue;
                }
                if (agentCall != null) {
                    return agentCall;
                }
                if (workflow.getStatus().isTerminal()) {
                    return null;
                }
                String state = workflow.getTasks().size() + ":" + statesOf(workflow);
                if (state.equals(last)) {
                    sleep();
                }
                last = state;
            }
            fail("the run made no progress: " + statusOf(run));
            return null;
        }

        private void answerHuman(Task human) {
            if (human.getReferenceTaskName().contains("approval")) {
                complete(human, Map.of("approved", true));
                return;
            }
            String content = String.valueOf(inputOf(human).get("llm_output"));
            complete(
                    human,
                    Map.of(
                            "approved",
                            false,
                            "edited_output",
                            content.replace(NEEDS_REVIEW, "REVIEWED")));
        }

        private void serveWorkers() {
            for (Map.Entry<String, Function<Map<String, Object>, Map<String, Object>>> worker :
                    workers.entrySet()) {
                for (Task task : executionService.poll(worker.getKey(), WORKER_ID, 10, 0)) {
                    TaskResult result = new TaskResult(task);
                    result.setStatus(TaskResult.Status.COMPLETED);
                    result.setOutputData(worker.getValue().apply(inputOf(task)));
                    workflowExecutor.updateTask(result);
                }
            }
        }
    }

    // ── Engine driver ──────────────────────────────────────────────────────────

    /** The input of a task, from external storage when it is there. Not counted. */
    private Map<String, Object> inputOf(Task task) {
        String path = task.getExternalInputPayloadStoragePath();
        if (path != null && (task.getInputData() == null || task.getInputData().isEmpty())) {
            return Io.paused(() -> externalPayloadStorageUtils.downloadPayload(path));
        }
        return task.getInputData();
    }

    private void complete(Task task, Map<String, Object> output) {
        TaskResult result = new TaskResult();
        result.setTaskId(task.getTaskId());
        result.setWorkflowInstanceId(task.getWorkflowInstanceId());
        result.setStatus(TaskResult.Status.COMPLETED);
        result.setOutputData(output);
        workflowExecutor.updateTask(result);
    }

    private void drainAsyncSystemTasksExceptLlm() {
        for (WorkflowSystemTask task : asyncSystemTasks) {
            if ("LLM_CHAT_COMPLETE".equals(task.getTaskType())) {
                continue;
            }
            for (String taskId : queueDAO.pop(task.getTaskType(), 5, 0)) {
                asyncSystemTaskExecutor.execute(task, taskId);
            }
        }
    }

    private Workflow.WorkflowStatus statusOf(String workflowId) {
        return Io.paused(() -> executionService.getExecutionStatus(workflowId, false).getStatus());
    }

    private static String statesOf(Workflow workflow) {
        StringBuilder states = new StringBuilder();
        for (Task task : workflow.getTasks()) {
            states.append(task.getStatus().ordinal());
        }
        return states.toString();
    }

    private static void sleep() {
        try {
            Thread.sleep(20);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ── Builders ───────────────────────────────────────────────────────────────

    private static String makeName(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().replace('-', '_');
    }

    /** The reference that the compiler makes of a name (as {@code AgentCompiler.toRef}). */
    static String toRef(String name) {
        return name.replaceAll("[^a-zA-Z0-9_]", "_");
    }

    private static String filler(int bytes) {
        StringBuilder text = new StringBuilder(bytes);
        while (text.length() < bytes) {
            text.append("lorem ipsum dolor sit amet ");
        }
        return text.substring(0, bytes);
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + needle.length())) {
            count++;
        }
        return count;
    }

    private static ToolConfig tool(String name, boolean approval, GuardrailConfig... guardrails) {
        return ToolConfig.builder()
                .name(name)
                .description("Test tool " + name)
                .toolType("worker")
                .approvalRequired(approval)
                .guardrails(List.of(guardrails))
                .build();
    }

    private static GuardrailConfig regex(String name, String position, String pattern) {
        return GuardrailConfig.builder()
                .name(name)
                .guardrailType("regex")
                .patterns(List.of(pattern))
                .mode("block")
                .position(position)
                .onFail("retry")
                .build();
    }

    private static GuardrailConfig custom(String name, String position, String onFail) {
        return GuardrailConfig.builder()
                .name(name)
                .guardrailType("custom")
                .taskName(name)
                .position(position)
                .onFail(onFail)
                .build();
    }

    private static GuardrailConfig judge(String position) {
        return GuardrailConfig.builder()
                .name(makeName("judge"))
                .guardrailType("llm")
                .model(MODEL)
                .policy("Reject personal information and destructive commands.")
                .position(position)
                .onFail("retry")
                .build();
    }

    // ── Counting the server's input and output ─────────────────────────────────

    /**
     * The calls and bytes of the server through the execution DAO and the external payload storage.
     * A proxy around each bean counts them; {@link #paused} leaves out the test's own reads.
     */
    static final class Io {

        private static final ThreadLocal<Boolean> PAUSED = ThreadLocal.withInitial(() -> false);
        private static final Map<String, LongAdder> CALLS = new ConcurrentHashMap<>();
        private static final Map<String, LongAdder> BYTES = new ConcurrentHashMap<>();

        /**
         * Suffix of a byte count of the data only: the input and output of the tasks, and the
         * input, output and variables of the workflow. The other bytes of a task or a workflow are
         * mostly its definition, which every write and read carries.
         */
        private static final String DATA = ":data";

        static volatile boolean countBytes = true;

        private Io() {}

        static void reset() {
            CALLS.clear();
            BYTES.clear();
        }

        static <T> T paused(Supplier<T> action) {
            boolean before = PAUSED.get();
            PAUSED.set(true);
            try {
                return action.get();
            } finally {
                PAUSED.set(before);
            }
        }

        static Map<String, Object> snapshot() {
            Map<String, Object> calls = new TreeMap<>();
            CALLS.forEach((k, v) -> calls.put(k, v.sum()));
            Map<String, Object> bytes = new TreeMap<>();
            BYTES.forEach((k, v) -> bytes.put(k, v.sum()));
            long[] sums = new long[4]; // written, read, data written, data read
            for (Map.Entry<String, Object> e : bytes.entrySet()) {
                if (!e.getKey().startsWith("dao.")) {
                    continue;
                }
                boolean data = e.getKey().endsWith(DATA);
                String method = e.getKey().substring(4).replace(DATA, "");
                int i = (isRead(method) ? 1 : 0) + (data ? 2 : 0);
                sums[i] += ((Number) e.getValue()).longValue();
            }
            Map<String, Object> io = new LinkedHashMap<>();
            io.put("calls", calls);
            io.put("bytes", bytes);
            io.put("daoBytesWritten", sums[0]);
            io.put("daoBytesRead", sums[1]);
            io.put("daoDataBytesWritten", sums[2]);
            io.put("daoDataBytesRead", sums[3]);
            return io;
        }

        static Object count(Object target, String kind) {
            Class<?>[] interfaces = ClassUtils.getAllInterfacesForClass(target.getClass());
            return Proxy.newProxyInstance(
                    target.getClass().getClassLoader(),
                    interfaces,
                    (proxy, method, args) -> {
                        Object result;
                        try {
                            result = method.invoke(target, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                        if (method.getDeclaringClass() == Object.class || PAUSED.get()) {
                            return result;
                        }
                        String key = kind + "." + method.getName();
                        CALLS.computeIfAbsent(key, k -> new LongAdder()).increment();
                        if (!countBytes
                                || ("dao".equals(kind)
                                        && method.getDeclaringClass() != ExecutionDAO.class)) {
                            return result;
                        }
                        if (result instanceof InputStream in) {
                            byte[] data = in.readAllBytes();
                            BYTES.computeIfAbsent(key, k -> new LongAdder()).add(data.length);
                            return new ByteArrayInputStream(data);
                        }
                        long n = sizeOf(method.getName(), args, result);
                        if (n > 0) {
                            BYTES.computeIfAbsent(key, k -> new LongAdder()).add(n);
                        }
                        long data = dataSizeOf(method.getName(), args, result);
                        if (data > 0) {
                            BYTES.computeIfAbsent(key + DATA, k -> new LongAdder()).add(data);
                        }
                        return result;
                    });
        }

        private static boolean isRead(String method) {
            return method.startsWith("get")
                    || method.startsWith("exists")
                    || method.startsWith("find")
                    || method.startsWith("search");
        }

        private static long sizeOf(String method, Object[] args, Object result) {
            if ("upload".equals(method) && args != null && args.length == 3) {
                return args[2] instanceof Long n ? n : 0;
            }
            if (isRead(method)) {
                return result instanceof WorkflowModel
                                || result instanceof TaskModel
                                || result instanceof Collection<?>
                        ? json(result)
                        : 0;
            }
            long n = 0;
            if (args != null) {
                for (Object arg : args) {
                    if (arg instanceof WorkflowModel workflow) {
                        n += jsonWithoutTasks(workflow);
                    } else if (arg instanceof TaskModel || arg instanceof Collection<?>) {
                        n += json(arg);
                    }
                }
            }
            return n;
        }

        /** The bytes of the data in a write or a read: see {@link #DATA}. */
        private static long dataSizeOf(String method, Object[] args, Object result) {
            if ("upload".equals(method) || "download".equals(method)) {
                return 0;
            }
            if (isRead(method)) {
                return dataOf(result, true);
            }
            long n = 0;
            if (args != null) {
                for (Object arg : args) {
                    n += dataOf(arg, false);
                }
            }
            return n;
        }

        private static long dataOf(Object value, boolean withTasks) {
            if (value instanceof TaskModel task) {
                return json(task.getRawInputData()) + json(task.getRawOutputData());
            }
            if (value instanceof WorkflowModel workflow) {
                long n =
                        json(workflow.getRawInput())
                                + json(workflow.getRawOutput())
                                + json(workflow.getVariables());
                if (withTasks && workflow.getTasks() != null) {
                    for (TaskModel task : workflow.getTasks()) {
                        n += dataOf(task, false);
                    }
                }
                return n;
            }
            if (value instanceof Collection<?> values) {
                long n = 0;
                for (Object v : values) {
                    n += dataOf(v, withTasks);
                }
                return n;
            }
            return 0;
        }

        @SuppressWarnings("unchecked")
        private static long jsonWithoutTasks(WorkflowModel workflow) {
            Map<String, Object> map = MAPPER.convertValue(workflow, Map.class);
            map.remove("tasks");
            return json(map);
        }
    }
}
