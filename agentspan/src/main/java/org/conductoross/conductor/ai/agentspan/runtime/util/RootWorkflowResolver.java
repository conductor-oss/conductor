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
package org.conductoross.conductor.ai.agentspan.runtime.util;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.netflix.conductor.common.run.Workflow;
import com.netflix.conductor.service.WorkflowService;

/**
 * Finds the root workflow of an agent execution by walking {@code parentWorkflowId}. The root of a
 * workflow never changes, so results are cached.
 */
@Component
public class RootWorkflowResolver {

    static final int MAX_CACHED_ROOTS = 10_000;

    /** Guards against a malformed parent cycle. Agent trees are far shallower. */
    static final int MAX_DEPTH = 100;

    private static final Logger log = LoggerFactory.getLogger(RootWorkflowResolver.class);

    private final WorkflowService workflowService;

    private final Map<String, String> roots =
            Collections.synchronizedMap(
                    new LinkedHashMap<>(16, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                            return size() > MAX_CACHED_ROOTS;
                        }
                    });

    public RootWorkflowResolver(WorkflowService workflowService) {
        this.workflowService = workflowService;
    }

    /**
     * @param workflowId the workflow to start from
     * @param parentWorkflowId its parent, or null when it is a root
     * @return the id of the root workflow
     */
    public String rootOf(String workflowId, String parentWorkflowId) {
        if (StringUtils.isBlank(parentWorkflowId)) {
            return workflowId;
        }
        String cached = roots.get(workflowId);
        if (cached != null) {
            return cached;
        }
        String current = parentWorkflowId;
        for (int depth = 0; depth < MAX_DEPTH; depth++) {
            String known = roots.get(current);
            if (known != null) {
                return cache(workflowId, known);
            }
            Workflow workflow = workflowService.getExecutionStatus(current, false);
            String parent = workflow == null ? null : workflow.getParentWorkflowId();
            if (StringUtils.isBlank(parent)) {
                return cache(workflowId, current);
            }
            current = parent;
        }
        // Not cached: the result is not known to be the root.
        log.warn(
                "No root found for workflow {} within {} parent levels; using {}",
                workflowId,
                MAX_DEPTH,
                current);
        return current;
    }

    private String cache(String workflowId, String rootId) {
        roots.put(workflowId, rootId);
        return rootId;
    }
}
