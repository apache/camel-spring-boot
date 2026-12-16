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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import org.apache.camel.CamelContext;
import org.apache.camel.spi.CamelEvent;
import org.apache.camel.spi.CamelEvent.Type;
import org.apache.camel.spi.EventNotifier;
import org.apache.camel.spi.ManagementStrategy;
import org.apache.camel.spi.SecretRotationException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.autoconfigure.ssl.JksSslBundleProperties;
import org.springframework.boot.autoconfigure.ssl.PemSslBundleProperties;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundleRegistry;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.ResourceLoader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CamelVaultSslBundleSecretRotationAwareTest {

    private static final String PROPERTY = "spring.ssl.bundle.jks.partner.protocol";
    private static final String PLACEHOLDER = "{{aws:partner-tls-protocol}}";

    @Test
    void refreshesOnlyTheBundleBackedByAVaultProperty() throws Exception {
        StandardEnvironment environment = environment();
        CamelContext camelContext = mock(CamelContext.class);
        when(camelContext.resolvePropertyPlaceholders(PLACEHOLDER)).thenReturn("TLSv1.3");
        SslBundleRegistry registry = mock(SslBundleRegistry.class);

        CamelVaultSslBundleSecretRotationAware.SslBundleFactory factory
                = new CamelVaultSslBundleSecretRotationAware.SslBundleFactory() {
                    @Override
                    public SslBundle create(JksSslBundleProperties properties, ResourceLoader resourceLoader) {
                        assertEquals("TLSv1.3", properties.getProtocol());
                        return SslBundle.systemDefault();
                    }

                    @Override
                    public SslBundle create(PemSslBundleProperties properties, ResourceLoader resourceLoader) {
                        throw new AssertionError("The PEM bundle factory must not be called");
                    }
                };

        SslBundles sslBundles = mock(SslBundles.class);
        when(sslBundles.getBundle("partner")).thenReturn(SslBundle.systemDefault());
        CamelVaultSslBundleSecretRotationAware listener = new CamelVaultSslBundleSecretRotationAware(
                camelContext, environment, sslBundles, registry, new DefaultResourceLoader(), factory);
        listener.onSecretRotation("test-rotation");

        assertEquals("TLSv1.3", environment.getProperty(PROPERTY));
        verify(registry).updateBundle(eq("partner"), any(SslBundle.class));
    }

    @Test
    void restoresRegistryBundleWhenAnUpdateHandlerFails() throws Exception {
        StandardEnvironment environment = environment();
        CamelContext camelContext = mock(CamelContext.class);
        when(camelContext.resolvePropertyPlaceholders(PLACEHOLDER)).thenReturn("TLSv1.3");

        DefaultSslBundleRegistry registry = new DefaultSslBundleRegistry();
        SslBundle previousBundle = SslBundle.systemDefault();
        registry.registerBundle("partner", previousBundle);
        registry.addBundleUpdateHandler("partner", updated -> {
            throw new IllegalStateException("update handler failed");
        });

        CamelVaultSslBundleSecretRotationAware.SslBundleFactory factory
                = new CamelVaultSslBundleSecretRotationAware.SslBundleFactory() {
                    @Override
                    public SslBundle create(JksSslBundleProperties properties, ResourceLoader resourceLoader) {
                        return SslBundle.systemDefault();
                    }

                    @Override
                    public SslBundle create(PemSslBundleProperties properties, ResourceLoader resourceLoader) {
                        throw new AssertionError("The PEM bundle factory must not be called");
                    }
                };

        CamelVaultSslBundleSecretRotationAware listener = new CamelVaultSslBundleSecretRotationAware(
                camelContext, environment, registry, registry, new DefaultResourceLoader(), factory);

        SecretRotationException exception = assertThrows(SecretRotationException.class,
                () -> listener.onSecretRotation("test-rotation"));
        assertEquals("Cannot refresh Vault-backed Spring SSL bundles after a secret rotation", exception.getMessage());
        assertSame(previousBundle, registry.getBundle("partner"));
        assertEquals("TLSv1.2", environment.getProperty(PROPERTY));
    }

    @Test
    void doesNothingWhenNoVaultBackedBundlePropertyExists() throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource(
                "application", Map.of(PROPERTY, "TLSv1.3")));
        CamelContext camelContext = mock(CamelContext.class);
        SslBundleRegistry registry = mock(SslBundleRegistry.class);

        SslBundles sslBundles = mock(SslBundles.class);
        CamelVaultSslBundleSecretRotationAware listener = new CamelVaultSslBundleSecretRotationAware(
                camelContext, environment, sslBundles, registry, new DefaultResourceLoader());
        listener.onSecretRotation("test-rotation");

        verify(camelContext, never()).resolvePropertyPlaceholders(any(String.class));
        verify(registry, never()).updateBundle(any(String.class), any(SslBundle.class));
    }

    @Test
    void doesNotRepublishAnUnchangedBundle() throws Exception {
        StandardEnvironment environment = environment();
        CamelContext camelContext = mock(CamelContext.class);
        when(camelContext.resolvePropertyPlaceholders(PLACEHOLDER)).thenReturn("TLSv1.2");
        SslBundleRegistry registry = mock(SslBundleRegistry.class);
        SslBundles sslBundles = mock(SslBundles.class);

        CamelVaultSslBundleSecretRotationAware listener = new CamelVaultSslBundleSecretRotationAware(
                camelContext, environment, sslBundles, registry, new DefaultResourceLoader());
        listener.onSecretRotation("test-rotation");

        verify(registry, never()).updateBundle(any(String.class), any(SslBundle.class));
        assertEquals("TLSv1.2", environment.getProperty(PROPERTY));
    }

    @Test
    void doesNotResolveVaultValueWhenRelaxedEnvironmentVariableOverridesIt() throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource(
                "test-environment", Map.of("SPRING_SSL_BUNDLE_JKS_PARTNER_PROTOCOL", "TLSv1.3")));
        environment.getPropertySources().addLast(new MapPropertySource(
                "application", Map.of(PROPERTY, PLACEHOLDER)));

        CamelContext camelContext = mock(CamelContext.class);
        SslBundleRegistry registry = mock(SslBundleRegistry.class);
        SslBundles sslBundles = mock(SslBundles.class);

        CamelVaultSslBundleSecretRotationAware listener = new CamelVaultSslBundleSecretRotationAware(
                camelContext, environment, sslBundles, registry, new DefaultResourceLoader());
        listener.onSecretRotation("test-rotation");

        assertEquals("TLSv1.3", environment.getProperty(PROPERTY));
        verify(camelContext, never()).resolvePropertyPlaceholders(any(String.class));
        verify(registry, never()).updateBundle(any(String.class), any(SslBundle.class));
    }

    @Test
    void registersSslOnlySecretsOnCamelContextStartedEvent() throws Exception {
        StandardEnvironment environment = environment();
        CamelContext camelContext = mock(CamelContext.class);
        when(camelContext.resolvePropertyPlaceholders(PLACEHOLDER)).thenReturn("TLSv1.3");

        ManagementStrategy managementStrategy = mock(ManagementStrategy.class);
        when(camelContext.getManagementStrategy()).thenReturn(managementStrategy);

        SslBundleRegistry registry = mock(SslBundleRegistry.class);
        SslBundles sslBundles = mock(SslBundles.class);

        new CamelVaultSslBundleSecretRotationAware(
                camelContext, environment, sslBundles, registry, new DefaultResourceLoader());

        ArgumentCaptor<EventNotifier> captor = ArgumentCaptor.forClass(EventNotifier.class);
        verify(managementStrategy).addEventNotifier(captor.capture());
        EventNotifier notifier = captor.getValue();

        CamelEvent unrelatedEvent = mock(CamelEvent.class);
        when(unrelatedEvent.getType()).thenReturn(Type.RouteStarted);
        assertFalse(notifier.isEnabled(unrelatedEvent),
                "events other than CamelContextStarted must be ignored");

        CamelEvent startedEvent = mock(CamelEvent.class);
        when(startedEvent.getType()).thenReturn(Type.CamelContextStarted);
        assertTrue(notifier.isEnabled(startedEvent));

        notifier.notify(startedEvent);
        notifier.notify(startedEvent);

        verify(camelContext, times(1)).resolvePropertyPlaceholders(PLACEHOLDER);
    }

    @Test
    void registersSslOnlySecretsAfterCamelHasStarted() {
        StandardEnvironment environment = environment();
        CamelContext camelContext = mock(CamelContext.class);
        when(camelContext.resolvePropertyPlaceholders(PLACEHOLDER)).thenReturn("TLSv1.3");
        SslBundleRegistry registry = mock(SslBundleRegistry.class);
        SslBundles sslBundles = mock(SslBundles.class);

        CamelVaultSslBundleSecretRotationAware listener = new CamelVaultSslBundleSecretRotationAware(
                camelContext, environment, sslBundles, registry, new DefaultResourceLoader());

        listener.afterApplicationStart(camelContext);

        verify(camelContext).resolvePropertyPlaceholders(PLACEHOLDER);
    }

    @Test
    void leavesThePreviousRefreshSourceInPlaceWhenResolutionFails() throws Exception {
        StandardEnvironment environment = environment();
        CamelContext camelContext = mock(CamelContext.class);
        when(camelContext.resolvePropertyPlaceholders(PLACEHOLDER))
                .thenThrow(new IllegalStateException("secret lookup failed"));
        SslBundleRegistry registry = mock(SslBundleRegistry.class);

        SslBundles sslBundles = mock(SslBundles.class);
        CamelVaultSslBundleSecretRotationAware listener = new CamelVaultSslBundleSecretRotationAware(
                camelContext, environment, sslBundles, registry, new DefaultResourceLoader());

        SecretRotationException exception = assertThrows(SecretRotationException.class,
                () -> listener.onSecretRotation("test-rotation"));
        assertEquals("Cannot refresh Vault-backed Spring SSL bundles after a secret rotation",
                exception.getMessage());
        assertNull(exception.getCause());
        assertEquals("TLSv1.2", environment.getProperty(PROPERTY));
        verify(registry, never()).updateBundle(any(String.class), any(SslBundle.class));
    }

    @Test
    void doesNotReplaceARefreshValueWithARelaxedEnvironmentVariableOverride() throws Exception {
        StandardEnvironment environment = environment();
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource(
                "test-environment", Map.of("SPRING_SSL_BUNDLE_JKS_PARTNER_PROTOCOL", "TLSv1.3")));

        CamelContext camelContext = mock(CamelContext.class);
        SslBundleRegistry registry = mock(SslBundleRegistry.class);
        SslBundles sslBundles = mock(SslBundles.class);
        CamelVaultSslBundleSecretRotationAware listener = new CamelVaultSslBundleSecretRotationAware(
                camelContext, environment, sslBundles, registry, new DefaultResourceLoader());

        listener.onSecretRotation("relaxed-environment-override-test");

        assertEquals("TLSv1.3", environment.getProperty(PROPERTY));
        verify(camelContext, never()).resolvePropertyPlaceholders(any(String.class));
        verify(registry, never()).updateBundle(any(String.class), any(SslBundle.class));
    }

    @Test
    void allowsTrustOnlyPemBundlesWithoutForcingKeyPairVerification() throws Exception {
        String trustProperty = "spring.ssl.bundle.pem.trust-only.truststore.certificate";
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource(
                "application", Map.of(trustProperty, "{{aws:partner-ca}}")));
        environment.getPropertySources().addFirst(new MapPropertySource(
                "overridden-ibm-secrets-manager-properties", Map.of(trustProperty, "certificate-A")));

        CamelContext camelContext = mock(CamelContext.class);
        when(camelContext.resolvePropertyPlaceholders("{{aws:partner-ca}}")).thenReturn("certificate-B");
        SslBundleRegistry registry = mock(SslBundleRegistry.class);
        SslBundles sslBundles = mock(SslBundles.class);
        when(sslBundles.getBundle("trust-only")).thenReturn(SslBundle.systemDefault());

        CamelVaultSslBundleSecretRotationAware.SslBundleFactory factory
                = new CamelVaultSslBundleSecretRotationAware.SslBundleFactory() {
                    @Override
                    public SslBundle create(JksSslBundleProperties properties, ResourceLoader resourceLoader) {
                        throw new AssertionError("The JKS bundle factory must not be called");
                    }

                    @Override
                    public SslBundle create(PemSslBundleProperties properties, ResourceLoader resourceLoader) {
                        assertEquals("certificate-B", properties.getTruststore().getCertificate());
                        assertEquals(null, properties.getKeystore().getCertificate());
                        assertEquals(null, properties.getKeystore().getPrivateKey());
                        assertEquals(false, properties.getKeystore().isVerifyKeys());
                        return SslBundle.systemDefault();
                    }
                };

        CamelVaultSslBundleSecretRotationAware listener = new CamelVaultSslBundleSecretRotationAware(
                camelContext, environment, sslBundles, registry, new DefaultResourceLoader(), factory);
        listener.onSecretRotation("trust-only-pem-test");

        verify(registry).updateBundle(eq("trust-only"), any(SslBundle.class));
    }

    @Test
    void refreshesBundleFromTheOriginalApplicationValueWhenIbmEarlyResolutionSourceExists() throws Exception {
        StandardEnvironment environment = environment();
        assertEquals("TLSv1.2", environment.getProperty(PROPERTY));

        CamelContext camelContext = mock(CamelContext.class);
        when(camelContext.resolvePropertyPlaceholders(PLACEHOLDER)).thenReturn("TLSv1.3");
        SslBundleRegistry registry = mock(SslBundleRegistry.class);
        SslBundles sslBundles = mock(SslBundles.class);
        when(sslBundles.getBundle("partner")).thenReturn(SslBundle.systemDefault());

        CamelVaultSslBundleSecretRotationAware.SslBundleFactory factory
                = new CamelVaultSslBundleSecretRotationAware.SslBundleFactory() {
                    @Override
                    public SslBundle create(JksSslBundleProperties properties, ResourceLoader resourceLoader) {
                        assertEquals("TLSv1.3", properties.getProtocol());
                        return SslBundle.systemDefault();
                    }

                    @Override
                    public SslBundle create(PemSslBundleProperties properties, ResourceLoader resourceLoader) {
                        throw new AssertionError("The PEM bundle factory must not be called");
                    }
                };

        CamelVaultSslBundleSecretRotationAware listener = new CamelVaultSslBundleSecretRotationAware(
                camelContext, environment, sslBundles, registry, new DefaultResourceLoader(), factory);
        listener.onSecretRotation("ibm-source-name-test");

        assertEquals("TLSv1.3", environment.getProperty(PROPERTY));
        verify(registry).updateBundle(eq("partner"), any(SslBundle.class));
    }

    @Test
    void updatesOnlyBundlesWhoseVaultBackedValuesActuallyChanged() throws Exception {
        String otherProperty = "spring.ssl.bundle.jks.other.protocol";
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("application", Map.of(
                PROPERTY, PLACEHOLDER,
                otherProperty, "{{aws:other-protocol}}")));
        environment.getPropertySources().addFirst(new MapPropertySource(
                "overridden-ibm-secrets-manager-properties", Map.of(
                        PROPERTY, "TLSv1.2",
                        otherProperty, "TLSv1.2")));

        CamelContext camelContext = mock(CamelContext.class);
        when(camelContext.resolvePropertyPlaceholders(PLACEHOLDER)).thenReturn("TLSv1.3");
        when(camelContext.resolvePropertyPlaceholders("{{aws:other-protocol}}" )).thenReturn("TLSv1.2");
        SslBundleRegistry registry = mock(SslBundleRegistry.class);
        SslBundles sslBundles = mock(SslBundles.class);
        when(sslBundles.getBundle("partner")).thenReturn(SslBundle.systemDefault());

        CamelVaultSslBundleSecretRotationAware.SslBundleFactory factory
                = new CamelVaultSslBundleSecretRotationAware.SslBundleFactory() {
                    @Override
                    public SslBundle create(JksSslBundleProperties properties, ResourceLoader resourceLoader) {
                        assertEquals("TLSv1.3", properties.getProtocol());
                        return SslBundle.systemDefault();
                    }

                    @Override
                    public SslBundle create(PemSslBundleProperties properties, ResourceLoader resourceLoader) {
                        throw new AssertionError("The PEM bundle factory must not be called");
                    }
                };

        CamelVaultSslBundleSecretRotationAware listener = new CamelVaultSslBundleSecretRotationAware(
                camelContext, environment, sslBundles, registry, new DefaultResourceLoader(), factory);
        listener.onSecretRotation("one-bundle-changed-test");

        verify(registry).updateBundle(eq("partner"), any(SslBundle.class));
        verify(registry, never()).updateBundle(eq("other"), any(SslBundle.class));
    }

    @Test
    void resolvesSpringPlaceholdersAndPlainFileLocationsLikeSpringBootOnRefresh() throws Exception {
        Path storeFile = Files.createTempFile("camel-vault-ssl-bundle", ".p12");
        try {
            Files.writeString(storeFile, "test-store-content");
            StandardEnvironment environment = new StandardEnvironment();
            Map<String, Object> applicationProperties = new LinkedHashMap<>();
            applicationProperties.put(PROPERTY, PLACEHOLDER);
            applicationProperties.put("spring.ssl.bundle.jks.partner.keystore.location", "${TLS_STORE_LOCATION}");
            applicationProperties.put("spring.ssl.bundle.jks.partner.keystore.password", "${TLS_STORE_PASSWORD}");
            applicationProperties.put("TLS_STORE_LOCATION", storeFile.toString());
            applicationProperties.put("TLS_STORE_PASSWORD", "store-password");
            environment.getPropertySources().addFirst(new MapPropertySource("application", applicationProperties));
            environment.getPropertySources().addFirst(new MapPropertySource(
                    "overridden-ibm-secrets-manager-properties", Map.of(PROPERTY, "TLSv1.2")));

            CamelContext camelContext = mock(CamelContext.class);
            when(camelContext.resolvePropertyPlaceholders(PLACEHOLDER)).thenReturn("TLSv1.3");
            SslBundleRegistry registry = mock(SslBundleRegistry.class);
            SslBundles sslBundles = mock(SslBundles.class);
            when(sslBundles.getBundle("partner")).thenReturn(SslBundle.systemDefault());

            CamelVaultSslBundleSecretRotationAware.SslBundleFactory factory
                    = new CamelVaultSslBundleSecretRotationAware.SslBundleFactory() {
                        @Override
                        public SslBundle create(JksSslBundleProperties properties, ResourceLoader resourceLoader) {
                            assertEquals(storeFile.toString(), properties.getKeystore().getLocation());
                            assertEquals("store-password", properties.getKeystore().getPassword());
                            assertTrue(resourceLoader.getResource(properties.getKeystore().getLocation()).exists(),
                                    "an unqualified file path must resolve as a file, as it does during Boot startup");
                            return SslBundle.systemDefault();
                        }

                        @Override
                        public SslBundle create(PemSslBundleProperties properties, ResourceLoader resourceLoader) {
                            throw new AssertionError("The PEM bundle factory must not be called");
                        }
                    };

            CamelVaultSslBundleSecretRotationAware listener = new CamelVaultSslBundleSecretRotationAware(
                    camelContext, environment, sslBundles, registry, new DefaultResourceLoader(), factory);
            listener.onSecretRotation("file-location-and-placeholder-test");

            verify(registry).updateBundle(eq("partner"), any(SslBundle.class));
        } finally {
            Files.deleteIfExists(storeFile);
        }
    }

    private static StandardEnvironment environment() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource(
                "application", new LinkedHashMap<>(Map.of(PROPERTY, PLACEHOLDER))));
        // Simulate the values resolved by AbstractEarlyResolutionPropertiesParser during Spring Boot startup.
        environment.getPropertySources().addFirst(new MapPropertySource(
                "overridden-ibm-secrets-manager-properties", Map.of(PROPERTY, "TLSv1.2")));
        return environment;
    }
}
