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
package org.conductoross.conductor.ai.agentspan.runtime.compiler;

import java.util.List;

import org.conductoross.conductor.common.metadata.agent.TerminationConfig;

/** Termination conditions shared by the compiler tests. */
final class TerminationFixtures {

    private TerminationFixtures() {}

    /** A worker condition that reads token usage but sets no limit the server enforces. */
    static TerminationConfig textAndTokens() {
        return TerminationConfig.builder()
                .type("and")
                .conditions(
                        List.of(
                                TerminationConfig.builder()
                                        .type("text_mention")
                                        .text("DONE")
                                        .build(),
                                TerminationConfig.builder()
                                        .type("token_usage")
                                        .maxTotalTokens(1000)
                                        .build()))
                .build();
    }
}
