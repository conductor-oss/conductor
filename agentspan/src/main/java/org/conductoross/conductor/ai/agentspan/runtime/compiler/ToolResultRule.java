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

import java.util.Map;

import org.conductoross.conductor.ai.agentspan.runtime.util.JavaScriptBuilder;

/** A swarm parent's {@code on_tool_result} rule, as a member's state merge reads it. */
record ToolResultRule(String toolName, String resultContains) {

    /** The rule as the workflow variable holds it, with the keys the state merge reads. */
    Map<String, String> toMap() {
        return Map.of(
                JavaScriptBuilder.TOOL_RESULT_RULE_TOOL_NAME,
                toolName,
                JavaScriptBuilder.TOOL_RESULT_RULE_RESULT_CONTAINS,
                resultContains);
    }
}
