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
package org.conductoross.conductor.ai.agentspan.runtime.guardrail;

import java.util.Set;

/**
 * The types of the system tasks of a tool guardrail block (CCOR-13900). They are the agent's own
 * machinery, not tool calls: the agent event stream does not report them as tools. A new system
 * task in this package goes into {@link #SYSTEM_TASK_TYPES}; {@code ToolGuardrailTaskTypesTest}
 * fails until it does.
 */
public final class ToolGuardrailTaskTypes {

    public static final Set<String> SYSTEM_TASK_TYPES =
            Set.of(
                    ToolRegexGuardrailTask.TASK_TYPE,
                    ToolGuardrailVerdictTask.TASK_TYPE,
                    ToolCallDecisionTask.TASK_TYPE,
                    ToolForkInputTask.TASK_TYPE,
                    ToolResultDecisionTask.TASK_TYPE,
                    ToolStateMergeTask.TASK_TYPE,
                    ToolGuardrailReviewValidateTask.TASK_TYPE,
                    ToolGuardrailReviewProcessTask.TASK_TYPE);

    private ToolGuardrailTaskTypes() {}
}
