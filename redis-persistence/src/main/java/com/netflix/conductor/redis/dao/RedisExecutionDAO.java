/*
 * Copyright 2022 Conductor Authors.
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
package com.netflix.conductor.redis.dao;

import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

import com.netflix.conductor.common.metadata.events.EventExecution;
import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.core.exception.TransientException;
import com.netflix.conductor.core.utils.QueueUtils;
import com.netflix.conductor.dao.ConcurrentExecutionLimitDAO;
import com.netflix.conductor.dao.ExecutionDAO;
import com.netflix.conductor.dao.QueueDAO;
import com.netflix.conductor.metrics.Monitors;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.redis.config.AnyRedisCondition;
import com.netflix.conductor.redis.config.RedisProperties;
import com.netflix.conductor.redis.jedis.JedisProxy;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;
import tools.jackson.databind.ObjectMapper;

@Component
@Conditional(AnyRedisCondition.class)
public class RedisExecutionDAO extends BaseDynoDAO
        implements ExecutionDAO, ConcurrentExecutionLimitDAO {

    public static final Logger LOGGER = LoggerFactory.getLogger(RedisExecutionDAO.class);

    // Keys Families
    private static final String TASK_LIMIT_BUCKET = "TASK_LIMIT_BUCKET";
    private static final String IN_PROGRESS_TASKS = "IN_PROGRESS_TASKS";
    private static final String TASKS_IN_PROGRESS_STATUS =
            "TASKS_IN_PROGRESS_STATUS"; // Tasks which are in IN_PROGRESS status.
    private static final String WORKFLOW_TO_TASKS = "WORKFLOW_TO_TASKS";
    private static final String SCHEDULED_TASKS = "SCHEDULED_TASKS";
    private static final String TASK = "TASK";
    private static final String WORKFLOW = "WORKFLOW";
    private static final String PENDING_WORKFLOWS = "PENDING_WORKFLOWS";
    private static final String WORKFLOW_DEF_TO_WORKFLOWS = "WORKFLOW_DEF_TO_WORKFLOWS";
    private static final String CORR_ID_TO_WORKFLOWS = "CORR_ID_TO_WORKFLOWS";
    private static final String EVENT_EXECUTION = "EVENT_EXECUTION";
    private final int ttlEventExecutionSeconds;
    private final QueueDAO queueDAO;

    /** True: load the tasks of a workflow in one batched read; false: one GET per task. */
    private final boolean batchedTaskReads;

    /** True: gzip the workflow and task payloads on write. Reads take gzip or JSON either way. */
    private final boolean compressPayloads;

    public RedisExecutionDAO(
            JedisProxy jedisProxy,
            ObjectMapper objectMapper,
            ConductorProperties conductorProperties,
            RedisProperties properties,
            QueueDAO queueDAO) {
        super(jedisProxy, objectMapper, conductorProperties, properties);

        ttlEventExecutionSeconds = (int) properties.getEventExecutionPersistenceTTL().getSeconds();
        this.batchedTaskReads = properties.isBatchedTaskReadsEnabled();
        LOGGER.info(
                "Task reads for a workflow: {}",
                batchedTaskReads ? "one batched read" : "one GET per task");
        this.compressPayloads = properties.isPayloadCompressionEnabled();
        LOGGER.info(
                "Workflow and task payloads are written to Redis as {}",
                compressPayloads ? "gzip" : "JSON");
        this.queueDAO = queueDAO;
    }

    /** A payload as it is stored: gzip when compression is on, else its UTF-8 bytes. */
    private byte[] encode(String payload) {
        return compressPayloads ? GZipUtils.zip(payload) : payload.getBytes(StandardCharsets.UTF_8);
    }

    /** A stored payload as JSON, whichever way it was written; null for a missing one. */
    private static String decode(byte[] stored) {
        if (stored == null) {
            return null;
        }
        return new String(
                GZipUtils.isGzip(stored) ? GZipUtils.unzip(stored) : stored,
                StandardCharsets.UTF_8);
    }

    private static String dateStr(Long timeInMs) {
        Date date = new Date(timeInMs);
        return dateStr(date);
    }

    private static String dateStr(Date date) {
        SimpleDateFormat format = new SimpleDateFormat("yyyyMMdd");
        return format.format(date);
    }

    private static List<String> dateStrBetweenDates(Long startdatems, Long enddatems) {
        List<String> dates = new ArrayList<>();
        Calendar calendar = new GregorianCalendar();
        Date startdate = new Date(startdatems);
        Date enddate = new Date(enddatems);
        calendar.setTime(startdate);
        while (calendar.getTime().before(enddate) || calendar.getTime().equals(enddate)) {
            Date result = calendar.getTime();
            dates.add(dateStr(result));
            calendar.add(Calendar.DATE, 1);
        }
        return dates;
    }

    @Override
    public List<TaskModel> getPendingTasksByWorkflow(String taskName, String workflowId) {
        List<TaskModel> tasks = new LinkedList<>();

        List<TaskModel> pendingTasks = getPendingTasksForTaskType(taskName);
        pendingTasks.forEach(
                pendingTask -> {
                    if (pendingTask.getWorkflowInstanceId().equals(workflowId)) {
                        tasks.add(pendingTask);
                    }
                });

        return tasks;
    }

    @Override
    public List<TaskModel> getTasks(String taskDefName, String startKey, int count) {
        List<TaskModel> tasks = new LinkedList<>();

        List<TaskModel> pendingTasks = getPendingTasksForTaskType(taskDefName);
        boolean startKeyFound = startKey == null;
        int foundcount = 0;
        for (TaskModel pendingTask : pendingTasks) {
            if (!startKeyFound) {
                if (pendingTask.getTaskId().equals(startKey)) {
                    startKeyFound = true;
                    if (startKey != null) {
                        continue;
                    }
                }
            }
            if (startKeyFound && foundcount < count) {
                tasks.add(pendingTask);
                foundcount++;
            }
        }
        return tasks;
    }

    @Override
    public List<TaskModel> createTasks(List<TaskModel> tasks) {

        List<TaskModel> tasksCreated = new LinkedList<>();

        for (TaskModel task : tasks) {
            validate(task);

            recordRedisDaoRequests("createTask", task.getTaskType(), task.getWorkflowType());

            String taskKey = task.getReferenceTaskName() + "" + task.getRetryCount();
            Long added =
                    jedisProxy.hset(
                            nsKey(SCHEDULED_TASKS, task.getWorkflowInstanceId()),
                            taskKey,
                            task.getTaskId());
            if (added < 1) {
                LOGGER.debug(
                        "Task already scheduled, skipping the run "
                                + task.getTaskId()
                                + ", ref="
                                + task.getReferenceTaskName()
                                + ", key="
                                + taskKey);
                continue;
            }

            if (task.getStatus() != null
                    && !task.getStatus().isTerminal()
                    && task.getScheduledTime() == 0) {
                task.setScheduledTime(System.currentTimeMillis());
            }

            correlateTaskToWorkflowInDS(task.getTaskId(), task.getWorkflowInstanceId());
            LOGGER.debug(
                    "Scheduled task added to WORKFLOW_TO_TASKS workflowId: {}, taskId: {}, taskType: {} during createTasks",
                    task.getWorkflowInstanceId(),
                    task.getTaskId(),
                    task.getTaskType());

            String inProgressTaskKey = nsKey(IN_PROGRESS_TASKS, task.getTaskDefName());
            jedisProxy.sadd(inProgressTaskKey, task.getTaskId());
            LOGGER.debug(
                    "Scheduled task added to IN_PROGRESS_TASKS with inProgressTaskKey: {}, workflowId: {}, taskId: {}, taskType: {} during createTasks",
                    inProgressTaskKey,
                    task.getWorkflowInstanceId(),
                    task.getTaskId(),
                    task.getTaskType());

            updateTask(task);
            tasksCreated.add(task);
        }

        return tasksCreated;
    }

    @Override
    public void updateTask(TaskModel task) {
        updateConcurrencyBookkeeping(task);
        String payload = toJson(task);
        recordTaskPayload(task, payload);
        jedisProxy.set(nsKey(TASK, task.getTaskId()), encode(payload));
        LOGGER.debug(
                "Workflow task payload saved to TASK with taskKey: {}, workflowId: {}, taskId: {}, taskType: {} during updateTask",
                nsKey(TASK, task.getTaskId()),
                task.getWorkflowInstanceId(),
                task.getTaskId(),
                task.getTaskType());
        updateTaskMembership(task);
    }

    /**
     * Writes a task's payload only if the stored task has not finished, in one step:
     * KEYS=[taskKey], ARGV=[payload, expected, the terminal statuses...]. Returns 1 when it wrote,
     * 0 when the stored task is gone or has a terminal status.
     *
     * <p>The script cannot read a gzip payload. For one it returns -1; the caller then reads the
     * stored task, checks its status and passes what it read as {@code expected}, and the script
     * writes only if that is still what is stored (-1 again if not). An empty {@code expected}
     * means the script checks the status itself.
     */
    private static final String SET_TASK_IF_NOT_TERMINAL =
            "local stored = redis.call('GET', KEYS[1])\n"
                    + "if not stored then return 0 end\n"
                    + "if ARGV[2] ~= '' then\n"
                    + "  if stored ~= ARGV[2] then return -1 end\n"
                    + "elseif string.byte(stored, 1) == 31 then\n"
                    + "  return -1\n"
                    + "else\n"
                    + "  local ok, task = pcall(cjson.decode, stored)\n"
                    + "  if ok and type(task) == 'table' then\n"
                    + "    for i = 3, #ARGV do\n"
                    + "      if task['status'] == ARGV[i] then return 0 end\n"
                    + "    end\n"
                    + "  end\n"
                    + "end\n"
                    + "redis.call('SET', KEYS[1], ARGV[1])\n"
                    + "return 1";

    private static final List<String> TERMINAL_TASK_STATUSES =
            Arrays.stream(TaskModel.Status.values())
                    .filter(TaskModel.Status::isTerminal)
                    .map(Enum::name)
                    .toList();

    /** The SHA of SET_TASK_IF_NOT_TERMINAL once loaded (the same on every node). */
    private volatile String setTaskIfNotTerminalSha;

    /**
     * The payload is written by a script that checks the stored task's status first, so two updates
     * of the same task need no lock: the first terminal write wins. A store that runs no scripts
     * (the in-memory one) reads, checks and writes instead.
     */
    @Override
    public boolean updateTaskIfNotTerminal(TaskModel task) {
        String payload = toJson(task);
        String key = nsKey(TASK, task.getTaskId());
        boolean readFirst = compressPayloads;
        byte[] expected = new byte[0];
        Object written;
        while (true) {
            if (readFirst) {
                expected = jedisProxy.getBytes(key);
                if (expected == null) {
                    return false;
                }
                TaskModel.Status stored = readValue(decode(expected), TaskModel.class).getStatus();
                if (stored != null && stored.isTerminal()) {
                    return false;
                }
            }
            written = setTaskIfNotTerminal(key, encode(payload), expected);
            if (written == null || ((Number) written).longValue() != -1L) {
                break;
            }
            // the stored task is gzip, or it changed after it was read: read it and try again
            readFirst = true;
        }
        if (written == null) {
            return ExecutionDAO.super.updateTaskIfNotTerminal(task);
        }
        if (((Number) written).longValue() != 1L) {
            return false;
        }
        recordTaskPayload(task, payload);
        updateConcurrencyBookkeeping(task);
        updateTaskMembership(task);
        return true;
    }

    /** Runs SET_TASK_IF_NOT_TERMINAL: 1, 0 or -1, or null when the store runs no scripts. */
    private Object setTaskIfNotTerminal(String key, byte[] payload, byte[] expected) {
        List<byte[]> keys = List.of(key.getBytes(StandardCharsets.UTF_8));
        List<byte[]> args = new ArrayList<>(TERMINAL_TASK_STATUSES.size() + 2);
        args.add(payload);
        args.add(expected);
        for (String status : TERMINAL_TASK_STATUSES) {
            args.add(status.getBytes(StandardCharsets.UTF_8));
        }
        String sha = setTaskIfNotTerminalSha;
        if (sha == null && (sha = loadSetTaskIfNotTerminal(key)) == null) {
            return null;
        }
        try {
            return jedisProxy.evalsha(sha.getBytes(StandardCharsets.UTF_8), keys, args);
        } catch (RuntimeException e) {
            if (e.getMessage() == null || !e.getMessage().contains("NOSCRIPT")) {
                throw e;
            }
            // the node lost its scripts (a restart, a failover) or never had it (another shard)
            sha = loadSetTaskIfNotTerminal(key);
            return sha == null
                    ? null
                    : jedisProxy.evalsha(sha.getBytes(StandardCharsets.UTF_8), keys, args);
        }
    }

    private String loadSetTaskIfNotTerminal(String sampleKey) {
        byte[] sha =
                jedisProxy.scriptLoad(
                        SET_TASK_IF_NOT_TERMINAL.getBytes(StandardCharsets.UTF_8),
                        sampleKey.getBytes(StandardCharsets.UTF_8));
        if (sha == null || sha.length == 0) {
            return null;
        }
        String loaded = new String(sha, StandardCharsets.UTF_8);
        setTaskIfNotTerminalSha = loaded;
        return loaded;
    }

    private void recordTaskPayload(TaskModel task, String payload) {
        recordRedisDaoPayloadSize(
                "updateTask",
                payload.length(),
                task.getTaskDefinition().map(TaskDef::getName).orElse("n/a"),
                task.getWorkflowType());
        recordRedisDaoRequests("updateTask", task.getTaskType(), task.getWorkflowType());
    }

    /** The concurrency-limit sets of a task's definition, as its new status has them. */
    private void updateConcurrencyBookkeeping(TaskModel task) {
        Optional<TaskDef> taskDefinition = task.getTaskDefinition();

        if (taskDefinition.isPresent() && taskDefinition.get().concurrencyLimit() > 0) {

            if (task.getStatus() != null && task.getStatus().equals(TaskModel.Status.IN_PROGRESS)) {
                jedisProxy.sadd(
                        nsKey(TASKS_IN_PROGRESS_STATUS, task.getTaskDefName()), task.getTaskId());
                LOGGER.debug(
                        "Workflow Task added to TASKS_IN_PROGRESS_STATUS with tasksInProgressKey: {}, workflowId: {}, taskId: {}, taskType: {}, taskStatus: {} during updateTask",
                        nsKey(TASKS_IN_PROGRESS_STATUS, task.getTaskDefName(), task.getTaskId()),
                        task.getWorkflowInstanceId(),
                        task.getTaskId(),
                        task.getTaskType(),
                        task.getStatus().name());
            } else {
                jedisProxy.srem(
                        nsKey(TASKS_IN_PROGRESS_STATUS, task.getTaskDefName()), task.getTaskId());
                LOGGER.debug(
                        "Workflow Task removed from TASKS_IN_PROGRESS_STATUS with tasksInProgressKey: {}, workflowId: {}, taskId: {}, taskType: {}, taskStatus: {} during updateTask",
                        nsKey(TASKS_IN_PROGRESS_STATUS, task.getTaskDefName(), task.getTaskId()),
                        task.getWorkflowInstanceId(),
                        task.getTaskId(),
                        task.getTaskType(),
                        task.getStatus().name());
                String key = nsKey(TASK_LIMIT_BUCKET, task.getTaskDefName());
                jedisProxy.zrem(key, task.getTaskId());
                LOGGER.debug(
                        "Workflow Task removed from TASK_LIMIT_BUCKET with taskLimitBucketKey: {}, workflowId: {}, taskId: {}, taskType: {}, taskStatus: {} during updateTask",
                        key,
                        task.getWorkflowInstanceId(),
                        task.getTaskId(),
                        task.getTaskType(),
                        task.getStatus().name());
                if (task.getStatus() != null && task.getStatus().isTerminal()) {
                    String queueName = QueueUtils.getQueueName(task);
                    List<String> nextIds = queueDAO.peekFirstIds(queueName, 1);
                    if (nextIds != null && !nextIds.isEmpty()) {
                        LOGGER.debug(
                                "Concurrency slot freed for {}, releasing postponed task {}",
                                task.getTaskDefName(),
                                nextIds.get(0));
                        queueDAO.resetOffsetTime(queueName, nextIds.get(0));
                    }
                }
            }
        }
    }

    /** The in-progress set and the workflow's task set, once the task is written. */
    private void updateTaskMembership(TaskModel task) {
        if (task.getStatus() != null && task.getStatus().isTerminal()) {
            jedisProxy.srem(nsKey(IN_PROGRESS_TASKS, task.getTaskDefName()), task.getTaskId());
            LOGGER.debug(
                    "Workflow Task removed from TASKS_IN_PROGRESS_STATUS with tasksInProgressKey: {}, workflowId: {}, taskId: {}, taskType: {}, taskStatus: {} during updateTask",
                    nsKey(IN_PROGRESS_TASKS, task.getTaskDefName()),
                    task.getWorkflowInstanceId(),
                    task.getTaskId(),
                    task.getTaskType(),
                    task.getStatus().name());
        }

        Set<String> taskIds =
                jedisProxy.smembers(nsKey(WORKFLOW_TO_TASKS, task.getWorkflowInstanceId()));
        if (!taskIds.contains(task.getTaskId())) {
            correlateTaskToWorkflowInDS(task.getTaskId(), task.getWorkflowInstanceId());
        }
    }

    @Override
    public boolean exceedsLimit(TaskModel task) {
        Optional<TaskDef> taskDefinition = task.getTaskDefinition();
        if (taskDefinition.isEmpty()) {
            return false;
        }
        int limit = taskDefinition.get().concurrencyLimit();
        if (limit <= 0) {
            return false;
        }

        long current = getInProgressTaskCount(task.getTaskDefName());
        if (current >= limit) {
            LOGGER.info(
                    "Task execution count limited. task - {}:{}, limit: {}, current: {}",
                    task.getTaskId(),
                    task.getTaskDefName(),
                    limit,
                    current);
            Monitors.recordTaskConcurrentExecutionLimited(task.getTaskDefName(), limit);
            return true;
        }

        String rateLimitKey = nsKey(TASK_LIMIT_BUCKET, task.getTaskDefName());
        double score = System.currentTimeMillis();
        String taskId = task.getTaskId();
        jedisProxy.zaddnx(rateLimitKey, score, taskId);
        recordRedisDaoRequests("checkTaskRateLimiting", task.getTaskType(), task.getWorkflowType());

        List<String> ids = jedisProxy.zrangeByScore(rateLimitKey, 0, score + 1, Integer.MAX_VALUE);
        boolean rateLimited = !ids.contains(taskId);
        if (rateLimited) {
            LOGGER.info(
                    "Task execution count limited. task - {}:{}, limit: {}, current: {}",
                    task.getTaskId(),
                    task.getTaskDefName(),
                    limit,
                    current);
            String inProgressKey = nsKey(TASKS_IN_PROGRESS_STATUS, task.getTaskDefName());
            // Cleanup any items that are still present in the rate limit bucket but not in progress
            // anymore!
            ids.stream()
                    .filter(id -> !jedisProxy.sismember(inProgressKey, id))
                    .forEach(id2 -> jedisProxy.zrem(rateLimitKey, id2));
            Monitors.recordTaskRateLimited(task.getTaskDefName(), limit);
        }
        return rateLimited;
    }

    private void removeTaskMappings(TaskModel task) {
        String taskKey = task.getReferenceTaskName() + "" + task.getRetryCount();

        jedisProxy.hdel(nsKey(SCHEDULED_TASKS, task.getWorkflowInstanceId()), taskKey);
        jedisProxy.srem(nsKey(IN_PROGRESS_TASKS, task.getTaskDefName()), task.getTaskId());
        jedisProxy.srem(nsKey(WORKFLOW_TO_TASKS, task.getWorkflowInstanceId()), task.getTaskId());
        jedisProxy.srem(nsKey(TASKS_IN_PROGRESS_STATUS, task.getTaskDefName()), task.getTaskId());
        jedisProxy.zrem(nsKey(TASK_LIMIT_BUCKET, task.getTaskDefName()), task.getTaskId());
    }

    private void removeTaskMappingsWithExpiry(TaskModel task) {
        String taskKey = task.getReferenceTaskName() + "" + task.getRetryCount();

        jedisProxy.hdel(nsKey(SCHEDULED_TASKS, task.getWorkflowInstanceId()), taskKey);
        jedisProxy.srem(nsKey(IN_PROGRESS_TASKS, task.getTaskDefName()), task.getTaskId());
        jedisProxy.srem(nsKey(TASKS_IN_PROGRESS_STATUS, task.getTaskDefName()), task.getTaskId());
        jedisProxy.zrem(nsKey(TASK_LIMIT_BUCKET, task.getTaskDefName()), task.getTaskId());
    }

    @Override
    public boolean removeTask(String taskId) {
        TaskModel task = getTask(taskId);
        if (task == null) {
            LOGGER.warn("No such task found by id {}", taskId);
            return false;
        }
        removeTaskMappings(task);

        jedisProxy.del(nsKey(TASK, task.getTaskId()));
        recordRedisDaoRequests("removeTask", task.getTaskType(), task.getWorkflowType());
        return true;
    }

    private boolean removeTaskWithExpiry(String taskId, int ttlSeconds) {
        TaskModel task = getTask(taskId);
        if (task == null) {
            LOGGER.warn("No such task found by id {}", taskId);
            return false;
        }
        removeTaskMappingsWithExpiry(task);

        jedisProxy.expire(nsKey(TASK, task.getTaskId()), ttlSeconds);
        recordRedisDaoRequests("removeTask", task.getTaskType(), task.getWorkflowType());
        return true;
    }

    @Override
    public TaskModel getTask(String taskId) {
        Preconditions.checkNotNull(taskId, "taskId cannot be null");
        return Optional.ofNullable(decode(jedisProxy.getBytes(nsKey(TASK, taskId))))
                .map(
                        json -> {
                            TaskModel task = readValue(json, TaskModel.class);
                            recordRedisDaoRequests(
                                    "getTask", task.getTaskType(), task.getWorkflowType());
                            recordRedisDaoPayloadSize(
                                    "getTask",
                                    toJson(task).length(),
                                    task.getTaskType(),
                                    task.getWorkflowType());
                            return task;
                        })
                .orElse(null);
    }

    /**
     * Loads the given tasks. With {@code conductor.redis.batched-task-reads-enabled=true} it uses
     * one batched read instead of one round trip per task, so a workflow with N tasks costs about
     * one round trip here (one per Redis node in cluster mode) rather than N sequential ones. With
     * the default, {@code false}, it reads one task at a time. Either way, ids with no stored task
     * are skipped and the order of {@code taskIds} is preserved.
     */
    @Override
    public List<TaskModel> getTasks(List<String> taskIds) {
        if (taskIds.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> stored = batchedTaskReads ? readBatched(taskIds) : readOneByOne(taskIds);
        return stored.stream()
                .filter(Objects::nonNull)
                .map(
                        jsonString -> {
                            TaskModel task = readValue(jsonString, TaskModel.class);
                            recordRedisDaoRequests(
                                    "getTask", task.getTaskType(), task.getWorkflowType());
                            recordRedisDaoPayloadSize(
                                    "getTask",
                                    jsonString.length(),
                                    task.getTaskType(),
                                    task.getWorkflowType());
                            return task;
                        })
                .collect(Collectors.toList());
    }

    /** One batched read; the cluster implementation groups the keys by node. */
    private List<String> readBatched(List<String> taskIds) {
        byte[][] keys = new byte[taskIds.size()][];
        for (int i = 0; i < keys.length; i++) {
            keys[i] = nsKey(TASK, taskIds.get(i)).getBytes(StandardCharsets.UTF_8);
        }
        List<String> stored = new ArrayList<>(keys.length);
        for (byte[] value : jedisProxy.mget(keys)) {
            if (value != null && value.length > 0) {
                stored.add(decode(value));
            }
        }
        return stored;
    }

    /** One GET per task, one after another. */
    private List<String> readOneByOne(List<String> taskIds) {
        List<String> stored = new ArrayList<>(taskIds.size());
        for (String taskId : taskIds) {
            stored.add(decode(jedisProxy.getBytes(nsKey(TASK, taskId))));
        }
        return stored;
    }

    @Override
    public List<TaskModel> getTasksForWorkflow(String workflowId) {
        Preconditions.checkNotNull(workflowId, "workflowId cannot be null");
        Set<String> taskIds = jedisProxy.smembers(nsKey(WORKFLOW_TO_TASKS, workflowId));
        recordRedisDaoRequests("getTasksForWorkflow");
        return getTasks(new ArrayList<>(taskIds));
    }

    @Override
    public List<TaskModel> getPendingTasksForTaskType(String taskName) {
        Preconditions.checkNotNull(taskName, "task name cannot be null");
        Set<String> taskIds = jedisProxy.smembers(nsKey(IN_PROGRESS_TASKS, taskName));
        recordRedisDaoRequests("getPendingTasksForTaskType");
        return getTasks(new ArrayList<>(taskIds));
    }

    @Override
    public String createWorkflow(WorkflowModel workflow) {
        return insertOrUpdateWorkflow(workflow, false);
    }

    @Override
    public String updateWorkflow(WorkflowModel workflow) {
        return insertOrUpdateWorkflow(workflow, true);
    }

    @Override
    public boolean removeWorkflow(String workflowId) {
        WorkflowModel workflow = getWorkflow(workflowId, true);
        if (workflow != null) {
            recordRedisDaoRequests("removeWorkflow");

            // Remove from lists
            String key =
                    nsKey(
                            WORKFLOW_DEF_TO_WORKFLOWS,
                            workflow.getWorkflowName(),
                            dateStr(workflow.getCreateTime()));
            jedisProxy.srem(key, workflowId);
            jedisProxy.srem(nsKey(CORR_ID_TO_WORKFLOWS, workflow.getCorrelationId()), workflowId);
            jedisProxy.srem(nsKey(PENDING_WORKFLOWS, workflow.getWorkflowName()), workflowId);

            // Remove the object
            jedisProxy.del(nsKey(WORKFLOW, workflowId));
            for (TaskModel task : workflow.getTasks()) {
                removeTask(task.getTaskId());
            }
            return true;
        }
        return false;
    }

    public boolean removeWorkflowWithExpiry(String workflowId, int ttlSeconds) {
        WorkflowModel workflow = getWorkflow(workflowId, true);
        if (workflow != null) {
            recordRedisDaoRequests("removeWorkflow");

            // Remove from lists
            String key =
                    nsKey(
                            WORKFLOW_DEF_TO_WORKFLOWS,
                            workflow.getWorkflowName(),
                            dateStr(workflow.getCreateTime()));
            jedisProxy.srem(key, workflowId);
            jedisProxy.srem(nsKey(CORR_ID_TO_WORKFLOWS, workflow.getCorrelationId()), workflowId);
            jedisProxy.srem(nsKey(PENDING_WORKFLOWS, workflow.getWorkflowName()), workflowId);

            // Remove the object
            jedisProxy.expire(nsKey(WORKFLOW, workflowId), ttlSeconds);
            for (TaskModel task : workflow.getTasks()) {
                removeTaskWithExpiry(task.getTaskId(), ttlSeconds);
            }
            jedisProxy.expire(nsKey(WORKFLOW_TO_TASKS, workflowId), ttlSeconds);

            return true;
        }
        return false;
    }

    @Override
    public void removeFromPendingWorkflow(String workflowType, String workflowId) {
        recordRedisDaoRequests("removePendingWorkflow");
        jedisProxy.del(nsKey(SCHEDULED_TASKS, workflowId));
        jedisProxy.srem(nsKey(PENDING_WORKFLOWS, workflowType), workflowId);
    }

    @Override
    public WorkflowModel getWorkflow(String workflowId) {
        return getWorkflow(workflowId, true);
    }

    @Override
    public WorkflowModel getWorkflow(String workflowId, boolean includeTasks) {
        String json = decode(jedisProxy.getBytes(nsKey(WORKFLOW, workflowId)));
        WorkflowModel workflow = null;

        if (json != null) {
            workflow = readValue(json, WorkflowModel.class);
            recordRedisDaoRequests("getWorkflow", "n/a", workflow.getWorkflowName());
            recordRedisDaoPayloadSize(
                    "getWorkflow", json.length(), "n/a", workflow.getWorkflowName());
            if (includeTasks) {
                List<TaskModel> tasks = getTasksForWorkflow(workflowId);
                tasks.sort(Comparator.comparingInt(TaskModel::getSeq));
                workflow.setTasks(tasks);
            }
        }
        return workflow;
    }

    /**
     * @param workflowName name of the workflow
     * @param version the workflow version
     * @return list of workflow ids that are in RUNNING state <em>returns workflows of all versions
     *     for the given workflow name</em>
     */
    @Override
    public List<String> getRunningWorkflowIds(String workflowName, int version) {
        Preconditions.checkNotNull(workflowName, "workflowName cannot be null");
        List<String> workflowIds;
        recordRedisDaoRequests("getRunningWorkflowsByName");
        Set<String> pendingWorkflows = jedisProxy.smembers(nsKey(PENDING_WORKFLOWS, workflowName));
        workflowIds = new LinkedList<>(pendingWorkflows);
        return workflowIds;
    }

    /**
     * @param workflowName name of the workflow
     * @param version the workflow version
     * @return list of workflows that are in RUNNING state
     */
    @Override
    public List<WorkflowModel> getPendingWorkflowsByType(String workflowName, int version) {
        Preconditions.checkNotNull(workflowName, "workflowName cannot be null");
        List<String> workflowIds = getRunningWorkflowIds(workflowName, version);
        return workflowIds.stream()
                .map(this::getWorkflow)
                .filter(workflow -> workflow.getWorkflowVersion() == version)
                .collect(Collectors.toList());
    }

    @Override
    public List<WorkflowModel> getWorkflowsByType(
            String workflowName, Long startTime, Long endTime) {
        Preconditions.checkNotNull(workflowName, "workflowName cannot be null");
        Preconditions.checkNotNull(startTime, "startTime cannot be null");
        Preconditions.checkNotNull(endTime, "endTime cannot be null");

        List<WorkflowModel> workflows = new LinkedList<>();

        // Get all date strings between start and end
        List<String> dateStrs = dateStrBetweenDates(startTime, endTime);
        dateStrs.forEach(
                dateStr -> {
                    String key = nsKey(WORKFLOW_DEF_TO_WORKFLOWS, workflowName, dateStr);
                    jedisProxy
                            .smembers(key)
                            .forEach(
                                    workflowId -> {
                                        try {
                                            WorkflowModel workflow = getWorkflow(workflowId);
                                            if (workflow.getCreateTime() >= startTime
                                                    && workflow.getCreateTime() <= endTime) {
                                                workflows.add(workflow);
                                            }
                                        } catch (Exception e) {
                                            LOGGER.error(
                                                    "Failed to get workflow: {}", workflowId, e);
                                        }
                                    });
                });

        return workflows;
    }

    @Override
    public List<WorkflowModel> getWorkflowsByCorrelationId(
            String workflowName, String correlationId, boolean includeTasks) {
        throw new UnsupportedOperationException(
                "This method is not implemented in RedisExecutionDAO. Please use ExecutionDAOFacade instead.");
    }

    @Override
    public boolean canSearchAcrossWorkflows() {
        return false;
    }

    /**
     * Inserts a new workflow/ updates an existing workflow in the datastore. Additionally, if a
     * workflow is in terminal state, it is removed from the set of pending workflows.
     *
     * @param workflow the workflow instance
     * @param update flag to identify if update or create operation
     * @return the workflowId
     */
    private String insertOrUpdateWorkflow(WorkflowModel workflow, boolean update) {
        Preconditions.checkNotNull(workflow, "workflow object cannot be null");

        List<TaskModel> tasks = workflow.getTasks();
        workflow.setTasks(new LinkedList<>());

        String payload = toJson(workflow);
        // Store the workflow object
        jedisProxy.set(nsKey(WORKFLOW, workflow.getWorkflowId()), encode(payload));
        recordRedisDaoRequests("storeWorkflow", "n/a", workflow.getWorkflowName());
        recordRedisDaoPayloadSize(
                "storeWorkflow", payload.length(), "n/a", workflow.getWorkflowName());
        if (!update) {
            // Add to list of workflows for a workflowdef
            String key =
                    nsKey(
                            WORKFLOW_DEF_TO_WORKFLOWS,
                            workflow.getWorkflowName(),
                            dateStr(workflow.getCreateTime()));
            jedisProxy.sadd(key, workflow.getWorkflowId());
            if (workflow.getCorrelationId() != null) {
                // Add to list of workflows for a correlationId
                jedisProxy.sadd(
                        nsKey(CORR_ID_TO_WORKFLOWS, workflow.getCorrelationId()),
                        workflow.getWorkflowId());
            }
        }
        // Add or remove from the pending workflows
        if (workflow.getStatus().isTerminal()) {
            jedisProxy.srem(
                    nsKey(PENDING_WORKFLOWS, workflow.getWorkflowName()), workflow.getWorkflowId());
        } else {
            jedisProxy.sadd(
                    nsKey(PENDING_WORKFLOWS, workflow.getWorkflowName()), workflow.getWorkflowId());
        }

        workflow.setTasks(tasks);
        return workflow.getWorkflowId();
    }

    /**
     * Stores the correlation of a task to the workflow instance in the datastore
     *
     * @param taskId the taskId to be correlated
     * @param workflowInstanceId the workflowId to which the tasks belongs to
     */
    @VisibleForTesting
    void correlateTaskToWorkflowInDS(String taskId, String workflowInstanceId) {
        String workflowToTaskKey = nsKey(WORKFLOW_TO_TASKS, workflowInstanceId);
        jedisProxy.sadd(workflowToTaskKey, taskId);
        LOGGER.debug(
                "Task mapped in WORKFLOW_TO_TASKS with workflowToTaskKey: {}, workflowId: {}, taskId: {}",
                workflowToTaskKey,
                workflowInstanceId,
                taskId);
    }

    public long getPendingWorkflowCount(String workflowName) {
        String key = nsKey(PENDING_WORKFLOWS, workflowName);
        recordRedisDaoRequests("getPendingWorkflowCount");
        return jedisProxy.scard(key);
    }

    @Override
    public long getInProgressTaskCount(String taskDefName) {
        String inProgressKey = nsKey(TASKS_IN_PROGRESS_STATUS, taskDefName);
        recordRedisDaoRequests("getInProgressTaskCount");
        return jedisProxy.scard(inProgressKey);
    }

    @Override
    public boolean addEventExecution(EventExecution eventExecution) {
        try {
            String key =
                    nsKey(
                            EVENT_EXECUTION,
                            eventExecution.getName(),
                            eventExecution.getEvent(),
                            eventExecution.getMessageId());
            String json = objectMapper.writeValueAsString(eventExecution);
            recordRedisDaoEventRequests("addEventExecution", eventExecution.getEvent());
            recordRedisDaoPayloadSize(
                    "addEventExecution", json.length(), eventExecution.getEvent(), "n/a");
            boolean added = jedisProxy.hsetnx(key, eventExecution.getId(), json) == 1L;

            if (ttlEventExecutionSeconds > 0) {
                jedisProxy.expire(key, ttlEventExecutionSeconds);
            }

            return added;
        } catch (Exception e) {
            throw new TransientException(
                    "Unable to add event execution for " + eventExecution.getId(), e);
        }
    }

    @Override
    public void updateEventExecution(EventExecution eventExecution) {
        try {

            String key =
                    nsKey(
                            EVENT_EXECUTION,
                            eventExecution.getName(),
                            eventExecution.getEvent(),
                            eventExecution.getMessageId());
            String json = objectMapper.writeValueAsString(eventExecution);
            LOGGER.info("updating event execution {}", key);
            jedisProxy.hset(key, eventExecution.getId(), json);
            recordRedisDaoEventRequests("updateEventExecution", eventExecution.getEvent());
            recordRedisDaoPayloadSize(
                    "updateEventExecution", json.length(), eventExecution.getEvent(), "n/a");
        } catch (Exception e) {
            throw new TransientException(
                    "Unable to update event execution for " + eventExecution.getId(), e);
        }
    }

    @Override
    public void removeEventExecution(EventExecution eventExecution) {
        try {
            String key =
                    nsKey(
                            EVENT_EXECUTION,
                            eventExecution.getName(),
                            eventExecution.getEvent(),
                            eventExecution.getMessageId());
            LOGGER.info("removing event execution {}", key);
            jedisProxy.hdel(key, eventExecution.getId());
            recordRedisDaoEventRequests("removeEventExecution", eventExecution.getEvent());
        } catch (Exception e) {
            throw new TransientException(
                    "Unable to remove event execution for " + eventExecution.getId(), e);
        }
    }

    public List<EventExecution> getEventExecutions(
            String eventHandlerName, String eventName, String messageId, int max) {
        try {
            String key = nsKey(EVENT_EXECUTION, eventHandlerName, eventName, messageId);
            LOGGER.info("getting event execution {}", key);
            List<EventExecution> executions = new LinkedList<>();
            for (int i = 0; i < max; i++) {
                String field = messageId + "_" + i;
                String value = jedisProxy.hget(key, field);
                if (value == null) {
                    break;
                }
                recordRedisDaoEventRequests("getEventExecution", eventHandlerName);
                recordRedisDaoPayloadSize(
                        "getEventExecution", value.length(), eventHandlerName, "n/a");
                EventExecution eventExecution = objectMapper.readValue(value, EventExecution.class);
                executions.add(eventExecution);
            }
            return executions;

        } catch (Exception e) {
            throw new TransientException(
                    "Unable to get event executions for " + eventHandlerName, e);
        }
    }

    private void validate(TaskModel task) {
        try {
            Preconditions.checkNotNull(task, "task object cannot be null");
            Preconditions.checkNotNull(task.getTaskId(), "Task id cannot be null");
            Preconditions.checkNotNull(
                    task.getWorkflowInstanceId(), "Workflow instance id cannot be null");
            Preconditions.checkNotNull(
                    task.getReferenceTaskName(), "Task reference name cannot be null");
        } catch (NullPointerException npe) {
            throw new IllegalArgumentException(npe.getMessage(), npe);
        }
    }
}
