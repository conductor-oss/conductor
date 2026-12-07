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

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;

/**
 * The addresses that a URL from a user or an LLM must not reach: the server itself and cloud
 * metadata services. Private network addresses are allowed, so that internal pages can be read.
 */
public final class BlockedAddresses {

    /** Cloud metadata services outside the link-local range. */
    private static final Set<InetAddress> METADATA_ADDRESSES =
            Set.of(
                    ipLiteral("100.100.100.200"), // Alibaba Cloud
                    ipLiteral("fd00:ec2::254")); // AWS over IPv6

    /** IPv4 addresses from 240.0.0.0 on are reserved or broadcast. */
    private static final int FIRST_RESERVED_OCTET = 240;

    /**
     * The NAT64 prefix 64:ff9b::/96 starts with these four bytes, then eight zero bytes. Read-only:
     * only {@code Arrays.equals} reads it.
     */
    private static final byte[] NAT64_PREFIX = {0x00, 0x64, (byte) 0xff, (byte) 0x9b};

    private BlockedAddresses() {}

    /** The first of the addresses that is blocked, if any. */
    public static Optional<InetAddress> firstBlocked(List<InetAddress> addresses) {
        return addresses.stream().filter(BlockedAddresses::isBlocked).findFirst();
    }

    /** Whether an address is the server itself or a cloud metadata service. */
    public static boolean isBlocked(InetAddress address) {
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isMulticastAddress()
                || METADATA_ADDRESSES.contains(address)) {
            return true;
        }
        byte[] b = address.getAddress();
        if (address instanceof Inet6Address) {
            return isBlockedIpv6(b);
        }
        int first = b[0] & 0xff;
        return first == 0
                || first >= FIRST_RESERVED_OCTET; // "this network", reserved and broadcast
    }

    /** An IPv6 address that carries an IPv4 address is checked as that IPv4 address. */
    private static boolean isBlockedIpv6(byte[] b) {
        if (Arrays.equals(b, 0, 4, NAT64_PREFIX, 0, 4) && isZero(b, 4, 12)) {
            return isBlockedIpv4(b, 12); // 64:ff9b::/96, NAT64
        }
        if (b[0] == 0x20 && b[1] == 0x02) {
            return isBlockedIpv4(b, 2); // 2002::/16, 6to4
        }
        if (isZero(b, 0, 10) && b[10] == (byte) 0xff && b[11] == (byte) 0xff) {
            return isBlockedIpv4(b, 12); // ::ffff:0:0/96, IPv4-mapped
        }
        if (isZero(b, 0, 12)) {
            return isBlockedIpv4(b, 12); // ::/96, IPv4-compatible
        }
        return false;
    }

    private static boolean isZero(byte[] b, int from, int to) {
        return IntStream.range(from, to).allMatch(i -> b[i] == 0);
    }

    private static boolean isBlockedIpv4(byte[] b, int offset) {
        try {
            return isBlocked(InetAddress.getByAddress(Arrays.copyOfRange(b, offset, offset + 4)));
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e); // four bytes are always a valid IPv4 address
        }
    }

    private static InetAddress ipLiteral(String address) {
        try {
            return InetAddress.getByName(address); // a literal: no DNS lookup
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }
}
