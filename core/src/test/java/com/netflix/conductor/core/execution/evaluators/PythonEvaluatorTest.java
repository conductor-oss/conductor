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
package com.netflix.conductor.core.execution.evaluators;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.AfterClass;
import org.junit.Test;

import com.netflix.conductor.core.exception.TerminateWorkflowException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class PythonEvaluatorTest {

    private static final PythonEvaluator EVALUATOR = new PythonEvaluator();

    @AfterClass
    public static void closeEvaluator() {
        EVALUATOR.shutdown();
    }

    @Test
    public void testBasicEvaluationWithInputBindings() {
        Object result = EVALUATOR.evaluate("return value * 2", Map.of("value", 21));

        assertEquals(42, ((Number) result).intValue());
    }

    @Test
    public void testInputIdentifierCanStillBeReassigned() {
        Object result = EVALUATOR.evaluate("value = value + 1\nreturn value", Map.of("value", 41));

        assertEquals(42, ((Number) result).intValue());
    }

    @Test
    public void testReservedWordInputKeyCanBeReadAsData() {
        Object result =
                EVALUATOR.evaluate("return __conductor_inputs__['class']", Map.of("class", "v1"));

        assertEquals("v1", result);
    }

    @Test
    public void testInvalidIdentifierInputKeyCanBeReadAsData() {
        String key = "bad-key'].__import__('os').system('true') #";
        Object result =
                EVALUATOR.evaluate(
                        "return __conductor_inputs__[\"bad-key'].__import__('os').system('true') #\"]",
                        Map.of(key, 17));

        assertEquals(17, ((Number) result).intValue());
    }

    @Test(expected = TerminateWorkflowException.class)
    public void testRejectsNullInputMapKey() {
        Map<Object, Object> input = new HashMap<>();
        input.put(null, "value");

        EVALUATOR.evaluate("return 1", input);
    }

    @Test(expected = TerminateWorkflowException.class)
    public void testRejectsNonStringInputMapKey() {
        Map<Object, Object> input = new HashMap<>();
        input.put(1, "value");

        EVALUATOR.evaluate("return 1", input);
    }

    @Test
    public void testEmptyInputMap() {
        Object result = EVALUATOR.evaluate("return 42", Map.of());

        assertEquals(42, ((Number) result).intValue());
    }

    @Test
    public void testNestedMapInput() {
        Map<String, Object> input = Map.of("outer", Map.of("inner", Map.of("value", 23)));

        Object result = EVALUATOR.evaluate("return outer['inner']['value'] * 2", input);

        assertEquals(46, ((Number) result).intValue());
    }

    @Test
    public void testNestedInputMutationDoesNotChangeOriginalJavaMap() {
        Map<String, Object> nested = new HashMap<>();
        nested.put("value", 23);
        Map<String, Object> input = Map.of("nested", nested);

        Object result =
                EVALUATOR.evaluate("nested['changed'] = 42\nreturn nested['changed']", input);

        assertEquals(42, ((Number) result).intValue());
        assertFalse("Guest mutations must not change host input", nested.containsKey("changed"));
    }

    @Test
    public void testNestedInputIsAStandardPythonCollection() {
        Object result =
                EVALUATOR.evaluate(
                        "return nested.__class__.__module__",
                        Map.of("nested", Map.of("value", 23)));

        assertEquals("builtins", result);
    }

    @Test
    public void testNestedListInput() {
        Map<String, Object> input = Map.of("values", List.of(1, List.of(2, 3)));

        Object result = EVALUATOR.evaluate("return values[1][0] + values[0]", input);

        assertEquals(3, ((Number) result).intValue());
    }

    @Test
    public void testPrimitiveArrayInput() {
        Object result =
                EVALUATOR.evaluate(
                        "return values[0] + values[2]", Map.of("values", new int[] {4, 9, 12}));

        assertEquals(16, ((Number) result).intValue());
    }

    @Test
    public void testBooleanInputsAndResult() {
        Object result =
                EVALUATOR.evaluate(
                        "return enabled and not disabled",
                        Map.of("enabled", true, "disabled", false));

        assertEquals(Boolean.TRUE, result);
    }

    @Test
    public void testMultipleInputValues() {
        Object result =
                EVALUATOR.evaluate(
                        "return first + second * third",
                        Map.of("first", 4, "second", 5, "third", 6));

        assertEquals(34, ((Number) result).intValue());
    }

    @Test
    public void testNullInputValue() {
        Map<String, Object> input = new HashMap<>();
        input.put("value", null);

        Object result = EVALUATOR.evaluate("return value is None", input);

        assertEquals(Boolean.TRUE, result);
    }

    @Test
    public void testPythonCollectionResultConversion() {
        Object result = EVALUATOR.evaluate("return {'answer': [42]}", Map.of());

        assertTrue(result instanceof Map);
        Object answer = ((Map<?, ?>) result).get("answer");
        assertTrue(answer instanceof List);
        assertEquals(42, ((Number) ((List<?>) answer).get(0)).intValue());
    }

    @Test(expected = TerminateWorkflowException.class)
    public void testRejectsUnsupportedHostObjectInput() {
        EVALUATOR.evaluate("return 1", Map.of("hostObject", new Object()));
    }

    @Test(expected = TerminateWorkflowException.class)
    public void testCannotStartHostProcess() {
        EVALUATOR.evaluate("import os\nos.system('true')\nreturn value", Map.of("value", 1));
    }

    @Test(expected = TerminateWorkflowException.class)
    public void testCannotLookUpJavaHostClasses() {
        EVALUATOR.evaluate(
                "from java.lang import System\nreturn System.getProperty('user.home')", Map.of());
    }

    @Test(expected = TerminateWorkflowException.class)
    public void testCannotReadEnvironmentVariables() {
        EVALUATOR.evaluate("import os\nreturn os.environ['PATH']", Map.of());
    }

    @Test
    public void testCannotReadHostFile() throws Exception {
        Path file = Files.createTempFile("python-evaluator-sandbox", ".txt");
        try {
            Files.writeString(file, "test-only data");
            EVALUATOR.evaluate("return open(path).read(1)", Map.of("path", file.toString()));
            fail("Python evaluation should not be able to read host files");
        } catch (TerminateWorkflowException expected) {
            assertFalse(expected.getMessage().isEmpty());
        } finally {
            Files.deleteIfExists(file);
        }
    }

    @Test(expected = TerminateWorkflowException.class)
    public void testCannotCreateHostThreads() {
        EVALUATOR.evaluate(
                "import threading\nthreading.Thread(target=lambda: None).start()\nreturn True",
                Map.of());
    }

    @Test(expected = TerminateWorkflowException.class)
    public void testCannotAccessAnotherPolyglotContext() {
        EVALUATOR.evaluate("import polyglot\nreturn polyglot.eval('python', '1')", Map.of());
    }

    @Test(timeout = 10000, expected = TerminateWorkflowException.class)
    public void testInfiniteLoopIsInterrupted() {
        EVALUATOR.evaluate("while True:\n    pass\nreturn value", Map.of("value", 1));
    }

    @Test
    public void testConcurrentEvaluationsDoNotRejectOrdinaryLoad() throws Exception {
        int evaluationCount = 10;
        CountDownLatch ready = new CountDownLatch(evaluationCount);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService callers = Executors.newFixedThreadPool(evaluationCount);
        List<Future<Object>> evaluations = new ArrayList<>();

        try {
            for (int i = 0; i < evaluationCount; i++) {
                final int input = i;
                evaluations.add(
                        callers.submit(
                                () -> {
                                    ready.countDown();
                                    if (!start.await(5, TimeUnit.SECONDS)) {
                                        throw new IllegalStateException(
                                                "Concurrent evaluation start timed out");
                                    }
                                    return EVALUATOR.evaluate(
                                            "return value * 2", Map.of("value", input));
                                }));
            }

            assertTrue("All evaluation threads should be ready", ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            for (int i = 0; i < evaluationCount; i++) {
                assertEquals(
                        i * 2, ((Number) evaluations.get(i).get(10, TimeUnit.SECONDS)).intValue());
            }
        } finally {
            start.countDown();
            callers.shutdownNow();
            assertTrue(
                    "Test executor should terminate",
                    callers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test(timeout = 20000)
    public void testExecutorSaturationIsReportedExplicitly() throws Exception {
        int submissionCount = 21;
        CountDownLatch ready = new CountDownLatch(submissionCount);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService callers = Executors.newFixedThreadPool(submissionCount);
        List<Future<Boolean>> submissions = new ArrayList<>();

        try {
            for (int i = 0; i < submissionCount; i++) {
                submissions.add(
                        callers.submit(
                                () -> {
                                    ready.countDown();
                                    if (!start.await(5, TimeUnit.SECONDS)) {
                                        throw new IllegalStateException(
                                                "Saturation test start timed out");
                                    }
                                    try {
                                        EVALUATOR.evaluate(
                                                "while True:\n    pass\nreturn value",
                                                Map.of("value", 1));
                                        return false;
                                    } catch (TerminateWorkflowException e) {
                                        return "Python evaluator is overloaded or shutting down"
                                                .equals(e.getMessage());
                                    }
                                }));
            }

            assertTrue("All saturation callers should be ready", ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            int rejectedForCapacity = 0;
            for (Future<Boolean> submission : submissions) {
                if (submission.get(15, TimeUnit.SECONDS)) {
                    rejectedForCapacity++;
                }
            }
            assertTrue(
                    "Full executor capacity should produce an explicit overload result",
                    rejectedForCapacity > 0);
        } finally {
            start.countDown();
            callers.shutdownNow();
            assertTrue(
                    "Saturation test callers should terminate",
                    callers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    public void testEvaluatorCanBeShutDownAndRejectsNewEvaluations() throws Exception {
        PythonEvaluator evaluator = new PythonEvaluator();
        evaluator.shutdown();

        try {
            evaluator.evaluate("return value", Map.of("value", 1));
            fail("A stopped evaluator should reject new evaluations");
        } catch (TerminateWorkflowException expected) {
            assertEquals("Python evaluator is shutting down", expected.getMessage());
        }
        assertEquals(0, activeContextCount(evaluator));
        assertTrue(engineClosed(evaluator));
    }

    @Test
    public void testEscapedStringsRoundTripUnchanged() {
        String value = "quote\" back\\slash\nnewline\ttab nul\u0000 unit\u001f \u00e9\ud83d\ude00";

        assertEquals(value, EVALUATOR.evaluate("return value", Map.of("value", value)));
    }

    @Test
    public void testInjectionLikeValueRemainsData() {
        String value = "'];import os;os.system('true');x=['";

        assertEquals(value, EVALUATOR.evaluate("return value", Map.of("value", value)));
    }

    @Test
    public void testEmptyStringValue() {
        assertEquals("", EVALUATOR.evaluate("return value", Map.of("value", "")));
    }

    @Test
    public void testMultilineLoopExpression() {
        Object result =
                EVALUATOR.evaluate(
                        "total = 0\nfor item in values:\n    total += item\nreturn total",
                        Map.of("values", List.of(1, 2, 3)));

        assertEquals(6, ((Number) result).intValue());
    }

    @Test(expected = TerminateWorkflowException.class)
    public void testRejectsCyclicInput() {
        Map<String, Object> cyclic = new HashMap<>();
        cyclic.put("self", cyclic);

        EVALUATOR.evaluate("return 1", Map.of("value", cyclic));
    }

    @Test(expected = TerminateWorkflowException.class)
    public void testRejectsExcessiveInputNesting() {
        Object nested = "leaf";
        for (int i = 0; i < 101; i++) {
            nested = Map.of("nested", nested);
        }

        EVALUATOR.evaluate("return 1", Map.of("value", nested));
    }

    @Test(expected = TerminateWorkflowException.class)
    public void testRejectsNonFiniteInputNumbers() {
        EVALUATOR.evaluate("return 1", Map.of("value", Double.NaN));
    }

    @Test(expected = TerminateWorkflowException.class)
    public void testRejectsOversizedInputCollection() {
        List<Integer> values = new ArrayList<>(100_001);
        for (int i = 0; i < 100_001; i++) {
            values.add(i);
        }

        EVALUATOR.evaluate("return 1", Map.of("values", values));
    }

    @Test
    public void testPythonDictWithNonStringKeys() {
        Object result = EVALUATOR.evaluate("return {1: 'one', None: 'none'}", Map.of());

        assertTrue(result instanceof Map);
        assertEquals("one", ((Map<?, ?>) result).get(1));
        assertEquals("none", ((Map<?, ?>) result).get(null));
    }

    @Test(expected = TerminateWorkflowException.class)
    public void testRejectsUnsupportedPythonResult() {
        EVALUATOR.evaluate("return lambda: 1", Map.of());
    }

    @Test(expected = TerminateWorkflowException.class)
    public void testRejectsDeeplyNestedPythonResult() {
        EVALUATOR.evaluate("x = 1\nfor i in range(101):\n    x = [x]\nreturn x", Map.of());
    }

    @Test(expected = TerminateWorkflowException.class)
    public void testRejectsOversizedPythonResult() {
        EVALUATOR.evaluate("return list(range(100001))", Map.of());
    }

    @Test(expected = TerminateWorkflowException.class)
    public void testCannotUseNativeAccess() {
        EVALUATOR.evaluate("import ctypes\nctypes.CDLL(None)\nreturn True", Map.of());
    }

    @Test(expected = TerminateWorkflowException.class)
    public void testCannotStartSubprocess() {
        EVALUATOR.evaluate("import subprocess\nsubprocess.run(['true'])\nreturn True", Map.of());
    }

    @Test(expected = TerminateWorkflowException.class)
    public void testCannotLookUpJavaClassWithJavaType() {
        EVALUATOR.evaluate("Java.type('java.lang.System')", Map.of());
    }

    @Test(expected = TerminateWorkflowException.class)
    public void testEmptyExpressionIsRejected() {
        EVALUATOR.evaluate("", Map.of());
    }

    @Test
    public void testStatementLimitStopsRunawayEvaluationAndClosesContext() throws Exception {
        int contextsBefore = activeContextCount(EVALUATOR);

        try {
            EVALUATOR.evaluate("while True:\n    pass", Map.of());
            fail("A runaway expression should be stopped by the statement limit");
        } catch (TerminateWorkflowException expected) {
            assertTrue(
                    "Statement limit should be reported explicitly: " + expected.getMessage(),
                    expected.getMessage().contains("statement limit"));
        }

        assertEquals(
                "Contexts must be closed after a resource-limit failure",
                contextsBefore,
                activeContextCount(EVALUATOR));
    }

    @Test(timeout = 20000)
    public void testShutdownInterruptsActiveEvaluation() throws Exception {
        PythonEvaluator evaluator = new PythonEvaluator();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        Future<Object> pending =
                caller.submit(
                        () ->
                                evaluator.evaluate(
                                        "import time\ntime.sleep(10)\nreturn True", Map.of()));

        try {
            awaitCondition(() -> activeContextCount(evaluator) >= 1, 5_000);
            evaluator.shutdown();

            try {
                pending.get(10, TimeUnit.SECONDS);
                fail("An evaluation running during shutdown must not complete normally");
            } catch (ExecutionException expected) {
                assertTrue(expected.getCause() instanceof TerminateWorkflowException);
            }
            assertEquals(0, activeContextCount(evaluator));
            assertTrue(engineClosed(evaluator));
        } finally {
            caller.shutdownNow();
            evaluator.shutdown();
        }
    }

    private static int activeContextCount(PythonEvaluator evaluator) {
        try {
            Field field = PythonEvaluator.class.getDeclaredField("activeContexts");
            field.setAccessible(true);
            return ((Set<?>) field.get(evaluator)).size();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static boolean engineClosed(PythonEvaluator evaluator) {
        try {
            Field field = PythonEvaluator.class.getDeclaredField("engineClosed");
            field.setAccessible(true);
            return (Boolean) field.get(evaluator);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static void awaitCondition(BooleanSupplier condition, long timeoutMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) {
                fail("Condition was not met within " + timeoutMillis + " ms");
            }
            Thread.yield();
        }
    }

    @Test
    public void testRepeatedEvaluatorLifecyclesDoNotLeakThreads() throws Exception {
        long threadsBefore = countEvaluatorThreads();

        for (int i = 0; i < 2; i++) {
            PythonEvaluator evaluator = new PythonEvaluator();
            try {
                assertEquals(
                        42,
                        ((Number) evaluator.evaluate("return value * 2", Map.of("value", 21)))
                                .intValue());
            } finally {
                evaluator.shutdown();
            }
            assertEquals(0, activeContextCount(evaluator));
            assertTrue(engineClosed(evaluator));
        }

        assertEquals(threadsBefore, countEvaluatorThreads());
    }

    private static long countEvaluatorThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.getName().startsWith("conductor-python-evaluator-"))
                .count();
    }
}
