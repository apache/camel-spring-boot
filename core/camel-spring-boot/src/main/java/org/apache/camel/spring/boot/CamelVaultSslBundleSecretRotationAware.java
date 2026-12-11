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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.apache.camel.CamelContext;
import org.apache.camel.spi.SecretRotationAware;
import org.apache.camel.spi.SecretRotationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.ssl.JksSslBundleProperties;
import org.springframework.boot.autoconfigure.ssl.PemSslBundleProperties;
import org.springframework.boot.autoconfigure.ssl.PropertiesSslBundle;
import org.springframework.boot.autoconfigure.ssl.SslProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundleRegistry;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ResourceLoader;

/**
 * Refreshes Spring Boot SSL bundles whose material is stored in a Camel Vault.
 * <p>
 * Camel's vault refresh tasks trigger a {@link org.apache.camel.spi.ContextReloadStrategy}. This listener is called
 * by that strategy after Camel has reloaded its property sources and before routes are restarted. It resolves the
 * original Vault placeholders in {@code spring.ssl.bundle.*}, rebuilds only the affected JKS or PEM bundles, and
 * updates Spring Boot's registry. Consumers that registered an SSL bundle update handler can then replace their
 * connections or other TLS resources.
 */
public class CamelVaultSslBundleSecretRotationAware implements SecretRotationAware {

    private static final Logger LOG = LoggerFactory.getLogger(CamelVaultSslBundleSecretRotationAware.class);

    private static final String SSL_BUNDLE_PREFIX = "spring.ssl.bundle.";
    private static final String REFRESH_PROPERTY_SOURCE = "camel-vault-ssl-bundle-refresh";
    private static final String EARLY_RESOLUTION_PROPERTY_SOURCE_PREFIX = "overridden-camel-";

    private static final Pattern VAULT_PLACEHOLDER = Pattern.compile(
            "\\{\\{(?:aws|gcp|azure|hashicorp|ibm|cyberark):[^{}]+\\}\\}");

    private final CamelContext camelContext;
    private final ConfigurableEnvironment environment;
    private final SslBundles sslBundles;
    private final SslBundleRegistry sslBundleRegistry;
    private final ResourceLoader resourceLoader;
    private final SslBundleFactory sslBundleFactory;

    public CamelVaultSslBundleSecretRotationAware(
            CamelContext camelContext,
            ConfigurableEnvironment environment,
            SslBundles sslBundles,
            SslBundleRegistry sslBundleRegistry,
            ResourceLoader resourceLoader) {
        this(camelContext, environment, sslBundles, sslBundleRegistry, resourceLoader, new DefaultSslBundleFactory());
    }

    CamelVaultSslBundleSecretRotationAware(
            CamelContext camelContext,
            ConfigurableEnvironment environment,
            SslBundles sslBundles,
            SslBundleRegistry sslBundleRegistry,
            ResourceLoader resourceLoader,
            SslBundleFactory sslBundleFactory) {
        this.camelContext = camelContext;
        this.environment = environment;
        this.sslBundles = sslBundles;
        this.sslBundleRegistry = sslBundleRegistry;
        this.resourceLoader = resourceLoader;
        this.sslBundleFactory = sslBundleFactory;
    }

    @Override
    public void onSecretRotation(Object source) throws Exception {
        if (sslBundleRegistry == null) {
            LOG.debug("The configured SslBundles implementation does not expose SslBundleRegistry; Vault SSL bundle refresh is unavailable");
            return;
        }

        MutablePropertySources propertySources = environment.getPropertySources();
        PropertySource<?> previousRefreshSource = propertySources.get(REFRESH_PROPERTY_SOURCE);
        boolean refreshSourceTouched = false;

        try {
            Map<String, Object> refreshedProperties = resolveVaultBackedBundleProperties();
            if (refreshedProperties.isEmpty()) {
                return;
            }

            refreshSourceTouched = true;
            if (previousRefreshSource != null) {
                propertySources.remove(REFRESH_PROPERTY_SOURCE);
            }
            propertySources.addFirst(new MapPropertySource(REFRESH_PROPERTY_SOURCE, refreshedProperties));

            SslProperties.Bundles bundles = new Binder(ConfigurationPropertySources.get(environment))
                    .bind(SSL_BUNDLE_PREFIX.substring(0, SSL_BUNDLE_PREFIX.length() - 1),
                            Bindable.of(SslProperties.Bundles.class))
                    .orElseGet(SslProperties.Bundles::new);

            Map<String, SslBundle> updates = createBundleUpdates(bundles, refreshedProperties.keySet());
            if (updates.isEmpty()) {
                restorePreviousRefreshSource(propertySources, previousRefreshSource);
                return;
            }

            // Resolve every current bundle before changing any of them. A malformed certificate or keystore must not
            // leave the registry with a partially rotated set of bundles.
            Map<String, SslBundle> previousBundles = new LinkedHashMap<>();
            for (String name : updates.keySet()) {
                previousBundles.put(name, sslBundles.getBundle(name));
            }

            List<String> updatedNames = new ArrayList<>();
            try {
                for (Map.Entry<String, SslBundle> entry : updates.entrySet()) {
                    // updateBundle replaces the registry entry before notifying update handlers. Record the
                    // attempted update first so a handler failure also rolls this bundle back.
                    updatedNames.add(entry.getKey());
                    sslBundleRegistry.updateBundle(entry.getKey(), entry.getValue());
                    LOG.debug("Updated Spring SSL bundle '{}' after a Camel secret rotation", entry.getKey());
                }
            } catch (Exception e) {
                // Best-effort rollback in reverse order, including the bundle whose update handler failed.
                for (int i = updatedNames.size() - 1; i >= 0; i--) {
                    String name = updatedNames.get(i);
                    try {
                        sslBundleRegistry.updateBundle(name, previousBundles.get(name));
                    } catch (Exception rollbackFailure) {
                        e.addSuppressed(rollbackFailure);
                    }
                }
                throw e;
            }
        } catch (Exception e) {
            if (refreshSourceTouched) {
                restorePreviousRefreshSource(propertySources, previousRefreshSource);
            }
            // Do not attach the provider/parser exception: some SDK exceptions include the secret value in their
            // message. The marker makes the context reload fail so the provider task can retry safely.
            throw new SecretRotationException(
                    "Cannot refresh Vault-backed Spring SSL bundles after a secret rotation");
        }
    }

