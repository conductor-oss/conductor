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
package org.conductoross.conductor.azureblob.storage;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import org.junit.Before;
import org.junit.Test;

import com.netflix.conductor.core.utils.IDGenerator;

import com.azure.storage.blob.BlobClient;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.models.BlobStorageException;
import com.azure.storage.blob.specialized.BlobInputStream;
import com.azure.storage.blob.specialized.BlockBlobClient;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class AzureBlobFileStorageTest {

    private static final int BLOCK_SIZE = 4;

    private BlobClient blobClient;
    private BlockBlobClient blockBlobClient;
    private AzureBlobFileStorage storage;

    @Before
    public void setUp() {
        BlobContainerClient containerClient = mock(BlobContainerClient.class);
        blobClient = mock(BlobClient.class);
        blockBlobClient = mock(BlockBlobClient.class);
        when(containerClient.getBlobClient("a/b")).thenReturn(blobClient);
        when(blobClient.getBlockBlobClient()).thenReturn(blockBlobClient);
        storage = new AzureBlobFileStorage(mock(IDGenerator.class), containerClient, BLOCK_SIZE);
    }

    @Test
    public void contentIsStagedInBlocksThenCommittedInOrder() {
        List<String> stagedIds = new ArrayList<>();
        List<Long> stagedSizes = new ArrayList<>();
        doAnswer(
                        call -> {
                            stagedIds.add(call.getArgument(0));
                            stagedSizes.add(call.getArgument(2));
                            return null;
                        })
                .when(blockBlobClient)
                .stageBlock(anyString(), any(InputStream.class), anyLong());

        storage.writeContent("a/b", new ByteArrayInputStream(new byte[BLOCK_SIZE + 1]));

        assertEquals(List.of((long) BLOCK_SIZE, 1L), stagedSizes);
        assertEquals(2, stagedIds.size());
        assertEquals(stagedIds.get(0).length(), stagedIds.get(1).length());
        verify(blockBlobClient).commitBlockList(stagedIds, true);
    }

    @Test
    public void emptyContentCommitsAnEmptyBlob() {
        storage.writeContent("a/b", new ByteArrayInputStream(new byte[0]));

        verify(blockBlobClient, never()).stageBlock(anyString(), any(InputStream.class), anyLong());
        verify(blockBlobClient).commitBlockList(List.of(), true);
    }

    @Test
    public void aFailedBlockCommitsNothing() {
        doThrow(mock(BlobStorageException.class))
                .when(blockBlobClient)
                .stageBlock(anyString(), any(InputStream.class), anyLong());

        assertThrows(
                BlobStorageException.class,
                () -> storage.writeContent("a/b", new ByteArrayInputStream(new byte[] {1})));

        verify(blockBlobClient, never()).commitBlockList(anyList(), anyBoolean());
    }

    @Test
    public void readContentOpensTheBlob() {
        BlobInputStream stream = mock(BlobInputStream.class);
        when(blobClient.openInputStream()).thenReturn(stream);

        assertSame(stream, storage.readContent("a/b"));
    }
}
