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
package org.conductoross.conductor.dao.file;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.conductoross.conductor.dao.FileMetadataDAO;
import org.conductoross.conductor.model.FileModel;
import org.conductoross.conductor.model.file.FileUploadStatus;
import org.conductoross.conductor.model.file.StorageType;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.run.SearchResult;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The {@link FileMetadataDAO#searchUploadedFiles} contract, run against each real backend. */
public abstract class FileMetadataDAOTest {

    /** Whole seconds apart: MySQL stores {@code TIMESTAMP} at second precision. */
    private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");

    protected abstract FileMetadataDAO getFileMetadataDAO();

    @Test
    void searchUploadedFiles_pagesTheWorkflowsOwnFilesInCreationOrder() {
        String workflow = workflowId();
        String third = store(workflow, 3, FileUploadStatus.UPLOADED);
        String first = store(workflow, 1, FileUploadStatus.UPLOADED);
        String second = store(workflow, 2, FileUploadStatus.UPLOADED);
        store(workflow, 4, FileUploadStatus.UPLOADING);
        store(workflowId(), 5, FileUploadStatus.UPLOADED);

        SearchResult<FileModel> all = getFileMetadataDAO().searchUploadedFiles(workflow, 0, 10);
        SearchResult<FileModel> middle = getFileMetadataDAO().searchUploadedFiles(workflow, 1, 1);
        SearchResult<FileModel> pastTheEnd =
                getFileMetadataDAO().searchUploadedFiles(workflow, 5, 10);
        SearchResult<FileModel> empty = getFileMetadataDAO().searchUploadedFiles(workflow, 0, 0);

        assertEquals(3, all.getTotalHits());
        assertEquals(List.of(first, second, third), ids(all));
        assertEquals(3, middle.getTotalHits());
        assertEquals(List.of(second), ids(middle));
        assertEquals(3, pastTheEnd.getTotalHits());
        assertTrue(pastTheEnd.getResults().isEmpty());
        assertEquals(3, empty.getTotalHits());
        assertTrue(empty.getResults().isEmpty());
    }

    @Test
    void searchUploadedFiles_breaksCreatedAtTiesByFileId() {
        String workflow = workflowId();
        String b = store(workflow, "b-" + UUID.randomUUID(), 1, FileUploadStatus.UPLOADED);
        String a = store(workflow, "a-" + UUID.randomUUID(), 1, FileUploadStatus.UPLOADED);

        SearchResult<FileModel> page = getFileMetadataDAO().searchUploadedFiles(workflow, 0, 10);

        assertEquals(List.of(a, b), ids(page));
    }

    @Test
    void searchUploadedFiles_forAWorkflowWithNoFilesIsEmpty() {
        SearchResult<FileModel> page =
                getFileMetadataDAO().searchUploadedFiles(workflowId(), 0, 10);

        assertEquals(0, page.getTotalHits());
        assertTrue(page.getResults().isEmpty());
    }

    private static String workflowId() {
        return "wf-" + UUID.randomUUID();
    }

    private static List<String> ids(SearchResult<FileModel> page) {
        return page.getResults().stream().map(FileModel::getFileId).toList();
    }

    private String store(String workflowId, int secondsAfterBase, FileUploadStatus status) {
        return store(workflowId, UUID.randomUUID().toString(), secondsAfterBase, status);
    }

    private String store(
            String workflowId, String fileId, int secondsAfterBase, FileUploadStatus status) {
        Instant createdAt = BASE.plusSeconds(secondsAfterBase);
        FileModel model = new FileModel();
        model.setFileId(fileId);
        model.setFileName(fileId + ".md");
        model.setContentType("text/markdown");
        model.setStorageType(StorageType.CONDUCTOR);
        model.setStoragePath("files/" + fileId);
        model.setUploadStatus(status);
        model.setWorkflowId(workflowId);
        model.setCreatedAt(createdAt);
        model.setUpdatedAt(createdAt);
        getFileMetadataDAO().createFileMetadata(model);
        return fileId;
    }
}
