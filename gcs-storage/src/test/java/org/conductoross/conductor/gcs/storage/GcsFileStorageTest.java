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
package org.conductoross.conductor.gcs.storage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;

import org.conductoross.conductor.gcs.config.GcsFileStorageProperties;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import com.google.cloud.ReadChannel;
import com.google.cloud.WriteChannel;
import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.Storage;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

public class GcsFileStorageTest {

    private Storage gcs;
    private WriteChannel writer;
    private ByteArrayOutputStream written;
    private GcsFileStorage storage;

    @Before
    public void setUp() throws IOException {
        gcs = mock(Storage.class);
        writer = mock(WriteChannel.class);
        written = new ByteArrayOutputStream();
        when(writer.isOpen()).thenReturn(true);
        when(writer.write(any(ByteBuffer.class)))
                .thenAnswer(
                        call -> {
                            ByteBuffer buffer = call.getArgument(0);
                            int size = buffer.remaining();
                            byte[] bytes = new byte[size];
                            buffer.get(bytes);
                            written.write(bytes);
                            return size;
                        });
        when(gcs.writer(any(BlobInfo.class))).thenReturn(writer);
        GcsFileStorageProperties properties = new GcsFileStorageProperties();
        properties.setBucketName("bucket");
        storage = new GcsFileStorage(properties, gcs);
    }

    @Test
    public void contentIsWrittenThenTheObjectIsFinalized() throws IOException {
        storage.writeContent("a/b", new ByteArrayInputStream(new byte[] {1, 2, 3}));

        ArgumentCaptor<BlobInfo> info = ArgumentCaptor.forClass(BlobInfo.class);
        verify(gcs).writer(info.capture());
        assertEquals(BlobId.of("bucket", "a/b"), info.getValue().getBlobId());
        assertArrayEquals(new byte[] {1, 2, 3}, written.toByteArray());
        verify(writer).close();
    }

    @Test
    public void aFailedReadLeavesTheObjectUnfinalized() throws IOException {
        InputStream failing =
                new InputStream() {
                    @Override
                    public int read() {
                        throw new IllegalStateException("too large");
                    }
                };

        assertThrows(IllegalStateException.class, () -> storage.writeContent("a/b", failing));

        verify(writer, never()).close();
    }

    @Test
    public void readContentStreamsTheObject() throws IOException {
        ReadChannel reader = mock(ReadChannel.class);
        when(reader.isOpen()).thenReturn(true);
        when(reader.read(any(ByteBuffer.class)))
                .thenAnswer(
                        call -> {
                            ((ByteBuffer) call.getArgument(0)).put(new byte[] {7, 8});
                            return 2;
                        })
                .thenReturn(-1);
        when(gcs.reader(BlobId.of("bucket", "a/b"))).thenReturn(reader);

        try (InputStream content = storage.readContent("a/b")) {
            assertArrayEquals(new byte[] {7, 8}, content.readAllBytes());
        }
    }
}
