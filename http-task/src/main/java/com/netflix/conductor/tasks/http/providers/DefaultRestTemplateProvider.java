/*
 * Copyright 2022 Conductor Authors.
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
package com.netflix.conductor.tasks.http.providers;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import org.apache.hc.client5.http.classic.HttpClient;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.cookie.BasicCookieStore;
import org.apache.hc.client5.http.impl.DefaultRedirectStrategy;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.HttpRequest;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.ProtocolException;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import com.netflix.conductor.tasks.http.HttpTask;
import com.netflix.conductor.tasks.http.SsrfProtectionSettings;

/**
 * Provides the {@link RestTemplate} for an HTTP task call. All calls share one pooled {@link
 * HttpClient}; each call's read and connect timeouts are set on its own request.
 */
@Component
public class DefaultRestTemplateProvider implements RestTemplateProvider {

    /** Pool size of the shared client. */
    private static final int MAX_CONNECTIONS = 500;

    private final int defaultReadTimeout;
    private final int defaultConnectTimeout;

    // Built once: a client per call opened a new connection every time, and new converters per
    // call re-scanned the classpath for Jackson modules. The redirect strategy re-applies the
    // SSRF target guard to every Location a 3xx response names: HttpTask only validates the URI
    // it is handed, once, before the first dial, and Apache HttpClient5 otherwise follows a
    // redirect transparently without ever asking that guard about the second address.
    private final HttpClient httpClient;
    private final List<HttpMessageConverter<?>> messageConverters =
            new RestTemplate().getMessageConverters();

    @Autowired
    public DefaultRestTemplateProvider(
            @Value("${conductor.tasks.http.readTimeout:150ms}") Duration readTimeout,
            @Value("${conductor.tasks.http.connectTimeout:100ms}") Duration connectTimeout,
            @Value("${conductor.tasks.http.ssrf-protection.enabled:true}")
                    boolean ssrfProtectionEnabled,
            @Value("${conductor.tasks.http.ssrf-protection.allowed-hosts:}")
                    String ssrfAllowedHostsCsv,
            @Value("${conductor.ai.outbound.allow-private-networks:false}")
                    boolean allowPrivateAiOrigins,
            @Value("${conductor.ai.outbound.allowed-origins:}") String allowedAiOriginsCsv,
            Environment environment) {
        this.defaultReadTimeout = (int) readTimeout.toMillis();
        this.defaultConnectTimeout = (int) connectTimeout.toMillis();
        this.httpClient =
                buildHttpClient(
                        new SsrfProtectionSettings(
                                ssrfProtectionEnabled,
                                ssrfAllowedHostsCsv,
                                allowPrivateAiOrigins,
                                allowedAiOriginsCsv,
                                SsrfProtectionSettings.resolveAllowedAiOrigins(environment)));
    }

    /**
     * Preserves the direct-construction API for callers that provide a comma-separated AI origin
     * list themselves. Spring uses the binder-aware constructor above so indexed properties work
     * too.
     */
    public DefaultRestTemplateProvider(
            Duration readTimeout,
            Duration connectTimeout,
            boolean ssrfProtectionEnabled,
            String ssrfAllowedHostsCsv,
            boolean allowPrivateAiOrigins,
            String allowedAiOriginsCsv) {
        this(
                readTimeout,
                connectTimeout,
                new SsrfProtectionSettings(
                        ssrfProtectionEnabled,
                        ssrfAllowedHostsCsv,
                        allowPrivateAiOrigins,
                        allowedAiOriginsCsv));
    }

    public DefaultRestTemplateProvider(
            Duration readTimeout,
            Duration connectTimeout,
            @Value("${conductor.tasks.http.ssrf-protection.enabled:true}")
                    boolean ssrfProtectionEnabled,
            @Value("${conductor.tasks.http.ssrf-protection.allowed-hosts:}")
                    String ssrfAllowedHostsCsv) {
        this(
                readTimeout,
                connectTimeout,
                SsrfProtectionSettings.withDirectAllowlist(
                        ssrfProtectionEnabled, ssrfAllowedHostsCsv));
    }

