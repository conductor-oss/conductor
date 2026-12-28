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
package org.conductoross.conductor.dao;

import java.util.Comparator;
import java.util.List;

import org.conductoross.conductor.model.FileModel;
import org.conductoross.conductor.model.file.FileUploadStatus;

import com.netflix.conductor.common.run.SearchResult;

import com.google.common.base.Preconditions;

/**
 * Cuts one page of {@link FileMetadataDAO#searchUploadedFiles} in memory, for backends that cannot
 * filter and order in the store. Keeps the order and the page bounds the same in every such
 * backend.
 */
public final class UploadedFilesPage {

    private static final Comparator<FileModel> CREATION_ORDER =
            Comparator.comparing(
                            FileModel::getCreatedAt,
                            Comparator.nullsFirst(Comparator.naturalOrder()))
                    .thenComparing(FileModel::getFileId);

    private UploadedFilesPage() {}

    /**
     * @param files every file of one workflow, in any order and any upload status
     * @return the {@code UPLOADED} files from {@code start}, at most {@code size} of them; {@code
     *     totalHits} counts every uploaded file
     */
    public static SearchResult<FileModel> of(List<FileModel> files, int start, int size) {
        Preconditions.checkArgument(start >= 0, "start cannot be negative: %s", start);
        Preconditions.checkArgument(size >= 0, "size cannot be negative: %s", size);
        List<FileModel> uploaded =
                files.stream()
                        .filter(model -> model.getUploadStatus() == FileUploadStatus.UPLOADED)
                        .sorted(CREATION_ORDER)
                        .toList();
        int from = Math.min(start, uploaded.size());
        int to = (int) Math.min((long) from + size, uploaded.size());
        return new SearchResult<>(uploaded.size(), uploaded.subList(from, to));
    }
}
