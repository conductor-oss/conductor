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
package com.netflix.conductor.core.storage;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.UUID;

import org.apache.commons.io.IOUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.netflix.conductor.common.run.ExternalStorageLocation;
import com.netflix.conductor.common.utils.ExternalPayloadStorage;

import tools.jackson.databind.ObjectMapper;

/**
 * A dummy implementation of {@link ExternalPayloadStorage} used when no external payload is
 * configured
 */
public class DummyPayloadStorage implements ExternalPayloadStorage {

    private static final Logger LOGGER = LoggerFactory.getLogger(DummyPayloadStorage.class);

    private ObjectMapper objectMapper;
    private File payloadDir;

    public DummyPayloadStorage() {
        try {
            this.objectMapper = new ObjectMapper();
            this.payloadDir = Files.createTempDirectory("payloads").toFile();
            LOGGER.info(
                    "{} initialized in directory: {}",
                    this.getClass().getSimpleName(),
                    payloadDir.getAbsolutePath());
        } catch (IOException ioException) {
            LOGGER.error(
                    "Exception encountered while creating payloads directory : {}",
                    ioException.getMessage());
        }
    }

    @Override
    public boolean isConfigured() {
        return false;
    }

    @Override
    public ExternalStorageLocation getLocation(
            Operation operation, PayloadType payloadType, String path) {
        ExternalStorageLocation location = new ExternalStorageLocation();
        location.setPath(path + UUID.randomUUID() + ".json");
        return location;
    }

    /**
     * Validates and resolves a file path to prevent directory traversal attacks.
     *
     * @param path the user-provided path
     * @return a validated Path object
     * @throws SecurityException if the path attempts directory traversal
     * @throws IOException if an I/O error occurs
     */
    private Path validateAndResolvePath(String path) throws IOException {
        if (path == null
                || path.isBlank()
                || path.indexOf('\0') >= 0
                || path.startsWith("/")
                || path.startsWith("\\")) {
            throw new SecurityException("Access denied - path outside allowed directory");
        }

        if (payloadDir == null) {
            throw new IOException("Payload directory is not initialized");
        }

        Path baseDir = payloadDir.toPath().toRealPath();
        Path resolved = baseDir.resolve(path).normalize();
        if (!resolved.startsWith(baseDir) || resolved.equals(baseDir)) {
            throw new SecurityException("Access denied - path outside allowed directory");
        }

        Path ancestor = resolved;
        while (ancestor != null && !Files.exists(ancestor, LinkOption.NOFOLLOW_LINKS)) {
            ancestor = ancestor.getParent();
        }
        if (ancestor == null) {
            throw new SecurityException("Access denied - path outside allowed directory");
        }

        Path realAncestor;
        try {
            realAncestor = ancestor.toRealPath();
        } catch (IOException e) {
            throw new SecurityException("Access denied - path outside allowed directory", e);
        }

        if (!realAncestor.startsWith(baseDir)
                || (realAncestor.equals(baseDir) && ancestor.equals(resolved))) {
            throw new SecurityException("Access denied - path outside allowed directory");
        }

        return resolved;
    }

    /** Visible for testing: the temp directory that all payloads are confined to. */
    File getPayloadDir() {
        return payloadDir;
    }

    @Override
    public void upload(String path, InputStream payload, long payloadSize) {
        try {
            Path resolved = validateAndResolvePath(path);
            Path parent = resolved.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            try (OutputStream os = Files.newOutputStream(resolved)) {
                IOUtils.copy(payload, os);
            }
            LOGGER.debug("Written to {}", resolved);
        } catch (SecurityException | IOException e) {
            // just handle this exception here so that the test will fail in case it is thrown
            LOGGER.error("Error writing payload for path: {}", path, e);
        } finally {
            // Always close the payload stream, including when validation rejects the path.
            try {
                if (payload != null) {
                    payload.close();
                }
            } catch (IOException e) {
                LOGGER.warn("Unable to close input stream when writing to file");
            }
        }
    }

    @Override
    public InputStream download(String path) {
        try {
            Path resolved = validateAndResolvePath(path);
            LOGGER.debug("Reading from {}", path);
            return Files.newInputStream(resolved);
        } catch (SecurityException | IOException e) {
            LOGGER.error("Error reading {}", path, e);
            return null;
        }
    }
}
