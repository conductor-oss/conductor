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
package com.netflix.conductor.tasks.http;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

/**
 * Immutable SSRF policy shared by the HTTP task's first request and redirect client.
 *
 * <p>The HTTP task's own host allowlist remains authoritative. AI outbound origins are narrower:
 * they permit private addresses only when private-network access is enabled, match the request's
 * exact origin, and never permit a cloud metadata address.
 */
public final class SsrfProtectionSettings {

    private static final String AI_ALLOWED_ORIGINS_PROPERTY =
            "conductor.ai.outbound.allowed-origins";

    private final boolean enabled;
    private final Set<String> allowedHosts;
    private final boolean allowPrivateAiOrigins;
    private final Set<Origin> allowedAiOrigins;

    public SsrfProtectionSettings(
            boolean enabled,
            String allowedHostsCsv,
            boolean allowPrivateAiOrigins,
            String allowedAiOriginsCsv) {
        this(
                enabled,
                allowedHostsCsv,
                allowPrivateAiOrigins,
                allowedAiOriginsCsv,
                Collections.emptyList());
    }

    /**
     * Builds the policy from the direct property value plus any list entries resolved by Spring
     * Boot's relaxed binder.
     *
     * <p>Spring accepts both a comma-separated property and indexed entries such as {@code
     * conductor.ai.outbound.allowed-origins[0]}. The playback launcher uses the first form, while
     * integration clients already use the latter. Accepting both avoids making the safety exception
     * depend on how an operator supplied the same configuration.
     */
    public SsrfProtectionSettings(
            boolean enabled,
            String allowedHostsCsv,
            boolean allowPrivateAiOrigins,
            String allowedAiOriginsCsv,
            Collection<String> boundAiOrigins) {
        this(
                enabled,
                parseAllowedHosts(allowedHostsCsv),
                allowPrivateAiOrigins,
                parseAllowedOrigins(allowedAiOriginsCsv, boundAiOrigins));
    }

    public SsrfProtectionSettings(boolean enabled, Set<String> allowedHosts) {
        this(enabled, normalizeHosts(allowedHosts), false, Collections.emptySet());
    }

    public static SsrfProtectionSettings withDirectAllowlist(
            boolean enabled, String allowedHostsCsv) {
        return new SsrfProtectionSettings(enabled, allowedHostsCsv, false, "");
    }

    public static SsrfProtectionSettings defaults() {
        return new SsrfProtectionSettings(true, "", false, "");
    }

    /** Resolves both supported Spring Boot representations of the configured outbound origins. */
    public static List<String> resolveAllowedAiOrigins(Environment environment) {
        return Binder.get(environment)
                .bind(AI_ALLOWED_ORIGINS_PROPERTY, Bindable.listOf(String.class))
                .orElseGet(List::of);
    }

    private SsrfProtectionSettings(
            boolean enabled,
            Set<String> allowedHosts,
            boolean allowPrivateAiOrigins,
            Collection<Origin> allowedAiOrigins) {
        this.enabled = enabled;
        this.allowedHosts = Set.copyOf(allowedHosts);
        this.allowPrivateAiOrigins = allowPrivateAiOrigins;
        this.allowedAiOrigins = Set.copyOf(allowedAiOrigins);
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** Rejects internal targets that neither explicit outbound policy permits. */
    public void rejectInternalTarget(URI uri) {
        if (!enabled) {
            return;
        }
        String host = uri.getHost();
        if (host == null) {
            throw new IllegalArgumentException("blocked internal address: no host in URI " + uri);
        }

        // Preserve the pre-existing HTTP-task contract: its direct host allowlist is a complete
        // exemption. The AI-origin exemption below is deliberately more restrictive.
        if (allowedHosts.contains(host.toLowerCase(Locale.ROOT))) {
            return;
        }

        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException(
                    "blocked internal address: cannot resolve host " + host, e);
        }

        boolean aiOriginMayUsePrivateAddress =
                allowPrivateAiOrigins && allowedAiOrigins.contains(Origin.from(uri));
        for (InetAddress address : addresses) {
            // An AI playback origin must never turn access to an infrastructure credential
            // endpoint into an allowed request, even when private-network access is enabled.
            if (isCloudMetadataAddress(address)) {
                throw blocked(host, address);
            }
            if (isDisallowedAddress(address) && !aiOriginMayUsePrivateAddress) {
                throw blocked(host, address);
            }
        }
    }

