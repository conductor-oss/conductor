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
package org.conductoross.conductor.ai.tasks.mapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.core.execution.mapper.TaskMapperContext;
import com.netflix.conductor.model.TaskModel;
import com.netflix.conductor.model.WorkflowModel;

import static org.assertj.core.api.Assertions.assertThat;

/** A retry of a chat task runs this mapper again, so the mapper must handle the failed attempt. */
class ChatCompleteTaskMapperRetryTest {

    private final ChatCompleteTaskMapper mapper = new ChatCompleteTaskMapper();

    @Test
    void aRetryRebuildsTheInput() {
        assertThat(mapper.rebuildsInputOnRetry()).isTrue();
    }

    @Test
    void aFailedAttemptIsNotATurn() {
        WorkflowTask chat = new WorkflowTask();
        chat.setName("LLM_CHAT_COMPLETE");
        chat.setType("LLM_CHAT_COMPLETE");
        chat.setTaskReferenceName("chat");
        chat.setInputParameters(
                new HashMap<>(
                        Map.of(
                                "llmProvider",
                                "openai",
                                "model",
                                "gpt-4o",
                                "messages",
                                List.of(Map.of("role", "user", "message", "Say hi.")))));

        TaskModel turn1 = loopTurn(chat, 1, TaskModel.Status.COMPLETED, "FIRST ANSWER");
        // The provider returned some text before the second turn failed; a retry follows.
        TaskModel failed = loopTurn(chat, 2, TaskModel.Status.FAILED, "HALF-WRITTEN ANSWER");

        WorkflowDef def = new WorkflowDef();
        def.setName("wf");
        def.setTasks(List.of(chat));
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowDefinition(def);
        workflow.setWorkflowId("wf");
        workflow.setTasks(new ArrayList<>(List.of(turn1, failed)));

        TaskMapperContext context =
                TaskMapperContext.newBuilder()
                        .withWorkflowModel(workflow)
                        .withTaskDefinition(new TaskDef())
                        .withWorkflowTask(chat)
                        .withTaskInput(new HashMap<>(chat.getInputParameters()))
                        .withRetryCount(1)
                        .withRetryTaskId(failed.getTaskId())
                        .withTaskId("retry")
                        .build();
        TaskModel retried = mapper.getMappedTasks(context).get(0);

        assertThat(String.valueOf(retried.getInputData().get("messages")))
                .contains("FIRST ANSWER")
                .doesNotContain("HALF-WRITTEN ANSWER");
    }

    private static TaskModel loopTurn(
            WorkflowTask chat, int iteration, TaskModel.Status status, String result) {
        TaskModel task = new TaskModel();
        task.setTaskId("chat_" + iteration);
        task.setReferenceTaskName("chat__" + iteration);
        task.setWorkflowTask(chat);
        task.setTaskType("LLM_CHAT_COMPLETE");
        task.setIteration(iteration);
        task.setStatus(status);
        task.setOutputData(new HashMap<>(Map.of("result", result)));
        return task;
    }
}
