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

import java.util.LinkedHashMap;
import java.util.Map;

import org.apache.camel.CamelContext;
import org.apache.camel.spi.SecretRotationException;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.ssl.JksSslBundleProperties;
import org.springframework.boot.autoconfigure.ssl.PemSslBundleProperties;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundleRegistry;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.ResourceLoader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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

    private static StandardEnvironment environment() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource(
                "application", new LinkedHashMap<>(Map.of(PROPERTY, PLACEHOLDER))));
        // Simulate the values resolved by AbstractEarlyResolutionPropertiesParser during Spring Boot startup.
        environment.getPropertySources().addFirst(new MapPropertySource(
                "overridden-camel-aws-secrets-manager-properties", Map.of(PROPERTY, "TLSv1.2")));
        return environment;
    }
}
