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

import java.nio.charset.StandardCharsets;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Builds the {@code Content-Disposition} value that makes a browser save a download under its file
 * name (RFC 6266), for the content endpoint and for the backends' signed download URLs.
 */
public final class AttachmentDisposition {

    private static final String ATTR_CHAR_SYMBOLS = "!#$&+-.^_`|~";
    private static final int FIRST_PRINTABLE_ASCII = 0x20;
    private static final int LAST_PRINTABLE_ASCII = 0x7e;

    private AttachmentDisposition() {}

    /** Returns the header value, or {@code null} when there is no file name. */
    public static String of(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return null;
        }
        return "attachment; filename=\"%s\"; filename*=UTF-8''%s"
                .formatted(asciiFallback(fileName), percentEncode(fileName));
    }

    /** The plain {@code filename} for old clients: printable ASCII only, quotes escaped. */
    private static String asciiFallback(String fileName) {
        return fileName.chars()
                .mapToObj(AttachmentDisposition::asciiChar)
                .collect(Collectors.joining());
    }

    private static String asciiChar(int c) {
        if (c < FIRST_PRINTABLE_ASCII || c > LAST_PRINTABLE_ASCII) {
            return "_";
        }
        return (c == '"' || c == '\\') ? "\\" + (char) c : String.valueOf((char) c);
    }

    /** The RFC 5987 {@code filename*} value: UTF-8 bytes, each byte outside attr-char as %XX. */
    private static String percentEncode(String fileName) {
        byte[] bytes = fileName.getBytes(StandardCharsets.UTF_8);
        return IntStream.range(0, bytes.length)
                .map(i -> bytes[i] & 0xff)
                .mapToObj(c -> isAttrChar(c) ? String.valueOf((char) c) : "%%%02X".formatted(c))
                .collect(Collectors.joining());
    }

    private static boolean isAttrChar(int c) {
        return (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9')
                || ATTR_CHAR_SYMBOLS.indexOf(c) >= 0;
    }
}
