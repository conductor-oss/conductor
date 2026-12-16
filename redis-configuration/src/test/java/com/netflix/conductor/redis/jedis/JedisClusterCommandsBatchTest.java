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
package com.netflix.conductor.redis.jedis;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.utility.DockerImageName;

import com.netflix.conductor.redis.testutil.FixedPortContainer;

import com.google.common.util.concurrent.Uninterruptibles;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.JedisCluster;
import redis.clients.jedis.providers.ClusterConnectionProvider;
import redis.clients.jedis.util.JedisClusterCRC16;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for {@link JedisClusterCommands} batch operations (mget, mgetBytes, mset) using
 * a real Redis Cluster via TestContainers. Keys are spread across shards by design.
 */
public class JedisClusterCommandsBatchTest {

    static int[] ports = new int[] {17000, 17001, 17002, 17003, 17004, 17005};

    private static FixedPortContainer redis =
            new FixedPortContainer(DockerImageName.parse("orkesio/redis-cluster"));

    static {
        redis.exposePort(17000, 7000);
        redis.exposePort(17001, 7001);
        redis.exposePort(17002, 7002);
        redis.exposePort(17003, 7003);
        redis.exposePort(17004, 7004);
        redis.exposePort(17005, 7005);
    }

    private static JedisClusterCommands commands;
    private static JedisCluster jedisCluster;
    private static ProviderAwareJedisCluster providerAwareCluster;
    private static JedisCluster plainCluster;
    private static DefaultJedisClientConfig clientConfigForTests;
    private static Set<HostAndPort> nodes;

    @BeforeAll
    public static void setUp() {
        redis.withStartupTimeout(Duration.ofSeconds(120)).start();
        Uninterruptibles.sleepUninterruptibly(10, TimeUnit.SECONDS);

        Set<HostAndPort> hostAndPorts = new HashSet<>();
        for (int port : ports) {
            hostAndPorts.add(new HostAndPort("localhost", port));
        }

        // Redis cluster nodes announce themselves on internal ports 7000-7005, but the container
        // exposes them on 17000-17005 to avoid host port conflicts. This mapper translates.
        DefaultJedisClientConfig clientConfig =
                DefaultJedisClientConfig.builder()
                        .hostAndPortMapper(
                                hp ->
                                        hp.getPort() >= 7000 && hp.getPort() <= 7005
                                                ? new HostAndPort("127.0.0.1", hp.getPort() + 10000)
                                                : hp)
                        .build();

        // Same client type as production: it exposes the slot cache that groups batched reads.
        providerAwareCluster =
                new ProviderAwareJedisCluster(
                        hostAndPorts,
                        clientConfig,
                        5,
                        Duration.ofSeconds(10),
                        new GenericObjectPoolConfig<>());
        jedisCluster = providerAwareCluster;
        commands = new JedisClusterCommands(providerAwareCluster);
        // A plain client has no slot cache, so its commands read key by key.
        plainCluster = new JedisCluster(hostAndPorts, clientConfig);
        clientConfigForTests = clientConfig;
        nodes = hostAndPorts;
    }

    private static List<byte[]> writeKeys(String prefix, int count) {
        List<byte[]> keys = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            byte[] key = (prefix + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
            jedisCluster.set(key, ("v" + i).getBytes(StandardCharsets.UTF_8));
            keys.add(key);
        }
        return keys;
    }

    private static List<String> asStrings(List<byte[]> values) {
        List<String> out = new ArrayList<>(values.size());
        for (byte[] v : values) {
            out.add(new String(v, StandardCharsets.UTF_8));
        }
        return out;
    }

    @Test
    void mgetBytes_returnsValuesInKeyOrder() {
        List<byte[]> keys = writeKeys("order:", 300);
        Set<HostAndPort> owners = new HashSet<>();
        for (byte[] key : keys) {
            owners.add(
                    providerAwareCluster
                            .clusterConnectionProvider()
                            .getNode(JedisClusterCRC16.getSlot(key)));
        }
        assertTrue(owners.size() > 1, "test keys must span several nodes");

        List<String> values = asStrings(commands.mgetBytes(keys.toArray(new byte[0][])));

        List<String> expected = new ArrayList<>();
        for (int i = 0; i < keys.size(); i++) {
            expected.add("v" + i);
        }
        assertEquals(expected, values);
    }

