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
package com.netflix.conductor.redis.dao;

import java.util.List;

import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.dao.QueueDAO;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.redis.config.RedisProperties;
import com.netflix.conductor.redis.jedis.JedisProxy;
import com.netflix.conductor.redis.jedis.JedisStandalone;

import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.exceptions.JedisConnectionException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Creating a task is several Redis commands: read the scheduled mark, store the task, mark it
 * scheduled, link it to its workflow. A create that stopped after the mark is linked by the next
 * create. Two creates that overlap store one task.
 */
public class RedisExecutionDAOCreateTasksTest {

    private static final String WF = "wf-create-tasks";

    private static final GenericContainer<?> redis =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

    private static JedisPool pool;
    private static InterceptingJedisCommands interceptor;
    private static RedisExecutionDAO dao;

    @BeforeClass
    public static void start() {
        redis.start();
        pool = new JedisPool(redis.getHost(), redis.getFirstMappedPort());
        interceptor = InterceptingJedisCommands.of(new JedisStandalone(pool));
        ConductorProperties conductorProperties = new ConductorProperties();
        dao =
                new RedisExecutionDAO(
                        new JedisProxy(interceptor.commands()),
                        new ObjectMapperProvider().getObjectMapper(),
                        conductorProperties,
                        new RedisProperties(conductorProperties),
                        mock(QueueDAO.class));
    }

    @AfterClass
    public static void stop() {
        if (pool != null) {
            pool.close();
        }
        redis.stop();
    }

    @Before
    public void flush() {
        interceptor.start(null);
        try (Jedis jedis = pool.getResource()) {
            jedis.flushAll();
        }
    }

    private static TaskModel task(String taskId) {
        TaskModel task = new TaskModel();
        task.setTaskId(taskId);
        task.setWorkflowInstanceId(WF);
        task.setReferenceTaskName("pull__10");
        task.setTaskDefName("pull");
        task.setTaskType("PULL_WORKFLOW_MESSAGES");
        task.setStatus(TaskModel.Status.SCHEDULED);
        return task;
    }

    private static List<String> taskIds() {
        return dao.getTasksForWorkflow(WF).stream().map(TaskModel::getTaskId).toList();
    }

    private static boolean stored(String taskId) {
        return dao.getTask(taskId) != null;
    }

    /** Loses the connection after command number {@code index} of the create. */
    private static void loseTheConnectionAfter(int index) {
        interceptor.start(
                new InterceptingJedisCommands.Hook() {
                    @Override
                    public void after(int i, String command) {
                        if (i == index) {
                            throw new JedisConnectionException("test: connection lost");
                        }
                    }
                });
    }

    @Test
    public void aCreateThatStoppedAfterItsMarkIsLinkedByTheNextCreate() {
        loseTheConnectionAfter(3); // the task is stored and marked, not linked
        assertThrows(JedisConnectionException.class, () -> dao.createTasks(List.of(task("t1"))));
        interceptor.start(null);
        assertEquals(List.of(), taskIds());

        // the decide runs again and makes the task again, with a new id
        TaskModel again = task("t2");
        assertEquals(0, dao.createTasks(List.of(again)).size());
        assertEquals(List.of("t1"), taskIds());
        assertFalse(stored("t2"));
        // the caller starts or queues the stored task, not the one it made
        assertEquals("t1", again.getTaskId());
    }

    @Test
    public void aCreateThatStoppedBeforeItsMarkIsMadeAgain() {
        loseTheConnectionAfter(2); // the task is stored, not marked
        assertThrows(JedisConnectionException.class, () -> dao.createTasks(List.of(task("t1"))));
        interceptor.start(null);

        assertEquals(1, dao.createTasks(List.of(task("t2"))).size());
        assertEquals(List.of("t2"), taskIds());
    }

    /** Server B creates the same task after command number {@code index} of server A's create. */
    /** Server B's task in the last {@link #anotherServerCreatesAfter}. */
    private static TaskModel serverBTask;

    private static void anotherServerCreatesAfter(int index, int expectedCreated) {
        interceptor.start(
                new InterceptingJedisCommands.Hook() {
                    @Override
                    public void after(int i, String command) {
                        if (i == index) {
                            assertEquals(
                                    expectedCreated,
                                    dao.createTasks(List.of(serverBTask = task("t2"))).size());
                        }
                    }
                });
    }

    @Test
    public void aCreateThatOverlapsAMarkedCreateStoresNothing() {
        anotherServerCreatesAfter(3, 0); // server A has marked its task, not linked it
        assertEquals(1, dao.createTasks(List.of(task("t1"))).size());
        assertEquals("t1", serverBTask.getTaskId()); // server B goes on with A's task
        interceptor.start(null);

        assertEquals(List.of("t1"), taskIds());
        assertTrue(stored("t1"));
        assertFalse(stored("t2"));
    }

    @Test
    public void aCreateThatMarksFirstWinsOverAStoredCreate() {
        anotherServerCreatesAfter(2, 1); // server A has stored its task, not marked it
        TaskModel serverATask = task("t1");
        assertEquals(0, dao.createTasks(List.of(serverATask)).size());
        assertEquals("t2", serverATask.getTaskId()); // server A goes on with B's task
        interceptor.start(null);

        assertEquals(List.of("t2"), taskIds());
        assertFalse(stored("t1"));
        assertTrue(stored("t2"));
    }

    /**
     * A Redis Cluster client sends a command again when it lost the answer. The mark sent again
     * answers 0, as if another create had set it: the create still stores and links its task.
     */
    @Test
    public void aMarkSentAgainAfterItsAnswerWasLostKeepsTheTask() {
        interceptor.start(
                new InterceptingJedisCommands.Hook() {
                    @Override
                    public void before(int index, String command) {
                        if (command.startsWith("hset")) { // the first send ran, its answer was lost
                            try (Jedis jedis = pool.getResource()) {
                                jedis.hset("test.SCHEDULED_TASKS." + WF, "pull__100", "t1");
                            }
                        }
                    }
                });
        dao.createTasks(List.of(task("t1")));
        interceptor.start(null);

        assertEquals(List.of("t1"), taskIds());
        assertTrue(stored("t1"));
    }

    @Test
    public void aTaskThatWasCreatedIsNotCreatedAgain() {
        assertEquals(1, dao.createTasks(List.of(task("t1"))).size());
        assertEquals(0, dao.createTasks(List.of(task("t2"))).size());
        assertEquals(List.of("t1"), taskIds());
        assertFalse(stored("t2"));
    }
}
