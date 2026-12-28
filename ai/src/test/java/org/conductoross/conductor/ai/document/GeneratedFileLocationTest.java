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

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.*;

class GeneratedFileLocationTest {

    @Test
    void fileStorageWhenItIsEnabled() {
        MockEnvironment env =
                new MockEnvironment()
                        .withProperty("conductor.file-storage.enabled", "true")
                        .withProperty("conductor.file-storage.parentDir", "/tmp/payload/");

        assertEquals("conductor://file/", GeneratedFileLocation.base(env));
    }

    @Test
    void theLocalDirectoryWhenFileStorageIsOff() {
        MockEnvironment env =
                new MockEnvironment()
                        .withProperty("conductor.file-storage.parentDir", "/tmp/payload/");

        assertEquals("/tmp/payload/", GeneratedFileLocation.base(env));
    }

    @Test
    void theDefaultDirectoryWhenNothingIsSet() {
        assertEquals(
                System.getProperty("user.home") + "/worker-payload/",
                GeneratedFileLocation.base(new MockEnvironment()));
    }
}