    private static IllegalArgumentException blocked(String host, InetAddress address) {
        return new IllegalArgumentException(
                "blocked internal address: " + host + " resolves to " + address.getHostAddress());
    }

    private static Set<String> parseAllowedHosts(String csv) {
        if (csv == null || csv.isBlank()) {
            return Collections.emptySet();
        }
        Set<String> hosts = new HashSet<>();
        for (String host : csv.split(",")) {
            String trimmed = host.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                hosts.add(trimmed);
            }
        }
        return hosts;
    }

    private static Set<String> normalizeHosts(Set<String> hosts) {
        if (hosts == null || hosts.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> normalized = new HashSet<>();
        for (String host : hosts) {
            if (host != null && !host.isBlank()) {
                normalized.add(host.trim().toLowerCase(Locale.ROOT));
            }
        }
        return normalized;
    }

    private static Set<Origin> parseAllowedOrigins(
            String directOriginsCsv, Collection<String> boundAiOrigins) {
        Set<Origin> origins = new HashSet<>();
        addOrigins(origins, directOriginsCsv);
        if (boundAiOrigins != null) {
            for (String configuredOrigin : boundAiOrigins) {
                addOrigins(origins, configuredOrigin);
            }
        }
        return origins;
    }

    private static void addOrigins(Set<Origin> origins, String originsCsv) {
        if (originsCsv == null || originsCsv.isBlank()) {
            return;
        }
        for (String configuredOrigin : originsCsv.split(",")) {
            Origin origin = Origin.parse(configuredOrigin);
            if (origin != null) {
                origins.add(origin);
            }
        }
    }

    private static boolean isDisallowedAddress(InetAddress address) {
        if (address.isLoopbackAddress()
                || address.isAnyLocalAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        return bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc;
    }

    private static boolean isCloudMetadataAddress(InetAddress address) {
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            return (bytes[0] & 0xff) == 169
                    && (bytes[1] & 0xff) == 254
                    && (bytes[2] & 0xff) == 169
                    && (bytes[3] & 0xff) == 254;
        }
        if (bytes.length != 16
                || (bytes[0] & 0xff) != 0xfd
                || bytes[1] != 0
                || (bytes[2] & 0xff) != 0x0e
                || (bytes[3] & 0xff) != 0xc2
                || (bytes[14] & 0xff) != 0x02
                || (bytes[15] & 0xff) != 0x54) {
            return false;
        }
        for (int i = 4; i < 14; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return true;
    }

    private record Origin(String scheme, String host, int port) {

        private static Origin parse(String configuredOrigin) {
            if (configuredOrigin == null || configuredOrigin.isBlank()) {
                return null;
            }
            try {
                URI uri = URI.create(configuredOrigin.trim());
                if (uri.getUserInfo() != null
                        || uri.getQuery() != null
                        || uri.getFragment() != null
                        || (uri.getPath() != null
                                && !uri.getPath().isEmpty()
                                && !"/".equals(uri.getPath()))) {
                    return null;
                }
                return from(uri);
            } catch (IllegalArgumentException e) {
                // Invalid entries grant no access; another valid configured origin may still match.
                return null;
            }
        }

        private static Origin from(URI uri) {
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) {
                return null;
            }
            scheme = scheme.toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return null;
            }
            int port = uri.getPort();
            if (port == -1) {
                port = "https".equals(scheme) ? 443 : 80;
            }
            return new Origin(scheme, host.toLowerCase(Locale.ROOT), port);
        }

        private Origin {
            Objects.requireNonNull(scheme, "scheme");
            Objects.requireNonNull(host, "host");
        }
    }
}
