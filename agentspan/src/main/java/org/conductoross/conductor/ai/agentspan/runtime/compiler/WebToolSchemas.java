/*
 * Copyright 2025 Conductor Authors.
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
package org.conductoross.conductor.ai.agentspan.runtime.compiler;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The input schemas that the LLM sees for the {@code web_search} and {@code web_fetch} tools. */
final class WebToolSchemas {

    private WebToolSchemas() {}

    static Map<String, Object> webSearch() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("query", property("string", "What to search for."));
        props.put("maxResults", property("integer", "How many results, 1 to 10."));
        return object(props, "query");
    }

    static Map<String, Object> webFetch() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("url", property("string", "The page to read."));
        props.put(
                "find",
                property("string", "Optional words to look for instead of reading every line."));
        props.put("offset", property("integer", "First line to read, from 1."));
        return object(props, "url");
    }

    private static Map<String, Object> property(String type, String description) {
        return Map.ofEntries(Map.entry("type", type), Map.entry("description", description));
    }

    private static Map<String, Object> object(Map<String, Object> props, String required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        schema.put("required", List.of(required));
        return schema;
    }
}
