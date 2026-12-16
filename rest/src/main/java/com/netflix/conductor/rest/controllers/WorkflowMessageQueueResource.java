/*
 * Copyright 2024 Conductor Authors.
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
package com.netflix.conductor.rest.controllers;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.conductoross.conductor.core.execution.NativeWorkflows;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.netflix.conductor.common.model.WorkflowMessage;
import com.netflix.conductor.core.exception.ConflictException;
import com.netflix.conductor.core.exception.NotFoundException;
import com.netflix.conductor.core.exception.TransientException;
import com.netflix.conductor.core.execution.WorkflowExecutor;
import com.netflix.conductor.dao.WorkflowMessageQueueDAO;
import com.netflix.conductor.model.WorkflowModel;
import com.netflix.conductor.service.WorkflowService;

import io.swagger.v3.oas.annotations.Operation;

import static com.netflix.conductor.rest.config.RequestMappingConstants.WORKFLOW;

import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;
import static org.springframework.http.MediaType.TEXT_PLAIN_VALUE;

/**
 * REST controller for the Workflow Message Queue (WMQ) push endpoint.
 *
 * <p>Only registered when {@code conductor.workflow-message-queue.enabled=true}. When the feature
 * is disabled this bean does not exist and the endpoint returns 404.
 */
@RestController
@RequestMapping(WORKFLOW)
@ConditionalOnProperty(name = "conductor.workflow-message-queue.enabled", havingValue = "true")
public class WorkflowMessageQueueResource {

    private static final Logger LOGGER =
            LoggerFactory.getLogger(WorkflowMessageQueueResource.class);

    /** Sent with a 503 when the workflow's execution lock is busy. */
    private static final String RETRY_AFTER_SECONDS = "1";

    private final WorkflowService workflowService;
    private final WorkflowMessageQueueDAO dao;
    private final WorkflowExecutor workflowExecutor;

    public WorkflowMessageQueueResource(
            WorkflowService workflowService,
            WorkflowMessageQueueDAO dao,
            WorkflowExecutor workflowExecutor) {
        this.workflowService = workflowService;
        this.dao = dao;
        this.workflowExecutor = workflowExecutor;
    }

    @PostMapping(
            value = "/{workflowId}/messages",
            consumes = APPLICATION_JSON_VALUE,
            produces = TEXT_PLAIN_VALUE)
    @Operation(
            summary = "Push a message into a running workflow's message queue",
            description =
                    "The workflow must be in RUNNING state and, for a native workflow, its code "
                            + "must not have returned. The message payload is arbitrary JSON. "
                            + "Returns the generated message ID. "
                            + "If a PULL_WORKFLOW_MESSAGES task is waiting, it will be woken up immediately.")
    public ResponseEntity<String> pushMessage(
            @PathVariable("workflowId") String workflowId,
            @RequestBody Map<String, Object> payload) {

        // Pushed inside a decide, in its one acquisition of the workflow's lock: a message is
        // then either queued before a completing decide checks for pending messages (and the
        // completion waits for it) or refused because the workflow has completed. Pushed outside
        // it, a message could pass the RUNNING check, be acknowledged, and be discarded by a
        // completion committing in between (found by the durability bench). The same decide
        // wakes a waiting PULL_WORKFLOW_MESSAGES task.
        String messageId = UUID.randomUUID().toString();
        boolean[] pushed = new boolean[1];
        try {
            workflowExecutor.decide(
                    workflowId,
                    workflow -> {
                        if (workflow.getStatus() != WorkflowModel.Status.RUNNING) {
                            throw new ConflictException(
                                    "Workflow %s is not in RUNNING state (current: %s)",
                                    workflowId, workflow.getStatus());
                        }
                        // a native workflow's code reads messages only until it returns
                        if (NativeWorkflows.isNative(workflow)
                                && NativeWorkflows.codeReturned(workflow)) {
                            throw new ConflictException(
                                    "Workflow %s is ending: its code has returned", workflowId);
                        }
                        dao.push(
                                workflowId,
                                new WorkflowMessage(
                                        messageId, workflowId, payload, Instant.now().toString()));
                        pushed[0] = true;
                    });
        } catch (RuntimeException e) {
            if (!pushed[0]) {
                return refused(workflowId, e);
            }
            // The message is stored and the rest of the decide is run again by the sweeper.
            // Answering an error would make the client push the message a second time.
            LOGGER.warn(
                    "Message {} was queued for workflow {}, but its decide failed: {}",
                    messageId,
                    workflowId,
                    e.toString());
        }
        return ResponseEntity.ok(messageId);
    }

    /** The answer to a push that did not store the message. */
    private static ResponseEntity<String> refused(String workflowId, RuntimeException e) {
        if (e instanceof NotFoundException) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body("Workflow not found: " + workflowId);
        }
        if (e instanceof ConflictException) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(e.getMessage());
        }
        if (e instanceof IllegalStateException) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(e.getMessage());
        }
        if (e instanceof TransientException) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .header(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS)
                    .body("Workflow " + workflowId + " is busy; retry the message");
        }
        throw e;
    }
}
