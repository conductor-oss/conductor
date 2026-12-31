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
package com.netflix.conductor.common.tasks;

import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.metadata.tasks.TaskType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** {@link TaskType#of(String)}: the type of a task type name. */
class TaskTypeTest {

    @Test
    void ofGivesTheConstantOfEachBuiltInName() {
        for (TaskType type : TaskType.values()) {
            assertEquals(type, TaskType.of(type.name()));
        }
    }

    /**
     * A system task type that a module adds, a worker's task type, a name in another case: none is
     * a constant, so each is {@link TaskType#USER_DEFINED}.
     */
    @Test
    void ofGivesUserDefinedForAnyOtherName() {
        for (String name :
                new String[] {"AGENT_TOOL_CALL_DECISION", "my_worker", "inline", "", " SIMPLE"}) {
            assertEquals(TaskType.USER_DEFINED, TaskType.of(name), name);
        }
    }

    @Test
    void ofNullThrows() {
        assertThrows(NullPointerException.class, () -> TaskType.of(null));
    }
}
