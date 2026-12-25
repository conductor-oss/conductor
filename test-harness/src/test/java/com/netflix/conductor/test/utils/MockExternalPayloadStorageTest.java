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
package com.netflix.conductor.test.utils;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.Before;
import org.junit.Test;

import tools.jackson.databind.ObjectMapper;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class MockExternalPayloadStorageTest {

    private MockExternalPayloadStorage storage;

    @Before
    public void setup() throws IOException {
        storage = new MockExternalPayloadStorage(new ObjectMapper());
    }

    @Test
    public void testNormalUploadAndDownload() {
        // Test normal file upload and download
        String validPath = "test-file.json";
        String content = "test content";
        InputStream inputStream =
                new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));

        storage.upload(validPath, inputStream, content.length());

        InputStream downloaded = storage.download(validPath);
        assertNotNull("Should be able to download a valid file", downloaded);
    }

    @Test
    public void testPathTraversalAttackWithDoubleDots() {
        // Test that path traversal with "../" is blocked
        String maliciousPath = "../../etc/passwd";
        String content = "malicious content";
        InputStream inputStream =
                new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));

        // Upload should not throw exception but should fail silently (logged)
        storage.upload(maliciousPath, inputStream, content.length());

        // Download should return null for path traversal attempts
        InputStream downloaded = storage.download(maliciousPath);
        assertNull("Path traversal attack should be blocked", downloaded);
    }

    @Test
    public void testPathTraversalAttackWithEncodedDots() {
        // Test various path traversal patterns
        String[] maliciousPaths = {
            "../../../etc/passwd", "foo/../../bar/../../../etc/passwd", "./../../sensitive-file.txt"
        };

        for (String maliciousPath : maliciousPaths) {
            InputStream downloaded = storage.download(maliciousPath);
            assertNull("Path traversal attack should be blocked for: " + maliciousPath, downloaded);
        }
    }

    @Test
    public void testValidNestedPath() {
        // Test that valid nested paths still work
        String validPath = "subdir/nested/file.json";
        String content = "test content";
        InputStream inputStream =
                new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));

        storage.upload(validPath, inputStream, content.length());

        InputStream downloaded = storage.download(validPath);
        assertNotNull("Valid nested path should work", downloaded);
    }

    @Test
    public void testPathWithDotInFilename() {
        // Test that files with dots in the name (not path traversal) work fine
        String validPath = "my.test.file.json";
        String content = "test content";
        InputStream inputStream =
                new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));

        storage.upload(validPath, inputStream, content.length());

        InputStream downloaded = storage.download(validPath);
        assertNotNull("Files with dots in filename should work", downloaded);
    }

    @Test
    public void testPathTraversalVariationsAreBlocked() {
        String[] badPaths = {
            "../escape.json", "sub/../../escape.json", "/etc/passwd", "", ".", "bad\0name.json"
        };
        String content = "content";
        for (String badPath : badPaths) {
            storage.upload(
                    badPath,
                    new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)),
                    content.length());
            assertNull(
                    "Path traversal attack should be blocked for: " + badPath,
                    storage.download(badPath));
        }
    }

    @Test
    public void testValidateAndResolvePathThrowsSecurityException() throws Exception {
        Method method =
                MockExternalPayloadStorage.class.getDeclaredMethod(
                        "validateAndResolvePath", String.class);
        method.setAccessible(true);
        String[] badPaths = {
            "../escape.json", "sub/../../escape.json", "/etc/passwd", "", ".", "bad\0name.json"
        };
        for (String badPath : badPaths) {
            try {
                method.invoke(storage, badPath);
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
        Path outsideFile = Files.createTempFile("outside-mock-payload-", ".json");
        Path symlink = storage.getPayloadDir().toPath().resolve("symlink-escape.json");
        try {
            Files.writeString(outsideFile, "{\"secret\":true}", StandardCharsets.UTF_8);
            Files.createSymbolicLink(symlink, outsideFile);

            assertNull(
                    "Symlink escape should be blocked on download",
                    storage.download("symlink-escape.json"));

            Method method =
                    MockExternalPayloadStorage.class.getDeclaredMethod(
                            "validateAndResolvePath", String.class);
            method.setAccessible(true);
            try {
                method.invoke(storage, "symlink-escape.json");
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
