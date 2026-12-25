/*
 * Copyright 2024 Conductor Authors.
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
package com.netflix.conductor.tasks.http;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import org.springframework.core.env.Environment;
import org.springframework.lang.Nullable;

/**
 * Validates and sanitizes URLs for HTTP tasks to prevent Server-Side Request Forgery (SSRF).
 * Enforces http/https protocols, restricts access to private/internal networks and cloud metadata
 * endpoints, canonicalizes rooted FQDN hostnames, scopes AI allowed-origin matching to the active
 * request hop, and breaks authority taint for CodeQL analysis.
 */
public final class HttpTaskUrlValidator {

    public static final String ALLOW_PRIVATE_NETWORKS_PROPERTY =
            "conductor.tasks.http.allow-private-networks";
    public static final String ALLOWED_HOSTS_PROPERTY = "conductor.tasks.http.allowed-hosts";

    private static final String ALLOWED_HOST_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789-.:[]";

    /**
     * Thread-local stack of active outbound request hop origins. Shared across validator instances
     * on the calling thread so HttpTask and DefaultRestTemplateProvider coordinate per-hop origin
     * context through redirects and DNS resolution.
     */
    private static final ThreadLocal<Deque<OriginContext>> ACTIVE_ORIGINS = new ThreadLocal<>();

    private final boolean allowPrivateNetworks;
    private final Set<String> allowedHosts;
    private final boolean aiAllowPrivateNetworks;
    private final Set<String> aiAllowedOrigins;

    /**
     * Scopes the active outbound hop origin on the current thread so {@link
     * #validateResolvedAddresses(String, InetAddress[])} verifies exact scheme/host/port matches
     * against {@code conductor.ai.outbound.allowed-origins}.
     */
    public static final class OriginScope implements AutoCloseable {
        private boolean closed;

