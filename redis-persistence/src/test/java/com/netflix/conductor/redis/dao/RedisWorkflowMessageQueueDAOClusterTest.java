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

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.core.config.WorkflowMessageQueueProperties;
import com.netflix.conductor.dao.WorkflowMessageQueueClaimContract;
import com.netflix.conductor.dao.WorkflowMessageQueueDAO;
import com.netflix.conductor.redis.config.RedisProperties;
import com.netflix.conductor.redis.jedis.JedisClusterCommands;
import com.netflix.conductor.redis.jedis.JedisProxy;
import com.netflix.conductor.redis.jedis.ProviderAwareJedisCluster;

import redis.clients.jedis.Connection;
import redis.clients.jedis.ConnectionPool;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisCluster;
import redis.clients.jedis.exceptions.JedisDataException;

import static com.netflix.conductor.redis.dao.WorkflowMessageQueueScenarios.ids;
import static com.netflix.conductor.redis.dao.WorkflowMessageQueueScenarios.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Runs the claim rules on a real Redis Cluster, through the client that {@code
 * conductor.db.type=redis_cluster} uses. A script can only use keys of one hash slot, so all keys
 * of one workflow's queue must be in one slot.
 */
public class RedisWorkflowMessageQueueDAOClusterTest extends WorkflowMessageQueueClaimContract {

    /**
     * The nodes announce ports 7000-7005; the host reaches them on 17100-17105. The cluster test of
     * the redis-configuration module uses 17000-17005 and can run at the same time.
     */
    private static final int PORT_OFFSET = 10_100;

    /** A container whose ports are the same on the host each time, as the nodes need. */
    private static final class ClusterContainer extends GenericContainer<ClusterContainer> {
        ClusterContainer() {
            super(DockerImageName.parse("orkesio/redis-cluster"));
            for (int port = 7000; port <= 7005; port++) {
                addFixedExposedPort(port + PORT_OFFSET, port);
            }
        }
    }

    private static final ClusterContainer cluster = new ClusterContainer();

    private static JedisCluster clientA;
    private static JedisCluster clientB;

    @BeforeClass
    public static void start() throws Exception {
        cluster.withStartupTimeout(Duration.ofSeconds(120)).start();
        long deadline = System.currentTimeMillis() + 120_000;
        while (true) {
            try {
                clientA = client();
                clientA.set("ready", "yes");
                break;
            } catch (RuntimeException e) {
                // the nodes are up before they have agreed on the slots
                if (System.currentTimeMillis() > deadline) {
                    throw e;
                }
                Thread.sleep(500);
            }
        }
        clientB = client();
    }

    @AfterClass
    public static void stop() {
        if (clientA != null) {
            clientA.close();
        }
        if (clientB != null) {
            clientB.close();
        }
        cluster.stop();
    }

    private static JedisCluster client() {
        Set<HostAndPort> nodes = new HashSet<>();
        for (int port = 7000; port <= 7005; port++) {
            nodes.add(new HostAndPort("127.0.0.1", port + PORT_OFFSET));
        }
        DefaultJedisClientConfig config =
                DefaultJedisClientConfig.builder()
                        .hostAndPortMapper(
                                node ->
                                        node.getPort() >= 7000 && node.getPort() <= 7005
                                                ? new HostAndPort(
                                                        "127.0.0.1", node.getPort() + PORT_OFFSET)
                                                : node)
                        .build();
        return new ProviderAwareJedisCluster(
                nodes, config, 5, Duration.ofSeconds(10), new GenericObjectPoolConfig<>());
    }

    private interface OnNode<T> {
        void run(Jedis node, T result);
    }

    /** Runs {@code body} on a connection to each node of the cluster. */
    private static <T> T onEachNode(T result, OnNode<T> body) {
        for (ConnectionPool pool : clientA.getClusterNodes().values()) {
            try (Connection connection = pool.getResource()) {
                body.run(new Jedis(connection), result);
            }
        }
        return result;
    }

    private static void flushCluster() {
        onEachNode(
                null,
                (node, none) -> {
                    try {
                        node.flushAll();
                    } catch (JedisDataException e) {
                        // a replica: its master flushes it
                    }
                });
    }

    private static RedisWorkflowMessageQueueDAO dao(JedisCluster client, int maxQueueSize) {
        WorkflowMessageQueueProperties wmq = new WorkflowMessageQueueProperties();
        wmq.setMaxQueueSize(maxQueueSize);
        wmq.setTtlSeconds(3600);
        ConductorProperties conductorProperties = new ConductorProperties();
        return new RedisWorkflowMessageQueueDAO(
                new JedisProxy(new JedisClusterCommands(client)),
                new ObjectMapperProvider().getObjectMapper(),
                conductorProperties,
                new RedisProperties(conductorProperties),
                wmq);
    }

