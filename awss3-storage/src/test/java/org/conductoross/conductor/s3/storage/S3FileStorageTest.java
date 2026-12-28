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
package org.conductoross.conductor.s3.storage;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import org.conductoross.conductor.s3.config.S3FileStorageProperties;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

public class S3FileStorageTest {

    private static final int PART_SIZE = 4;

    private S3Client s3Client;
    private S3FileStorage storage;

    @Before
    public void setUp() {
        s3Client = mock(S3Client.class);
        S3FileStorageProperties properties = new S3FileStorageProperties();
        properties.setBucketName("bucket");
        storage = new S3FileStorage(properties, s3Client, mock(S3Presigner.class), PART_SIZE);
    }

    @Test
    public void smallContentIsOnePut() throws IOException {
        storage.writeContent("a/b", new ByteArrayInputStream(new byte[] {1, 2, 3}));

        ArgumentCaptor<PutObjectRequest> request = ArgumentCaptor.forClass(PutObjectRequest.class);
        ArgumentCaptor<RequestBody> body = ArgumentCaptor.forClass(RequestBody.class);
        verify(s3Client).putObject(request.capture(), body.capture());
        assertEquals("bucket", request.getValue().bucket());
        assertEquals("a/b", request.getValue().key());
        assertArrayEquals(new byte[] {1, 2, 3}, bytesOf(body.getValue()));
        verify(s3Client, never()).createMultipartUpload(any(CreateMultipartUploadRequest.class));
    }

    @Test
    public void largeContentIsAMultipartUploadInOrder() throws IOException {
        givenAMultipartUpload();
        List<Integer> partSizes = new ArrayList<>();
        when(s3Client.uploadPart(any(UploadPartRequest.class), any(RequestBody.class)))
                .thenAnswer(
                        call -> {
                            UploadPartRequest part = call.getArgument(0);
                            partSizes.add(bytesOf(call.getArgument(1)).length);
                            return UploadPartResponse.builder()
                                    .eTag("etag-" + part.partNumber())
                                    .build();
                        });

        storage.writeContent("a/b", new ByteArrayInputStream(new byte[PART_SIZE + 1]));

        assertEquals(List.of(PART_SIZE, 1), partSizes);
        ArgumentCaptor<CompleteMultipartUploadRequest> complete =
                ArgumentCaptor.forClass(CompleteMultipartUploadRequest.class);
        verify(s3Client).completeMultipartUpload(complete.capture());
        assertEquals("upload-1", complete.getValue().uploadId());
        assertEquals(
                List.of("etag-1", "etag-2"),
                complete.getValue().multipartUpload().parts().stream()
                        .map(CompletedPart::eTag)
                        .toList());
        verify(s3Client, never()).putObject(any(PutObjectRequest.class), any(RequestBody.class));
    }

    @Test
    public void aFailedPartAbortsTheUpload() {
        givenAMultipartUpload();
        when(s3Client.uploadPart(any(UploadPartRequest.class), any(RequestBody.class)))
                .thenThrow(S3Exception.builder().message("boom").build());

        assertThrows(
                S3Exception.class,
                () -> storage.writeContent("a/b", new ByteArrayInputStream(new byte[PART_SIZE])));

        ArgumentCaptor<AbortMultipartUploadRequest> abort =
                ArgumentCaptor.forClass(AbortMultipartUploadRequest.class);
        verify(s3Client).abortMultipartUpload(abort.capture());
        assertEquals("upload-1", abort.getValue().uploadId());
        verify(s3Client, never())
                .completeMultipartUpload(any(CompleteMultipartUploadRequest.class));
    }

    @Test
    public void readContentStreamsTheObject() throws IOException {
        when(s3Client.getObject(any(GetObjectRequest.class)))
                .thenReturn(
                        new ResponseInputStream<>(
                                GetObjectResponse.builder().build(),
                                AbortableInputStream.create(
                                        new ByteArrayInputStream(new byte[] {7, 8}))));

        try (InputStream content = storage.readContent("a/b")) {
            assertArrayEquals(new byte[] {7, 8}, content.readAllBytes());
        }
        ArgumentCaptor<GetObjectRequest> request = ArgumentCaptor.forClass(GetObjectRequest.class);
        verify(s3Client).getObject(request.capture());
        assertEquals("a/b", request.getValue().key());
    }

    private void givenAMultipartUpload() {
        when(s3Client.createMultipartUpload(any(CreateMultipartUploadRequest.class)))
                .thenReturn(CreateMultipartUploadResponse.builder().uploadId("upload-1").build());
    }

    private static byte[] bytesOf(RequestBody body) throws IOException {
        try (InputStream stream = body.contentStreamProvider().newStream()) {
            return stream.readAllBytes();
        }
    }
}
