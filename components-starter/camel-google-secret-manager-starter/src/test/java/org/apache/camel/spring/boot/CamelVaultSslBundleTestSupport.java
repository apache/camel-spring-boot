/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.camel.spring.boot;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSocket;

import org.apache.camel.CamelContext;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.spi.PropertiesFunction;
import org.apache.camel.spi.SecretRotationAware;
import org.apache.camel.support.DefaultContextReloadStrategy;
import org.apache.camel.support.SimpleRegistry;
import org.springframework.boot.autoconfigure.ssl.PemSslBundleProperties;
import org.springframework.boot.autoconfigure.ssl.PropertiesSslBundle;
import org.springframework.boot.autoconfigure.ssl.SslProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.DefaultResourceLoader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/** Shared provider-test assertions. The provider client itself is supplied by each provider test. */
final class CamelVaultSslBundleTestSupport {

    private static final String CERTIFICATE_PROPERTY = "spring.ssl.bundle.pem.partner.keystore.certificate";
    private static final String PRIVATE_KEY_PROPERTY = "spring.ssl.bundle.pem.partner.keystore.private-key";
    private static final String TRUST_CERTIFICATE_PROPERTY = "spring.ssl.bundle.pem.partner.truststore.certificate";

    private CamelVaultSslBundleTestSupport() {
    }

    static void assertSslBundleRefresh(
            String certificatePlaceholder,
            String privateKeyPlaceholder,
            PropertiesFunction delegate,
            Runnable invalidRotateSecret,
            Runnable mismatchedRotateSecret,
            Runnable rotateSecret,
            Supplier<Set<String>> trackedSecrets) throws Exception {
        String certificateA = readFixture("certificate-a.pem");
        String privateKeyA = readFixture("private-key-a.pem");
        String certificateB = readFixture("certificate-b.pem");
        String privateKeyB = readFixture("private-key-b.pem");

        StandardEnvironment environment = new StandardEnvironment();
        String refreshEnabledProperty = "camel.vault." + delegate.getName() + ".refreshEnabled";
        environment.getPropertySources().addFirst(new MapPropertySource("application", Map.of(
                refreshEnabledProperty, "true",
                CERTIFICATE_PROPERTY, certificatePlaceholder,
                PRIVATE_KEY_PROPERTY, privateKeyPlaceholder,
                TRUST_CERTIFICATE_PROPERTY, certificatePlaceholder)));
        // Model the high-precedence source installed by AbstractEarlyResolutionPropertiesParser at startup.
        environment.getPropertySources().addFirst(new MapPropertySource(
                "overridden-ibm-secrets-manager-properties", Map.of(
                        CERTIFICATE_PROPERTY, certificateA,
                        PRIVATE_KEY_PROPERTY, privateKeyA,
                        TRUST_CERTIFICATE_PROPERTY, certificateA)));

        SimpleRegistry camelRegistry = new SimpleRegistry();
        DefaultSslBundleRegistry registry = new DefaultSslBundleRegistry();
        CamelContext camelContext = new DefaultCamelContext(camelRegistry);
        DefaultContextReloadStrategy contextReloadStrategy = new DefaultContextReloadStrategy();
        try {
            camelContext.getPropertiesComponent().addPropertiesFunction(new PropertiesFunction() {
                @Override
                public String getName() {
                    return delegate.getName();
                }

                @Override
                public String apply(String remainder) {
                    return delegate.apply(remainder);
                }

                @Override
                public boolean isSensitive() {
                    return true;
                }
            });

            // Register the real listener as a Camel Registry bean. DefaultContextReloadStrategy
            // discovers SecretRotationAware beans through the public Registry API.
            CamelVaultSslBundleSecretRotationAware listener = new CamelVaultSslBundleSecretRotationAware(
                    camelContext, environment, registry, registry, new DefaultResourceLoader());
            camelRegistry.bind("camelVaultSslBundleSecretRotationAware", SecretRotationAware.class, listener);
            camelContext.addService(contextReloadStrategy);
            camelContext.start();

            // This plain DefaultCamelContext test exercises the listener's registration logic directly.
            // The Spring Boot auto-configuration and provider refresh lifecycle are covered separately.
            listener.afterApplicationStart(camelContext);

            assertEquals(2, trackedSecrets.get().size(),
                    "the two distinct Vault secrets referenced only by SSL bundle properties must be tracked");

            assertEquals(certificateA, camelContext.resolvePropertyPlaceholders(certificatePlaceholder));
            assertEquals(privateKeyA, camelContext.resolvePropertyPlaceholders(privateKeyPlaceholder));

            SslBundle initialBundle = createPemBundle(environment);
            registry.registerBundle("partner", initialBundle);
            AtomicInteger updateNotifications = new AtomicInteger();
            registry.addBundleUpdateHandler("partner", bundle -> updateNotifications.incrementAndGet());

            BigInteger initialPeerSerial = peerCertificateSerialNumber(initialBundle);
            assertEquals(serialNumber(certificateA), initialPeerSerial,
                    "The initial TLS handshake must present certificate A");

            // An invalid provider value must fail the reload without replacing the active, working bundle.
            invalidRotateSecret.run();
            contextReloadStrategy.onReload("provider-test-invalid-secret-rotation");
            assertEquals(1, contextReloadStrategy.getFailedCounter(),
                    "An invalid SSL bundle rotation must fail the Camel context reload");
            assertSame(initialBundle, registry.getBundle("partner"),
                    "A failed rotation must leave the previously active SSL bundle registered");
            assertEquals(serialNumber(certificateA), peerCertificateSerialNumber(registry.getBundle("partner")),
                    "The previously active certificate must still complete a TLS handshake");
            assertEquals(0, updateNotifications.get(), "A failed bundle must not notify SSL bundle update handlers");

            // A parseable certificate with the old private key is also invalid. The refresh must verify the
            // certificate/key pair, retain the active bundle and leave the notification pending for retry.
            mismatchedRotateSecret.run();
            contextReloadStrategy.onReload("provider-test-mismatched-certificate-key-rotation");
            assertEquals(2, contextReloadStrategy.getFailedCounter(),
                    "a certificate and private key that do not match must fail the context reload");
            assertSame(initialBundle, registry.getBundle("partner"),
                    "a mismatched key pair must leave the previously active bundle registered");
            assertEquals(serialNumber(certificateA), peerCertificateSerialNumber(registry.getBundle("partner")),
                    "the previously active certificate must remain usable after a mismatched rotation");
            assertEquals(0, updateNotifications.get(),
                    "a mismatched certificate/key pair must not notify SSL bundle update handlers");

            // Rotate both provider values, then use Camel's normal context-reload notification path.
            // This verifies registry discovery and SecretRotationAware ordering without calling the listener directly.
            rotateSecret.run();
            contextReloadStrategy.onReload("provider-test-secret-rotation");
            assertEquals(1, contextReloadStrategy.getReloadCounter(), "Camel context reload must succeed");
            assertEquals(2, contextReloadStrategy.getFailedCounter(), "Only the deliberately invalid and mismatched rotations must fail");

            SslBundle rotatedBundle = registry.getBundle("partner");
            assertNotSame(initialBundle, rotatedBundle, "The SSL Bundle registry must publish a new bundle");
            assertEquals(1, updateNotifications.get(), "The Spring SSL Bundle update handler must run exactly once");
            assertEquals(certificateB, environment.getProperty(CERTIFICATE_PROPERTY));
            assertEquals(privateKeyB, environment.getProperty(PRIVATE_KEY_PROPERTY));

            BigInteger rotatedPeerSerial = peerCertificateSerialNumber(rotatedBundle);
            assertEquals(serialNumber(certificateB), rotatedPeerSerial,
                    "A new TLS handshake must present certificate B after the bundle update");
        } finally {
            camelContext.stop();
        }
    }

