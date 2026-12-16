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

/** The prefix carries state and signals; tool results reach the LLM through the history. */
class ContextInjectionScriptTest {

    @Test
    void rendersStateWithoutToolResults() {
        try (Context context = Context.newBuilder("js").allowAllAccess(true).build()) {
            context.getBindings("js").putMember("javaState", Map.of("topic", "laptops"));
            context.getBindings("js")
                    .putMember(
                            "javaToolResults",
                            List.of(Map.of("name", "searchCatalog", "output", "LAP-001")));

            String rendered =
                    context.eval(
                                    "js",
                                    "var $={state:javaState,signals:'',toolResults:javaToolResults};"
                                            + JavaScriptBuilder.contextInjectionScript())
                            .asString();

            assertThat(rendered)
                    .contains("Context:", "laptops")
                    .doesNotContain("[TOOL RESULTS]", "LAP-001");
        }
    }
}
