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
package com.netflix.conductor.core.execution;

import java.io.File;
import java.nio.file.Files;
import java.util.List;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.netflix.conductor.model.WorkflowModel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class DecideTraceTest {

    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void testAppendsOneLineForEachRecord() throws Exception {
        File dir = folder.newFolder("trace");
        WorkflowModel workflow = workflow("0f3c2b1a-9d8e-4f7a-b6c5-d4e3f2a1b0c9");

        DecideTrace.record(dir.getPath(), workflow);
        DecideTrace.record(dir.getPath(), workflow);

        List<String> lines =
                Files.readAllLines(new File(dir, workflow.getWorkflowId() + ".jsonl").toPath());
        assertEquals(2, lines.size());
        assertTrue(lines.get(0), lines.get(0).contains("\"status\":\"RUNNING\""));
    }

    @Test
    public void testAWorkflowIdThatIsNotAPlainFileNameIsNotTraced() throws Exception {
        File dir = folder.newFolder("trace");

        DecideTrace.record(dir.getPath(), workflow("../outside"));
        DecideTrace.record(dir.getPath(), workflow("a/b"));
        DecideTrace.record(dir.getPath(), workflow(".."));

        assertEquals(0, dir.list().length);
        assertEquals(List.of("trace"), List.of(folder.getRoot().list()));
    }

    private static WorkflowModel workflow(String id) {
        WorkflowModel workflow = new WorkflowModel();
        workflow.setWorkflowId(id);
        workflow.setStatus(WorkflowModel.Status.RUNNING);
        return workflow;
    }
}