        private OriginScope() {}

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            Deque<OriginContext> stack = ACTIVE_ORIGINS.get();
            if (stack != null) {
                stack.pollFirst();
                if (stack.isEmpty()) {
                    ACTIVE_ORIGINS.remove();
                }
            }
        }
    }

    private static final class OriginContext {
        private final String scheme;
        private final String canonicalHost;
        private final int port;

        private OriginContext(String scheme, String canonicalHost, int port) {
            this.scheme = scheme;
            this.canonicalHost = canonicalHost;
            this.port = port;
        }
    }

    private HttpTaskUrlValidator(
            boolean allowPrivateNetworks,
            Collection<String> allowedHosts,
            boolean aiAllowPrivateNetworks,
            Collection<String> aiAllowedOrigins) {
        this.allowPrivateNetworks = allowPrivateNetworks;
        Set<String> hosts = new HashSet<>();
        if (allowedHosts != null) {
            for (String h : allowedHosts) {
                String normalized = normalizeAllowedHostEntry(h);
                if (!normalized.isEmpty()) {
                    hosts.add(normalized);
                }
            }
        }
        this.allowedHosts = Collections.unmodifiableSet(hosts);
        this.aiAllowPrivateNetworks = aiAllowPrivateNetworks;
        Set<String> origins = new HashSet<>();
        if (aiAllowedOrigins != null) {
            for (String o : aiAllowedOrigins) {
                String normalized = normalizeOrigin(o);
                if (normalized != null && !normalized.isEmpty()) {
                    origins.add(normalized);
                }
            }
        }
        this.aiAllowedOrigins = Collections.unmodifiableSet(origins);
    }

    public static HttpTaskUrlValidator defaultPolicy() {
        return new HttpTaskUrlValidator(
                false, Collections.emptySet(), false, Collections.emptySet());
    }

    public static HttpTaskUrlValidator allowPrivateNetworks() {
        return new HttpTaskUrlValidator(
                true, Collections.emptySet(), false, Collections.emptySet());
    }

    public static HttpTaskUrlValidator withAllowedHosts(Collection<String> allowedHosts) {
        return new HttpTaskUrlValidator(
                false,
                allowedHosts != null ? allowedHosts : Collections.emptySet(),
                false,
                Collections.emptySet());
    }

    public static HttpTaskUrlValidator fromEnvironment(@Nullable Environment environment) {
        if (environment == null) {
            return defaultPolicy();
        }
        boolean allowPrivate =
                Boolean.parseBoolean(
                        environment.getProperty(ALLOW_PRIVATE_NETWORKS_PROPERTY, "false"));

        Set<String> hosts = new HashSet<>();
        String hostsProp = environment.getProperty(ALLOWED_HOSTS_PROPERTY);
        if (hostsProp != null && !hostsProp.isBlank()) {
            for (String h : hostsProp.split(",")) {
                String normalized = normalizeAllowedHostEntry(h);
                if (!normalized.isEmpty()) {
                    hosts.add(normalized);
                }
            }
        }
        int i = 0;
        while (true) {
            String indexed = environment.getProperty(ALLOWED_HOSTS_PROPERTY + "[" + i + "]");
            if (indexed == null) {
                break;
            }
            String normalized = normalizeAllowedHostEntry(indexed);
            if (!normalized.isEmpty()) {
                hosts.add(normalized);
            }
            i++;
        }

        boolean aiAllowPrivate =
                Boolean.parseBoolean(
                        environment.getProperty(
                                "conductor.ai.outbound.allow-private-networks", "false"));
        Set<String> origins = new HashSet<>();
        String originsProp = environment.getProperty("conductor.ai.outbound.allowed-origins");
        if (originsProp != null && !originsProp.isBlank()) {
            for (String o : originsProp.split(",")) {
                String normalized = normalizeOrigin(o);
                if (normalized != null && !normalized.isEmpty()) {
                    origins.add(normalized);
                }
            }
        }
        int j = 0;
        while (true) {
            String indexed =
                    environment.getProperty("conductor.ai.outbound.allowed-origins[" + j + "]");
            if (indexed == null) {
                break;
            }
            String normalized = normalizeOrigin(indexed);
            if (normalized != null && !normalized.isEmpty()) {
                origins.add(normalized);
            }
            j++;
        }

        return new HttpTaskUrlValidator(allowPrivate, hosts, aiAllowPrivate, origins);
    }

    public boolean isAllowPrivateNetworks() {
        return allowPrivateNetworks;
    }

    /**
     * Pushes the active hop's origin onto the current thread's scope stack. Callers must close the
     * returned {@link OriginScope} in a try-with-resources block.
     */
    public OriginScope openOriginScope(String scheme, String host, int port) {
        String normScheme = scheme != null ? scheme.trim().toLowerCase(Locale.ROOT) : "";
        String canonicalHost;
        try {
            canonicalHost = canonicalizeHost(host);
        } catch (IllegalArgumentException e) {
            canonicalHost = "";
        }
        Deque<OriginContext> stack = ACTIVE_ORIGINS.get();
        if (stack == null) {
            stack = new ArrayDeque<>();
            ACTIVE_ORIGINS.set(stack);
        }
        stack.addFirst(new OriginContext(normScheme, canonicalHost, port));
        return new OriginScope();
    }

    public URI validateAndSanitize(String rawUri) {
        if (rawUri == null || rawUri.isBlank()) {
            throw new IllegalArgumentException("Blocked SSRF target: URI must not be blank");
        }
        URI parsed;
        try {
            parsed = HttpTask.toUri(rawUri.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Blocked SSRF target: invalid URI: " + e.getMessage(), e);
        }
        return validateAndSanitize(parsed);
    }

    public URI validateAndSanitize(URI uri) {
        if (uri == null) {
            throw new IllegalArgumentException("Blocked SSRF target: URI must not be null");
        }

        // Scheme validation
        String rawScheme = uri.getScheme();
        if (rawScheme == null) {
            throw new IllegalArgumentException("Blocked SSRF target: scheme must not be null");
        }
        String safeScheme;
        if ("http".equalsIgnoreCase(rawScheme)) {
            safeScheme = "http";
        } else if ("https".equalsIgnoreCase(rawScheme)) {
            safeScheme = "https";
        } else {
            throw new IllegalArgumentException(
                    "Blocked SSRF target: scheme '" + rawScheme + "' not allowed");
        }

        // UserInfo check
        if (uri.getUserInfo() != null || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException(
                    "Blocked SSRF target: userInfo is not permitted in URI");
        }

        // Host canonicalization (strips trailing FQDN dots and normalizes IPv6 brackets)
        String rawHost = uri.getHost();
        String canonicalHost = canonicalizeHost(rawHost);
        String uriHost = formatHostForUri(canonicalHost);

        // Port validation
        int port = uri.getPort();
        if (port != -1 && (port < 1 || port > 65535)) {
            throw new IllegalArgumentException("Blocked SSRF target: invalid port: " + port);
        }

        // Validate host characters and reconstruct safeHost from constant table
        StringBuilder safeHost = new StringBuilder(uriHost.length());
        for (int i = 0; i < uriHost.length(); i++) {
            char c = uriHost.charAt(i);
            int idx = ALLOWED_HOST_CHARS.indexOf(c);
            if (idx < 0) {
                throw new IllegalArgumentException(
                        "Blocked SSRF target: invalid character in host: " + c);
            }
            safeHost.append(ALLOWED_HOST_CHARS.charAt(idx));
        }

        // Cloud metadata hostname check (ALWAYS blocked)
        if (isCloudMetadataHost(canonicalHost)) {
            throw new IllegalArgumentException(
                    "Blocked SSRF target: cloud metadata host is blocked: " + canonicalHost);
        }

        // If allowedHosts is configured, restrict host to allowedHosts or aiAllowedOrigins
        if (!allowedHosts.isEmpty()
                && !matchesAllowedHost(canonicalHost)
                && !matchesAiAllowedOrigin(safeScheme, canonicalHost, port)) {
            throw new IllegalArgumentException(
                    "Blocked SSRF target: host is not in allowed hosts: " + canonicalHost);
        }

        // Determine if private networks are permitted for this URI
        boolean allowPrivate = isPrivateNetworkPermitted(safeScheme, canonicalHost, port);

        // Check literal IP address or localhost
        InetAddress parsedAddr = parseIpAddress(canonicalHost);
        if (parsedAddr != null) {
            validateAddress(canonicalHost, parsedAddr, allowPrivate);
        } else if (isLocalhostHost(canonicalHost)) {
            if (!allowPrivate) {
                throw new IllegalArgumentException(
                        "Blocked SSRF target: localhost is blocked: " + canonicalHost);
            }
        }

        // Construct safe authority
        String safeAuthority;
        if (port == -1) {
            safeAuthority = safeHost.toString();
        } else {
            safeAuthority = safeHost.toString() + ":" + port;
        }

        String rawPath = uri.getRawPath();
        String rawQuery = uri.getRawQuery();
        String rawFragment = uri.getRawFragment();

        if ((rawPath == null || rawPath.isEmpty()) && rawQuery == null && rawFragment == null) {
            return URI.create(safeScheme + "://" + safeAuthority);
        }

        StringBuilder result = new StringBuilder();
        result.append(safeScheme).append("://").append(safeAuthority).append("/");

        if (rawPath != null && !rawPath.isEmpty()) {
            String relativePath = rawPath.startsWith("/") ? rawPath.substring(1) : rawPath;
            result.append(relativePath);
        }
        if (rawQuery != null) {
            result.append("?").append(rawQuery);
        }
        if (rawFragment != null) {
            result.append("#").append(rawFragment);
        }

        return URI.create(result.toString());
    }

    public void validateResolvedAddresses(String host, InetAddress[] addresses) {
        String canonicalHost = canonicalizeHost(host);

        // Cloud metadata hostnames are ALWAYS blocked regardless of policy or allowlists.
        if (isCloudMetadataHost(canonicalHost)) {
            throw new IllegalArgumentException(
                    "Blocked SSRF target: cloud metadata host is blocked: " + host);
        }

        boolean matchesAllowed = matchesAllowedHost(canonicalHost);
        boolean matchesScopedAiOrigin = matchesActiveAiOrigin(canonicalHost);
        boolean allowPrivate = allowPrivateNetworks || matchesAllowed || matchesScopedAiOrigin;

        if (!allowedHosts.isEmpty() && !matchesAllowed && !matchesScopedAiOrigin) {
            throw new IllegalArgumentException(
                    "Blocked SSRF target: host is not in allowed hosts: " + host);
        }

        if (!allowPrivate && isLocalhostHost(canonicalHost)) {
            throw new IllegalArgumentException(
                    "Blocked SSRF target: localhost is blocked: " + host);
        }

        if (addresses == null || addresses.length == 0) {
            return;
        }

        for (InetAddress addr : addresses) {
            validateAddress(canonicalHost, addr, allowPrivate);
        }
    }

    private void validateAddress(String host, InetAddress addr, boolean allowPrivate) {
        byte[] b = addr.getAddress();

        // 1. Unspecified address (0.0.0.0, ::) - ALWAYS blocked
        if (addr.isAnyLocalAddress() || isUnspecified(b)) {
            throw new IllegalArgumentException(
                    "Blocked SSRF target: unspecified address is blocked: "
                            + addr.getHostAddress());
        }

        // 2. Multicast address - ALWAYS blocked
        if (addr.isMulticastAddress() || isMulticast(b)) {
            throw new IllegalArgumentException(
                    "Blocked SSRF target: multicast address is blocked: " + addr.getHostAddress());
        }

        // 3. IPv4 Reserved (240.0.0.0/4) - ALWAYS blocked
        if (b.length == 4 && (b[0] & 0xF0) == 0xF0) {
            throw new IllegalArgumentException(
                    "Blocked SSRF target: reserved address is blocked: " + addr.getHostAddress());
        }

        // 4. Wrapped IPv4 addresses inside IPv6 (NAT64, 6to4, IPv4-mapped, IPv4-compatible)
        if (b.length == 16) {
            byte[] wrappedIpv4 = extractWrappedIpv4(b);
            if (wrappedIpv4 != null) {
                try {
                    InetAddress wrappedAddr = InetAddress.getByAddress(wrappedIpv4);
                    validateIpv4Address(wrappedAddr, allowPrivate);
                } catch (UnknownHostException ignored) {
                }
            }
        }

        // 5. Cloud metadata addresses - ALWAYS blocked
        if (isCloudMetadataAddress(addr, b)) {
            throw new IllegalArgumentException(
                    "Blocked SSRF target: cloud metadata address is blocked: "
                            + addr.getHostAddress());
        }

        // 6. Private / Loopback / Link-Local / Unique Local addresses - blocked unless permitted
        if (!allowPrivate && isPrivateOrLoopback(addr, b)) {
            throw new IllegalArgumentException(
                    "Blocked SSRF target: private/loopback address is blocked: "
                            + addr.getHostAddress()
                            + " (allow-private-networks=false)");
        }
    }

    private static boolean isUnspecified(byte[] b) {
        if (b.length == 4) {
            return (b[0] & 0xFF) == 0;
        }
        if (b.length == 16) {
            for (byte x : b) {
                if (x != 0) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private static boolean isMulticast(byte[] b) {
        if (b.length == 4) {
            return (b[0] & 0xF0) == 0xE0;
        }
        if (b.length == 16) {
            return (b[0] & 0xFF) == 0xFF;
        }
        return false;
    }

    private static boolean isCloudMetadataAddress(InetAddress addr, byte[] b) {
        if (b.length == 4) {
            // IPv4 link-local 169.254.0.0/16
            if ((b[0] & 0xFF) == 169 && (b[1] & 0xFF) == 254) {
                return true;
            }
            // Alibaba metadata 100.100.100.200
            if ((b[0] & 0xFF) == 100
                    && (b[1] & 0xFF) == 100
                    && (b[2] & 0xFF) == 100
                    && (b[3] & 0xFF) == 200) {
                return true;
            }
        } else if (b.length == 16) {
            // AWS IPv6 metadata fd00:ec2::254
            if (isAwsIpv6Metadata(b)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAwsIpv6Metadata(byte[] b) {
        if (b.length != 16) {
            return false;
        }
        return (b[0] & 0xFF) == 0xFD
                && b[1] == 0x00
                && b[2] == 0x0E
                && (b[3] & 0xFF) == 0xC2
                && b[4] == 0
                && b[5] == 0
                && b[6] == 0
                && b[7] == 0
                && b[8] == 0
                && b[9] == 0
                && b[10] == 0
                && b[11] == 0
                && b[12] == 0
                && b[13] == 0
                && b[14] == 0x02
                && (b[15] & 0xFF) == 0x54;
    }

    private static byte[] extractWrappedIpv4(byte[] b) {
        if (b.length != 16) {
            return null;
        }
        // IPv4-mapped (::ffff:0:0/96): 10 zero bytes, 2 0xFF bytes, 4 IPv4 bytes
        boolean isMapped = true;
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) {
                isMapped = false;
                break;
            }
        }
        if (isMapped && (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF) {
            return new byte[] {b[12], b[13], b[14], b[15]};
        }

        // IPv4-compatible (::/96): 12 zero bytes, 4 IPv4 bytes (excluding :: and ::1)
        boolean isCompat = true;
        for (int i = 0; i < 12; i++) {
            if (b[i] != 0) {
                isCompat = false;
                break;
            }
        }
        if (isCompat) {
            if (!(b[12] == 0 && b[13] == 0 && b[14] == 0 && (b[15] == 0 || b[15] == 1))) {
                return new byte[] {b[12], b[13], b[14], b[15]};
            }
        }

        // NAT64 (64:ff9b::/96): 00 64 ff 9b, followed by 8 zero bytes, 4 IPv4 bytes
        if (b[0] == 0x00
                && (b[1] & 0xFF) == 0x64
                && (b[2] & 0xFF) == 0xFF
                && (b[3] & 0xFF) == 0x9B) {
            boolean allZero = true;
            for (int i = 4; i < 12; i++) {
                if (b[i] != 0) {
                    allZero = false;
                    break;
                }
            }
            if (allZero) {
                return new byte[] {b[12], b[13], b[14], b[15]};
            }
        }

        // 6to4 (2002::/16): 20 02, next 4 bytes are IPv4
        if (b[0] == 0x20 && b[1] == 0x02) {
            return new byte[] {b[2], b[3], b[4], b[5]};
        }

        return null;
    }

    private static void validateIpv4Address(InetAddress addr, boolean allowPrivate) {
        byte[] b = addr.getAddress();
        if (b.length != 4) {
            return;
        }

        // Unspecified 0.0.0.0/8
        if ((b[0] & 0xFF) == 0) {
            throw new IllegalArgumentException(
                    "Blocked SSRF target: unspecified address is blocked: "
                            + addr.getHostAddress());
        }
        // Multicast 224.0.0.0/4
        if ((b[0] & 0xF0) == 0xE0) {
            throw new IllegalArgumentException(
                    "Blocked SSRF target: multicast address is blocked: " + addr.getHostAddress());
        }
        // Reserved 240.0.0.0/4
        if ((b[0] & 0xF0) == 0xF0) {
            throw new IllegalArgumentException(
                    "Blocked SSRF target: reserved address is blocked: " + addr.getHostAddress());
        }
        // Cloud metadata: 169.254.0.0/16 or 100.100.100.200 - ALWAYS blocked
        if (((b[0] & 0xFF) == 169 && (b[1] & 0xFF) == 254)
                || ((b[0] & 0xFF) == 100
                        && (b[1] & 0xFF) == 100
                        && (b[2] & 0xFF) == 100
                        && (b[3] & 0xFF) == 200)) {
            throw new IllegalArgumentException(
                    "Blocked SSRF target: cloud metadata address is blocked: "
                            + addr.getHostAddress());
        }
        // Private / Loopback
        if (!allowPrivate) {
            // 127.0.0.0/8
            if ((b[0] & 0xFF) == 127) {
                throw new IllegalArgumentException(
                        "Blocked SSRF target: loopback address is blocked: "
                                + addr.getHostAddress());
            }
            // 10.0.0.0/8
            if ((b[0] & 0xFF) == 10) {
                throw new IllegalArgumentException(
                        "Blocked SSRF target: private address is blocked: "
                                + addr.getHostAddress());
            }
            // 172.16.0.0/12
            if ((b[0] & 0xFF) == 172 && (b[1] & 0xF0) == 16) {
                throw new IllegalArgumentException(
                        "Blocked SSRF target: private address is blocked: "
                                + addr.getHostAddress());
            }
            // 192.168.0.0/16
            if ((b[0] & 0xFF) == 192 && (b[1] & 0xFF) == 168) {
                throw new IllegalArgumentException(
                        "Blocked SSRF target: private address is blocked: "
                                + addr.getHostAddress());
            }
        }
    }

    private static boolean isPrivateOrLoopback(InetAddress addr, byte[] b) {
        if (addr.isLoopbackAddress() || addr.isSiteLocalAddress() || addr.isLinkLocalAddress()) {
            return true;
        }
        if (b.length == 16) {
            // IPv6 Unique Local Address fc00::/7
            if ((b[0] & 0xFE) == 0xFC) {
                return true;
            }
            // IPv6 Link-Local fe80::/10
            if ((b[0] & 0xFF) == 0xFE && (b[1] & 0xC0) == 0x80) {
                return true;
            }
        } else if (b.length == 4) {
            // 127.0.0.0/8
            if ((b[0] & 0xFF) == 127) {
                return true;
            }
            // 10.0.0.0/8
            if ((b[0] & 0xFF) == 10) {
                return true;
            }
            // 172.16.0.0/12
            if ((b[0] & 0xFF) == 172 && (b[1] & 0xF0) == 16) {
                return true;
            }
            // 192.168.0.0/16
            if ((b[0] & 0xFF) == 192 && (b[1] & 0xFF) == 168) {
                return true;
            }
        }
        return false;
    }

    /**
     * Canonicalizes a host string to lowercase without IPv6 brackets and without trailing DNS root
     * dots. Rejects blank, dot-only, leading-dot, internal empty-label, and malformed bracketed
     * hosts so metadata/localhost checks and allowlist comparisons behave consistently across
     * {@link URI#getHost()}, {@code HttpHost#getHostName()}, and {@code DnsResolver}.
     */
    private static String canonicalizeHost(String rawHost) {
        if (rawHost == null) {
            throw new IllegalArgumentException("Blocked SSRF target: host must not be blank");
        }
        String h = rawHost.trim().toLowerCase(Locale.ROOT);
        if (h.isEmpty()) {
            throw new IllegalArgumentException("Blocked SSRF target: host must not be blank");
        }
        boolean bracketed = h.startsWith("[") && h.endsWith("]");
        if (bracketed) {
            String inner = h.substring(1, h.length() - 1);
            if (inner.isEmpty()
                    || !inner.contains(":")
                    || inner.indexOf('[') >= 0
                    || inner.indexOf(']') >= 0
                    || inner.startsWith(".")
                    || inner.endsWith(".")
                    || inner.contains("..")) {
                throw new IllegalArgumentException("Blocked SSRF target: invalid host: " + rawHost);
            }
            return inner;
        }
        if (h.indexOf('[') >= 0 || h.indexOf(']') >= 0) {
            throw new IllegalArgumentException("Blocked SSRF target: invalid host: " + rawHost);
        }
        if (h.contains(":")) {
            if (h.startsWith(".") || h.endsWith(".") || h.contains("..")) {
                throw new IllegalArgumentException("Blocked SSRF target: invalid host: " + rawHost);
            }
            return h;
        }
        // Strip all trailing DNS root dots on non-bracketed domain / IPv4 hosts.
        int end = h.length();
        while (end > 0 && h.charAt(end - 1) == '.') {
            end--;
        }
        String stripped = h.substring(0, end);
        if (stripped.isEmpty() || stripped.startsWith(".") || stripped.contains("..")) {
            throw new IllegalArgumentException("Blocked SSRF target: invalid host: " + rawHost);
        }
        return stripped;
    }

    private static String formatHostForUri(String canonicalHost) {
        return canonicalHost.contains(":") ? "[" + canonicalHost + "]" : canonicalHost;
    }

    private static String normalizeAllowedHostEntry(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()) {
            return "";
        }
        if (trimmed.startsWith("*.")) {
            try {
                return "*." + canonicalizeHost(trimmed.substring(2));
            } catch (IllegalArgumentException ignored) {
                return "";
            }
        }
        try {
            return canonicalizeHost(trimmed);
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }

    private static boolean isCloudMetadataHost(String host) {
        if (host == null || host.isEmpty()) {
            return false;
        }
        String h = host.trim().toLowerCase(Locale.ROOT);
        while (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        if ("metadata.google.internal".equals(h) || h.endsWith(".metadata.google.internal")) {
            return true;
        }
        if ("metadata".equals(h) || h.endsWith(".metadata")) {
            return true;
        }
        return false;
    }

    private static boolean isLocalhostHost(String canonicalHost) {
        return "localhost".equals(canonicalHost) || canonicalHost.endsWith(".localhost");
    }

    private boolean isPrivateNetworkPermitted(String scheme, String host, int port) {
        if (allowPrivateNetworks) {
            return true;
        }
        if (matchesAllowedHost(host)) {
            return true;
        }
        if (matchesAiAllowedOrigin(scheme, host, port)) {
            return true;
        }
        return false;
    }

    private boolean matchesAllowedHost(String host) {
        if (allowedHosts.isEmpty() || host == null) {
            return false;
        }
        String normHost;
        try {
            normHost = canonicalizeHost(host);
        } catch (IllegalArgumentException e) {
            return false;
        }
        for (String p : allowedHosts) {
            if (p.startsWith("*.")) {
                String suffix = p.substring(1);
                if (normHost.endsWith(suffix) || normHost.equals(p.substring(2))) {
                    return true;
                }
            } else if (normHost.equals(p)) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesActiveAiOrigin(String canonicalHost) {
        if (!aiAllowPrivateNetworks || aiAllowedOrigins.isEmpty()) {
            return false;
        }
        Deque<OriginContext> stack = ACTIVE_ORIGINS.get();
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        OriginContext active = stack.peekFirst();
        if (active == null || !canonicalHost.equals(active.canonicalHost)) {
            return false;
        }
        return matchesAiAllowedOrigin(active.scheme, canonicalHost, active.port);
    }

    private boolean matchesAiAllowedOrigin(String scheme, String host, int port) {
        if (!aiAllowPrivateNetworks || aiAllowedOrigins.isEmpty()) {
            return false;
        }
        String candidateKey = canonicalOriginKey(scheme, host, port);
        return candidateKey != null && aiAllowedOrigins.contains(candidateKey);
    }

    private static String canonicalOriginKey(String scheme, String host, int port) {
        if (scheme == null || host == null) {
            return null;
        }
        String normScheme;
        if ("http".equalsIgnoreCase(scheme)) {
            normScheme = "http";
        } else if ("https".equalsIgnoreCase(scheme)) {
            normScheme = "https";
        } else {
            return null;
        }
        if (port != -1 && (port < 1 || port > 65535)) {
            return null;
        }
        String canonicalHost;
        try {
            canonicalHost = canonicalizeHost(host);
        } catch (IllegalArgumentException e) {
            return null;
        }
        String hostForOrigin = formatHostForUri(canonicalHost);
        int defaultPort = "https".equals(normScheme) ? 443 : 80;
        int effectivePort = (port == -1) ? defaultPort : port;
        if (effectivePort == defaultPort) {
            return normScheme + "://" + hostForOrigin;
        }
        return normScheme + "://" + hostForOrigin + ":" + effectivePort;
    }

    private static String normalizeOrigin(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        try {
            URI u = URI.create(s);
            if (u.getUserInfo() != null || u.getRawUserInfo() != null) {
                return null;
            }
            return canonicalOriginKey(u.getScheme(), u.getHost(), u.getPort());
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static InetAddress parseIpAddress(String host) {
        if (host == null || host.isEmpty()) {
            return null;
        }
        String stripped = host;
        if (stripped.startsWith("[") && stripped.endsWith("]")) {
            stripped = stripped.substring(1, stripped.length() - 1);
        }
        if (stripped.contains(":")) {
            try {
                // Note: InetAddress.ofLiteral parses IPv6 and IPv4-mapped IPv6 literals
                // (e.g., "::ffff:169.254.169.254" -> Inet4Address 169.254.169.254) purely in
                // memory without triggering DNS resolution.
                return InetAddress.ofLiteral(stripped);
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
        return parseAlternativeIpv4(stripped);
    }

    private static InetAddress parseAlternativeIpv4(String host) {
        if (host == null || host.isEmpty()) {
            return null;
        }
        if (host.startsWith("[") && host.endsWith("]")) {
            return null;
        }
        String[] parts = host.split("\\.", -1);
        if (parts.length < 1 || parts.length > 4) {
            return null;
        }
        long[] values = new long[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            if (p.isEmpty()) {
                return null;
            }
            long val;
            try {
                if (p.startsWith("0x") || p.startsWith("0X")) {
                    val = Long.parseLong(p.substring(2), 16);
                } else if (p.length() > 1 && p.startsWith("0")) {
                    val = Long.parseLong(p.substring(1), 8);
                } else {
                    val = Long.parseLong(p, 10);
                }
            } catch (NumberFormatException e) {
                return null;
            }
            if (val < 0) {
                return null;
            }
            values[i] = val;
        }
        long ip;
        switch (parts.length) {
            case 1:
                if (values[0] > 0xFFFFFFFFL) {
                    return null;
                }
                ip = values[0];
                break;
            case 2:
                if (values[0] > 255 || values[1] > 0xFFFFFFL) {
                    return null;
                }
                ip = (values[0] << 24) | values[1];
                break;
            case 3:
                if (values[0] > 255 || values[1] > 255 || values[2] > 0xFFFFL) {
                    return null;
                }
                ip = (values[0] << 24) | (values[1] << 16) | values[2];
                break;
            case 4:
                for (long v : values) {
                    if (v > 255) {
                        return null;
                    }
                }
                ip = (values[0] << 24) | (values[1] << 16) | (values[2] << 8) | values[3];
                break;
            default:
                return null;
        }
        byte[] bytes = new byte[4];
        bytes[0] = (byte) ((ip >> 24) & 0xFF);
        bytes[1] = (byte) ((ip >> 16) & 0xFF);
        bytes[2] = (byte) ((ip >> 8) & 0xFF);
        bytes[3] = (byte) (ip & 0xFF);
        try {
            return InetAddress.getByAddress(bytes);
        } catch (UnknownHostException e) {
            return null;
        }
    }
}
