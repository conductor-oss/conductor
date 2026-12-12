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

import org.conductoross.conductor.core.execution.NativeDriver;
import org.conductoross.conductor.core.execution.NativeWorkflows;
import org.springframework.stereotype.Component;

import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.model.WorkflowModel;

/** Chooses the {@link WorkflowDriver} of an execution from its definition. */
@Component
public class WorkflowDrivers {

    private final StandardDriver standardDriver;
    private final NativeDriver nativeDriver;

    public WorkflowDrivers(StandardDriver standardDriver, NativeDriver nativeDriver) {
        this.standardDriver = standardDriver;
        this.nativeDriver = nativeDriver;
    }

    public WorkflowDriver of(WorkflowModel workflow) {
        return of(workflow.getWorkflowDefinition());
    }

    public WorkflowDriver of(WorkflowDef definition) {
        return NativeWorkflows.isNative(definition) ? nativeDriver : standardDriver;
    }
}
