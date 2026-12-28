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
package org.conductoross.conductor.ai.convert;

import org.conductoross.conductor.ai.model.ConvertDocumentRequest;

/** Turns markdown into one document format. Each format is one Spring bean. */
public interface DocumentConverter {

    /**
     * The format name callers pass, in lowercase letters and digits, for example {@code pdf}.
     * Callers may use any case; any other name fails at startup.
     */
    String format();

    String contentType();

    /** File extension with the dot, for example {@code .pdf}. */
    String extension();

    byte[] convert(ConvertDocumentRequest request);
}
