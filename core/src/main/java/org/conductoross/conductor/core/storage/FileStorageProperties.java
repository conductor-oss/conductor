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
package org.conductoross.conductor.core.storage;

import java.time.Duration;
import java.time.temporal.ChronoUnit;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.convert.DurationUnit;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;

/**
 * Configuration for the server-side file-storage feature. Bound to {@code
 * conductor.file-storage.*}. When {@code enabled=false}, no file-storage beans are created and the
 * {@code /api/files} endpoints return 404.
 */
@ConfigurationProperties("conductor.file-storage")
@Validated
public class FileStorageProperties {

    /** Feature flag — entire file-storage feature gated on this. Default: {@code false}. */
    private boolean enabled = false;

    /** Storage backend selector: {@code conductor}, {@code s3}, {@code azure-blob}, {@code gcs}. */
    private String type = "conductor";

    /** Presigned URL TTL. Default: 60 seconds. */
    @DurationUnit(ChronoUnit.SECONDS)
    private Duration signedUrlExpiration = Duration.ofSeconds(60);

    /**
     * Largest content, in bytes, that one request streams through the server to S3, Azure Blob or
     * GCS storage. The {@code conductor} backend uses its own {@code max-size}. Default: 100 MiB.
     */
    @Positive private long maxContentSize = 100L * 1024 * 1024;

    /**
     * Part size, in bytes, that S3 and Azure Blob backends buffer while streaming content of
     * unknown length. S3 needs at least 5 MiB for every part but the last. Default: 8 MiB.
     */
    @Min(5 * 1024 * 1024)
    private int streamPartSize = 8 * 1024 * 1024;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public Duration getSignedUrlExpiration() {
        return signedUrlExpiration;
    }

    public void setSignedUrlExpiration(Duration signedUrlExpiration) {
        this.signedUrlExpiration = signedUrlExpiration;
    }

    public long getMaxContentSize() {
        return maxContentSize;
    }

    public void setMaxContentSize(long maxContentSize) {
        this.maxContentSize = maxContentSize;
    }

    public int getStreamPartSize() {
        return streamPartSize;
    }

    public void setStreamPartSize(int streamPartSize) {
        this.streamPartSize = streamPartSize;
    }

    /** Rejects the removed local backend with a clear configuration binding error. */
    @AssertTrue(
            message =
                    "conductor.file-storage.type=local is no longer supported; use conductor.file-storage.type=conductor")
    public boolean isStorageTypeSupported() {
        return type == null || !"local".equalsIgnoreCase(type.trim());
    }
}
