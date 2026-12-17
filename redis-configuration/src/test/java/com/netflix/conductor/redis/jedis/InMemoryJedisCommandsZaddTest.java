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

import java.util.List;

import org.junit.jupiter.api.Test;

import redis.clients.jedis.params.ZAddParams;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** {@code ZADD} on the in-memory store answers as Redis does. */
class InMemoryJedisCommandsZaddTest {

    private final InMemoryJedisCommands store = new InMemoryJedisCommands();

    @Test
    void aNewScoreReplacesTheMembersEntry() {
        assertEquals(1L, store.zadd("z", 1, "a"));
        assertEquals(0L, store.zadd("z", 2, "a"));
        assertEquals(1L, store.zcard("z"));
        assertEquals(2.0, store.zscore("z", "a"));
    }

    @Test
    void xxUpdatesOnlyAPresentMember() {
        assertEquals(0L, store.zadd("z", 1, "a", ZAddParams.zAddParams().xx()));
        assertNull(store.zscore("z", "a"));
        store.zadd("z", 1, "a");
        store.zadd("z", 5, "a", ZAddParams.zAddParams().xx());
        assertEquals(5.0, store.zscore("z", "a"));
    }

    @Test
    void nxAddsOnlyAnAbsentMember() {
        store.zadd("z", 1, "a");
        assertEquals(0L, store.zadd("z", 5, "a", ZAddParams.zAddParams().nx()));
        assertEquals(1.0, store.zscore("z", "a"));
    }

    /** The call of {@code BaseRedisQueueDAO.setUnackTimeoutIfShorter}. */
    @Test
    void xxLtChMovesAPresentMemberOnlyEarlier() {
        ZAddParams xxLtCh = ZAddParams.zAddParams().xx().lt().ch();
        store.zadd("z", 10, "a");

        assertEquals(0L, store.zadd("z", 20, "a", xxLtCh));
        assertEquals(10.0, store.zscore("z", "a"));

        assertEquals(1L, store.zadd("z", 5, "a", xxLtCh));
        assertEquals(5.0, store.zscore("z", "a"));

        assertEquals(0L, store.zadd("z", 1, "b", xxLtCh));
        assertEquals(List.of("a"), store.zrange("z", 0, -1));
    }

    @Test
    void gtMovesAMemberOnlyLater() {
        store.zadd("z", 10, "a");
        store.zadd("z", 5, "a", ZAddParams.zAddParams().gt());
        assertEquals(10.0, store.zscore("z", "a"));
        store.zadd("z", 20, "a", ZAddParams.zAddParams().gt());
        assertEquals(20.0, store.zscore("z", "a"));
    }
}
