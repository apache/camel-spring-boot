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
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.camel.CamelContext;
import org.apache.camel.ExtendedStartupListener;
import org.apache.camel.spi.PropertiesComponent;
import org.apache.camel.spi.SecretRotationAware;
import org.apache.camel.spi.SecretRotationException;
import org.apache.camel.support.LifecycleStrategySupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.ssl.JksSslBundleProperties;
import org.springframework.boot.autoconfigure.ssl.PemSslBundleProperties;
import org.springframework.boot.autoconfigure.ssl.PropertiesSslBundle;
import org.springframework.boot.autoconfigure.ssl.SslProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.io.ApplicationResourceLoader;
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
    // These are the exact property-source names returned by the six Camel Vault parsers.
    // Do not skip arbitrary user property sources just because their names start with "overridden-".
    private static final Set<String> EARLY_RESOLUTION_PROPERTY_SOURCES = Set.of(
            "overridden-camel-aws-secrets-manager-properties",
            "overridden-camel-azure-key-vault-properties",
            "overridden-camel-google-secret-manager-properties",
            "overridden-camel-hashicorp-vault-properties",
            "overridden-ibm-secrets-manager-properties",
            "overridden-camel-cyberark-vault-properties");

    private static final Pattern VAULT_PLACEHOLDER = Pattern.compile(
            "\\{\\{(aws|gcp|azure|hashicorp|ibm|cyberark):[^{}]+\\}\\}");

    private final CamelContext camelContext;
    private final ConfigurableEnvironment environment;
    private final SslBundles sslBundles;
    private final SslBundleRegistry sslBundleRegistry;
    private final ResourceLoader resourceLoader;
    private final SslBundleFactory sslBundleFactory;
    // Startup registration must run once per complete CamelContext start, not once
    // per route start. Camel can restart routes after a secret-rotation notification.
    private final AtomicBoolean startupRegistrationAttempted = new AtomicBoolean();
    // Failed SSL secret lookups are retried independently of provider notifications.
    private final Set<String> startupRegistrationFailures = ConcurrentHashMap.newKeySet();
    private volatile ScheduledExecutorService vaultLookupRetryExecutor;
    private volatile ScheduledFuture<?> vaultLookupRetryFuture;
    private int vaultLookupRetryAttempts;

    // Track successful registration independently. A failed lookup must not prevent
    // other secrets from being registered, and failed properties must remain retryable.
    private final Set<String> registeredVaultProperties = ConcurrentHashMap.newKeySet();
    // Bundles with a successful property change and another unreadable Vault value
    // stay pending until every Vault-backed property for that bundle can be rebound.
    private final Set<String> pendingBundleUpdates = new LinkedHashSet<>();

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
        this.resourceLoader = ApplicationResourceLoader.get(resourceLoader, true);
        this.sslBundleFactory = sslBundleFactory;
        registerCamelContextStartedCallback();
    }


    private void registerCamelContextStartedCallback() {
        if (!isVaultRefreshEnabled() || findVaultBackedBundleProperties().isEmpty()) {
            return;
        }

        try {
            // Provider PropertiesFunctions clear their tracked secret names on stop.
            // Clear our matching state after the complete context has stopped so a
            // subsequent full start can register the SSL-only secrets again.
            camelContext.addLifecycleStrategy(new LifecycleStrategySupport() {
                @Override
                public void onContextStopped(CamelContext context) {
                    registeredVaultProperties.clear();
                    startupRegistrationFailures.clear();
                    startupRegistrationAttempted.set(false);
                    stopVaultLookupRetry(context);
                }
            });

            camelContext.addStartupListener(new ExtendedStartupListener() {
                @Override
                public void onCamelContextStarted(CamelContext context, boolean alreadyStarted) {
                    // Camel calls this immediately when the listener is added after startup.
                    if (alreadyStarted) {
                        afterApplicationStart(context);
                    }
                }

                @Override
                public void onCamelContextFullyStarted(CamelContext context, boolean alreadyStarted) {
                    // Normal startup path.
                    afterApplicationStart(context);
                }
            });
        } catch (Exception e) {
            LOG.warn("Unable to register the Vault SSL bundle startup listener ({})",
                    e.getClass().getSimpleName());
        }
    }

    private boolean isVaultRefreshEnabled() {
        return isProviderRefreshEnabled("aws")
                || isProviderRefreshEnabled("azure")
                || isProviderRefreshEnabled("gcp")
                || isProviderRefreshEnabled("hashicorp")
                || isProviderRefreshEnabled("ibm")
                || isProviderRefreshEnabled("cyberark");
    }

    private boolean isProviderRefreshEnabled(String provider) {
        return Binder.get(environment)
                .bind("camel.vault." + provider + ".refresh-enabled", Boolean.class)
                .orElse(false);
    }

    private boolean hasEnabledVaultPlaceholder(String value) {
        Matcher matcher = VAULT_PLACEHOLDER.matcher(value);
        boolean found = false;

        while (matcher.find()) {
            found = true;

            // Do not invoke a provider function when its refresh task is disabled.
            if (!isProviderRefreshEnabled(matcher.group(1))) {
                return false;
            }
        }

        return found;
    }

    public synchronized void afterApplicationStart(CamelContext context) {
        // Route restarts also invoke startup listeners. Registration must only
        // run once per complete CamelContext start.
        if (!startupRegistrationAttempted.compareAndSet(false, true)) {
            return;
        }

        PropertiesComponent propertiesComponent = context.getPropertiesComponent();
        Map<String, Object> startupChanges = new LinkedHashMap<>();
        Set<String> failedProperties = new LinkedHashSet<>();
        boolean applyFailed = false;

        for (Map.Entry<String, String> entry : findVaultBackedBundleProperties().entrySet()) {
            String propertyName = entry.getKey();

            if (registeredVaultProperties.contains(propertyName) && pendingBundleUpdates.isEmpty()) {
                continue;
            }

            try {
                // Do not use CamelContext.resolvePropertyPlaceholders here:
                // its DEBUG logging can expose resolved secret material.
                String resolvedValue = propertiesComponent.parseUri(entry.getValue());

                if (resolvedValue == null) {
                    throw new IllegalStateException("The properties function returned no value");
                }

                registeredVaultProperties.add(propertyName);

                String currentValue = getRawEffectivePropertyValue(propertyName);
                if (!Objects.equals(currentValue, resolvedValue)) {
                    startupChanges.put(propertyName, resolvedValue);
                }
            } catch (Exception e) {
                failedProperties.add(propertyName);
                LOG.warn(
                        "Unable to register Vault-backed SSL property '{}' ({})",
                        propertyName, e.getClass().getSimpleName());
            }
        }

        if (!startupChanges.isEmpty() || !pendingBundleUpdates.isEmpty()) {
            try {
                applyResolvedProperties(startupChanges, failedProperties);
            } catch (Exception e) {
                applyFailed = true;
                registeredVaultProperties.removeAll(startupChanges.keySet());
                LOG.warn(
                        "Unable to apply startup-resolved Vault SSL properties ({})",
                        e.getClass().getSimpleName());
            }
        }

        startupRegistrationFailures.clear();
        startupRegistrationFailures.addAll(failedProperties);

        if (!failedProperties.isEmpty() || applyFailed) {
            scheduleVaultLookupRetry(context);
        } else {
            cancelVaultLookupRetry();
        }
    }

    @Override
    public synchronized void onSecretRotation(Object source) throws Exception {
        if (sslBundleRegistry == null) {
            LOG.debug("The configured SslBundles implementation does not expose "
                    + "SslBundleRegistry; Vault SSL bundle refresh is unavailable");
            return;
        }

        Set<String> failedProperties = new LinkedHashSet<>();
        Map<String, Object> refreshedProperties =
                resolveVaultBackedBundleProperties(failedProperties);

        // A temporary lookup failure is not a reason to fail an unrelated
        // context reload. The local retry below ensures that an acknowledged
        // provider notification cannot permanently lose the SSL rotation.
        if (refreshedProperties.isEmpty() && pendingBundleUpdates.isEmpty()) {
            startupRegistrationFailures.clear();
            startupRegistrationFailures.addAll(failedProperties);

            if (!failedProperties.isEmpty()) {
                scheduleVaultLookupRetry(camelContext);
            } else {
                cancelVaultLookupRetry();
            }
            return;
        }

        try {
            // Readable bundles can be applied while a bundle with an unreadable
            // property remains pending. The previous active bundle is retained.
            applyResolvedProperties(refreshedProperties, failedProperties);
        } catch (Exception e) {
            // Invalid material and failed registry publication remain critical.
            // The provider must retain the notification and retry it.
            throw new SecretRotationException(
                    "Cannot refresh Vault-backed Spring SSL bundles after a secret rotation");
        }

        startupRegistrationFailures.clear();
        startupRegistrationFailures.addAll(failedProperties);

        if (!failedProperties.isEmpty()) {
            scheduleVaultLookupRetry(camelContext);
        } else {
            cancelVaultLookupRetry();
        }
    }

    /**
     * Retries failed Vault lookups with bounded exponential backoff.
     *
     * This retry is deliberately independent of Camel startup callbacks:
     * route restarts must not re-register properties or publish deferred
     * bundles using stale startup values.
     */
    private synchronized void scheduleVaultLookupRetry(CamelContext context) {
        if (context == null || !context.isStarted() || context.isStopping()) {
            return;
        }

        if (vaultLookupRetryFuture != null && !vaultLookupRetryFuture.isDone()) {
            return;
        }

        if (vaultLookupRetryExecutor == null || vaultLookupRetryExecutor.isShutdown()) {
            vaultLookupRetryExecutor = context.getExecutorServiceManager()
                    .newSingleThreadScheduledExecutor(this, "VaultSslBundleLookupRetry");
        }

        long multiplier = 1L << Math.min(vaultLookupRetryAttempts, 7);
        long delayMillis = Math.min(30_000L, 250L * multiplier);
        vaultLookupRetryAttempts = Math.min(vaultLookupRetryAttempts + 1, 7);

        vaultLookupRetryFuture = vaultLookupRetryExecutor.schedule(
                () -> retryVaultLookupProperties(context), delayMillis, TimeUnit.MILLISECONDS);
    }

    /**
     * Re-resolves current property values and completes pending bundle updates.
     * It never invokes the startup listener, which is reserved for complete
     * CamelContext start transitions.
     */
    private synchronized void retryVaultLookupProperties(CamelContext context) {
        vaultLookupRetryFuture = null;

        if (context == null || !context.isStarted() || context.isStopping()) {
            return;
        }

        Set<String> failedProperties = new LinkedHashSet<>();
        Map<String, Object> refreshedProperties =
                resolveVaultBackedBundleProperties(failedProperties);
        boolean retryAfterPublicationFailure = false;

        try {
            if (!refreshedProperties.isEmpty() || !pendingBundleUpdates.isEmpty()) {
                applyResolvedProperties(refreshedProperties, failedProperties);
            }
        } catch (Exception e) {
            // A lookup may have recovered but the newly readable material may
            // still be incomplete. Keep the previous bundle and retry later.
            retryAfterPublicationFailure = true;
            LOG.warn(
                    "Unable to publish a retried Vault-backed SSL bundle ({})",
                    e.getClass().getSimpleName());
        }

        startupRegistrationFailures.clear();
        startupRegistrationFailures.addAll(failedProperties);

        if (!failedProperties.isEmpty() || retryAfterPublicationFailure) {
            scheduleVaultLookupRetry(context);
        } else {
            cancelVaultLookupRetry();
        }
    }

    private synchronized void cancelVaultLookupRetry() {
        if (vaultLookupRetryFuture != null) {
            vaultLookupRetryFuture.cancel(false);
            vaultLookupRetryFuture = null;
        }
        vaultLookupRetryAttempts = 0;
    }

    private synchronized void stopVaultLookupRetry(CamelContext context) {
        cancelVaultLookupRetry();

        if (vaultLookupRetryExecutor != null) {
            try {
                context.getExecutorServiceManager().shutdownGraceful(vaultLookupRetryExecutor);
            } finally {
                vaultLookupRetryExecutor = null;
            }
        }
    }

    private Map<String, Object> resolveVaultBackedBundleProperties(Set<String> failedProperties) {
        Map<String, Object> resolved = new LinkedHashMap<>();
        PropertiesComponent propertiesComponent = camelContext.getPropertiesComponent();

        for (Map.Entry<String, String> entry : findVaultBackedBundleProperties().entrySet()) {
            String propertyName = entry.getKey();

            try {
                String newValue = propertiesComponent.parseUri(entry.getValue());

                if (newValue == null) {
                    throw new IllegalStateException("The properties function returned no value");
                }

                registeredVaultProperties.add(propertyName);

                String currentValue = getRawEffectivePropertyValue(propertyName);
                if (!Objects.equals(currentValue, newValue)) {
                    resolved.put(propertyName, newValue);
                }
            } catch (Exception e) {
                // A failed secret must not fail unrelated bundle refreshes.
                // The provider function records the secret name before retrieving its value,
                // allowing subsequent provider refreshes to retry the lookup.
                failedProperties.add(propertyName);
                LOG.warn(
                        "Unable to resolve Vault-backed SSL property '{}' ({})",
                        propertyName, e.getClass().getSimpleName());
            }
        }

        return resolved;
    }

    private Map<String, String> findVaultBackedBundleProperties() {
        Map<String, String> properties = new LinkedHashMap<>();
        Set<String> seen = new LinkedHashSet<>();
        MutablePropertySources propertySources = environment.getPropertySources();

        for (PropertySource<?> propertySource : propertySources) {
            String propertySourceName = propertySource.getName();
            if (isResolvedPropertySource(propertySourceName)
                    || "configurationProperties".equals(propertySourceName)) {
                continue;
            }
            if (!(propertySource instanceof EnumerablePropertySource<?> enumerable)) {
                continue;
            }

            for (String sourceName : enumerable.getPropertyNames()) {
                String name = EarlyResolutionPropertySources.canonicalSslBundlePropertyName(sourceName);
                if (name == null || !name.startsWith(SSL_BUNDLE_PREFIX) || !seen.add(name)) {
                    continue;
                }

                // Do not let a lower-precedence Vault placeholder replace an environment-variable override.
                if (hasHigherPrecedenceProperty(propertySources, propertySource, name)) {
                    continue;
                }

                String rawValue = EarlyResolutionPropertySources.asString(propertySource.getProperty(sourceName));
                if (rawValue == null) {
                    continue;
                }

                // Resolve Spring ${...} placeholders before checking for Vault expressions. This is important
                // for values such as ${DB_PASSWORD:{{aws:db-pass}}}: an explicitly configured DB_PASSWORD
                // must take precedence over the Vault fallback.
                String value = AbstractEarlyResolutionPropertiesParser.resolveSpringVaultFallbacks(rawValue, environment);
                if (hasEnabledVaultPlaceholder(value)) {
                    properties.put(name, value);
                }
            }
        }

        return properties;
    }

    private static boolean isResolvedPropertySource(String sourceName) {
        return EARLY_RESOLUTION_PROPERTY_SOURCES.contains(sourceName)
                || REFRESH_PROPERTY_SOURCE.equals(sourceName);
    }

    private static boolean hasHigherPrecedenceProperty(
            MutablePropertySources propertySources, PropertySource<?> currentPropertySource, String propertyName) {
        for (PropertySource<?> propertySource : propertySources) {
            if (propertySource == currentPropertySource) {
                return false;
            }

            String sourceName = propertySource.getName();
            if (isResolvedPropertySource(sourceName) || "configurationProperties".equals(sourceName)) {
                continue;
            }

            // SystemEnvironmentPropertySource already handles standard relaxed aliases. The helper also
            // recognises Spring Boot's additional PRIVATEKEY spelling for SSL bundle properties.
            if (EarlyResolutionPropertySources.containsCanonicalProperty(propertySource, propertyName)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Returns the unexpanded value from the highest-precedence real property source.
     * Spring's Environment.getProperty resolves ${...}; that is not equivalent to the value
     * returned by Camel's PropertiesComponent and can throw for secret values containing
     * literal placeholder syntax. The synthetic configurationProperties source is skipped
     * because it aggregates the underlying sources and performs binding-time resolution.
     */
    private String getRawEffectivePropertyValue(String propertyName) {
        for (PropertySource<?> propertySource : environment.getPropertySources()) {
            if ("configurationProperties".equals(propertySource.getName())) {
                continue;
            }

            if (propertySource instanceof EnumerablePropertySource<?> enumerable) {
                for (String sourceKey : enumerable.getPropertyNames()) {
                    String canonicalName = EarlyResolutionPropertySources.canonicalSslBundlePropertyName(sourceKey);
                    if (propertyName.equals(canonicalName)) {
                        String value = EarlyResolutionPropertySources.asString(propertySource.getProperty(sourceKey));
                        if (value != null) {
                            return value;
                        }
                    }
                }
            }

            String value = EarlyResolutionPropertySources.asString(propertySource.getProperty(propertyName));
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private void applyResolvedProperties(
            Map<String, Object> refreshedProperties, Set<String> failedProperties) throws Exception {
        if ((refreshedProperties.isEmpty() && pendingBundleUpdates.isEmpty()) || sslBundleRegistry == null) {
            return;
        }

        MutablePropertySources propertySources = environment.getPropertySources();
        PropertySource<?> previousRefreshSource = propertySources.get(REFRESH_PROPERTY_SOURCE);
        boolean refreshSourceTouched = false;

        try {
            // Preserve all successful earlier rotations, but use this invocation's
            // changed-property set to determine which bundles require rebuilding.
            Map<String, Object> effectiveRefreshProperties = new LinkedHashMap<>();

            if (previousRefreshSource instanceof MapPropertySource previousMapSource) {
                effectiveRefreshProperties.putAll(previousMapSource.getSource());
            }

            effectiveRefreshProperties.putAll(refreshedProperties);

            MapPropertySource nextRefreshSource = new MapPropertySource(
                    REFRESH_PROPERTY_SOURCE, effectiveRefreshProperties);

            if (previousRefreshSource != null) {
                propertySources.replace(REFRESH_PROPERTY_SOURCE, nextRefreshSource);
            } else {
                propertySources.addFirst(nextRefreshSource);
            }

            refreshSourceTouched = true;

            SslProperties.Bundles bundles = Binder.get(environment)
                    .bind(SSL_BUNDLE_PREFIX.substring(0, SSL_BUNDLE_PREFIX.length() - 1),
                            Bindable.of(SslProperties.Bundles.class))
                    .orElseGet(SslProperties.Bundles::new);

            Set<String> changedBundleNames = findAffectedBundleNames(bundles, refreshedProperties.keySet());
            Set<String> failedBundleNames = findAffectedBundleNames(bundles, failedProperties);

            // If one property changed while another property in the same bundle was unreadable,
            // remember the bundle. The changed value is committed to the refresh source above;
            // on a later poll the unreadable value may return to its startup value and therefore
            // produce no property-level delta. The pending bundle marker must still cause a rebuild.
            Set<String> nextPendingBundleUpdates = new LinkedHashSet<>(pendingBundleUpdates);
            for (String bundleName : changedBundleNames) {
                if (failedBundleNames.contains(bundleName)) {
                    nextPendingBundleUpdates.add(bundleName);
                }
            }

            Set<String> bundlesToUpdate = new LinkedHashSet<>(changedBundleNames);
            bundlesToUpdate.addAll(pendingBundleUpdates);
            bundlesToUpdate.removeAll(failedBundleNames);

            Map<String, SslBundle> updates = createBundleUpdates(bundles, bundlesToUpdate);

            // Preserve deferred work even when every changed bundle is temporarily blocked.
            if (updates.isEmpty()) {
                pendingBundleUpdates.clear();
                pendingBundleUpdates.addAll(nextPendingBundleUpdates);
                return;
            }

            Map<String, SslBundle> previousBundles = new LinkedHashMap<>();
            for (String name : updates.keySet()) {
                previousBundles.put(name, sslBundles.getBundle(name));
            }

            List<String> updatedNames = new ArrayList<>();

            try {
                for (Map.Entry<String, SslBundle> entry : updates.entrySet()) {
                    updatedNames.add(entry.getKey());
                    sslBundleRegistry.updateBundle(entry.getKey(), entry.getValue());
                    LOG.debug(
                            "Updated Spring SSL bundle '{}' after a Camel secret rotation",
                            entry.getKey());
                }
            } catch (Exception e) {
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

            // Commit the pending-state transition only after every registry update has succeeded.
            // If bundle creation or an update handler fails, the outer catch restores the refresh
            // source and leaves the old pending set intact for the provider's next retry.
            nextPendingBundleUpdates.removeAll(updates.keySet());
            pendingBundleUpdates.clear();
            pendingBundleUpdates.addAll(nextPendingBundleUpdates);
        } catch (Exception e) {
            if (refreshSourceTouched) {
                restorePreviousRefreshSource(propertySources, previousRefreshSource);
            }
            throw e;
        }
    }

    private static Set<String> findAffectedBundleNames(
            SslProperties.Bundles bundles, Set<String> propertyNames) {
        Set<String> affected = new LinkedHashSet<>();

        for (String name : bundles.getJks().keySet()) {
            if (hasRefreshedProperty(propertyNames, "jks", name)) {
                affected.add(name);
            }
        }

        for (String name : bundles.getPem().keySet()) {
            if (hasRefreshedProperty(propertyNames, "pem", name)) {
                affected.add(name);
            }
        }

        return affected;
    }

    private Map<String, SslBundle> createBundleUpdates(
            SslProperties.Bundles bundles, Set<String> bundleNamesToUpdate) {

        Map<String, SslBundle> updates = new LinkedHashMap<>();

        for (Map.Entry<String, JksSslBundleProperties> entry : bundles.getJks().entrySet()) {
            String name = entry.getKey();

            if (bundleNamesToUpdate.contains(name)) {
                SslBundle bundle = sslBundleFactory.create(entry.getValue(), resourceLoader);
                bundle.createSslContext();
                updates.put(name, bundle);
            }
        }

        for (Map.Entry<String, PemSslBundleProperties> entry : bundles.getPem().entrySet()) {
            String name = entry.getKey();

            if (bundleNamesToUpdate.contains(name)) {
                String certificate = entry.getValue().getKeystore().getCertificate();
                String privateKey = entry.getValue().getKeystore().getPrivateKey();

                if (certificate != null && !certificate.isBlank()
                        && privateKey != null && !privateKey.isBlank()) {
                    entry.getValue().getKeystore().setVerifyKeys(true);
                }

                SslBundle bundle = sslBundleFactory.create(entry.getValue(), resourceLoader);
                bundle.createSslContext();
                updates.put(name, bundle);
            }
        }

        return updates;
    }

    private static boolean hasRefreshedProperty(Set<String> names, String type, String bundleName) {
        String regularPrefix = SSL_BUNDLE_PREFIX + type + "." + bundleName + ".";
        String bracketedPrefix = SSL_BUNDLE_PREFIX + type + ".[" + bundleName + "].";
        // Spring YAML flattening produces jks[partner.eu], without a dot before '['.
        String yamlBracketedPrefix = SSL_BUNDLE_PREFIX + type + "[" + bundleName + "].";

        for (String name : names) {
            if (name.startsWith(regularPrefix)
                    || name.startsWith(bracketedPrefix)
                    || name.startsWith(yamlBracketedPrefix)) {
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
