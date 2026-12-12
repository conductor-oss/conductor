/*
 * Copyright 2021 Conductor Authors.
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
package com.netflix.conductor.core.config;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.convert.DataSizeUnit;
import org.springframework.boot.convert.DurationUnit;
import org.springframework.util.unit.DataSize;
import org.springframework.util.unit.DataUnit;

import com.netflix.conductor.model.TaskModel;

@ConfigurationProperties("conductor.app")
public class ConductorProperties {

    /**
     * Name of the stack within which the app is running. e.g. devint, testintg, staging, prod etc.
     */
    private String stack = "test";

    /** The id with the app has been registered. */
    private String appId = "conductor";

    /** The maximum number of threads to be allocated to the executor service threadpool. */
    private int executorServiceMaxThreadCount = 50;

    /** The timeout duration to set when a workflow is pushed to the decider queue. */
    @DurationUnit(ChronoUnit.SECONDS)
    private Duration workflowOffsetTimeout = Duration.ofSeconds(30);

    /**
     * The maximum timeout duration to set when a workflow with running task is pushed to the
     * decider queue.
     */
    @DurationUnit(ChronoUnit.SECONDS)
    private Duration maxPostponeDurationSeconds = Duration.ofSeconds(3600);

    /**
     * If set to true, a workflow blocked on an IN_PROGRESS HUMAN task is removed from the decider
     * queue instead of being repeatedly re-swept. It is re-queued automatically when the HUMAN task
     * is updated to a terminal status (see WorkflowExecutorOps#updateTask).
     */
    private boolean humanTaskPreventsDeciderQueue = true;

    /** The number of threads to use to do background sweep on active workflows. */
    private int sweeperThreadCount = Runtime.getRuntime().availableProcessors() * 2;

    /** The timeout (in milliseconds) for the polling of workflows to be swept. */
    private Duration sweeperWorkflowPollTimeout = Duration.ofMillis(2000);

    /** The number of threads to configure the threadpool in the event processor. */
    private int eventProcessorThreadCount = 2;

    /** Used to enable/disable the indexing of messages within event payloads. */
    private boolean eventMessageIndexingEnabled = true;

    /** Used to enable/disable the indexing of event execution results. */
    private boolean eventExecutionIndexingEnabled = true;

    /** Used to enable/disable the workflow execution lock. */
    private boolean workflowExecutionLockEnabled = true;

    /** The time (in milliseconds) for which the lock is leased for. */
    private Duration lockLeaseTime = Duration.ofMillis(60000);

    /**
     * The time (in milliseconds) for which the thread will block in an attempt to acquire the lock.
     */
    private Duration lockTimeToTry = Duration.ofMillis(500);

    /**
     * The time (in seconds) that is used to consider if a worker is actively polling for a task.
     */
    @DurationUnit(ChronoUnit.SECONDS)
    private Duration activeWorkerLastPollTimeout = Duration.ofSeconds(10);

    /**
     * The time (in seconds) for which a task execution will be postponed if being rate limited or
     * concurrent execution limited.
     */
    @DurationUnit(ChronoUnit.SECONDS)
    private Duration taskExecutionPostponeDuration = Duration.ofSeconds(60);

    /** Used to enable/disable the indexing of tasks. */
    private boolean taskIndexingEnabled = true;

    /** Used to enable/disable the indexing of task execution logs. */
    private boolean taskExecLogIndexingEnabled = true;

    /** Used to enable/disable asynchronous indexing to elasticsearch. */
    private boolean asyncIndexingEnabled = false;

    /**
     * Start SUB_WORKFLOW children inside the parent's decide instead of going through the
     * SUB_WORKFLOW queue.
     */
    private boolean subWorkflowSync = false;

    /** The number of threads to be used within the threadpool for system task workers. */
    private int systemTaskWorkerThreadCount = Runtime.getRuntime().availableProcessors() * 2;

    /** The max number of the threads to be polled within the threadpool for system task workers. */
    private int systemTaskMaxPollCount = systemTaskWorkerThreadCount;

    /**
     * The interval (in seconds) after which a system task will be checked by the system task worker
     * for completion.
     */
    @DurationUnit(ChronoUnit.SECONDS)
    private Duration systemTaskWorkerCallbackDuration = Duration.ofSeconds(30);

    /**
     * The interval (in milliseconds) at which system task queues will be polled by the system task
     * workers.
     */
    private Duration systemTaskWorkerPollInterval = Duration.ofMillis(50);

    /** The namespace for the system task workers to provide instance level isolation. */
    private String systemTaskWorkerExecutionNamespace = "";

    /**
     * The number of threads to be used within the threadpool for system task workers in each
     * isolation group.
     */
    private int isolatedSystemTaskWorkerThreadCount = 1;

    /**
     * Per-task-type worker overrides, keyed by task type name (e.g. "HTTP", "LLM_TEXT_COMPLETE"). A
     * positive {@code threadCount} gives the task type its own dedicated pool of that many threads,
     * which doubles as its in-flight cap: at most {@code threadCount} tasks of the type run
     * concurrently, and the poller never pops more messages than it has free capacity for. Types
     * without an entry share the common pool.
     *
     * <p>Example (YAML):
     *
     * <pre>
     * conductor:
     *   app:
     *     taskWorkerConfigs:
     *       HTTP:
     *         threadCount: 20
     *       LLM_TEXT_COMPLETE:
     *         threadCount: 4
     * </pre>
     */
    private Map<String, TaskWorkerConfig> taskWorkerConfigs = new HashMap<>();

    /** Limits and switches for native (code-first) workflows; see {@link NativeWorkflow}. */
    private NativeWorkflow nativeWorkflow = new NativeWorkflow();

    /**
     * Native workflows grow an execution's definition one continuation completion at a time. These
     * limits bound a single fragment and the definition it is appended to. Bound as {@code
     * conductor.app.nativeWorkflow.*}.
     */
    public static class NativeWorkflow {

        /**
         * When false, refuse native (code-first) workflows from their beginning: registration, a
         * start (of a registered or an inline definition), a restart and a full rerun. Runs already
         * going finish: their continuations, task completions, retries and reruns from a task are
         * not refused.
         */
        private boolean enabled = true;

        /** Maximum serialized size of one fragment. */
        private DataSize maxFragmentBytes = DataSize.ofMegabytes(1);

        /** Maximum number of tasks, nested ones included, in an execution's definition. */
        private int maxDefinitionTasks = 5000;

        /**
         * Percentage of {@code maxDefinitionTasks} at which an execution's growing definition is
         * logged as a warning and counted. 0 or less turns the warning off; above 100 it never
         * fires, because a definition cannot pass the limit.
         */
        private int definitionTasksWarnPercent = 80;

        /**
         * How long the worker that holds an execution in memory has to take a continuation offered
         * to it, and then again to complete it, before any worker of the code type may take it and
         * replay. It bounds the delay a worker that died or stalled adds to an execution pinned to
         * it; a continuation that takes its worker longer than this to complete is run by another
         * worker as well, and the first completion applies.
         */
        private Duration pinTimeout = Duration.ofSeconds(5);

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public DataSize getMaxFragmentBytes() {
            return maxFragmentBytes;
        }

        public void setMaxFragmentBytes(DataSize maxFragmentBytes) {
            this.maxFragmentBytes = maxFragmentBytes;
        }

        public int getMaxDefinitionTasks() {
            return maxDefinitionTasks;
        }

        public void setMaxDefinitionTasks(int maxDefinitionTasks) {
            this.maxDefinitionTasks = maxDefinitionTasks;
        }

        public int getDefinitionTasksWarnPercent() {
            return definitionTasksWarnPercent;
        }

        public void setDefinitionTasksWarnPercent(int definitionTasksWarnPercent) {
            this.definitionTasksWarnPercent = definitionTasksWarnPercent;
        }

        public Duration getPinTimeout() {
            return pinTimeout;
        }

        public void setPinTimeout(Duration pinTimeout) {
            this.pinTimeout = pinTimeout;
        }
    }

    public NativeWorkflow getNativeWorkflow() {
        return nativeWorkflow;
    }

    public void setNativeWorkflow(NativeWorkflow nativeWorkflow) {
        this.nativeWorkflow = nativeWorkflow;
    }

    public static class TaskWorkerConfig {

        /**
         * Number of dedicated threads for this task type — also its maximum in-flight task count. 0
         * = share the common pool.
         */
        private int threadCount = 0;

        public int getThreadCount() {
            return threadCount;
        }

        public void setThreadCount(int threadCount) {
            this.threadCount = threadCount;
        }
    }

    /**
     * The duration of workflow execution which qualifies a workflow as a short-running workflow
     * when async indexing to elasticsearch is enabled.
     */
    @DurationUnit(ChronoUnit.SECONDS)
    private Duration asyncUpdateShortRunningWorkflowDuration = Duration.ofSeconds(30);

    /**
     * The delay with which short-running workflows will be updated in the elasticsearch index when
     * async indexing is enabled.
     */
    @DurationUnit(ChronoUnit.SECONDS)
    private Duration asyncUpdateDelay = Duration.ofSeconds(60);

    /**
     * Used to control the validation for owner email field as mandatory within workflow and task
     * definitions.
     */
    private boolean ownerEmailMandatory = true;

    /**
     * The number of threads to be usde in Scheduler used for polling events from multiple event
     * queues. By default, a thread count equal to the number of CPU cores is chosen.
     */
    private int eventQueueSchedulerPollThreadCount = Runtime.getRuntime().availableProcessors();

    /** The time interval (in milliseconds) at which the default event queues will be polled. */
    private Duration eventQueuePollInterval = Duration.ofMillis(100);

    /** The number of messages to be polled from a default event queue in a single operation. */
    private int eventQueuePollCount = 10;

    /** The timeout (in milliseconds) for the poll operation on the default event queue. */
    private Duration eventQueueLongPollTimeout = Duration.ofMillis(1000);

    /**
     * The threshold of the workflow input payload size in KB beyond which the payload will be
     * stored in {@link com.netflix.conductor.common.utils.ExternalPayloadStorage}.
     */
    @DataSizeUnit(DataUnit.KILOBYTES)
    private DataSize workflowInputPayloadSizeThreshold = DataSize.ofKilobytes(5120L);

    /**
     * The maximum threshold of the workflow input payload size in KB beyond which input will be
     * rejected and the workflow will be marked as FAILED.
     */
    @DataSizeUnit(DataUnit.KILOBYTES)
    private DataSize maxWorkflowInputPayloadSizeThreshold = DataSize.ofKilobytes(10240L);

    /**
     * The threshold of the workflow output payload size in KB beyond which the payload will be
     * stored in {@link com.netflix.conductor.common.utils.ExternalPayloadStorage}.
     */
    @DataSizeUnit(DataUnit.KILOBYTES)
    private DataSize workflowOutputPayloadSizeThreshold = DataSize.ofKilobytes(5120L);

    /**
     * The maximum threshold of the workflow output payload size in KB beyond which output will be
     * rejected and the workflow will be marked as FAILED.
     */
    @DataSizeUnit(DataUnit.KILOBYTES)
    private DataSize maxWorkflowOutputPayloadSizeThreshold = DataSize.ofKilobytes(10240L);

    /**
     * The threshold of the task input payload size in KB beyond which the payload will be stored in
     * {@link com.netflix.conductor.common.utils.ExternalPayloadStorage}.
     */
    @DataSizeUnit(DataUnit.KILOBYTES)
    private DataSize taskInputPayloadSizeThreshold = DataSize.ofKilobytes(3072L);

    /**
     * The maximum threshold of the task input payload size in KB beyond which the task input will
     * be rejected and the task will be marked as FAILED_WITH_TERMINAL_ERROR.
     */
    @DataSizeUnit(DataUnit.KILOBYTES)
    private DataSize maxTaskInputPayloadSizeThreshold = DataSize.ofKilobytes(10240L);

    /**
     * The threshold of the task output payload size in KB beyond which the payload will be stored
     * in {@link com.netflix.conductor.common.utils.ExternalPayloadStorage}.
     */
    @DataSizeUnit(DataUnit.KILOBYTES)
    private DataSize taskOutputPayloadSizeThreshold = DataSize.ofKilobytes(3072L);

    /**
     * The maximum threshold of the task output payload size in KB beyond which the task input will
     * be rejected and the task will be marked as FAILED_WITH_TERMINAL_ERROR.
     */
    @DataSizeUnit(DataUnit.KILOBYTES)
    private DataSize maxTaskOutputPayloadSizeThreshold = DataSize.ofKilobytes(10240L);

    /**
     * The maximum threshold of the workflow variables payload size in KB beyond which the task
     * changes will be rejected and the task will be marked as FAILED_WITH_TERMINAL_ERROR.
     */
    @DataSizeUnit(DataUnit.KILOBYTES)
    private DataSize maxWorkflowVariablesPayloadSizeThreshold = DataSize.ofKilobytes(256L);

    /** Used to limit the size of task execution logs. */
    private int taskExecLogSizeLimit = 10;

    /**
     * This property defines the number of poll counts (executions) after which SystemTasks
     * implementing getEvaluationOffset should begin postponing the next execution.
     *
     * @see
     *     com.netflix.conductor.core.execution.tasks.WorkflowSystemTask#getEvaluationOffset(TaskModel,
     *     long)
     * @see com.netflix.conductor.core.execution.tasks.Join#getEvaluationOffset(TaskModel, long)
     */
    private int systemTaskPostponeThreshold = 200;

    /**
     * Timeout used by {@link com.netflix.conductor.core.execution.tasks.SystemTaskWorker} when
     * polling, i.e.: call to {@link com.netflix.conductor.dao.QueueDAO#pop(String, int, int)}.
     */
    @DurationUnit(ChronoUnit.MILLIS)
    private Duration systemTaskQueuePopTimeout = Duration.ofMillis(100);

    public String getStack() {
        return stack;
    }

    public void setStack(String stack) {
        this.stack = stack;
    }

    public String getAppId() {
        return appId;
    }

    public void setAppId(String appId) {
        this.appId = appId;
    }

    public int getExecutorServiceMaxThreadCount() {
        return executorServiceMaxThreadCount;
    }

    public void setExecutorServiceMaxThreadCount(int executorServiceMaxThreadCount) {
        this.executorServiceMaxThreadCount = executorServiceMaxThreadCount;
    }

    public Duration getWorkflowOffsetTimeout() {
        return workflowOffsetTimeout;
    }

    public void setWorkflowOffsetTimeout(Duration workflowOffsetTimeout) {
        this.workflowOffsetTimeout = workflowOffsetTimeout;
    }

    public Duration getMaxPostponeDurationSeconds() {
        return maxPostponeDurationSeconds;
    }

    public void setMaxPostponeDurationSeconds(Duration maxPostponeDurationSeconds) {
        this.maxPostponeDurationSeconds = maxPostponeDurationSeconds;
    }

    public boolean isHumanTaskPreventsDeciderQueue() {
        return humanTaskPreventsDeciderQueue;
    }

    public void setHumanTaskPreventsDeciderQueue(boolean humanTaskPreventsDeciderQueue) {
        this.humanTaskPreventsDeciderQueue = humanTaskPreventsDeciderQueue;
    }

    public int getSweeperThreadCount() {
        return sweeperThreadCount;
    }

    public void setSweeperThreadCount(int sweeperThreadCount) {
        this.sweeperThreadCount = sweeperThreadCount;
    }

    public Duration getSweeperWorkflowPollTimeout() {
        return sweeperWorkflowPollTimeout;
    }

    public void setSweeperWorkflowPollTimeout(Duration sweeperWorkflowPollTimeout) {
        this.sweeperWorkflowPollTimeout = sweeperWorkflowPollTimeout;
    }

    public int getEventProcessorThreadCount() {
        return eventProcessorThreadCount;
    }

    public void setEventProcessorThreadCount(int eventProcessorThreadCount) {
        this.eventProcessorThreadCount = eventProcessorThreadCount;
    }

    public boolean isEventMessageIndexingEnabled() {
        return eventMessageIndexingEnabled;
    }

    public void setEventMessageIndexingEnabled(boolean eventMessageIndexingEnabled) {
        this.eventMessageIndexingEnabled = eventMessageIndexingEnabled;
    }

    public boolean isEventExecutionIndexingEnabled() {
        return eventExecutionIndexingEnabled;
    }

    public void setEventExecutionIndexingEnabled(boolean eventExecutionIndexingEnabled) {
        this.eventExecutionIndexingEnabled = eventExecutionIndexingEnabled;
    }

    public boolean isWorkflowExecutionLockEnabled() {
        return workflowExecutionLockEnabled;
    }

    public void setWorkflowExecutionLockEnabled(boolean workflowExecutionLockEnabled) {
        this.workflowExecutionLockEnabled = workflowExecutionLockEnabled;
    }

    public Duration getLockLeaseTime() {
        return lockLeaseTime;
    }

    public void setLockLeaseTime(Duration lockLeaseTime) {
        this.lockLeaseTime = lockLeaseTime;
    }

    public Duration getLockTimeToTry() {
        return lockTimeToTry;
    }

    public void setLockTimeToTry(Duration lockTimeToTry) {
        this.lockTimeToTry = lockTimeToTry;
    }

    public Duration getActiveWorkerLastPollTimeout() {
        return activeWorkerLastPollTimeout;
    }

    public void setActiveWorkerLastPollTimeout(Duration activeWorkerLastPollTimeout) {
        this.activeWorkerLastPollTimeout = activeWorkerLastPollTimeout;
    }

    public Duration getTaskExecutionPostponeDuration() {
        return taskExecutionPostponeDuration;
    }

    public void setTaskExecutionPostponeDuration(Duration taskExecutionPostponeDuration) {
        this.taskExecutionPostponeDuration = taskExecutionPostponeDuration;
    }

    public boolean isTaskExecLogIndexingEnabled() {
        return taskExecLogIndexingEnabled;
    }

    public void setTaskExecLogIndexingEnabled(boolean taskExecLogIndexingEnabled) {
        this.taskExecLogIndexingEnabled = taskExecLogIndexingEnabled;
    }

    public boolean isTaskIndexingEnabled() {
        return taskIndexingEnabled;
    }

    public void setTaskIndexingEnabled(boolean taskIndexingEnabled) {
        this.taskIndexingEnabled = taskIndexingEnabled;
    }

    public boolean isAsyncIndexingEnabled() {
        return asyncIndexingEnabled;
    }

    public void setAsyncIndexingEnabled(boolean asyncIndexingEnabled) {
        this.asyncIndexingEnabled = asyncIndexingEnabled;
    }

    public boolean isSubWorkflowSync() {
        return subWorkflowSync;
    }

    public void setSubWorkflowSync(boolean subWorkflowSync) {
        this.subWorkflowSync = subWorkflowSync;
    }

    public int getSystemTaskWorkerThreadCount() {
        return systemTaskWorkerThreadCount;
    }

    public void setSystemTaskWorkerThreadCount(int systemTaskWorkerThreadCount) {
        this.systemTaskWorkerThreadCount = systemTaskWorkerThreadCount;
    }

    public int getSystemTaskMaxPollCount() {
        return systemTaskMaxPollCount;
    }

    public void setSystemTaskMaxPollCount(int systemTaskMaxPollCount) {
        this.systemTaskMaxPollCount = systemTaskMaxPollCount;
    }

    public Duration getSystemTaskWorkerCallbackDuration() {
        return systemTaskWorkerCallbackDuration;
    }

    public void setSystemTaskWorkerCallbackDuration(Duration systemTaskWorkerCallbackDuration) {
        this.systemTaskWorkerCallbackDuration = systemTaskWorkerCallbackDuration;
    }

    public Duration getSystemTaskWorkerPollInterval() {
        return systemTaskWorkerPollInterval;
    }

    public void setSystemTaskWorkerPollInterval(Duration systemTaskWorkerPollInterval) {
        this.systemTaskWorkerPollInterval = systemTaskWorkerPollInterval;
    }

    public String getSystemTaskWorkerExecutionNamespace() {
        return systemTaskWorkerExecutionNamespace;
    }

    public void setSystemTaskWorkerExecutionNamespace(String systemTaskWorkerExecutionNamespace) {
        this.systemTaskWorkerExecutionNamespace = systemTaskWorkerExecutionNamespace;
    }

    public int getIsolatedSystemTaskWorkerThreadCount() {
        return isolatedSystemTaskWorkerThreadCount;
    }

    public void setIsolatedSystemTaskWorkerThreadCount(int isolatedSystemTaskWorkerThreadCount) {
        this.isolatedSystemTaskWorkerThreadCount = isolatedSystemTaskWorkerThreadCount;
    }

    public Map<String, TaskWorkerConfig> getTaskWorkerConfigs() {
        return taskWorkerConfigs;
    }

    public void setTaskWorkerConfigs(Map<String, TaskWorkerConfig> taskWorkerConfigs) {
        this.taskWorkerConfigs = taskWorkerConfigs;
    }

    public Duration getAsyncUpdateShortRunningWorkflowDuration() {
        return asyncUpdateShortRunningWorkflowDuration;
    }

    public void setAsyncUpdateShortRunningWorkflowDuration(
            Duration asyncUpdateShortRunningWorkflowDuration) {
        this.asyncUpdateShortRunningWorkflowDuration = asyncUpdateShortRunningWorkflowDuration;
    }

    public Duration getAsyncUpdateDelay() {
        return asyncUpdateDelay;
    }

    public void setAsyncUpdateDelay(Duration asyncUpdateDelay) {
        this.asyncUpdateDelay = asyncUpdateDelay;
    }

    public boolean isOwnerEmailMandatory() {
        return ownerEmailMandatory;
    }

    public void setOwnerEmailMandatory(boolean ownerEmailMandatory) {
        this.ownerEmailMandatory = ownerEmailMandatory;
    }

    public int getEventQueueSchedulerPollThreadCount() {
        return eventQueueSchedulerPollThreadCount;
    }

    public void setEventQueueSchedulerPollThreadCount(int eventQueueSchedulerPollThreadCount) {
        this.eventQueueSchedulerPollThreadCount = eventQueueSchedulerPollThreadCount;
    }

    public Duration getEventQueuePollInterval() {
        return eventQueuePollInterval;
    }

    public void setEventQueuePollInterval(Duration eventQueuePollInterval) {
        this.eventQueuePollInterval = eventQueuePollInterval;
    }

    public int getEventQueuePollCount() {
        return eventQueuePollCount;
    }

    public void setEventQueuePollCount(int eventQueuePollCount) {
        this.eventQueuePollCount = eventQueuePollCount;
    }

    public Duration getEventQueueLongPollTimeout() {
        return eventQueueLongPollTimeout;
    }

    public void setEventQueueLongPollTimeout(Duration eventQueueLongPollTimeout) {
        this.eventQueueLongPollTimeout = eventQueueLongPollTimeout;
    }

    public DataSize getWorkflowInputPayloadSizeThreshold() {
        return workflowInputPayloadSizeThreshold;
    }

    public void setWorkflowInputPayloadSizeThreshold(DataSize workflowInputPayloadSizeThreshold) {
        this.workflowInputPayloadSizeThreshold = workflowInputPayloadSizeThreshold;
    }

    public DataSize getMaxWorkflowInputPayloadSizeThreshold() {
        return maxWorkflowInputPayloadSizeThreshold;
    }

    public void setMaxWorkflowInputPayloadSizeThreshold(
            DataSize maxWorkflowInputPayloadSizeThreshold) {
        this.maxWorkflowInputPayloadSizeThreshold = maxWorkflowInputPayloadSizeThreshold;
    }

    public DataSize getWorkflowOutputPayloadSizeThreshold() {
        return workflowOutputPayloadSizeThreshold;
    }

    public void setWorkflowOutputPayloadSizeThreshold(DataSize workflowOutputPayloadSizeThreshold) {
        this.workflowOutputPayloadSizeThreshold = workflowOutputPayloadSizeThreshold;
    }

    public DataSize getMaxWorkflowOutputPayloadSizeThreshold() {
        return maxWorkflowOutputPayloadSizeThreshold;
    }

    public void setMaxWorkflowOutputPayloadSizeThreshold(
            DataSize maxWorkflowOutputPayloadSizeThreshold) {
        this.maxWorkflowOutputPayloadSizeThreshold = maxWorkflowOutputPayloadSizeThreshold;
    }

    public DataSize getTaskInputPayloadSizeThreshold() {
        return taskInputPayloadSizeThreshold;
    }

    public void setTaskInputPayloadSizeThreshold(DataSize taskInputPayloadSizeThreshold) {
        this.taskInputPayloadSizeThreshold = taskInputPayloadSizeThreshold;
    }

    public DataSize getMaxTaskInputPayloadSizeThreshold() {
        return maxTaskInputPayloadSizeThreshold;
    }

    public void setMaxTaskInputPayloadSizeThreshold(DataSize maxTaskInputPayloadSizeThreshold) {
        this.maxTaskInputPayloadSizeThreshold = maxTaskInputPayloadSizeThreshold;
    }

    public DataSize getTaskOutputPayloadSizeThreshold() {
        return taskOutputPayloadSizeThreshold;
    }

    public void setTaskOutputPayloadSizeThreshold(DataSize taskOutputPayloadSizeThreshold) {
        this.taskOutputPayloadSizeThreshold = taskOutputPayloadSizeThreshold;
    }

    public DataSize getMaxTaskOutputPayloadSizeThreshold() {
        return maxTaskOutputPayloadSizeThreshold;
    }

    public void setMaxTaskOutputPayloadSizeThreshold(DataSize maxTaskOutputPayloadSizeThreshold) {
        this.maxTaskOutputPayloadSizeThreshold = maxTaskOutputPayloadSizeThreshold;
    }

    public DataSize getMaxWorkflowVariablesPayloadSizeThreshold() {
        return maxWorkflowVariablesPayloadSizeThreshold;
    }

    public void setMaxWorkflowVariablesPayloadSizeThreshold(
            DataSize maxWorkflowVariablesPayloadSizeThreshold) {
        this.maxWorkflowVariablesPayloadSizeThreshold = maxWorkflowVariablesPayloadSizeThreshold;
    }

    public int getTaskExecLogSizeLimit() {
        return taskExecLogSizeLimit;
    }

    public void setTaskExecLogSizeLimit(int taskExecLogSizeLimit) {
        this.taskExecLogSizeLimit = taskExecLogSizeLimit;
    }

    static final String MASKED_VALUE = "********";

    private static final String[] SENSITIVE_KEY_TOKENS = {
        "password", "secret", "token", "key", "credential"
    };

    /**
     * Returns the {@code conductor.}-prefixed system properties, with sensitive values masked.
     *
     * <p>Only {@code conductor.}-prefixed properties are returned; unrelated JVM system properties
     * (e.g. {@code sun.java.command}, {@code java.class.path}, {@code user.dir}) are omitted so
     * that secrets passed via {@code -D} are not disclosed through {@code GET /api/admin/config}.
     * Values whose key contains {@code password}, {@code secret}, {@code token}, {@code key}, or
     * {@code credential} are masked.
     *
     * @return the filtered, masked configuration map.
     */
    public Map<String, Object> getAll() {
        Map<String, Object> map = new HashMap<>();
        Properties props = System.getProperties();
        props.forEach(
                (key, value) -> {
                    String name = key.toString();
                    if (name.startsWith("conductor.")) {
                        map.put(name, isSensitiveKey(name) ? MASKED_VALUE : value);
                    }
                });
        return map;
    }

    private static boolean isSensitiveKey(String key) {
        String lower = key.toLowerCase();
        for (String token : SENSITIVE_KEY_TOKENS) {
            if (lower.contains(token)) {
                return true;
            }
        }
        return false;
    }

    public void setSystemTaskPostponeThreshold(int systemTaskPostponeThreshold) {
        this.systemTaskPostponeThreshold = systemTaskPostponeThreshold;
    }

    public int getSystemTaskPostponeThreshold() {
        return systemTaskPostponeThreshold;
    }

    public Duration getSystemTaskQueuePopTimeout() {
        return systemTaskQueuePopTimeout;
    }

    public void setSystemTaskQueuePopTimeout(Duration systemTaskQueuePopTimeout) {
        this.systemTaskQueuePopTimeout = systemTaskQueuePopTimeout;
    }
}