    private DefaultRestTemplateProvider(
            Duration readTimeout,
            Duration connectTimeout,
            SsrfProtectionSettings ssrfProtectionSettings) {
        this.defaultReadTimeout = (int) readTimeout.toMillis();
        this.defaultConnectTimeout = (int) connectTimeout.toMillis();
        this.httpClient = buildHttpClient(ssrfProtectionSettings);
    }

    /** Test-visible: SSRF protection enabled, no allowlisted hosts. */
    public DefaultRestTemplateProvider(Duration readTimeout, Duration connectTimeout) {
        this(readTimeout, connectTimeout, SsrfProtectionSettings.defaults());
    }

    private static HttpClient buildHttpClient(SsrfProtectionSettings ssrfProtectionSettings) {
        HttpClientBuilder builder =
                HttpClients.custom()
                        .setConnectionManager(
                                PoolingHttpClientConnectionManagerBuilder.create()
                                        .setMaxConnTotal(MAX_CONNECTIONS)
                                        .setMaxConnPerRoute(MAX_CONNECTIONS)
                                        .build())
                        .evictIdleConnections(TimeValue.ofSeconds(30));
        if (ssrfProtectionSettings.isEnabled()) {
            builder.setRedirectStrategy(new SsrfGuardedRedirectStrategy(ssrfProtectionSettings));
        }
        return builder.build();
    }

    /**
     * Validates the Location of every redirect the shared client is about to follow, using the same
     * disallowed-address rules as {@code HttpTask.rejectInternalTarget}: loopback, any-local,
     * link-local (incl. 169.254.169.254 / fd00:ec2::254 cloud metadata), site-local, multicast and
     * IPv6 unique-local (fc00::/7) addresses are rejected unless the host is explicitly
     * allowlisted. Resolves the host once and checks every returned address, so a split DNS answer
     * cannot slip a redirect past the guard.
     */
    private static final class SsrfGuardedRedirectStrategy extends DefaultRedirectStrategy {

        private final SsrfProtectionSettings ssrfProtectionSettings;

        private SsrfGuardedRedirectStrategy(SsrfProtectionSettings ssrfProtectionSettings) {
            this.ssrfProtectionSettings = ssrfProtectionSettings;
        }

        @Override
        public URI getLocationURI(HttpRequest request, HttpResponse response, HttpContext context)
                throws HttpException {
            URI uri = super.getLocationURI(request, response, context);
            try {
                ssrfProtectionSettings.rejectInternalTarget(uri);
            } catch (IllegalArgumentException e) {
                throw new ProtocolException(e.getMessage(), e);
            }
            return uri;
        }
    }

    @Override
    public @NonNull RestTemplate getRestTemplate(@NonNull HttpTask.Input input) {
        Timeout readTimeout =
                Timeout.ofMilliseconds(
                        Optional.ofNullable(input.getReadTimeOut()).orElse(defaultReadTimeout));
        Timeout connectTimeout =
                Timeout.ofMilliseconds(
                        Optional.ofNullable(input.getConnectionTimeOut())
                                .orElse(defaultConnectTimeout));
        HttpComponentsClientHttpRequestFactory requestFactory =
                new HttpComponentsClientHttpRequestFactory(httpClient) {
                    @Override
                    protected RequestConfig mergeRequestConfig(RequestConfig clientConfig) {
                        // HttpClient applies both per request, also on a pooled connection. The
                        // request's connect timeout is deprecated in favor of the connection
                        // manager's, which is one value for the whole pool; it is still honored.
                        return RequestConfig.copy(clientConfig)
                                .setConnectTimeout(connectTimeout)
                                .setResponseTimeout(readTimeout)
                                .build();
                    }
                };
        // Each call owns its cookies, also across redirects within that call, so a cookie one
        // workflow's call receives is never sent on another's. The client and its connection pool
        // stay shared.
        requestFactory.setHttpContextFactory(
                (method, uri) -> {
                    HttpClientContext context = HttpClientContext.create();
                    context.setCookieStore(new BasicCookieStore());
                    return context;
                });
        RestTemplate restTemplate = new RestTemplate(messageConverters);
        restTemplate.setRequestFactory(requestFactory);
        return restTemplate;
    }
}