    private static SslBundle createPemBundle(StandardEnvironment environment) {
        SslProperties.Bundles bundles = new Binder(ConfigurationPropertySources.get(environment))
                .bind("spring.ssl.bundle", Bindable.of(SslProperties.Bundles.class))
                .orElseThrow(() -> new IllegalStateException("The PEM SSL Bundle properties are missing"));
        PemSslBundleProperties properties = bundles.getPem().get("partner");
        if (properties == null) {
            throw new IllegalStateException("The partner PEM SSL Bundle properties are missing");
        }
        return PropertiesSslBundle.get(properties, new DefaultResourceLoader());
    }

    static BigInteger peerCertificateSerialNumber(SslBundle bundle) throws Exception {
        SSLServerSocketFactory serverSocketFactory = bundle.createSslContext().getServerSocketFactory();
        try (SSLServerSocket serverSocket = (SSLServerSocket) serverSocketFactory.createServerSocket()) {
            serverSocket.bind(new InetSocketAddress("127.0.0.1", 0));
            serverSocket.setSoTimeout(5000);
            ExecutorService executor = Executors.newSingleThreadExecutor();
            try {
                var serverHandshake = executor.submit(() -> {
                    try (SSLSocket accepted = (SSLSocket) serverSocket.accept()) {
                        accepted.setSoTimeout(5000);
                        accepted.startHandshake();
                    }
                    return null;
                });

                BigInteger peerSerialNumber;
                try (SSLSocket client = (SSLSocket) bundle.createSslContext().getSocketFactory().createSocket()) {
                    client.connect(new InetSocketAddress("127.0.0.1", serverSocket.getLocalPort()), 5000);
                    client.setSoTimeout(5000);
                    SSLParameters parameters = client.getSSLParameters();
                    parameters.setEndpointIdentificationAlgorithm("HTTPS");
                    client.setSSLParameters(parameters);
                    client.startHandshake();
                    X509Certificate peer = (X509Certificate) client.getSession().getPeerCertificates()[0];
                    peerSerialNumber = peer.getSerialNumber();
                }

                // Close the client before waiting for the server task. The server's try-with-resources
                // closes its SSLSocket after the handshake and may wait for the peer's TLS close_notify.
                // Waiting for the server task while the client is still open deadlocks until the timeout.
                serverHandshake.get(5, TimeUnit.SECONDS);
                return peerSerialNumber;
            } finally {
                executor.shutdownNow();
                executor.awaitTermination(5, TimeUnit.SECONDS);
            }
        }
    }

    static BigInteger serialNumber(String certificatePem) throws Exception {
        try (var input = new ByteArrayInputStream(certificatePem.getBytes(StandardCharsets.US_ASCII))) {
            return ((X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(input))
                    .getSerialNumber();
        }
    }

    private static String readFixture(String name) throws IOException {
        try (var input = new ClassPathResource("camel-vault-ssl/" + name).getInputStream()) {
            return new String(input.readAllBytes(), StandardCharsets.US_ASCII);
        }
    }
}
