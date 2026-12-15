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
package io.conductor.e2e.filestorage;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.conductoross.conductor.client.FileClient;
import org.conductoross.conductor.client.model.file.FileMetadata;
import org.conductoross.conductor.client.model.file.FileUploadStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.netflix.conductor.client.http.TaskClient;
import com.netflix.conductor.client.http.WorkflowClient;
import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskResult;
import com.netflix.conductor.common.metadata.workflow.StartWorkflowRequest;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.common.run.Workflow;

import io.conductor.e2e.util.ApiUtil;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * E2E test for files that AI tasks generate. With file storage on, {@code GENERATE_PDF} stores the
 * PDF in file storage and returns its handle, and it reads an image given as a handle. {@code
 * GENERATE_PDF} needs no LLM, so this test runs on any server with file storage.
 */
@DisabledIfSystemProperty(
        named = "E2E_DISABLED_CAPABILITIES",
        matches = ".*\\bfilestorage\\b.*",
        disabledReason = "target server does not expose the /api/files resource")
class GeneratedFilesE2ETest {

    private static final String PREFIX = "conductor://file/";

    /** A valid 1x1 PNG. */
    private static final byte[] PNG =
            Base64.getDecoder()
                    .decode(
                            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC");

    private final FileClient fileClient = ApiUtil.FILE_CLIENT;
    private final WorkflowClient workflowClient = ApiUtil.WORKFLOW_CLIENT;
    private final TaskClient taskClient = ApiUtil.TASK_CLIENT;

    @Test
    void generatePdfStoresThePdfInFileStorageAndReadsAnImageHandle() throws Exception {
        String workflowId = workflowClient.startWorkflow(pdfWorkflow());

        Path image = Files.createTempFile("conductor-e2e-", ".png");
        Files.write(image, PNG);
        String imageHandle = fileClient.upload(workflowId, image);
        completeWait(workflowId, Map.of("image", imageHandle));

        Workflow workflow = awaitCompletion(workflowId);
        Task pdfTask = workflow.getTaskByRefName("pdf");
        Map<?, ?> result = (Map<?, ?>) pdfTask.getOutputData().get("result");
        String location = (String) result.get("location");
        assertTrue(location.startsWith(PREFIX), location);

        FileMetadata metadata = fileClient.getMetadata(workflowId, location);
        assertEquals("application/pdf", metadata.getContentType());
        assertEquals(FileUploadStatus.UPLOADED, metadata.getUploadStatus());
        assertEquals(pdfTask.getTaskId(), metadata.getTaskId());

        Path downloaded =
                fileClient.download(
                        workflowId, location, Files.createTempFile("conductor-e2e-", ".pdf"));
        String pdf = Files.readString(downloaded, StandardCharsets.ISO_8859_1);
        assertTrue(pdf.startsWith("%PDF-"));
        assertTrue(pdf.contains("/Image"), "the PDF embeds the image read through its handle");
    }

    @ParameterizedTest
    @CsvSource({"pdf, application/pdf, %PDF-", "html, text/html, <!DOCTYPE html>"})
    void convertDocumentStoresTheDocumentInFileStorage(
            String format, String contentType, String start) throws Exception {
        WorkflowTask task = new WorkflowTask();
        task.setType("CONVERT_DOCUMENT");
        task.setName("convert");
        task.setTaskReferenceName("convert");
        task.getInputParameters()
                .putAll(
                        Map.of(
                                "markdown",
                                "# Report\n\nGPUs → racks\n\n| Provider | GPUs |\n|---|---|\n| A | 10 |\n",
                                "format",
                                format));
        String workflowId = workflowClient.startWorkflow(oneTaskWorkflow(task));

        Workflow workflow = awaitCompletion(workflowId);
        Task convert = workflow.getTaskByRefName("convert");
        Map<?, ?> result = (Map<?, ?>) convert.getOutputData().get("result");
        assertEquals(format, result.get("format"));
        assertEquals(contentType, result.get("contentType"));
        String location = (String) result.get("location");
        assertTrue(location.startsWith(PREFIX), location);

        FileMetadata metadata = fileClient.getMetadata(workflowId, location);
        assertEquals(contentType, metadata.getContentType());
        assertEquals(convert.getTaskId(), metadata.getTaskId());
        Path downloaded =
                fileClient.download(
                        workflowId, location, Files.createTempFile("conductor-e2e-", "." + format));
        String content = Files.readString(downloaded, StandardCharsets.ISO_8859_1);
        assertTrue(content.startsWith(start), content.substring(0, Math.min(80, content.length())));
        if (format.equals("html")) {
            assertTrue(content.contains("<table>"), content);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
    void generatedImageIsStoredInFileStorage() throws Exception {
        assertGeneratedMediaIsAHandle(
                "GENERATE_IMAGE",
                Map.of(
                        "llmProvider", "openai",
                        "model", "gpt-image-2",
                        "prompt", "A plain red square on a white background",
                        "size", "1024x1024"),
                "image/");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
    void generatedAudioIsStoredInFileStorage() throws Exception {
        assertGeneratedMediaIsAHandle(
                "GENERATE_AUDIO",
                Map.of(
                        "llmProvider", "openai",
                        "model", "tts-1",
                        "text", "Conductor stores generated files in file storage.",
                        "voice", "alloy"),
                "audio/");
    }

    private void assertGeneratedMediaIsAHandle(
            String taskType, Map<String, Object> input, String contentTypePrefix) throws Exception {
        WorkflowTask task = new WorkflowTask();
        task.setType(taskType);
        task.setName("media");
        task.setTaskReferenceName("media");
        task.getInputParameters().putAll(input);
        String workflowId = workflowClient.startWorkflow(oneTaskWorkflow(task));

        Workflow workflow = awaitCompletion(workflowId);
        Task mediaTask = workflow.getTaskByRefName("media");
        List<?> media = (List<?>) mediaTask.getOutputData().get("media");
        assertFalse(media == null || media.isEmpty(), "output: " + mediaTask.getOutputData());
        String location = (String) ((Map<?, ?>) media.get(0)).get("location");
        assertTrue(location.startsWith(PREFIX), location);

        FileMetadata metadata = fileClient.getMetadata(workflowId, location);
        assertTrue(
                metadata.getContentType().startsWith(contentTypePrefix), metadata.getContentType());
        assertEquals(FileUploadStatus.UPLOADED, metadata.getUploadStatus());
        assertEquals(mediaTask.getTaskId(), metadata.getTaskId());
        Path downloaded =
                fileClient.download(
                        workflowId, location, Files.createTempFile("conductor-e2e-", ".bin"));
        assertTrue(Files.size(downloaded) > 0);
    }

    private static StartWorkflowRequest oneTaskWorkflow(WorkflowTask task) {
        WorkflowDef def = new WorkflowDef();
        def.setName("e2e_generated_media_" + UUID.randomUUID().toString().substring(0, 8));
        def.setVersion(1);
        def.setSchemaVersion(2);
        def.setOwnerEmail("e2e@conductor.io");
        def.setTasks(List.of(task));

        StartWorkflowRequest request = new StartWorkflowRequest();
        request.setName(def.getName());
        request.setVersion(def.getVersion());
        request.setWorkflowDef(def);
        return request;
    }

    private static StartWorkflowRequest pdfWorkflow() {
        WorkflowTask wait = new WorkflowTask();
        wait.setType("WAIT");
        wait.setName("wait");
        wait.setTaskReferenceName("wait");

        WorkflowTask pdf = new WorkflowTask();
        pdf.setType("GENERATE_PDF");
        pdf.setName("pdf");
        pdf.setTaskReferenceName("pdf");
        pdf.getInputParameters().put("markdown", "# Report\n\n![chart](${wait.output.image})");

        WorkflowDef def = new WorkflowDef();
        def.setName("e2e_generated_pdf_" + UUID.randomUUID().toString().substring(0, 8));
        def.setVersion(1);
        def.setSchemaVersion(2);
        def.setOwnerEmail("e2e@conductor.io");
        def.setTasks(List.of(wait, pdf));

        StartWorkflowRequest request = new StartWorkflowRequest();
        request.setName(def.getName());
        request.setVersion(def.getVersion());
        request.setWorkflowDef(def);
        return request;
    }

    private void completeWait(String workflowId, Map<String, Object> output) {
        Task wait =
                await().atMost(30, TimeUnit.SECONDS)
                        .until(
                                () ->
                                        workflowClient
                                                .getWorkflow(workflowId, true)
                                                .getTaskByRefName("wait"),
                                task ->
                                        task != null
                                                && task.getStatus() == Task.Status.IN_PROGRESS);
        TaskResult result = new TaskResult(wait);
        result.setStatus(TaskResult.Status.COMPLETED);
        result.setOutputData(output);
        taskClient.updateTask(result);
    }

    private Workflow awaitCompletion(String workflowId) {
        Workflow workflow =
                await().atMost(180, TimeUnit.SECONDS)
                        .until(
                                () -> workflowClient.getWorkflow(workflowId, true),
                                wf -> wf.getStatus().isTerminal());
        assertEquals(
                Workflow.WorkflowStatus.COMPLETED,
                workflow.getStatus(),
                workflow.getReasonForIncompletion());
        return workflow;
    }
}
