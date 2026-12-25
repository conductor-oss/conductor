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

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.apache.hc.client5.http.classic.ExecChain;
import org.apache.hc.client5.http.classic.HttpClient;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.cookie.BasicCookieStore;
import org.apache.hc.client5.http.impl.ChainElement;
import org.apache.hc.client5.http.impl.DefaultRedirectStrategy;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.HttpRequest;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.lang.NonNull;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import com.netflix.conductor.tasks.http.HttpTask;
import com.netflix.conductor.tasks.http.HttpTaskUrlValidator;

/**
 * Provides the {@link RestTemplate} for an HTTP task call. All calls share one pooled {@link
 * HttpClient}; each call's read and connect timeouts are set on its own request. Enforces SSRF URL
 * and DNS validation on outbound requests and redirects.
 */
@Component
public class DefaultRestTemplateProvider implements RestTemplateProvider {

    /** Pool size of the shared client. */
    private static final int MAX_CONNECTIONS = 500;

    private final int defaultReadTimeout;
    private final int defaultConnectTimeout;
    private final HttpTaskUrlValidator urlValidator;
    private final HttpClient httpClient;
    private final List<HttpMessageConverter<?>> messageConverters =
            new RestTemplate().getMessageConverters();

    @Autowired
    public DefaultRestTemplateProvider(
            @Value("${conductor.tasks.http.readTimeout:150ms}") Duration readTimeout,
            @Value("${conductor.tasks.http.connectTimeout:100ms}") Duration connectTimeout,
            @Nullable Environment environment) {
        this(readTimeout, connectTimeout, HttpTaskUrlValidator.fromEnvironment(environment));
    }

    public DefaultRestTemplateProvider(Duration readTimeout, Duration connectTimeout) {
        this(readTimeout, connectTimeout, HttpTaskUrlValidator.defaultPolicy());
    }

    public DefaultRestTemplateProvider(
            Duration readTimeout, Duration connectTimeout, HttpTaskUrlValidator urlValidator) {
        this.defaultReadTimeout = (int) readTimeout.toMillis();
        this.defaultConnectTimeout = (int) connectTimeout.toMillis();
        this.urlValidator =
                urlValidator != null ? urlValidator : HttpTaskUrlValidator.defaultPolicy();
        DnsResolver dnsResolver =
                new DnsResolver() {
                    @Override
                    public InetAddress[] resolve(String host) throws UnknownHostException {
                        InetAddress[] addresses = SystemDefaultDnsResolver.INSTANCE.resolve(host);
                        DefaultRestTemplateProvider.this.urlValidator.validateResolvedAddresses(
                                host, addresses);
                        return addresses;
                    }

                    @Override
                    public String resolveCanonicalHostname(String host)
                            throws UnknownHostException {
                        return SystemDefaultDnsResolver.INSTANCE.resolveCanonicalHostname(host);
                    }
                };
        this.httpClient =
                HttpClients.custom()
                        .setConnectionManager(
                                PoolingHttpClientConnectionManagerBuilder.create()
                                        .setDnsResolver(dnsResolver)
                                        .setMaxConnTotal(MAX_CONNECTIONS)
                                        .setMaxConnPerRoute(MAX_CONNECTIONS)
                                        .build())
                        .setRedirectStrategy(
                                new DefaultRedirectStrategy() {
                                    @Override
                                    public URI getLocationURI(
                                            HttpRequest request,
                                            org.apache.hc.core5.http.HttpResponse response,
                                            HttpContext context)
                                            throws HttpException {
                                        URI location =
                                                super.getLocationURI(request, response, context);
                                        return DefaultRestTemplateProvider.this.urlValidator
                                                .validateAndSanitize(location);
                                    }
                                })
                        // Scope each outbound hop (initial request and every 30x redirect target)
                        // after REDIRECT so DnsResolver validates resolved IPs against the exact
                        // hop scheme, host, and port rather than a previous hop or bare hostname.
                        .addExecInterceptorAfter(
                                ChainElement.REDIRECT.name(),
                                "ssrfOriginScope",
                                (request, scope, chain) -> {
                                    URI hopUri = resolveHopUri(request, scope);
                                    URI validatedHopUri =
                                            DefaultRestTemplateProvider.this.urlValidator
                                                    .validateAndSanitize(hopUri);
                                    try (HttpTaskUrlValidator.OriginScope ignored =
                                            DefaultRestTemplateProvider.this.urlValidator
                                                    .openOriginScope(
                                                            validatedHopUri.getScheme(),
                                                            validatedHopUri.getHost(),
                                                            validatedHopUri.getPort())) {
                                        return chain.proceed(request, scope);
                                    }
                                })
                        .evictIdleConnections(TimeValue.ofSeconds(30))
                        .build();
    }

    private static URI resolveHopUri(ClassicHttpRequest request, ExecChain.Scope scope) {
        URI requestUri;
        try {
            requestUri = request.getUri();
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(
                    "Blocked SSRF target: invalid URI: " + e.getMessage(), e);
        }
        if (requestUri != null && requestUri.isAbsolute() && requestUri.getHost() != null) {
            return requestUri;
        }
        HttpHost targetHost =
                scope != null && scope.route != null ? scope.route.getTargetHost() : null;
        if (targetHost == null) {
            throw new IllegalArgumentException("Blocked SSRF target: missing target host");
        }
        String host = targetHost.getHostName();
        String uriHost =
                host != null && host.contains(":") && !host.startsWith("[")
                        ? "[" + host + "]"
                        : host;
        String scheme = targetHost.getSchemeName();
        int port = targetHost.getPort();
        String authority = port == -1 ? uriHost : uriHost + ":" + port;
        String rawPath = requestUri != null ? requestUri.getRawPath() : null;
        String rawQuery = requestUri != null ? requestUri.getRawQuery() : null;
        StringBuilder sb = new StringBuilder();
        sb.append(scheme).append("://").append(authority);
        if (rawPath != null && !rawPath.isEmpty()) {
            if (!rawPath.startsWith("/")) {
                sb.append('/');
            }
            sb.append(rawPath);
        }
        if (rawQuery != null) {
            sb.append('?').append(rawQuery);
        }
        return URI.create(sb.toString());
    }

    public HttpTaskUrlValidator getUrlValidator() {
        return urlValidator;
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
