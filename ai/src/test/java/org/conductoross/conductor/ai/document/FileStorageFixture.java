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
package org.conductoross.conductor.ai.document;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import org.conductoross.conductor.core.storage.ConductorFileStorageProperties;
import org.conductoross.conductor.core.storage.FileStorageProperties;
import org.conductoross.conductor.core.storage.FileStorageService;
import org.conductoross.conductor.core.storage.FileStorageServiceImpl;
import org.conductoross.conductor.core.storage.StubFileMetadataDAO;
import org.conductoross.conductor.core.storage.WorkflowFamilyResolver;
import org.conductoross.conductor.filestorage.storage.ConductorFileStorage;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.sdk.workflow.executor.task.TaskContext;

/**
 * A real file storage stack for tests: {@link FileStorageServiceImpl} over the Conductor backend in
 * a temporary directory, with in-memory metadata. The Conductor backend cannot issue an upload URL
 * outside an HTTP request, so a server-side write that asked for one fails here as in production.
 */
public final class FileStorageFixture {

    public final FileStorageProperties properties = new FileStorageProperties();
    public final FileStorageService service;
    public final ObjectProvider<FileStorageService> provider;
    public final FileStorageDocumentLoader loader;

    public FileStorageFixture(WorkflowFamilyResolver families) throws Exception {
        Path directory = Files.createTempDirectory("file-storage-fixture");
        ConductorFileStorageProperties backend = new ConductorFileStorageProperties();
        backend.setDirectory(directory);
        service =
                new FileStorageServiceImpl(
                        new ConductorFileStorage(backend),
                        new StubFileMetadataDAO(),
                        properties,
                        families);
        provider =
                new StaticListableBeanFactory(Map.of("fileStorageService", service))
                        .getBeanProvider(FileStorageService.class);
        loader =
                new FileStorageDocumentLoader(
                        provider,
                        new StaticListableBeanFactory(Map.of("fileStorageProperties", properties))
                                .getBeanProvider(FileStorageProperties.class));
    }

    public FileStorageFixture() throws Exception {
        this(Set::of);
    }

    /** Makes the given workflow and task the running task, as a system task worker would. */
    public static void runAs(String workflowId, String taskId) {
        Task task = new Task();
        task.setWorkflowInstanceId(workflowId);
        task.setTaskId(taskId);
        task.setStatus(Task.Status.IN_PROGRESS);
        TaskContext.set(task);
    }

    public static void clearRunningTask() {
        TaskContext.TASK_CONTEXT_INHERITABLE_THREAD_LOCAL.remove();
    }
}
