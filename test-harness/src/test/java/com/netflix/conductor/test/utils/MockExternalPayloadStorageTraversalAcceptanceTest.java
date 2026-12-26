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
package com.netflix.conductor.test.utils;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.apache.commons.io.IOUtils;
import org.junit.Before;
import org.junit.Test;

import tools.jackson.databind.ObjectMapper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/**
 * Regression test for CodeQL alert 5 (java/path-injection) on {@link MockExternalPayloadStorage}.
 * Confirms the canonical-prefix barrier in {@code validateAndResolvePath} keeps a "../" key from
 * ever writing outside {@code payloadDir}, while an ordinary nested key still round-trips.
 */
public class MockExternalPayloadStorageTraversalAcceptanceTest {

    private MockExternalPayloadStorage storage;

    private static final String MOCK_PAYLOAD = "{\"output\":\"TEST_OUTPUT\"}";

    @Before
    public void setup() throws IOException {
        storage = new MockExternalPayloadStorage(new ObjectMapper());
    }

    @Test
    public void testUploadRejectsPathTraversal() throws Exception {
        String traversalPath = "../escaped.json";
        byte[] payloadBytes = MOCK_PAYLOAD.getBytes(StandardCharsets.UTF_8);

        // Where an unguarded "../" write would land: one level above payloadDir.
        File escaped = new File(storage.getPayloadDir().getParentFile(), "escaped.json");
        escaped.delete(); // clear any stale file from a prior run so the assertion is meaningful

        storage.upload(
                traversalPath, new ByteArrayInputStream(payloadBytes), payloadBytes.length);

        // The guard must prevent the file from ever being written outside payloadDir.
        assertFalse("Traversal upload must not write outside payloadDir", escaped.exists());
        // And it is not readable back through the guarded download path either.
        assertNull(storage.download(traversalPath));
    }

    @Test
    public void testUploadAndDownloadNestedPath() throws Exception {
        String nestedPath = "a/b/p.json";
        byte[] payloadBytes = MOCK_PAYLOAD.getBytes(StandardCharsets.UTF_8);

        storage.upload(nestedPath, new ByteArrayInputStream(payloadBytes), payloadBytes.length);

        try (InputStream inputStream = storage.download(nestedPath)) {
            assertNotNull("A nested path within payloadDir should be readable", inputStream);
            assertEquals(MOCK_PAYLOAD, IOUtils.toString(inputStream, StandardCharsets.UTF_8));
        }
    }
}
