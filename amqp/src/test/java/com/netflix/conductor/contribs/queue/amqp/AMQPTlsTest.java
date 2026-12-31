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
package com.netflix.conductor.contribs.queue.amqp;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.netflix.conductor.contribs.queue.amqp.config.AMQPEventQueueProperties;

import com.rabbitmq.client.ConnectionFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies AMQP TLS defaults (certificate + hostname verification), custom truststores, mutual TLS
 * keystores, and the explicit dev/test {@code trustAllCertificates} opt-in against real PKCS12
 * keystores and {@link SSLServerSocket} handshakes.
 */
public class AMQPTlsTest {

    private static final String STORE_PASSWORD = "changeit";
    private static final String KEY_PASSWORD = "keypass";

    @TempDir static Path tempDir;

    private static Path serverKeyStore;
    private static Path serverTrustStore;
    private static Path clientTrustStore;
    private static Path clientKeyStore;

    @BeforeAll
    static void generateCertificates() throws Exception {
        serverKeyStore = tempDir.resolve("server-keystore.p12");
        serverTrustStore = tempDir.resolve("server-truststore.p12");
        clientTrustStore = tempDir.resolve("client-truststore.p12");
        clientKeyStore = tempDir.resolve("client-keystore.p12");

        Path serverCert = tempDir.resolve("server.cer");
        Path clientCert = tempDir.resolve("client.cer");

        runKeytool(
                "-genkeypair",
                "-alias",
                "broker",
                "-keyalg",
                "RSA",
                "-keysize",
                "2048",
                "-validity",
                "2",
                "-dname",
                "CN=localhost",
                "-ext",
                "SAN=dns:localhost",
                "-storetype",
                "PKCS12",
                "-keystore",
                serverKeyStore.toString(),
                "-storepass",
                STORE_PASSWORD,
                "-keypass",
                STORE_PASSWORD);

        runKeytool(
                "-exportcert",
                "-alias",
                "broker",
                "-keystore",
                serverKeyStore.toString(),
                "-storepass",
                STORE_PASSWORD,
                "-file",
                serverCert.toString(),
                "-rfc");

        runKeytool(
                "-importcert",
                "-noprompt",
                "-alias",
                "broker",
                "-file",
                serverCert.toString(),
                "-storetype",
                "PKCS12",
                "-keystore",
                clientTrustStore.toString(),
                "-storepass",
                STORE_PASSWORD);

        runKeytool(
                "-genkeypair",
                "-alias",
                "client",
                "-keyalg",
                "RSA",
                "-keysize",
                "2048",
                "-validity",
                "2",
                "-dname",
                "CN=conductor-client",
                "-storetype",
                "JKS",
                "-keystore",
                clientKeyStore.toString(),
                "-storepass",
                STORE_PASSWORD,
                "-keypass",
                KEY_PASSWORD);

        runKeytool(
                "-exportcert",
                "-alias",
                "client",
                "-keystore",
                clientKeyStore.toString(),
                "-storepass",
                STORE_PASSWORD,
                "-file",
                clientCert.toString(),
                "-rfc");

        runKeytool(
                "-importcert",
                "-noprompt",
                "-alias",
                "client",
                "-file",
                clientCert.toString(),
                "-storetype",
                "PKCS12",
                "-keystore",
                serverTrustStore.toString(),
                "-storepass",
                STORE_PASSWORD);
    }

    @Test
    void sslDisabledLeavesPlainConnectionFactory() throws Exception {
        AMQPEventQueueProperties properties = baseProperties();
        properties.setUseSslProtocol(false);

        ConnectionFactory factory = buildFactory(properties);
        assertFalse(factory.isSSL());
    }