    @Test
    void mgetBytes_dropsMissingKeysAndKeepsTheOrderOfTheRest() {
        List<byte[]> present = writeKeys("gap:", 40);
        List<byte[]> keys = new ArrayList<>();
        for (int i = 0; i < present.size(); i++) {
            keys.add(present.get(i));
            // A missing key after every present one, so every node sees gaps.
            keys.add(("gap-missing:" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8));
        }

        List<String> values = asStrings(commands.mgetBytes(keys.toArray(new byte[0][])));

        List<String> expected = new ArrayList<>();
        for (int i = 0; i < present.size(); i++) {
            expected.add("v" + i);
        }
        assertEquals(expected, values);
    }

    @Test
    void mgetBytes_handlesNoKeysAndOneKey() {
        assertTrue(commands.mgetBytes().isEmpty());
        List<byte[]> keys = writeKeys("single:", 1);
        assertEquals(List.of("v0"), asStrings(commands.mgetBytes(keys.get(0))));
    }

    @Test
    void mgetBytes_doesNotCreateThreadsPerCall() {
        List<byte[]> keys = writeKeys("threads:", 60);
        byte[][] keyArray = keys.toArray(new byte[0][]);
        commands.mgetBytes(keyArray); // warm up pools and connections

        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        int before = threads.getThreadCount();
        long started = threads.getTotalStartedThreadCount();
        for (int i = 0; i < 200; i++) {
            assertEquals(60, commands.mgetBytes(keyArray).size());
        }

        // ClusterPipeline.sync() (Jedis 6.0.0 and 7.4.1) starts a new pool of threads on every
        // call; the
        // per-node pipelines run on the calling thread and start none.
        assertTrue(
                threads.getTotalStartedThreadCount() - started < 20,
                "threads started by 200 batched reads: "
                        + (threads.getTotalStartedThreadCount() - started));
        assertTrue(threads.getThreadCount() - before < 20);
    }

    @Test
    void mgetBytes_followsRedirectsWhenTheSlotCacheIsWrong() {
        List<byte[]> keys = writeKeys("moved:", 120);

        // A provider that always names a node that does not own the slot, so every pipelined GET
        // is answered with MOVED and must be re-read by the cluster client.
        ClusterConnectionProvider wrongOwner =
                new ClusterConnectionProvider(nodes, clientConfigForTests) {
                    @Override
                    public HostAndPort getNode(int slot) {
                        HostAndPort owner = super.getNode(slot);
                        for (String address : getNodes().keySet()) {
                            HostAndPort candidate = HostAndPort.from(address);
                            if (!candidate.equals(owner)) {
                                return candidate;
                            }
                        }
                        return owner;
                    }
                };
        try {
            JedisClusterCommands wrongCommands = new JedisClusterCommands(jedisCluster, wrongOwner);

            List<String> values = asStrings(wrongCommands.mgetBytes(keys.toArray(new byte[0][])));

            List<String> expected = new ArrayList<>();
            for (int i = 0; i < keys.size(); i++) {
                expected.add("v" + i);
            }
            assertEquals(expected, values);
        } finally {
            wrongOwner.close();
        }
    }

    @Test
    void mgetBytes_withoutASlotCacheReadsKeyByKey() {
        List<byte[]> keys = writeKeys("plain:", 50);
        JedisClusterCommands plainCommands = new JedisClusterCommands(plainCluster);

        List<String> values = asStrings(plainCommands.mgetBytes(keys.toArray(new byte[0][])));

        List<String> expected = new ArrayList<>();
        for (int i = 0; i < keys.size(); i++) {
            expected.add("v" + i);
        }
        assertEquals(expected, values);
    }

    @Test
    void mget_withKeysAcrossShards_returnsAllValues() {
        int keyCount = 2000;
        String[] keys = new String[keyCount];
        Map<String, String> expected = new HashMap<>();

        for (int i = 0; i < keyCount; i++) {
            // UUID keys ensure distribution across different hash slots
            keys[i] = "mget-test:" + UUID.randomUUID();
            expected.put(keys[i], "value-" + i);
            jedisCluster.set(keys[i], "value-" + i);
        }

        List<String> results = commands.mget(keys);

        assertEquals(keyCount, results.size());
        // All expected values should be present (order may differ due to null filtering)
        Set<String> resultSet = new HashSet<>(results);
        for (String value : expected.values()) {
            assertTrue(resultSet.contains(value), "Missing value: " + value);
        }
    }

