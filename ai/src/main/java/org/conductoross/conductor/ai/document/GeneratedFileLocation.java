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

import org.conductoross.conductor.model.file.FileIdToFileHandleIdConverter;
import org.springframework.core.env.Environment;

/** Where AI tasks store the files they generate when the caller gives no output location. */
public final class GeneratedFileLocation {

    public static final String ENABLED_PROPERTY = "conductor.file-storage.enabled";
    public static final String PARENT_DIR_PROPERTY = "conductor.file-storage.parentDir";

    private GeneratedFileLocation() {}

    /** The local directory used when {@link #PARENT_DIR_PROPERTY} is not set. */
    public static String defaultParentDir() {
        return System.getProperty("user.home") + "/worker-payload/";
    }

    /**
     * File storage when it is enabled, so generated files come back as handles; otherwise the local
     * {@code conductor.file-storage.parentDir}.
     */
    public static String base(Environment env) {
        if (Boolean.TRUE.equals(env.getProperty(ENABLED_PROPERTY, Boolean.class))) {
            return FileIdToFileHandleIdConverter.PREFIX;
        }
        return env.getProperty(PARENT_DIR_PROPERTY, defaultParentDir());
    }
}