    @Test
    void sslEnabledByDefaultRejectsUntrustedBrokerCertificate() throws Exception {
        AMQPEventQueueProperties properties = baseProperties();
        properties.setUseSslProtocol(true);

        ConnectionFactory factory = buildFactory(properties);
        assertTrue(factory.isSSL());

        try (SSLServerSocket server = startTlsServer(false)) {
            CompletableFuture<Void> serverFuture = acceptSingleHandshake(server, false);
            assertThrows(
                    SSLHandshakeException.class,
                    () -> performClientHandshake(factory, "localhost", server.getLocalPort()));
            serverFuture.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void customTrustStoreVerifiesBrokerCertificateAndHostname() throws Exception {
        AMQPEventQueueProperties properties = baseProperties();
        properties.setUseSslProtocol(true);
        properties.setTrustStorePath(clientTrustStore.toString());
        properties.setTrustStorePassword(STORE_PASSWORD);
        properties.setTrustStoreType("PKCS12");

        ConnectionFactory factory = buildFactory(properties);

        try (SSLServerSocket server = startTlsServer(false)) {
            CompletableFuture<Void> serverFuture = acceptSingleHandshake(server, false);
            performClientHandshake(factory, "localhost", server.getLocalPort());
            serverFuture.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void hostnameVerificationRejectsMismatchedIpUnlessDisabled() throws Exception {
        AMQPEventQueueProperties strictProps = baseProperties();
        strictProps.setUseSslProtocol(true);
        strictProps.setTrustStorePath(clientTrustStore.toString());
        strictProps.setTrustStorePassword(STORE_PASSWORD);

        ConnectionFactory strictFactory = buildFactory(strictProps);

        try (SSLServerSocket server = startTlsServer(false)) {
            CompletableFuture<Void> serverFuture = acceptSingleHandshake(server, false);
            assertThrows(
                    SSLHandshakeException.class,
                    () ->
                            performClientHandshake(
                                    strictFactory, "127.0.0.1", server.getLocalPort()));
            serverFuture.get(5, TimeUnit.SECONDS);
        }

        AMQPEventQueueProperties noHostVerifyProps = baseProperties();
        noHostVerifyProps.setUseSslProtocol(true);
        noHostVerifyProps.setVerifyHostname(false);
        noHostVerifyProps.setTrustStorePath(clientTrustStore.toString());
        noHostVerifyProps.setTrustStorePassword(STORE_PASSWORD);

        ConnectionFactory noHostVerifyFactory = buildFactory(noHostVerifyProps);

        try (SSLServerSocket server = startTlsServer(false)) {
            CompletableFuture<Void> serverFuture = acceptSingleHandshake(server, false);
            performClientHandshake(noHostVerifyFactory, "127.0.0.1", server.getLocalPort());
            serverFuture.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void mutualTlsRequiresAndUsesClientKeyStore() throws Exception {
        AMQPEventQueueProperties noClientCert = baseProperties();
        noClientCert.setUseSslProtocol(true);
        noClientCert.setTrustStorePath(clientTrustStore.toString());
        noClientCert.setTrustStorePassword(STORE_PASSWORD);

        ConnectionFactory noClientFactory = buildFactory(noClientCert);

        try (SSLServerSocket server = startTlsServer(true)) {
            CompletableFuture<Void> serverFuture = acceptSingleHandshake(server, true);
            assertThrows(
                    IOException.class,
                    () ->
                            performClientHandshake(
                                    noClientFactory, "localhost", server.getLocalPort()));
            serverFuture.get(5, TimeUnit.SECONDS);
        }

        AMQPEventQueueProperties mtlsProps = baseProperties();
        mtlsProps.setUseSslProtocol(true);
        mtlsProps.setTrustStorePath(clientTrustStore.toString());
        mtlsProps.setTrustStorePassword(STORE_PASSWORD);
        mtlsProps.setKeyStorePath(clientKeyStore.toString());
        mtlsProps.setKeyStorePassword(STORE_PASSWORD);
        mtlsProps.setKeyPassword(KEY_PASSWORD);
        mtlsProps.setKeyStoreType("JKS");

        ConnectionFactory mtlsFactory = buildFactory(mtlsProps);

        try (SSLServerSocket server = startTlsServer(true)) {
            CompletableFuture<Void> serverFuture = acceptSingleHandshake(server, true);
            performClientHandshake(mtlsFactory, "localhost", server.getLocalPort());
            serverFuture.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void trustAllCertificatesOptInBypassesCertificateAndHostnameChecks() throws Exception {
        AMQPEventQueueProperties properties = baseProperties();
        properties.setUseSslProtocol(true);
        properties.setTrustAllCertificates(true);

        ConnectionFactory factory = buildFactory(properties);
        assertTrue(factory.isSSL());

        try (SSLServerSocket server = startTlsServer(false)) {
            CompletableFuture<Void> serverFuture = acceptSingleHandshake(server, false);
            performClientHandshake(factory, "127.0.0.1", server.getLocalPort());
            serverFuture.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void missingTrustStoreOrKeyStoreFailsFast() {
        AMQPEventQueueProperties badTrust = baseProperties();
        badTrust.setUseSslProtocol(true);
        badTrust.setTrustStorePath(tempDir.resolve("missing-truststore.p12").toString());

        assertThrows(
                IllegalArgumentException.class, () -> new AMQPObservableQueue.Builder(badTrust));

        AMQPEventQueueProperties badKey = baseProperties();
        badKey.setUseSslProtocol(true);
        badKey.setTrustStorePath(clientTrustStore.toString());
        badKey.setTrustStorePassword(STORE_PASSWORD);
        badKey.setKeyStorePath(tempDir.resolve("missing-keystore.p12").toString());

        assertThrows(IllegalArgumentException.class, () -> new AMQPObservableQueue.Builder(badKey));
    }

    private static AMQPEventQueueProperties baseProperties() {
        AMQPEventQueueProperties properties = new AMQPEventQueueProperties();
        properties.setHosts("localhost");
        properties.setPort(5671);
        return properties;
    }

    private static ConnectionFactory buildFactory(AMQPEventQueueProperties properties)
            throws Exception {
        AMQPObservableQueue.Builder builder = new AMQPObservableQueue.Builder(properties);
        Field factoryField = AMQPObservableQueue.Builder.class.getDeclaredField("factory");
        factoryField.setAccessible(true);
        return (ConnectionFactory) factoryField.get(builder);
    }

    private static void performClientHandshake(ConnectionFactory factory, String host, int port)
            throws IOException {
        try (SSLSocket socket = (SSLSocket) factory.getSocketFactory().createSocket(host, port)) {
            if (factory.getSocketConfigurator() != null) {
                factory.getSocketConfigurator().configure(socket);
            }
            socket.startHandshake();
            assertNotNull(socket.getSession().getCipherSuite());
            // Exchange 1 byte so TLS 1.3 post-handshake server alerts (e.g. bad_certificate)
            // are observed by the client socket before closing.
            socket.getOutputStream().write(1);
            socket.getOutputStream().flush();
            socket.getInputStream().read();
        }
    }

    private static SSLServerSocket startTlsServer(boolean needClientAuth) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream is = Files.newInputStream(serverKeyStore)) {
            ks.load(is, STORE_PASSWORD.toCharArray());
        }
        KeyManagerFactory kmf =
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, STORE_PASSWORD.toCharArray());

        KeyStore ts = KeyStore.getInstance("PKCS12");
        try (InputStream is = Files.newInputStream(serverTrustStore)) {
            ts.load(is, STORE_PASSWORD.toCharArray());
        }
        TrustManagerFactory tmf =
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ts);

        SSLContext serverContext = SSLContext.getInstance("TLS");
        serverContext.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);

        SSLServerSocket serverSocket =
                (SSLServerSocket) serverContext.getServerSocketFactory().createServerSocket(0);
        serverSocket.setNeedClientAuth(needClientAuth);
        return serverSocket;
    }

    private static CompletableFuture<Void> acceptSingleHandshake(
            SSLServerSocket serverSocket, boolean expectClientCert) {
        return CompletableFuture.runAsync(
                () -> {
                    try (SSLSocket client = (SSLSocket) serverSocket.accept()) {
                        client.startHandshake();
                        if (expectClientCert) {
                            assertEquals(1, client.getSession().getPeerCertificates().length);
                        }
                        client.getInputStream().read();
                        client.getOutputStream().write(1);
                        client.getOutputStream().flush();
                    } catch (IOException ignored) {
                        // Expected on negative handshake tests (untrusted cert / missing mTLS
                        // cert).
                    }
                });
    }

    private static void runKeytool(String... args) throws Exception {
        Path keytoolPath = Path.of(System.getProperty("java.home"), "bin", "keytool");
        List<String> command = new ArrayList<>();
        command.add(keytoolPath.toString());
        command.addAll(Arrays.asList(args));

        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new IllegalStateException("keytool failed (" + exitCode + "): " + output);
        }
    }
}
