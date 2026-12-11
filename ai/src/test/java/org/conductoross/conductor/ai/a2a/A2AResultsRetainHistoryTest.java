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
package org.conductoross.conductor.ai.a2a;

import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.a2a.model.A2AMessage;
import org.conductoross.conductor.ai.a2a.model.A2ATask;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.config.ObjectMapperProvider;

import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class A2AResultsRetainHistoryTest {

    private static final ObjectMapper MAPPER = new ObjectMapperProvider().getObjectMapper();

    private A2AMessage msg(String id, String text) {
        A2AMessage m = new A2AMessage();
        m.setMessageId(id);
        m.setRole("user");
        m.setParts(List.of());
        return m;
    }

    private Map<String, Object> storedTask(A2ATask task) {
        return MAPPER.convertValue(task, Map.class);
    }

    @Test
    void mergesHistoryByMessageId() {
        A2ATask prior = new A2ATask();
        prior.setId("t1");
        prior.setHistory(List.of(msg("a", "first"), msg("b", "second")));

        A2ATask remote = new A2ATask();
        remote.setId("t1");
        remote.setHistory(List.of(msg("b", "updated-b"), msg("c", "third")));

        A2AResults.retainHistory(remote, storedTask(prior), MAPPER);

        assertEquals(List.of("a", "b", "c"), remote.getHistory().stream()
                .map(A2AMessage::getMessageId).toList());
    }

    @Test
    void doesNotMergeWhenRemoteIdIsNull() {
        A2ATask prior = new A2ATask();
        prior.setId("t1");
        prior.setHistory(List.of(msg("a", "first")));

        A2ATask remote = new A2ATask();
        remote.setId(null);
        remote.setHistory(List.of(msg("b", "new")));

        A2AResults.retainHistory(remote, storedTask(prior), MAPPER);

        assertEquals(List.of("b"), remote.getHistory().stream()
                .map(A2AMessage::getMessageId).toList());
    }

    @Test
    void doesNotMergeWhenIdsDiffer() {
        A2ATask prior = new A2ATask();
        prior.setId("t1");
        prior.setHistory(List.of(msg("a", "first")));

        A2ATask remote = new A2ATask();
        remote.setId("t2");
        remote.setHistory(List.of(msg("b", "new")));

        A2AResults.retainHistory(remote, storedTask(prior), MAPPER);

        assertEquals(List.of("b"), remote.getHistory().stream()
                .map(A2AMessage::getMessageId).toList());
    }

    @Test
    void skipsMessagesWithNullMessageId() {
        A2ATask prior = new A2ATask();
        prior.setId("t1");
        A2AMessage nullIdMsg = msg(null, "no-id");
        prior.setHistory(List.of(msg("a", "first"), nullIdMsg));

        A2ATask remote = new A2ATask();
        remote.setId("t1");
        remote.setHistory(List.of(msg("b", "second")));

        A2AResults.retainHistory(remote, storedTask(prior), MAPPER);

        // null-ID message from prior is dropped; "a" and "b" survive
        assertEquals(List.of("a", "b"), remote.getHistory().stream()
                .map(A2AMessage::getMessageId).toList());
    }

    @Test
    void noOpWhenPriorIsNull() {
        A2ATask remote = new A2ATask();
        remote.setId("t1");
        remote.setHistory(List.of(msg("a", "only")));

        A2AResults.retainHistory(remote, null, MAPPER);

        assertEquals(List.of("a"), remote.getHistory().stream()
                .map(A2AMessage::getMessageId).toList());
    }

    @Test
    void noOpWhenPriorHasNullHistory() {
        A2ATask prior = new A2ATask();
        prior.setId("t1");
        prior.setHistory(null);

        A2ATask remote = new A2ATask();
        remote.setId("t1");
        remote.setHistory(List.of(msg("a", "only")));

        A2AResults.retainHistory(remote, storedTask(prior), MAPPER);

        assertEquals(List.of("a"), remote.getHistory().stream()
                .map(A2AMessage::getMessageId).toList());
    }
}
