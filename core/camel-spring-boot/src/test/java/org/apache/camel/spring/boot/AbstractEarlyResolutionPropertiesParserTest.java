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
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.camel.RuntimeCamelException;
import org.apache.camel.spi.PropertiesFunction;
import org.apache.camel.support.service.ServiceSupport;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.bootstrap.DefaultBootstrapContext;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.origin.OriginTrackedValue;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class AbstractEarlyResolutionPropertiesParserTest {

    private static final String GUARD = "camel.component.test-vault.early-resolve-properties";
    private static final String OVERRIDE_SOURCE = "overridden-camel-test-vault-properties";

    /**
     * Records every key the parser asks the environment for, so that the order in which the guard and the
     * opt-out flag are read can be asserted.
     */
    private static final class RecordingEnvironment extends StandardEnvironment {
        private final List<String> queried = new ArrayList<>();

        @Override
        public String getProperty(String key) {
            queried.add(key);
            return super.getProperty(key);
        }
    }

    /**
     * Stands in for a vault client. Records what it was asked to resolve and fails for a configured set of
     * remainders, so no container or network is needed.
     */
    private static final class StubPropertiesFunction implements PropertiesFunction {
        private final Map<String, String> values;
        private final Set<String> failing;
        private final List<String> applied = new ArrayList<>();

        StubPropertiesFunction(Map<String, String> values, Set<String> failing) {
            this.values = values;
            this.failing = failing;
        }

        @Override
        public String getName() {
            return "test";
        }

        @Override
        public String apply(String remainder) {
            applied.add(remainder);
            if (failing.contains(remainder)) {
                throw new IllegalStateException("cannot resolve " + remainder);
            }
            return values.get(remainder);
        }
    }

    /**
     * A properties function that is a Camel service, as the functions of the Camel vaults are, and counts how often it
     * was stopped.
     */
    private static final class StubServiceFunction extends ServiceSupport implements PropertiesFunction {
        private final Map<String, String> values;
        private int stops;

        StubServiceFunction(Map<String, String> values) {
            this.values = values;
        }

        @Override
        public String getName() {
            return "test";
        }

        @Override
        public String apply(String remainder) {
            if (!values.containsKey(remainder)) {
                throw new IllegalStateException("cannot resolve " + remainder);
            }
            return values.get(remainder);
        }

        @Override
        protected void doStop() {
            stops++;
        }
    }

    /**
     * A parser that keeps the default release of the properties function.
     */
    private static final class DefaultReleaseParser extends AbstractEarlyResolutionPropertiesParser {
        private final PropertiesFunction function;

        DefaultReleaseParser(PropertiesFunction function) {
            this.function = function;
        }

        @Override
        protected String getEarlyResolutionProperty() {
            return GUARD;
        }

        @Override
        protected String getOverridePropertySourceName() {
            return OVERRIDE_SOURCE;
        }

        @Override
        protected PropertiesFunction createPropertiesFunction(ConfigurableEnvironment environment) {
            return function;
        }
    }

    private static final class TestParser extends AbstractEarlyResolutionPropertiesParser {
        private final StubPropertiesFunction function;
        private int factoryCalls;
        private int releaseCalls;
        private boolean failingRelease;

        TestParser(StubPropertiesFunction function) {
            this.function = function;
        }

        @Override
        protected String getEarlyResolutionProperty() {
            return GUARD;
        }

        @Override
        protected String getOverridePropertySourceName() {
            return OVERRIDE_SOURCE;
        }

        @Override
        protected PropertiesFunction createPropertiesFunction(ConfigurableEnvironment environment) {
            factoryCalls++;
            return function;
        }

        @Override
        protected void release(PropertiesFunction propertiesFunction) {
            assertEquals(function, propertiesFunction);
            releaseCalls++;
            if (failingRelease) {
                throw new IllegalStateException("cannot release");
            }
        }
    }

    private static ApplicationEnvironmentPreparedEvent eventFor(ConfigurableEnvironment environment) {
        return new ApplicationEnvironmentPreparedEvent(
                new DefaultBootstrapContext(), new SpringApplication(), new String[0], environment);
    }

    /**
     * Accepts {@code Map<String, ?>} so that both {@code Map.of("k", "v")} (which infers
     * {@code Map<String, String>}) and maps holding an OriginTrackedValue can be passed.
     */
    private static RecordingEnvironment environmentWith(Map<String, ?> properties) {
        RecordingEnvironment environment = new RecordingEnvironment();
        environment.getPropertySources()
                .addFirst(new MapPropertySource("test-properties", new LinkedHashMap<>(properties)));
        return environment;
    }

    @Test
    public void guardDisabledDoesNotBuildTheClient() {
        RecordingEnvironment environment = environmentWith(Map.of(
                "my.secret", "{{test:some/secret}}"));
        TestParser parser = new TestParser(new StubPropertiesFunction(Map.of(), Set.of()));

        parser.onApplicationEvent(eventFor(environment));

        assertEquals(0, parser.factoryCalls,
                "building a vault client while early resolution is disabled would abort startup for every "
                        + "application that never opted in");
        assertNull(environment.getPropertySources().get(OVERRIDE_SOURCE),
                "no override property source may be added when early resolution is disabled");
    }

    @Test
    void releasesThePropertiesFunctionOnceResolved() {
        RecordingEnvironment environment = environmentWith(Map.of(GUARD, "true", "my.secret", "{{test:db}}"));
        TestParser parser = new TestParser(new StubPropertiesFunction(Map.of("db", "pazzword"), Set.of()));

        parser.onApplicationEvent(eventFor(environment));

        assertEquals("pazzword", environment.getProperty("my.secret"));
        assertEquals(1, parser.releaseCalls, "the function is released once the properties are resolved");
    }

    @Test
    void releasesThePropertiesFunctionAlsoWhenResolutionFails() {
        RecordingEnvironment environment = environmentWith(Map.of(GUARD, "true", "my.secret", "{{test:missing}}"));
        TestParser parser = new TestParser(new StubPropertiesFunction(Map.of(), Set.of("missing")));

        assertThrows(RuntimeCamelException.class, () -> parser.onApplicationEvent(eventFor(environment)));

        assertEquals(1, parser.releaseCalls, "the function is released also when startup is aborted");
    }

    @Test
    void aFailingReleaseDoesNotHideTheResolutionError() {
        RecordingEnvironment environment = environmentWith(Map.of(GUARD, "true", "my.secret", "{{test:missing}}"));
        TestParser parser = new TestParser(new StubPropertiesFunction(Map.of(), Set.of("missing")));
        parser.failingRelease = true;

        RuntimeCamelException thrown = assertThrows(RuntimeCamelException.class,
                () -> parser.onApplicationEvent(eventFor(environment)));

        assertTrue(thrown.getMessage().contains("my.secret"),
                "the error must still name the unresolved property, was: " + thrown.getMessage());
        assertEquals(1, parser.releaseCalls);
    }

    @Test
    void aFailingReleaseDoesNotAbortStartup() {
        RecordingEnvironment environment = environmentWith(Map.of(GUARD, "true", "my.secret", "{{test:db}}"));
        TestParser parser = new TestParser(new StubPropertiesFunction(Map.of("db", "pazzword"), Set.of()));
        parser.failingRelease = true;

        parser.onApplicationEvent(eventFor(environment));

        assertEquals("pazzword", environment.getProperty("my.secret"));
        assertEquals(1, parser.releaseCalls);
    }

    @Test
    void stopsAPropertiesFunctionThatIsAServiceByDefault() {
        RecordingEnvironment environment = environmentWith(Map.of(GUARD, "true", "my.secret", "{{test:db}}"));
        StubServiceFunction function = new StubServiceFunction(Map.of("db", "pazzword"));

        new DefaultReleaseParser(function).onApplicationEvent(eventFor(environment));

        assertEquals("pazzword", environment.getProperty("my.secret"));
        assertEquals(1, function.stops, "stopping the function closes what it holds, such as the client of a vault");
    }

    @Test
    void stopsAPropertiesFunctionThatIsAServiceByDefaultAlsoWhenResolutionFails() {
        RecordingEnvironment environment = environmentWith(Map.of(GUARD, "true", "my.secret", "{{test:missing}}"));
        StubServiceFunction function = new StubServiceFunction(Map.of());
        DefaultReleaseParser parser = new DefaultReleaseParser(function);

        assertThrows(RuntimeCamelException.class, () -> parser.onApplicationEvent(eventFor(environment)));

        assertEquals(1, function.stops, "the function is stopped also when startup is aborted");
    }

    @Test
    void releasesAPropertiesFunctionThatIsNotAServiceByDefault() {
        RecordingEnvironment environment = environmentWith(Map.of(GUARD, "true", "my.secret", "{{test:db}}"));
        DefaultReleaseParser parser
                = new DefaultReleaseParser(new StubPropertiesFunction(Map.of("db", "pazzword"), Set.of()));

        parser.onApplicationEvent(eventFor(environment));

        assertEquals("pazzword", environment.getProperty("my.secret"));
    }

    @Test
    public void guardEnabledBuildsTheClientAndAddsTheOverrideSource() {
        RecordingEnvironment environment = environmentWith(Map.of(GUARD, "true"));
        TestParser parser = new TestParser(new StubPropertiesFunction(Map.of(), Set.of()));

        parser.onApplicationEvent(eventFor(environment));

        assertEquals(1, parser.factoryCalls, "the client is built exactly once per event");
        assertNotNull(environment.getPropertySources().get(OVERRIDE_SOURCE),
                "the override source must be registered so later property resolution sees it");
    }

    @Test
    public void resolvesWholeValuePlaceholders() {
        RecordingEnvironment environment = environmentWith(Map.of(
                GUARD, "true",
                "my.secret", "{{test:database/password}}"));
        TestParser parser = new TestParser(
                new StubPropertiesFunction(Map.of("database/password", "pazzword"), Set.of()));

        parser.onApplicationEvent(eventFor(environment));

        assertEquals("pazzword", environment.getProperty("my.secret"),
                "the resolved value must take effect, because the placeholder text is not a usable secret");
    }

    @Test
    public void resolvesPlaceholderWithLiteralPrefixAndSuffix() {
        ConfigurableEnvironment environment = environmentWith(Map.of(
                GUARD, "true",
                "spring.ssl.bundle.jks.client.keystore.location", "base64:{{test:tls/keystore}}",
                "spring.ssl.bundle.jks.client.keystore.password", "{{test:tls/password}}",
                "spring.ssl.bundle.pem.client.truststore.certificate", "{{test:tls/ca}}",
                "literal.suffix", "prefix:{{test:tls/suffix}}:suffix"));
        StubPropertiesFunction function = new StubPropertiesFunction(Map.of(
                "tls/keystore", "c29tZS1iYXNlNjQtZGF0YQ==",
                "tls/password", "changeit",
                "tls/ca", "-----BEGIN CERTIFICATE-----\nY2VydA==\n-----END CERTIFICATE-----",
                "tls/suffix", "resolved"), Set.of());
        TestParser parser = new TestParser(function);

        parser.onApplicationEvent(eventFor(environment));

        assertEquals("base64:c29tZS1iYXNlNjQtZGF0YQ==",
                environment.getProperty("spring.ssl.bundle.jks.client.keystore.location"));
        assertEquals("changeit", environment.getProperty("spring.ssl.bundle.jks.client.keystore.password"));
        assertEquals("-----BEGIN CERTIFICATE-----\nY2VydA==\n-----END CERTIFICATE-----",
                environment.getProperty("spring.ssl.bundle.pem.client.truststore.certificate"));
        assertEquals("prefix:{{test:tls/suffix}}:suffix", environment.getProperty("literal.suffix"),
                "embedded placeholders outside spring.ssl.bundle.* must remain for Camel's normal parser");
        assertEquals(Set.of("tls/keystore", "tls/password", "tls/ca"), Set.copyOf(function.applied));
    }

    @Test
    public void doesNotResolveVaultFallbackWhenSpringPlaceholderIsConfigured() {
        String property = "spring.ssl.bundle.pem.partner.keystore.private-key";
        RecordingEnvironment environment = environmentWith(Map.of(
                GUARD, "true",
                "DB_PASSWORD", "configured-password",
                property, "${DB_PASSWORD:{{test:db-pass}}}"));
        StubPropertiesFunction function = new StubPropertiesFunction(
                Map.of("db-pass", "vault-password"), Set.of());

        new TestParser(function).onApplicationEvent(eventFor(environment));

        assertEquals("configured-password", environment.getProperty(property));
        assertTrue(function.applied.isEmpty(),
                "the Vault fallback must not be read when the Spring placeholder is already configured");
    }

    @Test
    public void resolvesVaultFallbackWhenSpringPlaceholderIsNotConfigured() {
        String property = "spring.ssl.bundle.pem.partner.keystore.private-key";
        RecordingEnvironment environment = environmentWith(Map.of(
                GUARD, "true",
                property, "${DB_PASSWORD:{{test:db-pass}}}"));
        StubPropertiesFunction function = new StubPropertiesFunction(
                Map.of("db-pass", "vault-password"), Set.of());

        new TestParser(function).onApplicationEvent(eventFor(environment));

        assertEquals("vault-password", environment.getProperty(property));
        assertEquals(List.of("db-pass"), function.applied);
    }

    @Test
    public void skipsRelaxedEnvironmentVariableOverrides() {
        String property = "spring.ssl.bundle.pem.partner.keystore.private-key";
        ConfigurableEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource(
                "test-environment", Map.of("SPRING_SSL_BUNDLE_PEM_PARTNER_KEYSTORE_PRIVATE_KEY", "env-key")));
        environment.getPropertySources().addLast(new MapPropertySource("application", Map.of(
                GUARD, "true",
                property, "{{test:private-key}}")));

        StubPropertiesFunction function = new StubPropertiesFunction(
                Map.of("private-key", "vault-key"), Set.of());
        new TestParser(function).onApplicationEvent(eventFor(environment));

        assertEquals("env-key", environment.getProperty(property));
        assertTrue(function.applied.isEmpty(),
                "early resolution must not override a relaxed environment-variable property");
    }

    @Test
    public void leavesNonMatchingValuesAlone() {
        ConfigurableEnvironment environment = environmentWith(Map.of(
                GUARD, "true",
                "multiple.placeholders", "{{test:user}}:{{test:password}}",
                "foreign.prefix", "{{other:host}}",
                "plain.value", "just-a-string"));
        StubPropertiesFunction function = new StubPropertiesFunction(Map.of(
                "user", "resolved-user", "password", "resolved-password", "host", "resolved-host"), Set.of());
        TestParser parser = new TestParser(function);

        parser.onApplicationEvent(eventFor(environment));

        assertEquals(List.of(), function.applied,
                "early resolution handles one placeholder per property value; multiple and foreign placeholders "
                        + "are left for the normal property resolution mechanisms");
        assertEquals("{{test:user}}:{{test:password}}", environment.getProperty("multiple.placeholders"));
        assertEquals("{{other:host}}", environment.getProperty("foreign.prefix"));
        assertEquals("just-a-string", environment.getProperty("plain.value"));
    }

    @Test
    public void stripsOnlyTheLeadingPrefixAndTrailingDelimiters() {
        RecordingEnvironment environment = environmentWith(Map.of(
                GUARD, "true",
                "my.secret", "{{test:a}}b}}"));
        StubPropertiesFunction function = new StubPropertiesFunction(Map.of("a}}b", "resolved"), Set.of());

        new TestParser(function).onApplicationEvent(eventFor(environment));

        assertEquals(List.of("a}}b"), function.applied);
        assertEquals("resolved", environment.getProperty("my.secret"));
    }

    @Test
    public void resolvesSslVaultFallbackWithLiteralDefaultPrefix() {
        String key = "spring.ssl.bundle.jks.partner.keystore.location";
        RecordingEnvironment environment = environmentWith(Map.of(
                GUARD, "true",
                key, "${KEYSTORE_LOCATION:base64:{{test:keystore}}}"));
        StubPropertiesFunction function = new StubPropertiesFunction(Map.of("keystore", "payload"), Set.of());

        new TestParser(function).onApplicationEvent(eventFor(environment));

        assertEquals("base64:payload", environment.getProperty(key));
        assertEquals(List.of("keystore"), function.applied);
    }

    @Test
    public void resolvesCanonicalPrivateKeyEnvironmentVariableName() {
        String key = "spring.ssl.bundle.pem.partner.keystore.private-key";
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("guard", Map.of(GUARD, "true")));
        environment.getPropertySources().addLast(new SystemEnvironmentPropertySource(
                "systemEnvironment",
                Map.of("SPRING_SSL_BUNDLE_PEM_PARTNER_KEYSTORE_PRIVATEKEY", "{{test:private-key}}")));

        StubPropertiesFunction function = new StubPropertiesFunction(
                Map.of("private-key", "resolved-private-key"), Set.of());
        new TestParser(function).onApplicationEvent(eventFor(environment));

        assertEquals("resolved-private-key", environment.getProperty(key));
        assertEquals(List.of("private-key"), function.applied);
    }

    @Test
    public void resolvesSslBundlePropertyDefinedAsAnEnvironmentVariable() {
        String property = "spring.ssl.bundle.jks.partner.keystore.location";
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("guard", Map.of(GUARD, "true")));
        environment.getPropertySources().addLast(new SystemEnvironmentPropertySource(
                "systemEnvironment", Map.of(
                        "SPRING_SSL_BUNDLE_JKS_PARTNER_KEYSTORE_LOCATION", "base64:{{test:keystore}}")));

        StubPropertiesFunction function = new StubPropertiesFunction(Map.of("keystore", "encoded-store"), Set.of());
        new TestParser(function).onApplicationEvent(eventFor(environment));

        assertEquals("base64:encoded-store", environment.getProperty(property),
                "environment-variable SSL bundle values must pass through early Vault resolution");
        assertEquals(List.of("keystore"), function.applied,
                "the runtime value must be resolved exactly once by the provider function");
    }

    @Test
    public void resolvesOrdinaryWholeValuePlaceholderWithNestedJsonRemainder() {
        String property = "my.password";
        String value = "{{test:db:{\"a\":1}}}";
        RecordingEnvironment environment = environmentWith(Map.of(GUARD, "true", property, value));
        StubPropertiesFunction function = new StubPropertiesFunction(
                Map.of("db:{\"a\":1}", "resolved-password"), Set.of());

        new TestParser(function).onApplicationEvent(eventFor(environment));

        assertEquals("resolved-password", environment.getProperty(property));
        assertEquals(List.of("db:{\"a\":1}"), function.applied,
                "ordinary whole-value placeholders retain their original delimiter semantics");
    }

    @Test
    public void canonicalPrivateKeyEnvironmentVariableOverridesApplicationPlaceholder() {
        String key = "spring.ssl.bundle.pem.partner.keystore.private-key";
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("guard", Map.of(GUARD, "true")));
        environment.getPropertySources().addLast(new MapPropertySource(
                "application", Map.of(key, "{{test:private-key}}")));
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource(
                "systemEnvironment",
                Map.of("SPRING_SSL_BUNDLE_PEM_PARTNER_KEYSTORE_PRIVATEKEY", "environment-private-key")));

        StubPropertiesFunction function = new StubPropertiesFunction(Map.of(), Set.of());
        new TestParser(function).onApplicationEvent(eventFor(environment));

        assertEquals("environment-private-key",
                Binder.get(environment).bind(key, String.class).orElse(null));
        assertTrue(function.applied.isEmpty(),
                "the canonical Spring Boot environment-variable name must override the application placeholder");
    }

    @Test
    public void resolvesOriginTrackedValues() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put(GUARD, "true");
        properties.put("my.secret", OriginTrackedValue.of("{{test:database/password}}"));
        RecordingEnvironment environment = environmentWith(properties);
        TestParser parser = new TestParser(
                new StubPropertiesFunction(Map.of("database/password", "pazzword"), Set.of()));

        parser.onApplicationEvent(eventFor(environment));

        assertEquals("pazzword", environment.getProperty("my.secret"),
                "values loaded from application.properties arrive wrapped in OriginTrackedValue");
    }

    @Test
    public void guardDisabledDoesNotReadTheIgnoreFlag() {
        RecordingEnvironment environment = environmentWith(Map.of(
                "my.secret", "{{test:some/secret}}"));
        TestParser parser = new TestParser(new StubPropertiesFunction(Map.of(), Set.of()));

        parser.onApplicationEvent(eventFor(environment));

        assertTrue(environment.queried.contains(GUARD),
                "the guard property must be queried so that the ordering below is actually exercised");
        assertFalse(environment.queried.contains(
                AbstractEarlyResolutionPropertiesParser.IGNORE_RESOLUTION_FAILURES),
                "the opt-out flag is only meaningful once early resolution is enabled, so it must not be "
                        + "evaluated before the guard");
    }

    @Test
    public void failClosedReportsEveryFailingPropertyTogether() {
        RecordingEnvironment environment = environmentWith(Map.of(
                GUARD, "true",
                "first.secret", "{{test:missing/one}}",
                "second.secret", "{{test:missing/two}}"));
        StubPropertiesFunction function = new StubPropertiesFunction(
                Map.of(), Set.of("missing/one", "missing/two"));
        TestParser parser = new TestParser(function);

        RuntimeCamelException thrown = assertThrows(RuntimeCamelException.class,
                () -> parser.onApplicationEvent(eventFor(environment)));

        assertTrue(thrown.getMessage().contains("first.secret"),
                "the failure must name every property that could not be resolved, was: " + thrown.getMessage());
        assertTrue(thrown.getMessage().contains("second.secret"),
                "the failure must name every property that could not be resolved, was: " + thrown.getMessage());
        assertTrue(thrown.getMessage().contains(
                AbstractEarlyResolutionPropertiesParser.IGNORE_RESOLUTION_FAILURES),
                "the failure must point at the opt-out property, was: " + thrown.getMessage());
        assertEquals(2, thrown.getSuppressed().length,
                "each individual failure is attached so its cause survives");
        assertEquals(2, function.applied.size(),
                "aborting on the first failure would hide the remaining broken placeholders from the operator");
    }

    @Test
    public void nullResolutionResultIsTreatedAsAFailure() {
        RecordingEnvironment environment = environmentWith(Map.of(
                GUARD, "true",
                "my.secret", "{{test:missing/subkey}}"));
        TestParser parser = new TestParser(new StubPropertiesFunction(Map.of(), Set.of()));

        RuntimeCamelException thrown = assertThrows(RuntimeCamelException.class,
                () -> parser.onApplicationEvent(eventFor(environment)));

        assertTrue(thrown.getMessage().contains("my.secret"),
                "a null result is a resolution failure like any other, so it must name the property, was: "
                        + thrown.getMessage());
        assertNull(environment.getPropertySources().get(OVERRIDE_SOURCE),
                "a null resolution result must abort startup rather than silently storing no value");
    }

    @Test
    public void failClosedDoesNotRegisterAnOverrideSource() {
        RecordingEnvironment environment = environmentWith(Map.of(
                GUARD, "true",
                "my.secret", "{{test:missing}}"));
        TestParser parser = new TestParser(new StubPropertiesFunction(Map.of(), Set.of("missing")));

        assertThrows(RuntimeCamelException.class, () -> parser.onApplicationEvent(eventFor(environment)));

        assertNull(environment.getPropertySources().get(OVERRIDE_SOURCE),
                "a partially populated override source must not be left behind after an aborted startup");
    }

    @Test
    public void ignoreResolutionFailuresKeepsStartupGoing() {
        RecordingEnvironment environment = environmentWith(Map.of(
                GUARD, "true",
                AbstractEarlyResolutionPropertiesParser.IGNORE_RESOLUTION_FAILURES, "true",
                "good.secret", "{{test:present}}",
                "bad.secret", "{{test:missing}}"));
        TestParser parser = new TestParser(
                new StubPropertiesFunction(Map.of("present", "resolved"), Set.of("missing")));

        assertDoesNotThrow(() -> parser.onApplicationEvent(eventFor(environment)));

        assertEquals("resolved", environment.getProperty("good.secret"),
                "a failure elsewhere must not discard the values that did resolve");
        assertEquals("{{test:missing}}", environment.getProperty("bad.secret"),
                "in tolerant mode the unresolved placeholder is deliberately left in place");
    }

    @Test
    public void preservesHighestPrecedencePlaceholderForDuplicateKeys() {
        RecordingEnvironment environment = new RecordingEnvironment();
        environment.getPropertySources().addLast(new MapPropertySource("application.properties", Map.of(
                "my.secret", "{{test:default-secret}}")));
        environment.getPropertySources().addFirst(new MapPropertySource("application-prod.properties", Map.of(
                "my.secret", "{{test:prod-secret}}")));
        environment.getPropertySources().addFirst(new MapPropertySource("guard", Map.of(GUARD, "true")));
        StubPropertiesFunction function = new StubPropertiesFunction(
                Map.of("prod-secret", "from-prod", "default-secret", "from-default"), Set.of());
        TestParser parser = new TestParser(function);

        parser.onApplicationEvent(eventFor(environment));

        assertEquals("from-prod", environment.getProperty("my.secret"),
                "the highest-precedence placeholder must win when the same key appears in multiple sources");
        assertEquals(List.of("prod-secret"), function.applied,
                "the lower-precedence duplicate must not contact the vault backend");
    }

    @Test
    public void skipsLowerPrecedencePlaceholderWhenHigherPrecedenceDefinesKey() {
        RecordingEnvironment environment = new RecordingEnvironment();
        environment.getPropertySources().addLast(new MapPropertySource("application.properties", Map.of(
                "my.secret", "{{test:missing}}")));
        environment.getPropertySources().addFirst(new MapPropertySource("application-prod.properties", Map.of(
                "my.secret", "plain-value")));
        environment.getPropertySources().addFirst(new MapPropertySource("guard", Map.of(GUARD, "true")));
        StubPropertiesFunction function = new StubPropertiesFunction(Map.of(), Set.of("missing"));
        TestParser parser = new TestParser(function);

        assertDoesNotThrow(() -> parser.onApplicationEvent(eventFor(environment)));

        assertEquals(List.of(), function.applied,
                "a shadowed lower-precedence placeholder must not be resolved");
        assertEquals("plain-value", environment.getProperty("my.secret"));
    }
    @Test
    public void leavesEmbeddedVaultPlaceholdersInOrdinaryPropertiesForCamelToResolve() {
        String value = "login password=\"{{test:kafka-pass}}\";";
        RecordingEnvironment environment = environmentWith(Map.of(GUARD, "true", "my.jaas", value));
        StubPropertiesFunction function = new StubPropertiesFunction(Map.of("kafka-pass", "resolved"), Set.of());

        new TestParser(function).onApplicationEvent(eventFor(environment));

        assertEquals(value, environment.getProperty("my.jaas"));
        assertTrue(function.applied.isEmpty(),
                "embedded placeholders outside spring.ssl.bundle.* must remain for Camel's normal parser");
    }

    @Test
    public void usesTheFirstClosingDelimiterForVaultPlaceholderInsideSslMaterial() {
        String key = "spring.ssl.bundle.pem.partner.keystore.certificate";
        String value = "{\"a\":{\"k\":\"{{test:certificate}}\"}}";
        RecordingEnvironment environment = environmentWith(Map.of(GUARD, "true", key, value));
        StubPropertiesFunction function = new StubPropertiesFunction(Map.of("certificate", "resolved-cert"), Set.of());

        new TestParser(function).onApplicationEvent(eventFor(environment));

        assertEquals("{\"a\":{\"k\":\"resolved-cert\"}}", environment.getProperty(key));
        assertEquals(List.of("certificate"), function.applied,
                "JSON closing braces after the Vault expression must not be passed to the properties function");
    }

    @Test
    public void prefersConfiguredSpringPropertyOverNestedVaultFallback() {
        String key = "spring.ssl.bundle.pem.partner.keystore.private-key";
        RecordingEnvironment environment = environmentWith(Map.of(
                GUARD, "true",
                "DB_PASSWORD", "configured-password",
                key, "${DB_PASSWORD:{{test:db-pass}}}"));
        StubPropertiesFunction function = new StubPropertiesFunction(Map.of("db-pass", "vault-password"), Set.of());

        new TestParser(function).onApplicationEvent(eventFor(environment));

        assertEquals("configured-password", environment.getProperty(key));
        assertTrue(function.applied.isEmpty(),
                "the Vault fallback must not be requested when the Spring property is present");
    }

    @Test
    public void resolvesNestedVaultFallbackWhenSpringPropertyIsAbsent() {
        String key = "spring.ssl.bundle.pem.partner.keystore.private-key";
        RecordingEnvironment environment = environmentWith(Map.of(
                GUARD, "true",
                key, "${DB_PASSWORD:{{test:db-pass}}}"));
        StubPropertiesFunction function = new StubPropertiesFunction(Map.of("db-pass", "vault-password"), Set.of());

        new TestParser(function).onApplicationEvent(eventFor(environment));

        assertEquals("vault-password", environment.getProperty(key));
        assertEquals(List.of("db-pass"), function.applied);
    }



    @Test
    public void resolvesPrivateKeyPasswordEnvironmentAliasesWithBootMapping() {
        String keyStorePassword = "spring.ssl.bundle.pem.partner.keystore.private-key-password";
        String trustStorePassword = "spring.ssl.bundle.pem.partner.truststore.private-key-password";

        RecordingEnvironment environment = environmentWith(Map.of(GUARD, "true"));
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource(
                "systemEnvironment", Map.of(
                        "SPRING_SSL_BUNDLE_PEM_PARTNER_KEYSTORE_PRIVATE_KEY_PASSWORD",
                        "{{test:keystore-password}}",
                        "SPRING_SSL_BUNDLE_PEM_PARTNER_TRUSTSTORE_PRIVATEKEYPASSWORD",
                        "{{test:truststore-password}}")));

        StubPropertiesFunction function = new StubPropertiesFunction(Map.of(
                "keystore-password", "resolved-keystore-password",
                "truststore-password", "resolved-truststore-password"), Set.of());

        new TestParser(function).onApplicationEvent(eventFor(environment));

        assertEquals("resolved-keystore-password",
                Binder.get(environment).bind(keyStorePassword, String.class).orElse(null));
        assertEquals("resolved-truststore-password",
                Binder.get(environment).bind(trustStorePassword, String.class).orElse(null));
        assertEquals(Set.of("keystore-password", "truststore-password"), Set.copyOf(function.applied));
    }

    @Test
    public void honoursAllBootPrivateKeyEnvironmentAliasesOverLowerPrecedenceVaultValues() {
        String[][] aliases = {
                {"SPRING_SSL_BUNDLE_PEM_PARTNER_KEYSTORE_PRIVATEKEY",
                        "spring.ssl.bundle.pem.partner.keystore.private-key"},
                {"SPRING_SSL_BUNDLE_PEM_PARTNER_KEYSTORE_PRIVATE_KEY",
                        "spring.ssl.bundle.pem.partner.keystore.private-key"},
                {"SPRING_SSL_BUNDLE_PEM_PARTNER_KEYSTORE_PRIVATEKEYPASSWORD",
                        "spring.ssl.bundle.pem.partner.keystore.private-key-password"},
                {"SPRING_SSL_BUNDLE_PEM_PARTNER_KEYSTORE_PRIVATE_KEY_PASSWORD",
                        "spring.ssl.bundle.pem.partner.keystore.private-key-password"},
                {"SPRING_SSL_BUNDLE_PEM_PARTNER_TRUSTSTORE_PRIVATEKEY",
                        "spring.ssl.bundle.pem.partner.truststore.private-key"},
                {"SPRING_SSL_BUNDLE_PEM_PARTNER_TRUSTSTORE_PRIVATE_KEY",
                        "spring.ssl.bundle.pem.partner.truststore.private-key"},
                {"SPRING_SSL_BUNDLE_PEM_PARTNER_TRUSTSTORE_PRIVATEKEYPASSWORD",
                        "spring.ssl.bundle.pem.partner.truststore.private-key-password"},
                {"SPRING_SSL_BUNDLE_PEM_PARTNER_TRUSTSTORE_PRIVATE_KEY_PASSWORD",
                        "spring.ssl.bundle.pem.partner.truststore.private-key-password"}
        };

        for (String[] alias : aliases) {
            StandardEnvironment environment = new StandardEnvironment();
            environment.getPropertySources().replace(
                    StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                    new SystemEnvironmentPropertySource(
                            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                            Map.of(alias[0], "environment-override")));
            environment.getPropertySources().addLast(new MapPropertySource("application", Map.of(
                    GUARD, "true",
                    alias[1], "{{test:must-not-run}}")));

            StubPropertiesFunction function = new StubPropertiesFunction(Map.of(), Set.of("must-not-run"));
            new TestParser(function).onApplicationEvent(eventFor(environment));

            assertEquals("environment-override",
                    Binder.get(environment).bind(alias[1], String.class).orElse(null),
                    "Boot's mapper must recognize " + alias[0] + " as " + alias[1]);
            assertTrue(function.applied.isEmpty(),
                    "the lower-precedence Vault placeholder must not be invoked for " + alias[0]);
        }
    }

    @Test
    public void honoursBootCanonicalEnvironmentOverrideOverLowerPrecedenceVaultPlaceholder() {
        String property = "spring.ssl.bundle.pem.partner.keystore.private-key-password";

        RecordingEnvironment environment = environmentWith(Map.of(
                GUARD, "true",
                property, "{{test:must-not-run}}"));

        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource(
                "systemEnvironment", Map.of(
                        "SPRING_SSL_BUNDLE_PEM_PARTNER_KEYSTORE_PRIVATEKEYPASSWORD",
                        "environment-password")));

        StubPropertiesFunction function = new StubPropertiesFunction(Map.of(), Set.of("must-not-run"));
        new TestParser(function).onApplicationEvent(eventFor(environment));

        assertEquals("environment-password",
                Binder.get(environment).bind(property, String.class).orElse(null));
        assertTrue(function.applied.isEmpty(),
                "the lower-precedence Vault placeholder must not be resolved");
    }

    @Test
    public void prefersConfiguredSpringPropertyWhenVaultFallbackHasLiteralSuffix() {
        String property = "spring.ssl.bundle.jks.partner.keystore.location";

        RecordingEnvironment environment = environmentWith(Map.of(
                GUARD, "true",
                "STORE", "configured-store.p12",
                property, "${STORE:base64:{{test:keystore}}.p12}"));

        StubPropertiesFunction function = new StubPropertiesFunction(
                Map.of("keystore", "vault-store"), Set.of());

        new TestParser(function).onApplicationEvent(eventFor(environment));

        assertEquals("configured-store.p12", environment.getProperty(property));
        assertTrue(function.applied.isEmpty(),
                "a configured Spring value must suppress the Vault fallback");
    }

    @Test
    public void resolvesVaultFallbackAndPreservesItsLiteralSuffix() {
        String property = "spring.ssl.bundle.jks.partner.keystore.location";

        RecordingEnvironment environment = environmentWith(Map.of(
                GUARD, "true",
                property, "${STORE:base64:{{test:keystore}}.p12}"));

        StubPropertiesFunction function = new StubPropertiesFunction(
                Map.of("keystore", "vault-store"), Set.of());

        new TestParser(function).onApplicationEvent(eventFor(environment));

        assertEquals("base64:vault-store.p12", environment.getProperty(property));
        assertEquals(List.of("keystore"), function.applied);
    }

}