    @Override
    protected WorkflowMessageQueueDAO dao(int maxQueueSize) {
        flushCluster();
        return dao(clientA, maxQueueSize);
    }

    /**
     * The queue of each workflow, with queued messages, claimed messages and a pull that has
     * claimed nothing, has all its keys in one slot. The workflows are on more than one node, and a
     * claim works on each node.
     */
    @Test
    public void allKeysOfAWorkflowAreInOneSlotAndClaimsWorkOnEveryNode() {
        flushCluster();
        RedisWorkflowMessageQueueDAO dao = dao(clientA, 100);
        List<String> workflowIds = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            workflowIds.add(UUID.randomUUID().toString());
        }
        for (String workflowId : workflowIds) {
            dao.push(workflowId, message("a", workflowId));
            dao.push(workflowId, message("b", workflowId));
            dao.push(workflowId, message("c", workflowId));
            assertEquals(List.of("a"), ids(dao.claim(workflowId, 1, "pull_a", 1)));
            assertEquals(List.of("b"), ids(dao.claim(workflowId, 1, "pull_b", 7)));
            assertEquals(List.of("a"), ids(dao.claim(workflowId, 1, "pull_a", 1)));
            assertEquals(1, dao.size(workflowId));
        }

        // key -> slot, and the nodes that hold keys, as Redis reports them
        Map<String, Long> slotOfKey = new HashMap<>();
        Set<String> nodesWithKeys = new HashSet<>();
        onEachNode(
                slotOfKey,
                (node, slots) -> {
                    if (!node.info("replication").contains("role:master")) {
                        return;
                    }
                    for (String key : node.keys("*")) {
                        slots.put(key, node.clusterKeySlot(key));
                        nodesWithKeys.add(node.clusterMyId());
                    }
                });
        assertTrue("the workflows are on several nodes", nodesWithKeys.size() > 1);
        for (String workflowId : workflowIds) {
            Map<String, Long> keys = new HashMap<>();
            slotOfKey.forEach(
                    (key, slot) -> {
                        if (key.contains(workflowId)) {
                            keys.put(key, slot);
                        }
                    });
            assertTrue("queue and claims of " + workflowId + ": " + keys, keys.size() >= 2);
            assertEquals(
                    "slots of the keys of " + workflowId + ": " + keys,
                    1,
                    new HashSet<>(keys.values()).size());
        }

        for (String workflowId : workflowIds) {
            assertEquals(List.of("c"), ids(dao.claim(workflowId, 5, "pull_a", 2)));
            dao.delete(workflowId);
        }
        Set<String> left = new HashSet<>();
        onEachNode(left, (node, keys) -> keys.addAll(node.keys("*")));
        assertEquals("keys left after delete", Set.of(), left);
    }

    /**
     * A workflow id from another id generator can hold braces, which Redis Cluster reads as a hash
     * tag. The script still gets keys of one slot.
     */
    @Test
    public void aWorkflowIdWithBracesIsClaimedOnTheCluster() {
        flushCluster();
        RedisWorkflowMessageQueueDAO dao = dao(clientA, 100);
        for (String workflowId :
                List.of("a}b", "{tag}x", "x{tag}", "x{", "{}y", "}{", "{a}{b}", "a}{b}c")) {
            dao.push(workflowId, message("a", workflowId));
            dao.push(workflowId, message("b", workflowId));
            assertEquals(workflowId, List.of("a"), ids(dao.claim(workflowId, 1, "pull", 1)));
            assertEquals(workflowId, List.of("a"), ids(dao.claim(workflowId, 1, "pull", 1)));
            assertEquals(workflowId, List.of("b"), ids(dao.claim(workflowId, 1, "pull", 2)));
            assertEquals(workflowId, List.of(), ids(dao.pop(workflowId, 1)));
            dao.delete(workflowId);
        }
        Set<String> left = new HashSet<>();
        onEachNode(left, (node, keys) -> keys.addAll(node.keys("*")));
        assertEquals("keys left after delete", Set.of(), left);
    }

    /** Two servers, each with its own cluster client, many runs at once. */
    @Test
    public void runsOnTwoServersGiveEachMessageToOneOrdinal() throws Exception {
        flushCluster();
        WorkflowMessageQueueScenarios.concurrentRunsGiveEachMessageToOneOrdinal(
                List.of(dao(clientA, 100_000), dao(clientB, 100_000)),
                UUID.randomUUID().toString(),
                List.of("pull_a", "pull_b", "handlers"),
                600);
    }
}
