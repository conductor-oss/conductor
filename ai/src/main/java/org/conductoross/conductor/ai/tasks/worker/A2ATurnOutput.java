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
package org.conductoross.conductor.ai.tasks.worker;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.conductoross.conductor.ai.a2a.model.A2ATask;

import com.netflix.conductor.sdk.workflow.executor.task.NonRetryableException;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Applies one remote journal page and its cursor to the same Conductor task output update. */
final class A2ATurnOutput {
    private A2ATurnOutput() {}

    record Event(long sequence, String timestamp, String kind, String text) {}

    record Turn(String turnId, List<Event> events) {}

    static boolean append(Map<String, Object> output, A2ATask remote, ObjectMapper mapper) {
        String uri = A2AWorkers.TURN_HISTORY;
        Map<String, Object> metadata = remote.getMetadata();
        if (metadata == null || metadata.get(uri) == null) {
            throw new NonRetryableException("Missing turn-history page");
        }
        Object expectedId = output.get("taskId");
        if (StringUtils.isBlank(remote.getId())
                || (expectedId != null && !expectedId.equals(remote.getId()))) {
            throw new NonRetryableException("Turn-history page has an unexpected task ID");
        }
        JsonNode page = mapper.valueToTree(metadata.get(uri));
        JsonNode events = page.path("events");
        if (!events.isArray()
                || events.size() > 100
                || !page.path("hasMore").isBoolean()
                || (page.path("hasMore").asBoolean() && events.isEmpty())) {
            throw new NonRetryableException("Invalid turn-history page");
        }
        long cursor = ((Number) output.getOrDefault("traceCursor", 0)).longValue();
        if (!events.isEmpty()) {
            // Convert from persisted JSON into detached collections. A malformed page leaves the
            // previous output intact.
            List<Turn> previous =
                    mapper.convertValue(
                            output.getOrDefault("turns", List.of()),
                            new TypeReference<List<Turn>>() {});
            Map<String, Turn> turns = new LinkedHashMap<>();
            for (Turn turn : previous) {
                turns.put(turn.turnId(), turn);
            }
            List<Event> ungrouped =
                    mapper.convertValue(
                            output.getOrDefault("turnEvents", List.of()),
                            new TypeReference<List<Event>>() {});
            for (JsonNode event : events) {
                JsonNode seq = event.path("sequence");
                if (!seq.isIntegralNumber()
                        || !seq.canConvertToLong()
                        || seq.asLong() != cursor + 1
                        || !event.path("text").isTextual()
                        || event.path("text").asText().isBlank()) {
                    throw new NonRetryableException(
                            "Invalid turn-history sequence or text after " + cursor);
                }
                String timestamp = event.path("timestamp").asText("");
                try {
                    Instant.parse(timestamp);
                } catch (DateTimeParseException e) {
                    throw new NonRetryableException("Invalid turn-history timestamp");
                }
                Event entry =
                        new Event(
                                ++cursor,
                                timestamp,
                                event.path("kind").asText("event"),
                                event.path("text").asText());
                String turnId = event.path("turnId").asText("");
                if (turnId.isBlank()) {
                    ungrouped.add(entry);
                } else {
                    turns.computeIfAbsent(turnId, id -> new Turn(id, new ArrayList<>()))
                            .events()
                            .add(entry);
                }
            }
            if (!turns.isEmpty()) output.put("turns", List.copyOf(turns.values()));
            if (!ungrouped.isEmpty()) output.put("turnEvents", ungrouped);
        }
        output.put("traceCursor", cursor);
        Map<String, Object> remaining = new HashMap<>(metadata);
        remaining.remove(uri);
        remote.setMetadata(remaining);
        return page.path("hasMore").asBoolean();
    }
}
