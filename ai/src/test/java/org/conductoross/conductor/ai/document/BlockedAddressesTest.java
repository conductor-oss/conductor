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

import java.net.InetAddress;
import java.net.UnknownHostException;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class BlockedAddressesTest {

    @ParameterizedTest
    @ValueSource(
            strings = {
                "127.0.0.1",
                "169.254.169.254",
                "169.254.170.2",
                "100.100.100.200", // Alibaba Cloud metadata
                "0.0.0.0",
                "255.255.255.255",
                "224.0.0.1",
                "::1",
                "::",
                "fe80::1",
                "fd00:ec2::254", // AWS metadata over IPv6
                "64:ff9b::a9fe:a9fe", // NAT64 to 169.254.169.254
                "2002:a9fe:a9fe::", // 6to4 from 169.254.169.254
                "::a9fe:a9fe", // IPv4-compatible 169.254.169.254
                "::7f00:1" // IPv4-compatible 127.0.0.1
            })
    void theServerItselfAndMetadataServicesAreBlocked(String address) throws UnknownHostException {
        assertTrue(BlockedAddresses.isBlocked(InetAddress.getByName(address)), address);
    }

    /** An internal network stays reachable, as with DocumentAccessPolicy. */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "10.0.0.1",
                "172.16.0.1",
                "192.168.1.1",
                "100.64.0.1",
                "fd00::1",
                "64:ff9b::a00:1",
                "8.8.8.8",
                "2606:4700::1111",
                "2002:808:808::"
            })
    void otherAddressesStayReachable(String address) throws UnknownHostException {
        assertFalse(BlockedAddresses.isBlocked(InetAddress.getByName(address)), address);
    }
}
