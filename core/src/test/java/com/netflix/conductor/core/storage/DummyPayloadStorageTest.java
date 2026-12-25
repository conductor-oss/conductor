/*
 * Copyright 2023 Conductor Authors.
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

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.apache.commons.io.IOUtils;
import org.junit.Before;
import org.junit.Test;

import com.netflix.conductor.common.run.ExternalStorageLocation;
import com.netflix.conductor.common.utils.ExternalPayloadStorage;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import static com.netflix.conductor.common.utils.ExternalPayloadStorage.PayloadType;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class DummyPayloadStorageTest {

    private DummyPayloadStorage dummyPayloadStorage;

    private static final String TEST_STORAGE_PATH = "test-storage";

    private ExternalStorageLocation location;

    private ObjectMapper objectMapper;

    public static final String MOCK_PAYLOAD = "{\n" + "\"output\": \"TEST_OUTPUT\",\n" + "}\n";

    @Before
    public void setup() {
        dummyPayloadStorage = new DummyPayloadStorage();
        objectMapper = new ObjectMapper();
        location =
                dummyPayloadStorage.getLocation(
                        ExternalPayloadStorage.Operation.WRITE,
                        PayloadType.TASK_OUTPUT,
                        TEST_STORAGE_PATH);
        try {
            byte[] payloadBytes = MOCK_PAYLOAD.getBytes("UTF-8");
            dummyPayloadStorage.upload(
                    location.getPath(),
                    new ByteArrayInputStream(payloadBytes),
                    payloadBytes.length);
        } catch (UnsupportedEncodingException unsupportedEncodingException) {
        }
    }

    @Test
    public void testGetLocationNotNull() {
        assertNotNull(location);
    }

    @Test
    public void testDownloadForValidPath() {
        try (InputStream inputStream = dummyPayloadStorage.download(location.getPath())) {
            Map<String, Object> payload =
                    objectMapper.readValue(
                            IOUtils.toString(inputStream, StandardCharsets.UTF_8), Map.class);
            assertTrue(payload.containsKey("output"));
            assertEquals(payload.get("output"), "TEST_OUTPUT");
        } catch (Exception e) {
            assertTrue(e instanceof IOException || e instanceof JacksonException);
        }
    }

    @Test
    public void testDownloadForInvalidPath() {
        InputStream inputStream = dummyPayloadStorage.download("testPath");
        assertNull(inputStream);
    }

    @Test
    public void testDownloadRejectsPathTraversal() {
        assertNull(dummyPayloadStorage.download("../../etc/passwd"));
        assertNull(dummyPayloadStorage.download("subdir/../../../etc/passwd"));
    }

    @Test
    public void testUploadRejectsPathTraversal() throws Exception {
        String traversalPath = "../escaped-payload.json";
        byte[] payloadBytes = MOCK_PAYLOAD.getBytes(StandardCharsets.UTF_8);

        // Where an unguarded "../" write would land: one level above payloadDir.
        File escaped =
                new File(
                        dummyPayloadStorage.getPayloadDir().getParentFile(),
                        "escaped-payload.json");
        escaped.delete(); // clear any stale file from a prior run so the assertion is meaningful

        dummyPayloadStorage.upload(
                traversalPath, new ByteArrayInputStream(payloadBytes), payloadBytes.length);

        // The guard must prevent the file from ever being written outside payloadDir.
        assertFalse("Traversal upload must not write outside payloadDir", escaped.exists());
        // And it is not readable back through the guarded download path either.
        assertNull(dummyPayloadStorage.download(traversalPath));
    }

    @Test
    public void testUploadAndDownloadNestedPath() throws Exception {
        String nestedPath = "nested/dir/payload.json";
        byte[] payloadBytes = MOCK_PAYLOAD.getBytes(StandardCharsets.UTF_8);

        dummyPayloadStorage.upload(
                nestedPath, new ByteArrayInputStream(payloadBytes), payloadBytes.length);

        try (InputStream inputStream = dummyPayloadStorage.download(nestedPath)) {
            assertNotNull("A nested path within payloadDir should be readable", inputStream);
            assertEquals(MOCK_PAYLOAD, IOUtils.toString(inputStream, StandardCharsets.UTF_8));
        }
    }

    @Test
    public void testPathTraversalVariationsAreBlocked() {
        String[] badPaths = {
            "../escape.json", "sub/../../escape.json", "/etc/passwd", "", ".", "bad\0name.json"
        };
        byte[] payloadBytes = MOCK_PAYLOAD.getBytes(StandardCharsets.UTF_8);
        for (String badPath : badPaths) {
            dummyPayloadStorage.upload(
                    badPath, new ByteArrayInputStream(payloadBytes), payloadBytes.length);
            assertNull(
                    "Path traversal attempt should return null on download: " + badPath,
                    dummyPayloadStorage.download(badPath));
        }
    }

    @Test
    public void testValidateAndResolvePathThrowsSecurityException() throws Exception {
        Method method =
                DummyPayloadStorage.class.getDeclaredMethod("validateAndResolvePath", String.class);
        method.setAccessible(true);
        String[] badPaths = {
            "../escape.json", "sub/../../escape.json", "/etc/passwd", "", ".", "bad\0name.json"
        };
        for (String badPath : badPaths) {
            try {
                method.invoke(dummyPayloadStorage, badPath);
                fail("Expected SecurityException for: " + badPath);
            } catch (InvocationTargetException ite) {
                assertTrue(
                        "Expected SecurityException cause for " + badPath,
                        ite.getCause() instanceof SecurityException);
            }
        }
    }

    @Test
    public void testSymlinkEscapeIsBlocked() throws Exception {
        Path outsideFile = Files.createTempFile("outside-dummy-payload-", ".json");
        Path symlink = dummyPayloadStorage.getPayloadDir().toPath().resolve("symlink-escape.json");
        try {
            Files.writeString(outsideFile, MOCK_PAYLOAD, StandardCharsets.UTF_8);
            Files.createSymbolicLink(symlink, outsideFile);

            assertNull(
                    "Symlink escape should be blocked on download",
                    dummyPayloadStorage.download("symlink-escape.json"));

            Method method =
                    DummyPayloadStorage.class.getDeclaredMethod(
                            "validateAndResolvePath", String.class);
            method.setAccessible(true);
            try {
                method.invoke(dummyPayloadStorage, "symlink-escape.json");
                fail("Expected SecurityException for symlink escape");
            } catch (InvocationTargetException ite) {
                assertTrue(
                        "Expected SecurityException cause for symlink escape",
                        ite.getCause() instanceof SecurityException);
            }
        } finally {
            Files.deleteIfExists(symlink);
            Files.deleteIfExists(outsideFile);
        }
    }
}
