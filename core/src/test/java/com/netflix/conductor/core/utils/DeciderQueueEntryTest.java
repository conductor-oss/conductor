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
package com.netflix.conductor.core.utils;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

public class DeciderQueueEntryTest {

    private static final String WORKFLOW_ID = "5f0e1a6c-3b1e-4b57-9d5c-0a2f4c6e8b10";

    @Test
    public void aRetryEntryIsNotTheWorkflowsOwnEntry() {
        assertNotEquals(WORKFLOW_ID, Utils.deciderRetryEntry(WORKFLOW_ID));
    }

    @Test
    public void aWorkflowHasOneRetryEntry() {
        assertEquals(Utils.deciderRetryEntry(WORKFLOW_ID), Utils.deciderRetryEntry(WORKFLOW_ID));
    }

    @Test
    public void bothEntriesAreForTheWorkflow() {
        assertEquals(WORKFLOW_ID, Utils.workflowIdFromQueueEntry(WORKFLOW_ID));
        assertEquals(
                WORKFLOW_ID, Utils.workflowIdFromQueueEntry(Utils.deciderRetryEntry(WORKFLOW_ID)));
    }
}
