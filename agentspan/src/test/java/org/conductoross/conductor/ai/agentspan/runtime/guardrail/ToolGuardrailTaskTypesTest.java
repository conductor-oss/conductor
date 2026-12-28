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
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AssignableTypeFilter;

import com.netflix.conductor.core.execution.tasks.WorkflowSystemTask;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every system task of the tool guardrail package is in {@link
 * ToolGuardrailTaskTypes#SYSTEM_TASK_TYPES}, so the agent event stream does not report it as a tool
 * call. A new system task in this package fails this test until it is in the set.
 */
class ToolGuardrailTaskTypesTest {

    @Test
    void everySystemTaskOfThePackageIsInTheSet() throws Exception {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AssignableTypeFilter(WorkflowSystemTask.class));
        Set<String> found = new TreeSet<>();
        for (BeanDefinition candidate :
                scanner.findCandidateComponents(getClass().getPackageName())) {
            Class<?> type = Class.forName(candidate.getBeanClassName());
            found.add((String) type.getField("TASK_TYPE").get(null));
        }

        assertThat(found).isNotEmpty();
        assertThat(found).isEqualTo(new TreeSet<>(ToolGuardrailTaskTypes.SYSTEM_TASK_TYPES));
    }
}
