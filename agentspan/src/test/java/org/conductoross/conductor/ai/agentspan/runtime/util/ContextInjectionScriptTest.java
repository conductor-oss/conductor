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
package org.conductoross.conductor.ai.agentspan.runtime.util;

import java.util.List;
import java.util.Map;

import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Verifies that durable Java-backed tool observations remain visible to the next LLM turn. */
class ContextInjectionScriptTest {

    @Test
    void preservesJavaListAndMapToolResultsAsJson() {
        try (Context context = Context.newBuilder("js").allowAllAccess(true).build()) {
            context.getBindings("js")
                    .putMember(
                            "javaToolResults",
                            List.of(
                                    Map.of(
                                            "name",
                                            "searchCatalog",
                                            "output",
                                            Map.of(
                                                    "results",
                                                    List.of(Map.of("sku", "LAP-001")),
                                                    "total_found",
                                                    1))));

            String rendered =
                    context.eval(
                                    "js",
                                    "var $={state:{},signals:'',toolResults:javaToolResults};"
                                            + JavaScriptBuilder.contextInjectionScript())
                            .asString();

            assertThat(rendered)
                    .contains("[TOOL RESULTS]", "searchCatalog", "LAP-001", "total_found")
                    .doesNotContain("[{}]");
        }
    }

    /** The results of blocked calls show in the [TOOL RESULTS] block, after the other results. */
    @Test
    void showsBlockedToolCallsInTheToolResults() {
        String rendered =
                render(
                        List.of(Map.of("name", "search", "output", Map.of("result", "3 stories"))),
                        List.of(blockedResult("db")));

        assertThat(rendered)
                .contains("[TOOL RESULTS]", "3 stories", "A guardrail blocked this call")
                .containsSubsequence("3 stories", "A guardrail blocked this call");
    }

    /** A turn in which every call was blocked still has a [TOOL RESULTS] block. */
    @Test
    void showsBlockedToolCallsWithoutOtherToolResults() {
        String rendered = render(List.of(), List.of(blockedResult("db")));

        assertThat(rendered).contains("[TOOL RESULTS]", "A guardrail blocked this call");
    }

    @Test
    void noResultsAndNoBlockedCallsGiveNoPrefix() {
        assertThat(render(List.of(), List.of())).isEmpty();
    }

    private static Map<String, Object> blockedResult(String tool) {
        return Map.of(
                "name",
                tool,
                "output",
                Map.of(
                        "result",
                        "[A guardrail blocked this call, so it did not run: no_sql: no SQL.]"));
    }

    private static String render(List<?> toolResults, List<?> blockedToolResults) {
        try (Context context = Context.newBuilder("js").allowAllAccess(true).build()) {
            context.getBindings("js").putMember("javaToolResults", toolResults);
            context.getBindings("js").putMember("javaBlocked", blockedToolResults);
            return context.eval(
                            "js",
                            "var $={state:{},signals:'',toolResults:javaToolResults,"
                                    + "blockedToolResults:javaBlocked};"
                                    + JavaScriptBuilder.contextInjectionScript())
                    .asString();
        }
    }
}
