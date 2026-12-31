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
package com.netflix.conductor.contribs.queue.amqp.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.netflix.conductor.contribs.queue.amqp.config.AMQPEventQueueProperties;

import com.rabbitmq.client.ConnectionFactory;

/** Configures TLS on RabbitMQ {@link ConnectionFactory} instances for AMQP event queues. */
public final class AMQPTlsSupport {

    private static final Logger LOGGER = LoggerFactory.getLogger(AMQPTlsSupport.class);
    private static final String CLASSPATH_PREFIX = "classpath:";

    private AMQPTlsSupport() {}

    /**
     * Applies TLS settings from {@code properties} onto {@code factory} when {@code useSslProtocol}
     * is enabled.
     *
     * <p>By default, verifies the broker certificate against the configured truststore (or the JVM
     * default truststore when unset), enables hostname verification, and optionally loads a client
     * keystore for mutual TLS. The legacy trust-all path is used only when {@code
     * trustAllCertificates} is explicitly enabled.
     */
    public static void configureSsl(
            ConnectionFactory factory, AMQPEventQueueProperties properties) {
        if (!properties.isUseSslProtocol()) {
            return;
        }

        if (properties.isTrustAllCertificates()) {
            LOGGER.warn(
                    "AMQP TLS certificate and hostname verification are disabled "
                            + "(conductor.event-queues.amqp.trustAllCertificates=true); "
                            + "use only in dev/test environments");
            try {
                SSLContext trustAllContext = SSLContext.getInstance("TLS");
                trustAllContext.init(null, new TrustManager[] {TRUST_ALL_MANAGER}, null);
                applySslContext(factory, trustAllContext, false);
            } catch (GeneralSecurityException e) {
                throw new IllegalArgumentException("Failed to configure trust-all AMQP TLS", e);
            }
            return;
        }

        try {
            TrustManager[] trustManagers = buildTrustManagers(properties);
            KeyManager[] keyManagers = buildKeyManagers(properties);
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(keyManagers, trustManagers, null);
            applySslContext(factory, sslContext, properties.isVerifyHostname());
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalArgumentException("Failed to configure AMQP TLS", e);
        }
    }

    private static void applySslContext(
            ConnectionFactory factory, SSLContext sslContext, boolean verifyHostname) {
        if (verifyHostname) {
            factory.useSslProtocol(sslContext);
        } else {
            factory.setSslContextFactory(name -> sslContext);
            factory.setSocketFactory(sslContext.getSocketFactory());
            factory.setSocketConfigurator(
                    socket -> {
                        if (socket instanceof SSLSocket sslSocket) {
                            SSLParameters params = sslSocket.getSSLParameters();
                            params.setEndpointIdentificationAlgorithm(null);
                            sslSocket.setSSLParameters(params);
                        }
                    });
        }
    }

    private static final TrustManager TRUST_ALL_MANAGER =
            new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) {}

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) {}

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            };

    private static TrustManager[] buildTrustManagers(AMQPEventQueueProperties properties)
            throws IOException, GeneralSecurityException {
        TrustManagerFactory tmf =
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        if (StringUtils.isNotBlank(properties.getTrustStorePath())) {
            KeyStore trustStore =
                    loadKeyStore(
                            properties.getTrustStorePath(),
                            properties.getTrustStoreType(),
                            properties.getTrustStorePassword());
            tmf.init(trustStore);
        } else {
            tmf.init((KeyStore) null);
        }
        return tmf.getTrustManagers();
    }

    private static KeyManager[] buildKeyManagers(AMQPEventQueueProperties properties)
            throws IOException, GeneralSecurityException {
        if (StringUtils.isBlank(properties.getKeyStorePath())) {
            return null;
        }
        KeyStore keyStore =
                loadKeyStore(
                        properties.getKeyStorePath(),
                        properties.getKeyStoreType(),
                        properties.getKeyStorePassword());
        String effectiveKeyPassword =
                properties.getKeyPassword() != null
                        ? properties.getKeyPassword()
                        : properties.getKeyStorePassword();
        KeyManagerFactory kmf =
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, toPasswordChars(effectiveKeyPassword));
        return kmf.getKeyManagers();
    }

    private static KeyStore loadKeyStore(String location, String type, String password)
            throws IOException, GeneralSecurityException {
        String storeType = StringUtils.isNotBlank(type) ? type.trim() : KeyStore.getDefaultType();
        KeyStore keyStore = KeyStore.getInstance(storeType);
        try (InputStream is = openStoreStream(location.trim())) {
            keyStore.load(is, toPasswordChars(password));
        }
        return keyStore;
    }

    private static InputStream openStoreStream(String location) throws IOException {
        if (location.startsWith(CLASSPATH_PREFIX)) {
            String resourcePath = location.substring(CLASSPATH_PREFIX.length());
            if (resourcePath.startsWith("/")) {
                resourcePath = resourcePath.substring(1);
            }
            InputStream stream =
                    Thread.currentThread()
                            .getContextClassLoader()
                            .getResourceAsStream(resourcePath);
            if (stream == null) {
                throw new IOException("Classpath keystore/truststore not found: " + location);
            }
            return stream;
        }
        return Files.newInputStream(Path.of(location));
    }

    private static char[] toPasswordChars(String password) {
        return password != null ? password.toCharArray() : null;
    }
}
