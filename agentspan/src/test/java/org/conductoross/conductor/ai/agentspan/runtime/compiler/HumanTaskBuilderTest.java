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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.ai.agentspan.runtime.util.JavaScriptBuilder;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.metadata.workflow.WorkflowTask;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The LLM normalizer of a human review turns the reviewer's free-text answer into JSON. It reads
 * only its own prompt and the answer: the history of the agent loop is not its input (review item
 * 12). In a loop, the history holds the normalizer's answers of earlier turns.
 */
class HumanTaskBuilderTest {

    private static final String MODEL = "openai/gpt-4o-mini";

    @Test
    void guardrailReviewNormalizerGetsNoHistory() {
        HumanTaskBuilder.Pipeline pipeline =
                HumanTaskBuilder.create("agent_guardrail_human", "Guardrail Review")
                        .guardrailValidation(MODEL, "${agent_llm.output.result}")
                        .build();

        assertThat(normalizerOf(pipeline).getInputParameters())
                .containsEntry(JavaScriptBuilder.NO_HISTORY, true);
    }

    @Test
    void toolApprovalNormalizerGetsNoHistory() {
        HumanTaskBuilder.Pipeline pipeline =
                HumanTaskBuilder.create("agent_approval_human", "Tool Approval")
                        .contextInput("tool_calls", "${agent_llm.output.toolCalls}")
                        .approvalValidation(MODEL)
                        .build();

        assertThat(normalizerOf(pipeline).getInputParameters())
                .containsEntry(JavaScriptBuilder.NO_HISTORY, true);
    }

    @Test
    void graphNodeNormalizerGetsNoHistory() {
        HumanTaskBuilder.Pipeline pipeline =
                HumanTaskBuilder.create("graph_human", "Review")
                        .graphNodeValidation(MODEL, "Approve the plan?", Map.of())
                        .build();

        assertThat(normalizerOf(pipeline).getInputParameters())
                .containsEntry(JavaScriptBuilder.NO_HISTORY, true);
    }

    /** The one LLM call of the pipeline: the normalizer, inside its SWITCH. */
    private static WorkflowTask normalizerOf(HumanTaskBuilder.Pipeline pipeline) {
        List<WorkflowTask> llmCalls = new ArrayList<>();
        collectLlmCalls(pipeline.getTasks(), llmCalls);
        assertThat(llmCalls).hasSize(1);
        assertThat(llmCalls.get(0).getTaskReferenceName()).endsWith("_normalizer");
        return llmCalls.get(0);
    }

    private static void collectLlmCalls(List<WorkflowTask> tasks, List<WorkflowTask> out) {
        for (WorkflowTask task : tasks) {
            if ("LLM_CHAT_COMPLETE".equals(task.getType())) {
                out.add(task);
            }
            if (task.getDecisionCases() != null) {
                task.getDecisionCases().values().forEach(c -> collectLlmCalls(c, out));
            }
            if (task.getDefaultCase() != null) {
                collectLlmCalls(task.getDefaultCase(), out);
            }
        }
    }
}
