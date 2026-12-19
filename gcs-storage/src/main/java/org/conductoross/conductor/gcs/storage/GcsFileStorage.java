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
package org.conductoross.conductor.gcs.storage;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.channels.Channels;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.conductoross.conductor.core.storage.FileStorage;
import org.conductoross.conductor.core.storage.StorageFileInfo;
import org.conductoross.conductor.gcs.config.GcsFileStorageProperties;
import org.conductoross.conductor.model.file.StorageType;

import com.netflix.conductor.core.exception.TransientException;

import com.google.cloud.WriteChannel;
import com.google.cloud.storage.*;

/** {@link FileStorage} backed by Google Cloud Storage. */
public class GcsFileStorage implements FileStorage {

    /** The signed URL query parameter that sets the download response's Content-Disposition. */
    public static final String RESPONSE_CONTENT_DISPOSITION = "response-content-disposition";

    private final String bucketName;
    private final Storage storage;

    public GcsFileStorage(GcsFileStorageProperties properties, Storage storage) {
        this.bucketName = properties.getBucketName();
        this.storage = storage;
    }

    @Override
    public StorageType getStorageType() {
        return StorageType.GCS;
    }

    @Override
    public String generateUploadUrl(String storagePath, Duration expiration) {
        BlobInfo blobInfo = BlobInfo.newBuilder(BlobId.of(bucketName, storagePath)).build();
        URL url = getSignedUrl(blobInfo, expiration, HttpMethod.PUT, Map.of());
        return url.toString();
    }

    @Override
    public String generateDownloadUrl(
            String storagePath, Duration expiration, String contentDisposition) {
        BlobInfo blobInfo = BlobInfo.newBuilder(BlobId.of(bucketName, storagePath)).build();
        Map<String, String> queryParams =
                contentDisposition == null
                        ? Map.of()
                        : Map.of(RESPONSE_CONTENT_DISPOSITION, contentDisposition);
        return getSignedUrl(blobInfo, expiration, HttpMethod.GET, queryParams).toString();
    }

    @Override
    public StorageFileInfo getStorageFileInfo(String storagePath) {
        Blob blob = storage.get(BlobId.of(bucketName, storagePath));
        if (blob == null || !blob.exists()) {
            return null;
        }
        StorageFileInfo info = new StorageFileInfo();
        info.setExists(true);
        info.setContentHash(blob.getMd5());
        info.setContentSize(blob.getSize());
        return info;
    }

    /**
     * Streams content through a resumable upload. The writer is closed only after the whole stream
     * is copied: closing finalizes the object, and an abandoned session expires unseen.
     *
     * <p>The failure is transient, unlike on S3 and Azure. The GCS write channel wraps its own
     * service errors in {@link IOException}, so here an {@code IOException} can be a failed write
     * to GCS as well as a failed read of {@code content}. S3 and Azure throw service errors as
     * runtime exceptions; their {@code IOException} is always a failed read.
     */
    @Override
    public void writeContent(String storagePath, InputStream content) {
        WriteChannel writer =
                storage.writer(BlobInfo.newBuilder(BlobId.of(bucketName, storagePath)).build());
        try {
            content.transferTo(Channels.newOutputStream(writer));
            writer.close();
        } catch (IOException e) {
            throw new TransientException("Failed to write content to " + storagePath, e);
        }
    }

    @Override
    public InputStream readContent(String storagePath) {
        return Channels.newInputStream(storage.reader(BlobId.of(bucketName, storagePath)));
    }

    @Override
    public String initiateMultipartUpload(String storagePath) {
        // GCS compose: create a signed URL for resumable upload
        // SDK handles the actual resumable session — return a signed PUT URL
        return generateUploadUrl(storagePath, Duration.ofHours(1));
    }

    @Override
    public String generatePartUploadUrl(
            String storagePath, String uploadId, int partNumber, Duration expiration) {
        // GCS reuses the resumable URI for all parts
        return uploadId;
    }

    @Override
    public void completeMultipartUpload(
            String storagePath, String uploadId, List<String> partETags) {
        // GCS resumable upload auto-completes on final byte range — no-op
    }

    private URL getSignedUrl(
            BlobInfo blobInfo,
            Duration expiration,
            HttpMethod httpMethod,
            Map<String, String> queryParams) {
        return storage.signUrl(
                blobInfo,
                expiration.getSeconds(),
                TimeUnit.SECONDS,
                Storage.SignUrlOption.httpMethod(httpMethod),
                Storage.SignUrlOption.withV4Signature(),
                Storage.SignUrlOption.withQueryParams(queryParams));
    }
}
