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
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.time.Duration;

import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.spi.PropertiesFunction;
import org.apache.camel.spi.SecretRotationAware;
import org.apache.camel.spi.SecretRotationException;
import org.apache.camel.support.DefaultContextReloadStrategy;
import org.apache.camel.support.SimpleRegistry;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.ssl.JksSslBundleProperties;
import org.springframework.boot.autoconfigure.ssl.PemSslBundleProperties;
import org.springframework.boot.autoconfigure.ssl.PropertiesSslBundle;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.ResourceLoader;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CamelVaultSslBundleSecretRotationAwareTest {

    private static final String PARTNER_PROTOCOL = "spring.ssl.bundle.jks.partner.protocol";
    private static final String PARTNER_PLACEHOLDER = "{{aws:partner-tls-protocol}}";
    private static final String OTHER_PROTOCOL = "spring.ssl.bundle.jks.other.protocol";
    private static final String OTHER_PLACEHOLDER = "{{aws:other-tls-protocol}}";
    private static final String EARLY_SOURCE = "overridden-camel-aws-secrets-manager-properties";

    /** A deterministic PropertiesFunction registered with Camel's real PropertiesComponent. */
    private static final class TestPropertiesFunction implements PropertiesFunction {
        private final String name;
        private final Map<String, String> values = new HashMap<>();
        private final Set<String> failOnce = new HashSet<>();
        private final List<String> resolved = new ArrayList<>();

        TestPropertiesFunction() {
            this("aws");
        }

        TestPropertiesFunction(String name) {
            this.name = name;
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public String apply(String remainder) {
            resolved.add(remainder);
            if (failOnce.remove(remainder)) {
                throw new IllegalStateException("simulated transient lookup failure");
            }
            String value = values.get(remainder);
            if (value == null) {
                throw new IllegalArgumentException("No test value configured for the requested property");
            }
            return value;
        }

        void put(String key, String value) {
            values.put(key, value);
        }

        void failOnce(String key) {
            failOnce.add(key);
        }
    }

    private static final class TestBundleFactory implements CamelVaultSslBundleSecretRotationAware.SslBundleFactory {
        private final List<String> protocols = new ArrayList<>();
        private final List<String> passwords = new ArrayList<>();

        @Override
        public SslBundle create(JksSslBundleProperties properties, ResourceLoader resourceLoader) {
            protocols.add(properties.getProtocol());
            if (properties.getKeystore() != null && properties.getKeystore().getPassword() != null) {
                passwords.add(properties.getKeystore().getPassword());
            }
            // Exercise Spring Boot's production SSL bundle construction, not a Mockito or dummy bundle.
            return PropertiesSslBundle.get(properties, resourceLoader);
        }

        @Override
        public SslBundle create(PemSslBundleProperties properties, ResourceLoader resourceLoader) {
            protocols.add(properties.getProtocol());
            // This test verifies the PEM property-to-bundle selection path, not PEM parsing.
            return SslBundle.systemDefault();
        }
    }

    private static final class TestContext implements AutoCloseable {
        final DefaultCamelContext camelContext = new DefaultCamelContext();
        final StandardEnvironment environment = new StandardEnvironment();
        final DefaultSslBundleRegistry registry = new DefaultSslBundleRegistry();
        final TestPropertiesFunction propertiesFunction;
        final TestBundleFactory bundleFactory = new TestBundleFactory();
        final CamelVaultSslBundleSecretRotationAware listener;

        TestContext(Map<String, Object> application, Map<String, Object> earlyValues, String... bundleNames) {
            this("aws", EARLY_SOURCE, application, earlyValues, bundleNames);
        }

        TestContext(
                String earlySourceName,
                Map<String, Object> application,
                Map<String, Object> earlyValues,
                String... bundleNames) {
            this("aws", earlySourceName, application, earlyValues, bundleNames);
        }

        TestContext(
                String providerName,
                String earlySourceName,
                Map<String, Object> application,
                Map<String, Object> earlyValues,
                String... bundleNames) {
            Map<String, Object> configured = new LinkedHashMap<>();
            configured.put("camel.vault." + providerName + ".refreshEnabled", "true");
            configured.putAll(application);
            environment.getPropertySources().addFirst(new MapPropertySource("application", configured));
            environment.getPropertySources().addFirst(new MapPropertySource(earlySourceName, earlyValues));
            propertiesFunction = new TestPropertiesFunction(providerName);
            camelContext.getPropertiesComponent().addPropertiesFunction(propertiesFunction);
            for (String bundleName : bundleNames) {
                registry.registerBundle(bundleName, SslBundle.systemDefault());
            }
            listener = new CamelVaultSslBundleSecretRotationAware(
                    camelContext, environment, registry, registry, new DefaultResourceLoader(), bundleFactory);
        }

        MapPropertySource refreshSource() {
            return (MapPropertySource) environment.getPropertySources().get("camel-vault-ssl-bundle-refresh");
        }

        @Override
        public void close() {
            try {
                camelContext.stop();
            } catch (Exception ignored) {
                // The context is deliberately lightweight; preserve the assertion failure, if any.
            }
        }
    }

    @Test
    void resolvesVaultPropertiesAndPublishesOnlyTheBundleWhoseValueChanged() throws Exception {
        try (TestContext test = new TestContext(
                Map.of(PARTNER_PROTOCOL, PARTNER_PLACEHOLDER, OTHER_PROTOCOL, OTHER_PLACEHOLDER),
                Map.of(PARTNER_PROTOCOL, "TLSv1.2", OTHER_PROTOCOL, "TLSv1.2"), "partner", "other")) {
            test.propertiesFunction.put("partner-tls-protocol", "TLSv1.3");
            test.propertiesFunction.put("other-tls-protocol", "TLSv1.2");
            SslBundle partnerBefore = test.registry.getBundle("partner");
            SslBundle otherBefore = test.registry.getBundle("other");

            test.listener.onSecretRotation("partner-rotation");

            SslBundle partnerAfter = test.registry.getBundle("partner");
            assertNotSame(partnerBefore, partnerAfter, "the changed partner bundle must be published");
            assertSame(otherBefore, test.registry.getBundle("other"),
                    "an unchanged bundle must not notify its update handlers");
            assertEquals("TLSv1.3", test.refreshSource().getProperty(PARTNER_PROTOCOL),
                    "the resolved Vault property must be installed in Spring's effective property sources");
            assertEquals(2, test.propertiesFunction.resolved.size(),
                    "both configured SSL-only secrets must be resolved so the runtime function tracks them");
            assertEquals(List.of("TLSv1.3"), test.bundleFactory.protocols,
                    "Spring Boot's Binder must pass the resolved value into the actual bundle factory");

            test.listener.onSecretRotation("unchanged-rotation");
            assertSame(partnerAfter, test.registry.getBundle("partner"),
                    "an unchanged advisory rotation must not republish the bundle");
        }
    }

    @Test
    void skipsTheExactIbmEarlyResolutionSourceAndRefreshesTheOriginalPlaceholder() throws Exception {
        try (TestContext test = new TestContext(
                "ibm",
                "overridden-ibm-secrets-manager-properties",
                Map.of(PARTNER_PROTOCOL, "{{ibm:partner-tls-protocol}}"),
                Map.of(PARTNER_PROTOCOL, "TLSv1.2"), "partner")) {
            test.propertiesFunction.put("partner-tls-protocol", "TLSv1.3");
            SslBundle original = test.registry.getBundle("partner");

            test.listener.onSecretRotation("ibm-source-name");

            assertNotSame(original, test.registry.getBundle("partner"),
                    "the IBM parser's historical source name must not hide its original Vault placeholder");
            assertEquals("TLSv1.3", test.environment.getProperty(PARTNER_PROTOCOL));
            assertEquals(List.of("TLSv1.3"), test.bundleFactory.protocols,
                    "the IBM-backed property must be rebound and passed to the real Spring Boot Binder");
        }
    }

    @Test
    void restoresThePreviousRegistryBundleWhenAnUpdateHandlerFails() throws Exception {
        try (TestContext test = new TestContext(
                Map.of(PARTNER_PROTOCOL, PARTNER_PLACEHOLDER),
                Map.of(PARTNER_PROTOCOL, "TLSv1.2"), "partner")) {
            test.propertiesFunction.put("partner-tls-protocol", "TLSv1.3");
            SslBundle original = test.registry.getBundle("partner");
            test.registry.addBundleUpdateHandler("partner", updated -> {
                throw new IllegalStateException("simulated update-handler failure");
            });

            SecretRotationException exception = assertThrows(SecretRotationException.class,
                    () -> test.listener.onSecretRotation("update-handler-failure"));

            assertEquals("Cannot refresh Vault-backed Spring SSL bundles after a secret rotation",
                    exception.getMessage());
            assertSame(original, test.registry.getBundle("partner"),
                    "the registry must be restored even when an update handler fails");
            assertEquals("TLSv1.2", test.environment.getProperty(PARTNER_PROTOCOL),
                    "the failed refresh source must be rolled back to the previous effective property value");
        }
    }

    @Test
    void retainsEarlierRotationsWhenADifferentBundlePropertyChanges() throws Exception {
        try (TestContext test = new TestContext(
                Map.of(PARTNER_PROTOCOL, PARTNER_PLACEHOLDER, OTHER_PROTOCOL, OTHER_PLACEHOLDER),
                Map.of(PARTNER_PROTOCOL, "TLSv1.2", OTHER_PROTOCOL, "TLSv1.2"), "partner", "other")) {
            test.propertiesFunction.put("partner-tls-protocol", "TLSv1.3");
            test.propertiesFunction.put("other-tls-protocol", "TLSv1.2");
            SslBundle partnerBefore = test.registry.getBundle("partner");
            SslBundle otherBefore = test.registry.getBundle("other");

            test.listener.onSecretRotation("first-rotation");
            SslBundle partnerAfterFirstRotation = test.registry.getBundle("partner");
            assertNotSame(partnerBefore, partnerAfterFirstRotation);
            assertSame(otherBefore, test.registry.getBundle("other"));

            // Rotate only the second bundle. The first bundle must continue to bind from
            // the merged refresh source rather than falling back to the startup value.
            test.propertiesFunction.put("other-tls-protocol", "TLSv1.3");
            test.listener.onSecretRotation("second-rotation");

            assertSame(partnerAfterFirstRotation, test.registry.getBundle("partner"),
                    "a later unrelated rotation must not republish or revert the earlier bundle");
            assertNotSame(otherBefore, test.registry.getBundle("other"));
            assertEquals("TLSv1.3", test.refreshSource().getProperty(PARTNER_PROTOCOL));
            assertEquals("TLSv1.3", test.refreshSource().getProperty(OTHER_PROTOCOL));
            assertEquals(List.of("TLSv1.3", "TLSv1.3"), test.bundleFactory.protocols,
                    "each bundle must be rebuilt from the effective resolved property value");
        }
    }

    @Test
    void comparesRawValuesWhenSecretMaterialContainsSpringPlaceholderSyntax() throws Exception {
        String passwordProperty = "spring.ssl.bundle.jks.partner.keystore.password";
        String secretValue = "Ab${unresolved-placeholder}9";
        try (TestContext test = new TestContext(
                Map.of(passwordProperty, "{{aws:partner-keystore-password}}"),
                Map.of(passwordProperty, "startup-password"), "partner")) {
            test.propertiesFunction.put("partner-keystore-password", secretValue);
            SslBundle initial = test.registry.getBundle("partner");

            assertDoesNotThrow(() -> test.listener.onSecretRotation("password-rotation"),
                    "change detection must not ask Spring to expand placeholder syntax inside a secret");
            SslBundle rotated = test.registry.getBundle("partner");
            assertNotSame(initial, rotated);
            assertEquals(secretValue, test.refreshSource().getProperty(passwordProperty),
                    "the secret must be stored byte-for-byte as returned by the provider function");
            assertEquals(secretValue, test.bundleFactory.passwords.get(0),
                    "Spring Boot binding must receive the literal secret value");

            assertDoesNotThrow(() -> test.listener.onSecretRotation("unchanged-password-rotation"));
            assertSame(rotated, test.registry.getBundle("partner"),
                    "the same literal secret must compare equal on a subsequent notification");
        }
    }

    @Test
    void unreadableSecretDoesNotBlockAnUnrelatedBundleAndIsRetried() throws Exception {
        try (TestContext test = new TestContext(
                Map.of(PARTNER_PROTOCOL, PARTNER_PLACEHOLDER, OTHER_PROTOCOL, OTHER_PLACEHOLDER),
                Map.of(PARTNER_PROTOCOL, "TLSv1.2", OTHER_PROTOCOL, "TLSv1.2"), "partner", "other")) {

            // Establish the initial values before simulating the rotation.
            test.propertiesFunction.put("partner-tls-protocol", "TLSv1.2");
            test.propertiesFunction.put("other-tls-protocol", "TLSv1.2");
            test.camelContext.start();

            SslBundle partnerBefore = test.registry.getBundle("partner");
            SslBundle otherBefore = test.registry.getBundle("other");

            test.propertiesFunction.put("partner-tls-protocol", "TLSv1.3");
            test.propertiesFunction.put("other-tls-protocol", "TLSv1.3");
            test.propertiesFunction.failOnce("partner-tls-protocol");

            assertThrows(SecretRotationException.class,
                    () -> test.listener.onSecretRotation("unrelated-secret-rotation"),
                    "a failed SSL lookup must keep the provider notification pending");

            assertSame(partnerBefore, test.registry.getBundle("partner"),
                    "the bundle with an unreadable property must remain active until provider retry");
            assertNotSame(otherBefore, test.registry.getBundle("other"),
                    "a different readable bundle must still be refreshed before the failure is reported");

            // Simulate the provider's next poll, which retries the still-pending notification.
            test.listener.onSecretRotation("provider-retry-after-transient-failure");
            assertNotSame(partnerBefore, test.registry.getBundle("partner"),
                    "the failed bundle must publish after the provider retries the notification");
        }
    }

    @Test
    void retriesDeferredSameBundleUpdateWhenTheFailedPropertyReturnsItsStartupValue() throws Exception {
        String passwordProperty = "spring.ssl.bundle.jks.partner.keystore.password";
        String passwordPlaceholder = "{{aws:partner-keystore-password}}";

        try (TestContext test = new TestContext(
                Map.of(
                        PARTNER_PROTOCOL, PARTNER_PLACEHOLDER,
                        passwordProperty, passwordPlaceholder),
                Map.of(
                        PARTNER_PROTOCOL, "TLSv1.2",
                        passwordProperty, "startup-password"),
                "partner")) {

            test.propertiesFunction.put("partner-tls-protocol", "TLSv1.2");
            test.propertiesFunction.put("partner-keystore-password", "startup-password");
            test.camelContext.start();

            SslBundle original = test.registry.getBundle("partner");

            test.propertiesFunction.put("partner-tls-protocol", "TLSv1.3");
            test.propertiesFunction.failOnce("partner-keystore-password");

            assertThrows(SecretRotationException.class,
                    () -> test.listener.onSecretRotation("defer-same-bundle-update"),
                    "the provider must retry while one property in the changed bundle is unreadable");

            assertSame(original, test.registry.getBundle("partner"),
                    "a bundle must not be published while one of its Vault properties is unreadable");
            assertEquals("TLSv1.3", test.refreshSource().getProperty(PARTNER_PROTOCOL),
                    "the readable rotated value must be retained while publication is deferred");
            assertEquals("startup-password", test.environment.getProperty(passwordProperty),
                    "the unreadable property must continue using its last effective value");

            // The provider redelivers the pending rotation. The changed protocol remains
            // in the refresh source, and the now-readable password completes the bundle.
            test.listener.onSecretRotation("provider-retry-deferred-same-bundle-update");
            assertNotSame(original, test.registry.getBundle("partner"),
                    "the deferred bundle must publish when the provider retry can read every property");

            assertEquals(List.of("TLSv1.3"), test.bundleFactory.protocols);
            assertEquals(List.of("startup-password"), test.bundleFactory.passwords);
            assertEquals("TLSv1.3", test.refreshSource().getProperty(PARTNER_PROTOCOL));
        }
    }

    @Test
    void startupRegistrationContinuesAfterFailureAndRetriesWithoutProviderNotification() throws Exception {
        try (TestContext test = new TestContext(
                Map.of(PARTNER_PROTOCOL, PARTNER_PLACEHOLDER, OTHER_PROTOCOL, OTHER_PLACEHOLDER),
                Map.of(PARTNER_PROTOCOL, "TLSv1.2", OTHER_PROTOCOL, "TLSv1.2"), "partner", "other")) {

            test.propertiesFunction.put("partner-tls-protocol", "TLSv1.3");
            test.propertiesFunction.put("other-tls-protocol", "TLSv1.2");
            test.propertiesFunction.failOnce("partner-tls-protocol");

            SslBundle partnerBefore = test.registry.getBundle("partner");
            SslBundle otherBefore = test.registry.getBundle("other");

            test.camelContext.start();

            assertTrue(test.propertiesFunction.resolved.containsAll(
                    List.of("partner-tls-protocol", "other-tls-protocol")),
                    "a failed lookup must not stop startup registration of later properties");
            assertSame(partnerBefore, test.registry.getBundle("partner"));
            assertSame(otherBefore, test.registry.getBundle("other"));

            // The failed startup property must recover without waiting for a provider
            // event. This also closes the race where a provider task establishes a
            // first successful polling baseline before it can emit a rotation event.
            Awaitility.await().pollInterval(Duration.ofMillis(50)).atMost(Duration.ofSeconds(10))
                    .untilAsserted(() -> assertNotSame(
                            partnerBefore, test.registry.getBundle("partner")));

            assertSame(otherBefore, test.registry.getBundle("other"),
                    "unchanged properties must not cause an unrelated bundle to be republished");
            assertEquals(List.of("TLSv1.3"), test.bundleFactory.protocols);
        }
    }

    @Test
    void doesNotTreatUserPropertySourcesWithOverriddenPrefixAsInternalSources() throws Exception {
        DefaultCamelContext context = new DefaultCamelContext();
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("overridden-user-settings", Map.of(
                PARTNER_PROTOCOL, PARTNER_PLACEHOLDER)));
        environment.getPropertySources().addLast(new MapPropertySource("application", Map.of(
                "camel.vault.aws.refreshEnabled", "true")));
        TestPropertiesFunction function = new TestPropertiesFunction();
        function.put("partner-tls-protocol", "TLSv1.3");
        context.getPropertiesComponent().addPropertiesFunction(function);
        DefaultSslBundleRegistry registry = new DefaultSslBundleRegistry();
        registry.registerBundle("partner", SslBundle.systemDefault());
        try {
            CamelVaultSslBundleSecretRotationAware listener = new CamelVaultSslBundleSecretRotationAware(
                    context, environment, registry, registry, new DefaultResourceLoader(), new TestBundleFactory());
            listener.onSecretRotation("user-source-prefix-test");

            assertEquals(List.of("partner-tls-protocol"), function.resolved,
                    "a user-owned source whose name starts with overridden- must still be inspected");
            assertEquals("TLSv1.3", environment.getProperty(PARTNER_PROTOCOL),
                    "the user-defined property source must be refreshed normally");
        } finally {
            try {
                context.stop();
            } catch (Exception ignored) {
                // Keep cleanup from obscuring the test result.
            }
        }
    }

    @Test
    void doesNotRegisterOrResolveSslOnlySecretsWhenProviderRefreshIsDisabled() throws Exception {
        DefaultCamelContext context = new DefaultCamelContext();
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("application", Map.of(
                PARTNER_PROTOCOL, PARTNER_PLACEHOLDER)));
        TestPropertiesFunction function = new TestPropertiesFunction();
        function.put("partner-tls-protocol", "TLSv1.3");
        context.getPropertiesComponent().addPropertiesFunction(function);
        DefaultSslBundleRegistry registry = new DefaultSslBundleRegistry();
        registry.registerBundle("partner", SslBundle.systemDefault());
        try {
            new CamelVaultSslBundleSecretRotationAware(
                    context, environment, registry, registry, new DefaultResourceLoader(), new TestBundleFactory());
            context.start();

            assertTrue(function.resolved.isEmpty(),
                    "constructing the SSL listener must not contact Vault when automatic refresh is disabled");
        } finally {
            try {
                context.stop();
            } catch (Exception ignored) {
                // Keep cleanup from obscuring the test result.
            }
        }
    }

    @Test
    void recognisesSpringBootCanonicalPrivateKeyEnvironmentVariableAndHonoursItsPrecedence() throws Exception {
        DefaultCamelContext context = new DefaultCamelContext();
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource(
                "systemEnvironment", Map.of(
                        "SPRING_SSL_BUNDLE_PEM_PARTNER_KEYSTORE_PRIVATEKEY", "environment-private-key")));
        environment.getPropertySources().addLast(new MapPropertySource("application", Map.of(
                "camel.vault.aws.refreshEnabled", "true",
                "spring.ssl.bundle.pem.partner.keystore.private-key", "{{aws:partner-private-key}}")));
        TestPropertiesFunction function = new TestPropertiesFunction();
        context.getPropertiesComponent().addPropertiesFunction(function);
        DefaultSslBundleRegistry registry = new DefaultSslBundleRegistry();
        registry.registerBundle("partner", SslBundle.systemDefault());
        SslBundle original = registry.getBundle("partner");
        try {
            CamelVaultSslBundleSecretRotationAware listener = new CamelVaultSslBundleSecretRotationAware(
                    context, environment, registry, registry, new DefaultResourceLoader(), new TestBundleFactory());
            listener.onSecretRotation("environment-override");

            assertTrue(function.resolved.isEmpty(),
                    "the lower-precedence Vault placeholder must not be invoked when PRIVATEKEY is set");
            assertSame(original, registry.getBundle("partner"));
            assertEquals("environment-private-key",
                    Binder.get(environment)
                            .bind("spring.ssl.bundle.pem.partner.keystore.private-key", String.class)
                            .orElse(null),
                    "Spring Boot's Binder must honour the PRIVATEKEY environment-variable spelling");
        } finally {
            try {
                context.stop();
            } catch (Exception ignored) {
                // Keep cleanup from obscuring the test result.
            }
        }
    }

    @Test
    void startupListenerRegistersSslOnlySecretsWithTheRuntimeFunction() throws Exception {
        try (TestContext test = new TestContext(
                Map.of(PARTNER_PROTOCOL, PARTNER_PLACEHOLDER),
                Map.of(PARTNER_PROTOCOL, "TLSv1.2"), "partner")) {
            test.propertiesFunction.put("partner-tls-protocol", "TLSv1.2");

            // Starting the real Camel context drives ExtendedStartupListener; no explicit
            // camel.vault.aws.secrets list is configured in this environment.
            test.camelContext.start();

            assertTrue(test.propertiesFunction.resolved.contains("partner-tls-protocol"),
                    "the post-start callback must resolve the SSL-only secret through the runtime function");
            assertEquals("TLSv1.2", test.environment.getProperty(PARTNER_PROTOCOL));
        }
    }

    @Test
    void appliesASecretChangeThatOccursBetweenEarlyResolutionAndCamelStartup() throws Exception {
        try (TestContext test = new TestContext(
                Map.of(PARTNER_PROTOCOL, PARTNER_PLACEHOLDER),
                Map.of(PARTNER_PROTOCOL, "TLSv1.2"), "partner")) {
            test.propertiesFunction.put("partner-tls-protocol", "TLSv1.3");
            SslBundle original = test.registry.getBundle("partner");

            test.camelContext.start();

            assertNotSame(original, test.registry.getBundle("partner"),
                    "startup registration must publish a value rotated after early resolution");
            assertEquals("TLSv1.3", test.environment.getProperty(PARTNER_PROTOCOL),
                    "the newer provider value must replace the early-resolution value");
            assertEquals(List.of("TLSv1.3"), test.bundleFactory.protocols,
                    "the new startup value must be parsed by Spring Boot's Binder before publication");
        }
    }

    @Test
    void registersSslOnlySecretsWhenTheListenerIsCreatedAfterCamelAlreadyStarted() throws Exception {
        DefaultCamelContext context = new DefaultCamelContext();
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("application", Map.of(
                "camel.vault.aws.refreshEnabled", "true",
                PARTNER_PROTOCOL, PARTNER_PLACEHOLDER)));
        TestPropertiesFunction function = new TestPropertiesFunction();
        function.put("partner-tls-protocol", "TLSv1.3");
        context.getPropertiesComponent().addPropertiesFunction(function);
        DefaultSslBundleRegistry registry = new DefaultSslBundleRegistry();
        registry.registerBundle("partner", SslBundle.systemDefault());
        TestBundleFactory bundleFactory = new TestBundleFactory();
        try {
            // Models lazy bean creation: Camel starts before the SSL integration bean exists.
            context.start();
            new CamelVaultSslBundleSecretRotationAware(
                    context, environment, registry, registry, new DefaultResourceLoader(), bundleFactory);

            assertTrue(function.resolved.contains("partner-tls-protocol"),
                    "adding the listener after startup must invoke the already-started callback");
            assertEquals("TLSv1.3", environment.getProperty(PARTNER_PROTOCOL));
            assertEquals(List.of("TLSv1.3"), bundleFactory.protocols,
                    "the already-started callback must pass the bound property to the bundle factory");
        } finally {
            try {
                context.stop();
            } catch (Exception ignored) {
                // Preserve the assertion failure if cleanup fails.
            }
        }
    }

    @Test
    void refreshesBracketedBundleNames() throws Exception {
        String bracketedProperty = "spring.ssl.bundle.jks.[partner.eu].protocol";
        try (TestContext test = new TestContext(
                Map.of(bracketedProperty, "{{aws:partner-eu-protocol}}"),
                Map.of(bracketedProperty, "TLSv1.2"), "partner.eu")) {
            test.propertiesFunction.put("partner-eu-protocol", "TLSv1.3");
            SslBundle original = test.registry.getBundle("partner.eu");

            test.listener.onSecretRotation("bracketed-bundle-name");

            assertNotSame(original, test.registry.getBundle("partner.eu"),
                    "a bracketed SSL bundle name must be considered affected by its Vault property");
            assertEquals("TLSv1.3", test.refreshSource().getProperty(bracketedProperty));
            assertEquals(List.of("TLSv1.3"), test.bundleFactory.protocols);
        }
    }

    @Test
    void refreshesYamlBracketedJksBundleNamesWithoutDot() throws Exception {
        String property = "spring.ssl.bundle.jks[partner.eu].protocol";
        try (TestContext test = new TestContext(
                Map.of(property, "{{aws:partner-eu-protocol}}"),
                Map.of(property, "TLSv1.2"), "partner.eu")) {
            test.propertiesFunction.put("partner-eu-protocol", "TLSv1.3");
            SslBundle original = test.registry.getBundle("partner.eu");

            test.listener.onSecretRotation("yaml-bracketed-jks-name");

            assertNotSame(original, test.registry.getBundle("partner.eu"));
            assertEquals("TLSv1.3", test.refreshSource().getProperty(property));
            assertEquals(List.of("TLSv1.3"), test.bundleFactory.protocols);
        }
    }

    @Test
    void refreshesYamlBracketedPemBundleNamesWithoutDot() throws Exception {
        String property = "spring.ssl.bundle.pem[partner.eu].protocol";
        try (TestContext test = new TestContext(
                Map.of(property, "{{aws:partner-eu-protocol}}"),
                Map.of(property, "TLSv1.2"), "partner.eu")) {
            test.propertiesFunction.put("partner-eu-protocol", "TLSv1.3");
            SslBundle original = test.registry.getBundle("partner.eu");

            test.listener.onSecretRotation("yaml-bracketed-pem-name");

            assertNotSame(original, test.registry.getBundle("partner.eu"));
            assertEquals("TLSv1.3", test.refreshSource().getProperty(property));
            assertEquals(List.of("TLSv1.3"), test.bundleFactory.protocols);
        }
    }

    @Test
    void routeRestartDoesNotPublishDeferredBundleAndFullContextRestartReregistersSecrets() throws Exception {
        String passwordProperty = "spring.ssl.bundle.jks.partner.keystore.password";

        SimpleRegistry camelRegistry = new SimpleRegistry();
        DefaultCamelContext context = new DefaultCamelContext(camelRegistry);
        StandardEnvironment environment = new StandardEnvironment();

        environment.getPropertySources().addFirst(new MapPropertySource("application", Map.of(
                "camel.vault.aws.refreshEnabled", "true",
                PARTNER_PROTOCOL, PARTNER_PLACEHOLDER,
                passwordProperty, "{{aws:partner-keystore-password}}")));

        environment.getPropertySources().addFirst(new MapPropertySource(EARLY_SOURCE, Map.of(
                PARTNER_PROTOCOL, "TLSv1.2",
                passwordProperty, "startup-password")));

        TestPropertiesFunction function = new TestPropertiesFunction();
        function.put("partner-tls-protocol", "TLSv1.2");
        function.put("partner-keystore-password", "startup-password");
        context.getPropertiesComponent().addPropertiesFunction(function);

        DefaultSslBundleRegistry registry = new DefaultSslBundleRegistry();
        registry.registerBundle("partner", SslBundle.systemDefault());

        TestBundleFactory bundleFactory = new TestBundleFactory();

        CamelVaultSslBundleSecretRotationAware listener = new CamelVaultSslBundleSecretRotationAware(
                context, environment, registry, registry, new DefaultResourceLoader(), bundleFactory);
        camelRegistry.bind("camelVaultSslBundleSecretRotationAware", SecretRotationAware.class, listener);

        DefaultContextReloadStrategy reloadStrategy = new DefaultContextReloadStrategy();
        context.addService(reloadStrategy);

        context.addRoutes(new RouteBuilder() {
            @Override
            public void configure() {
                from("direct:ssl-startup-retry")
                        .routeId("ssl-startup-retry")
                        .log("SSL bundle retry test route");
            }
        });

        try {
            context.start();

            assertTrue(function.resolved.containsAll(
                    List.of("partner-tls-protocol", "partner-keystore-password")),
                    "startup registration must resolve both SSL-only secrets");

            SslBundle original = registry.getBundle("partner");

            function.put("partner-tls-protocol", "TLSv1.3");
            function.failOnce("partner-keystore-password");

            // The context reload restarts the route. Its startup callback must not
            // rebuild the deferred bundle with the stale password.
            reloadStrategy.onReload("unreadable-password-rotation");

            assertEquals(1, reloadStrategy.getFailedCounter(),
                    "a failed SSL lookup must mark the provider-triggered reload as failed");
            assertSame(original, registry.getBundle("partner"),
                    "route restart must not publish a bundle with the stale password");
            assertTrue(bundleFactory.protocols.isEmpty(),
                    "the deferred bundle must not be constructed during route restart");

            // The provider retries the pending notification. The startup callback must
            // not run again during route restart; the rotation listener completes the bundle.
            reloadStrategy.onReload("retry-unreadable-password-rotation");
            assertEquals(1, reloadStrategy.getReloadCounter());
            assertNotSame(original, registry.getBundle("partner"));

            assertEquals(List.of("TLSv1.3"), bundleFactory.protocols);
            assertEquals(List.of("startup-password"), bundleFactory.passwords);

            // A full context stop/start clears provider tracking and must register
            // SSL-only secrets with the runtime PropertiesFunction again.
            context.stop();
            function.resolved.clear();
            context.start();

            assertTrue(function.resolved.containsAll(
                    List.of("partner-tls-protocol", "partner-keystore-password")),
                    "SSL-only secrets must be re-registered after a full CamelContext restart");
        } finally {
            try {
                context.stop();
            } catch (Exception ignored) {
                // Preserve the assertion failure if cleanup fails.
            }
        }
    }


}