    private Map<String, Object> resolveVaultBackedBundleProperties() throws Exception {
        Map<String, Object> resolved = new LinkedHashMap<>();
        Set<String> seen = new LinkedHashSet<>();

        for (PropertySource<?> propertySource : environment.getPropertySources()) {
            String sourceName = propertySource.getName();
            if (sourceName.startsWith(EARLY_RESOLUTION_PROPERTY_SOURCE_PREFIX)
                    || REFRESH_PROPERTY_SOURCE.equals(sourceName)) {
                // These sources contain previously resolved values. The original placeholder values remain in the
                // lower-precedence application property sources and are deliberately re-read on each rotation.
                continue;
            }
            if (!(propertySource instanceof EnumerablePropertySource<?> enumerable)) {
                continue;
            }

            for (String name : enumerable.getPropertyNames()) {
                if (!name.startsWith(SSL_BUNDLE_PREFIX) || !seen.add(name)) {
                    continue;
                }

                String value = EarlyResolutionPropertySources.asString(propertySource.getProperty(name));
                if (value == null || !VAULT_PLACEHOLDER.matcher(value).find()) {
                    continue;
                }

                try {
                    String newValue = camelContext.resolvePropertyPlaceholders(value);
                    if (newValue == null) {
                        throw new IllegalStateException("The properties function returned no value");
                    }
                    resolved.put(name, newValue);
                } catch (Exception e) {
                    // Never include the raw value: it can contain a private key or another secret.
                    throw new IllegalStateException(
                            "Cannot refresh Vault-backed SSL bundle property " + name, e);
                }
            }
        }
        return resolved;
    }

    private Map<String, SslBundle> createBundleUpdates(
            SslProperties.Bundles bundles, Set<String> refreshedPropertyNames) {
        Map<String, SslBundle> updates = new LinkedHashMap<>();

        for (Map.Entry<String, JksSslBundleProperties> entry : bundles.getJks().entrySet()) {
            String prefix = SSL_BUNDLE_PREFIX + "jks." + entry.getKey() + ".";
            if (hasRefreshedProperty(refreshedPropertyNames, prefix)) {
                SslBundle bundle = sslBundleFactory.create(entry.getValue(), resourceLoader);
                // Force keystore and key/trust manager initialization before changing the active registry.
                bundle.createSslContext();
                updates.put(entry.getKey(), bundle);
            }
        }

        for (Map.Entry<String, PemSslBundleProperties> entry : bundles.getPem().entrySet()) {
            String prefix = SSL_BUNDLE_PREFIX + "pem." + entry.getKey() + ".";
            if (hasRefreshedProperty(refreshedPropertyNames, prefix)) {
                SslBundle bundle = sslBundleFactory.create(entry.getValue(), resourceLoader);
                // Force PEM parsing and key/trust manager initialization before changing the active registry.
                bundle.createSslContext();
                updates.put(entry.getKey(), bundle);
            }
        }
        return updates;
    }

    private static boolean hasRefreshedProperty(Set<String> names, String prefix) {
        for (String name : names) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static void restorePreviousRefreshSource(
            MutablePropertySources propertySources, PropertySource<?> previousRefreshSource) {
        propertySources.remove(REFRESH_PROPERTY_SOURCE);
        if (previousRefreshSource != null) {
            propertySources.addFirst(previousRefreshSource);
        }
    }

    interface SslBundleFactory {
        SslBundle create(JksSslBundleProperties properties, ResourceLoader resourceLoader);

        SslBundle create(PemSslBundleProperties properties, ResourceLoader resourceLoader);
    }

    private static final class DefaultSslBundleFactory implements SslBundleFactory {
        @Override
        public SslBundle create(JksSslBundleProperties properties, ResourceLoader resourceLoader) {
            return PropertiesSslBundle.get(properties, resourceLoader);
        }

        @Override
        public SslBundle create(PemSslBundleProperties properties, ResourceLoader resourceLoader) {
            return PropertiesSslBundle.get(properties, resourceLoader);
        }
    }
}
