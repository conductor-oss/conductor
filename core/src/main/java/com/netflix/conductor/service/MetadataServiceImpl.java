/*
 * Copyright 2022 Conductor Authors.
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
package com.netflix.conductor.service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

import org.conductoross.conductor.core.listener.MetadataChangeListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.netflix.conductor.common.constraints.OwnerEmailMandatoryConstraint;
import com.netflix.conductor.common.metadata.events.EventHandler;
import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowDefSummary;
import com.netflix.conductor.common.model.BulkResponse;
import com.netflix.conductor.core.WorkflowContext;
import com.netflix.conductor.core.config.ConductorProperties;
import com.netflix.conductor.core.exception.NotFoundException;
import com.netflix.conductor.dao.EventHandlerDAO;
import com.netflix.conductor.dao.MetadataDAO;
import com.netflix.conductor.validations.ValidationContext;

@Service
public class MetadataServiceImpl implements MetadataService {
    private static final Logger LOGGER = LoggerFactory.getLogger(MetadataServiceImpl.class);
    private final MetadataDAO metadataDAO;
    private final EventHandlerDAO eventHandlerDAO;
    private final MetadataChangeListener metadataChangeListener;
    private final boolean nativeWorkflowsEnabled;
    private boolean workflowMessageQueueEnabled;

    public MetadataServiceImpl(
            MetadataDAO metadataDAO,
            EventHandlerDAO eventHandlerDAO,
            MetadataChangeListener metadataChangeListener,
            ConductorProperties properties) {
        this.metadataDAO = metadataDAO;
        this.eventHandlerDAO = eventHandlerDAO;
        this.metadataChangeListener = metadataChangeListener;
        this.nativeWorkflowsEnabled =
                properties == null
                        || properties.getNativeWorkflow() == null
                        || properties.getNativeWorkflow().isEnabled();

        ValidationContext.initialize(metadataDAO);
        OwnerEmailMandatoryConstraint.WorkflowTaskValidValidator.setOwnerEmailMandatory(
                properties.isOwnerEmailMandatory());
    }

    /**
     * @param taskDefinitions Task Definitions to register
     */
    public void registerTaskDef(List<TaskDef> taskDefinitions) {
        for (TaskDef taskDefinition : taskDefinitions) {
            taskDefinition.setCreatedBy(WorkflowContext.get().getClientApp());
            taskDefinition.setCreateTime(System.currentTimeMillis());
            taskDefinition.setUpdatedBy(null);
            taskDefinition.setUpdateTime(null);

            metadataDAO.createTaskDef(taskDefinition);
            metadataChangeListener.onTaskDefRegistered(taskDefinition);
        }
    }

    @Override
    public void validateWorkflowDef(WorkflowDef workflowDef) {
        // do nothing, WorkflowDef is annotated with @Valid and calling this method will validate it
    }

    /**
     * @param taskDefinition Task Definition to be updated
     */
    public void updateTaskDef(TaskDef taskDefinition) {
        TaskDef existing = metadataDAO.getTaskDef(taskDefinition.getName());
        if (existing == null) {
            throw new NotFoundException("No such task by name %s", taskDefinition.getName());
        }
        taskDefinition.setUpdatedBy(WorkflowContext.get().getClientApp());
        taskDefinition.setUpdateTime(System.currentTimeMillis());
        taskDefinition.setCreateTime(existing.getCreateTime());
        taskDefinition.setCreatedBy(existing.getCreatedBy());
        // Preserve server-configured credential names when worker re-registration supplies an
        // empty value. A fresh TaskDef defaults runtimeMetadata to an empty list, so an empty
        // update cannot distinguish "clear" from "not provided"; keep the stored names and
        // require an explicit non-empty list to change them.
        if (taskDefinition.getRuntimeMetadata() == null
                || taskDefinition.getRuntimeMetadata().isEmpty()) {
            taskDefinition.setRuntimeMetadata(existing.getRuntimeMetadata());
        }
        metadataDAO.updateTaskDef(taskDefinition);
        metadataChangeListener.onTaskDefUpdated(taskDefinition);
    }

    /**
     * @param taskType Remove task definition
     */
    public void unregisterTaskDef(String taskType) {
        metadataDAO.removeTaskDef(taskType);
        metadataChangeListener.onTaskDefUnregistered(taskType);
    }

    /**
     * @return List of all the registered tasks
     */
    public List<TaskDef> getTaskDefs() {
        return metadataDAO.getAllTaskDefs();
    }

    /**
     * @param taskType Task to retrieve
     * @return Task Definition
     */
    public TaskDef getTaskDef(String taskType) {
        TaskDef taskDef = metadataDAO.getTaskDef(taskType);
        if (taskDef == null) {
            throw new NotFoundException("No such taskType found by name: %s", taskType);
        }
        return taskDef;
    }

    /**
     * @param workflowDef Workflow definition to be updated
     */
    @Autowired(required = false)
    void setWorkflowMessageQueueEnabled(
            @Value("${conductor.workflow-message-queue.enabled:false}") boolean enabled) {
        this.workflowMessageQueueEnabled = enabled;
    }

    /**
     * Native (code-first) workflow definitions carry {@code metadata.native}. They are refused when
     * {@code conductor.app.nativeWorkflow.enabled} is false. A native definition with a handler
     * lane needs the workflow message queue, without which its signal, update and query handlers
     * never run; that is logged at registration rather than refused, since the queue can be enabled
     * before the first execution.
     */
    @SuppressWarnings("unchecked")
    private void checkNativeWorkflow(WorkflowDef workflowDef) {
        if (workflowDef.getMetadata() == null
                || !(workflowDef.getMetadata().get("native") instanceof Map<?, ?> nativeMeta)) {
            return;
        }
        if (!nativeWorkflowsEnabled) {
            throw new IllegalArgumentException(
                    "workflow "
                            + workflowDef.getName()
                            + " is a native (code-defined) workflow, but native workflows are"
                            + " disabled (conductor.app.nativeWorkflow.enabled=false)");
        }
        if (Boolean.TRUE.equals(nativeMeta.get("handlers")) && !workflowMessageQueueEnabled) {
            LOGGER.warn(
                    "Native workflow {} has signal, update or query handlers, but the workflow"
                            + " message queue is disabled; set"
                            + " conductor.workflow-message-queue.enabled=true or its handlers"
                            + " will never run",
                    workflowDef.getName());
        }
    }

    public void updateWorkflowDef(WorkflowDef workflowDef) {
        checkNativeWorkflow(workflowDef);
        workflowDef.setUpdateTime(System.currentTimeMillis());
        metadataDAO.updateWorkflowDef(workflowDef);
        metadataChangeListener.onWorkflowDefUpdated(workflowDef);
    }

    /**
     * @param workflowDefList Workflow definitions to be updated.
     */
    public BulkResponse<String> updateWorkflowDef(List<WorkflowDef> workflowDefList) {
        BulkResponse<String> bulkResponse = new BulkResponse<>();
        for (WorkflowDef workflowDef : workflowDefList) {
            try {
                updateWorkflowDef(workflowDef);
                bulkResponse.appendSuccessResponse(workflowDef.getName());
            } catch (Exception e) {
                LOGGER.error("bulk update workflow def failed, name {} ", workflowDef.getName(), e);
                bulkResponse.appendFailedResponse(workflowDef.getName(), e.getMessage());
            }
        }
        return bulkResponse;
    }

    /**
     * @param name Name of the workflow to retrieve
     * @param version Optional. Version. If null, then retrieves the latest
     * @return Workflow definition
     */
    public WorkflowDef getWorkflowDef(String name, Integer version) {
        Optional<WorkflowDef> workflowDef;
        if (version == null) {
            workflowDef = metadataDAO.getLatestWorkflowDef(name);
        } else {
            workflowDef = metadataDAO.getWorkflowDef(name, version);
        }

        return workflowDef.orElseThrow(
                () ->
                        new NotFoundException(
                                "No such workflow found by name: %s, version: %d", name, version));
    }

    /**
     * @param name Name of the workflow to retrieve
     * @return Latest version of the workflow definition
     */
    public Optional<WorkflowDef> getLatestWorkflow(String name) {
        return metadataDAO.getLatestWorkflowDef(name);
    }

    public List<WorkflowDef> getWorkflowDefs() {
        return metadataDAO.getAllWorkflowDefs();
    }

    public void registerWorkflowDef(WorkflowDef workflowDef) {
        checkNativeWorkflow(workflowDef);
        workflowDef.setCreateTime(System.currentTimeMillis());
        metadataDAO.createWorkflowDef(workflowDef);
        metadataChangeListener.onWorkflowDefRegistered(workflowDef);
    }

    public Optional<WorkflowDef> findWorkflowDef(String name, Integer version) {
        return metadataDAO.getWorkflowDef(name, version);
    }

    /**
     * @param name Name of the workflow definition to be removed
     * @param version Version of the workflow definition to be removed
     */
    public void unregisterWorkflowDef(String name, Integer version) {
        metadataDAO.removeWorkflowDef(name, version);
        metadataChangeListener.onWorkflowDefUnregistered(name, version);
    }

    /**
     * @param eventHandler Event handler to be added. Will throw an exception if an event handler
     *     already exists with the name
     */
    public void addEventHandler(EventHandler eventHandler) {
        eventHandlerDAO.addEventHandler(eventHandler);
        metadataChangeListener.onEventHandlerRegistered(eventHandler);
    }

    /**
     * @param eventHandler Event handler to be updated.
     */
    public void updateEventHandler(EventHandler eventHandler) {
        eventHandlerDAO.updateEventHandler(eventHandler);
        metadataChangeListener.onEventHandlerUpdated(eventHandler);
    }

    /**
     * @param name Removes the event handler from the system
     */
    public void removeEventHandlerStatus(String name) {
        eventHandlerDAO.removeEventHandler(name);
        metadataChangeListener.onEventHandlerUnregistered(name);
    }

    /**
     * @return All the event handlers registered in the system
     */
    public List<EventHandler> getAllEventHandlers() {
        return eventHandlerDAO.getAllEventHandlers();
    }

    /**
     * @param event name of the event
     * @param activeOnly if true, returns only the active handlers
     * @return Returns the list of all the event handlers for a given event
     */
    public List<EventHandler> getEventHandlersForEvent(String event, boolean activeOnly) {
        return eventHandlerDAO.getEventHandlersForEvent(event, activeOnly);
    }

    @Override
    public List<WorkflowDef> getWorkflowDefsLatestVersions() {
        return metadataDAO.getAllWorkflowDefsLatestVersions();
    }

    public Map<String, ? extends Iterable<WorkflowDefSummary>> getWorkflowNamesAndVersions() {
        List<WorkflowDef> workflowDefs = metadataDAO.getAllWorkflowDefs();

        Map<String, TreeSet<WorkflowDefSummary>> retval = new HashMap<>();
        for (WorkflowDef def : workflowDefs) {
            String workflowName = def.getName();
            WorkflowDefSummary summary = fromWorkflowDef(def);

            retval.putIfAbsent(workflowName, new TreeSet<WorkflowDefSummary>());

            TreeSet<WorkflowDefSummary> versions = retval.get(workflowName);
            versions.add(summary);
        }

        return retval;
    }

    @Override
    public List<String> getWorkflowNames() {
        return metadataDAO.getWorkflowNames();
    }

    @Override
    public List<WorkflowDefSummary> getWorkflowVersions(String name) {
        return metadataDAO.getWorkflowVersions(name);
    }

    private WorkflowDefSummary fromWorkflowDef(WorkflowDef def) {
        WorkflowDefSummary summary = new WorkflowDefSummary();
        summary.setName(def.getName());
        summary.setVersion(def.getVersion());
        summary.setCreateTime(def.getCreateTime());
        summary.setUpdateTime(def.getUpdateTime());

        return summary;
    }
}
