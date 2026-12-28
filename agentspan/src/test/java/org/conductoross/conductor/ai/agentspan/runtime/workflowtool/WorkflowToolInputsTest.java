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
package org.conductoross.conductor.ai.agentspan.runtime.workflowtool;

import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WorkflowToolInputsTest {

    @Test
    void callInputsMapTheToolConfigToTheCallTaskInputs() {
        Map<String, Object> cfg =
                Map.of(
                        "workflowName", "start_server",
                        "version", 2,
                        "syncWaitSeconds", 5,
                        "retryCount", 3,
                        "retryDelaySeconds", 7);

        assertThat(WorkflowToolInputs.callInputs(cfg))
                .containsExactly(
                        Map.entry("workflowName", "start_server"),
                        Map.entry("version", 2),
                        Map.entry("syncWaitSeconds", 5),
                        Map.entry("autoRetryCount", 3),
                        Map.entry("autoRetryDelaySeconds", 7));
    }

    @Test
    void callInputsLeaveOutTheSettingsTheConfigDoesNotSet() {
        assertThat(
                        WorkflowToolInputs.callInputs(
                                Map.of("workflowName", "start_server", "version", 1)))
                .containsOnlyKeys("workflowName", "version");
    }
}
