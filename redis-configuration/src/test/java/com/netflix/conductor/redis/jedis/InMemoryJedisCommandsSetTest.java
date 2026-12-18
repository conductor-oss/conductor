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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;

import redis.clients.jedis.params.SetParams;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** {@code SET} with NX and XX on the in-memory store answers as Redis does. */
class InMemoryJedisCommandsSetTest {

    private final InMemoryJedisCommands store = new InMemoryJedisCommands();

    @Test
    void nxSetsAnAbsentKeyAndLeavesAPresentOne() {
        assertEquals("OK", store.set("k", "first", SetParams.setParams().nx().px(10_000)));
        assertNull(store.set("k", "second", SetParams.setParams().nx().px(10_000)));
        assertEquals("first", store.get("k"));
    }

    @Test
    void xxSetsOnlyAPresentKey() {
        assertNull(store.set("k", "first", SetParams.setParams().xx()));
        assertNull(store.get("k"));
        store.set("k", "first");
        assertEquals("OK", store.set("k", "second", SetParams.setParams().xx()));
        assertEquals("second", store.get("k"));
    }

    @Test
    void withoutNxOrXxASetReplaces() {
        store.set("k", "first");
        assertEquals("OK", store.set("k", "second", SetParams.setParams().ex(60)));
        assertEquals("second", store.get("k"));
    }

    @Test
    void nxOnBytesSetsAnAbsentKeyAndLeavesAPresentOne() {
        byte[] key = "k".getBytes(StandardCharsets.UTF_8);
        byte[] first = "first".getBytes(StandardCharsets.UTF_8);
        assertEquals("OK", store.set(key, first, SetParams.setParams().nx()));
        assertNull(
                store.set(
                        key,
                        "second".getBytes(StandardCharsets.UTF_8),
                        SetParams.setParams().nx()));
        assertArrayEquals(first, store.getBytes(key));
    }

    @Test
    void ofManyNxSetsAtOnceOneWins() throws Exception {
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int round = 0; round < 200; round++) {
                String key = "lock-" + round;
                CountDownLatch start = new CountDownLatch(1);
                List<Future<String>> answers = new ArrayList<>();
                for (int t = 0; t < threads; t++) {
                    String me = "holder-" + t;
                    answers.add(
                            pool.submit(
                                    () -> {
                                        start.await();
                                        return store.set(key, me, SetParams.setParams().nx());
                                    }));
                }
                start.countDown();
                int won = 0;
                for (Future<String> answer : answers) {
                    if ("OK".equals(answer.get())) {
                        won++;
                    }
                }
                assertEquals(1, won, key);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