    @Test
    void mget_withMissingKeys_filtersNulls() {
        int existingCount = 1000;
        int missingCount = 500;
        String[] keys = new String[existingCount + missingCount];

        for (int i = 0; i < existingCount; i++) {
            keys[i] = "mget-exists:" + UUID.randomUUID();
            jedisCluster.set(keys[i], "val-" + i);
        }
        for (int i = 0; i < missingCount; i++) {
            keys[existingCount + i] = "mget-missing:" + UUID.randomUUID();
        }

        List<String> results = commands.mget(keys);

        assertEquals(existingCount, results.size());
    }

    @Test
    void mgetBytes_withKeysAcrossShards_returnsAllValues() {
        int keyCount = 2000;
        byte[][] keys = new byte[keyCount][];
        Set<String> expectedValues = new HashSet<>();

        for (int i = 0; i < keyCount; i++) {
            String keyStr = "mgetb-test:" + UUID.randomUUID();
            String valStr = "bytes-value-" + i;
            keys[i] = keyStr.getBytes(StandardCharsets.UTF_8);
            expectedValues.add(valStr);
            jedisCluster.set(keys[i], valStr.getBytes(StandardCharsets.UTF_8));
        }

        List<byte[]> results = commands.mgetBytes(keys);

        assertEquals(keyCount, results.size());
        Set<String> resultSet = new HashSet<>();
        for (byte[] r : results) {
            resultSet.add(new String(r, StandardCharsets.UTF_8));
        }
        assertEquals(expectedValues, resultSet);
    }

    @Test
    void mgetBytes_withMissingKeys_filtersNullsAndEmpty() {
        int existingCount = 1000;
        int missingCount = 500;
        byte[][] keys = new byte[existingCount + missingCount][];

        for (int i = 0; i < existingCount; i++) {
            String keyStr = "mgetb-exists:" + UUID.randomUUID();
            keys[i] = keyStr.getBytes(StandardCharsets.UTF_8);
            jedisCluster.set(keys[i], ("val-" + i).getBytes(StandardCharsets.UTF_8));
        }
        for (int i = 0; i < missingCount; i++) {
            keys[existingCount + i] =
                    ("mgetb-missing:" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        }

        List<byte[]> results = commands.mgetBytes(keys);

        assertEquals(existingCount, results.size());
    }

    @Test
    void mset_withKeysAcrossShards_writesAllValues() {
        int keyCount = 2000;
        byte[][] keyvalues = new byte[keyCount * 2][];
        byte[][] keys = new byte[keyCount][];

        for (int i = 0; i < keyCount; i++) {
            String keyStr = "mset-test:" + UUID.randomUUID();
            String valStr = "mset-value-" + i;
            keys[i] = keyStr.getBytes(StandardCharsets.UTF_8);
            keyvalues[i * 2] = keys[i];
            keyvalues[i * 2 + 1] = valStr.getBytes(StandardCharsets.UTF_8);
        }

        commands.mset(keyvalues);

        // Verify all values were written by reading them back
        for (int i = 0; i < keyCount; i++) {
            byte[] value = jedisCluster.get(keys[i]);
            assertNotNull(
                    value,
                    "Key " + new String(keys[i], StandardCharsets.UTF_8) + " was not written");
            String expected = "mset-value-" + i;
            assertEquals(expected, new String(value, StandardCharsets.UTF_8));
        }
    }

    @Test
    void mset_then_mgetBytes_roundtrip() {
        int keyCount = 5000;
        byte[][] keyvalues = new byte[keyCount * 2][];
        byte[][] keys = new byte[keyCount][];
        Set<String> expectedValues = new HashSet<>();

        for (int i = 0; i < keyCount; i++) {
            String keyStr = "roundtrip:" + UUID.randomUUID();
            String valStr = "rt-value-" + i;
            keys[i] = keyStr.getBytes(StandardCharsets.UTF_8);
            keyvalues[i * 2] = keys[i];
            keyvalues[i * 2 + 1] = valStr.getBytes(StandardCharsets.UTF_8);
            expectedValues.add(valStr);
        }

        commands.mset(keyvalues);
        List<byte[]> results = commands.mgetBytes(keys);

        assertEquals(keyCount, results.size());
        Set<String> resultSet = new HashSet<>();
        for (byte[] r : results) {
            resultSet.add(new String(r, StandardCharsets.UTF_8));
        }
        assertEquals(expectedValues, resultSet);
    }
}
