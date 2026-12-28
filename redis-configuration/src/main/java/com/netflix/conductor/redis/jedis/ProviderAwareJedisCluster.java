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
package com.netflix.conductor.redis.jedis;

import java.time.Duration;
import java.util.Set;

import org.apache.commons.pool2.impl.GenericObjectPoolConfig;

import redis.clients.jedis.Connection;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.JedisClientConfig;
import redis.clients.jedis.JedisCluster;
import redis.clients.jedis.providers.ClusterConnectionProvider;

/**
 * A {@link JedisCluster} that hands out the {@link ClusterConnectionProvider} it was built with.
 *
 * <p>{@code UnifiedJedis.provider} is protected, so the only way to reach the slot cache and the
 * per-node connection pools without building a second provider (which would double the Redis
 * connections of every pod) is to subclass. {@link JedisClusterCommands} uses the provider to group
 * the keys of a batched read by the node that owns them. Construction is identical to the
 * five-argument {@link JedisCluster} constructor used before, so connection behaviour does not
 * change.
 */
public class ProviderAwareJedisCluster extends JedisCluster {

    public ProviderAwareJedisCluster(
            Set<HostAndPort> clusterNodes,
            JedisClientConfig clientConfig,
            int maxAttempts,
            Duration maxTotalRetriesDuration,
            GenericObjectPoolConfig<Connection> poolConfig) {
        super(clusterNodes, clientConfig, maxAttempts, maxTotalRetriesDuration, poolConfig);
    }

    /** The provider that owns the slot cache and the connection pool of every node. */
    public ClusterConnectionProvider clusterConnectionProvider() {
        return (ClusterConnectionProvider) provider;
    }
}
