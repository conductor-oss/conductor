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
package com.netflix.conductor.redis.dao;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

public class GZipUtils {

    private static final int COMPRESSION_RATIO = 5;

    /** True when the bytes start with the gzip header; JSON never does. */
    public static boolean isGzip(byte[] input) {
        return input.length > 1 && input[0] == (byte) 0x1f && input[1] == (byte) 0x8b;
    }

    public static byte[] unzip(byte[] input) {
        try (GZIPInputStream inStream = new GZIPInputStream(new ByteArrayInputStream(input))) {
            return inStream.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static byte[] zip(String inputStr) {
        byte[] input = inputStr.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream byteOutStream =
                new ByteArrayOutputStream(input.length / COMPRESSION_RATIO);
        try (GZIPOutputStream outStream = new GZIPOutputStream(byteOutStream)) {
            outStream.write(input);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return byteOutStream.toByteArray();
    }
}
