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
package com.netflix.conductor.core.sync.local;

import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * A re-entrant acquisition (the sweeper holds the workflow lock and calls decide, which acquires it
 * again on the same thread) must not leave a lease job behind that later removes the lock from
 * another holder.
 */
public class LocalOnlyLockReentrantLeaseTest {

    private static final long LEASE_MS = 500;

    private final LocalOnlyLock localOnlyLock = new LocalOnlyLock();
    private final ExecutorService sweeper = Executors.newSingleThreadExecutor();
    private final ExecutorService holder = Executors.newSingleThreadExecutor();
    private final ExecutorService contender = Executors.newSingleThreadExecutor();
    private final String lockId = "reentrant-lease-" + UUID.randomUUID();

    @After
    public void tearDown() throws Exception {
        holder.submit(() -> localOnlyLock.releaseLock(lockId)).get();
        sweeper.shutdownNow();
        holder.shutdownNow();
        contender.shutdownNow();
        localOnlyLock.cache().invalidate(lockId);
        var future = localOnlyLock.scheduledFutures().remove(lockId);
        if (future != null) {
            future.cancel(false);
        }
    }

    @Test(timeout = 30_000)
    public void reentrantAcquireDoesNotLeaveALeaseJobThatHandsTheLockToASecondThread()
            throws Exception {
        sweeper.submit(
                        () -> {
                            assertTrue(
                                    localOnlyLock.acquireLock(
                                            lockId, 100, LEASE_MS, TimeUnit.MILLISECONDS));
                            assertTrue(
                                    localOnlyLock.acquireLock(
                                            lockId, 100, LEASE_MS, TimeUnit.MILLISECONDS));
                            localOnlyLock.releaseLock(lockId);
                            localOnlyLock.releaseLock(lockId);
                        })
                .get();
        assertFalse(localOnlyLock.cache().get(lockId).isLocked());

        // Another thread takes the lock and keeps it, with a lease longer than the test.
        assertTrue(
                holder.submit(
                                () ->
                                        localOnlyLock.acquireLock(
                                                lockId, 100, 60_000, TimeUnit.MILLISECONDS))
                        .get());

        // Wait past the lease of the sweeper's first acquisition.
        Thread.sleep(LEASE_MS * 3);

        boolean acquiredWhileHeld =
                contender
                        .submit(
                                () ->
                                        localOnlyLock.acquireLock(
                                                lockId, 100, LEASE_MS, TimeUnit.MILLISECONDS))
                        .get();
        if (acquiredWhileHeld) {
            contender.submit(() -> localOnlyLock.releaseLock(lockId)).get();
        }
        assertFalse("a second thread acquired a lock that is still held", acquiredWhileHeld);
    }

    @Test(timeout = 30_000)
    public void onlyTheOutermostReleaseCancelsTheLease() throws Exception {
        sweeper.submit(
                        () -> {
                            localOnlyLock.acquireLock(lockId, 100, 60_000, TimeUnit.MILLISECONDS);
                            localOnlyLock.acquireLock(lockId, 100, 60_000, TimeUnit.MILLISECONDS);
                            localOnlyLock.releaseLock(lockId);
                            assertNotNull(localOnlyLock.scheduledFutures().get(lockId));
                            localOnlyLock.releaseLock(lockId);
                            assertEquals(null, localOnlyLock.scheduledFutures().get(lockId));
                        })
                .get();
    }

    @Test(timeout = 30_000)
    public void releaseByANonHolderKeepsTheHoldersLease() throws Exception {
        assertTrue(
                holder.submit(
                                () ->
                                        localOnlyLock.acquireLock(
                                                lockId, 100, 60_000, TimeUnit.MILLISECONDS))
                        .get());
        var lease = localOnlyLock.scheduledFutures().get(lockId);
        assertNotNull(lease);

        contender.submit(() -> localOnlyLock.releaseLock(lockId)).get();

        assertFalse(lease.isCancelled());
        assertEquals(lease, localOnlyLock.scheduledFutures().get(lockId));
    }
}
