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
package org.apache.camel.component.cyberark.vault;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.component.cyberark.vault.client.ConjurClient;
import org.apache.camel.spring.boot.CamelVaultSslBundleSecretRotationAware;
import org.apache.camel.support.DefaultContextReloadStrategy;
import org.junit.jupiter.api.Test;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.DefaultResourceLoader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CyberArkSslBundleRefreshTaskTest {

    private static final class InMemoryConjurClient implements ConjurClient {
        private final Map<String, String> values = new ConcurrentHashMap<>();
        private final AtomicInteger readCount = new AtomicInteger();
        private final AtomicInteger failOnRead = new AtomicInteger(-1);
        private final AtomicInteger transientFailureCount = new AtomicInteger();

        /** Fail one read after the requested number of successful reads. */
        void failAfterSuccessfulReads(int successfulReads) {
            if (successfulReads < 0) {
                throw new IllegalArgumentException("successfulReads must not be negative");
            }
            failOnRead.set(readCount.get() + successfulReads + 1);
        }

        int getReadCount() {
            return readCount.get();
        }

        int getTransientFailureCount() {
            return transientFailureCount.get();
        }

        private String read(String secretId) {
            int invocation = readCount.incrementAndGet();
            if (failOnRead.compareAndSet(invocation, -1)) {
                transientFailureCount.incrementAndGet();
                throw new IllegalStateException("simulated transient Conjur read failure");
            }
            return values.get(secretId);
        }

        @Override
        public String retrieveSecret(String secretId) {
            return read(secretId);
        }

        @Override
        public String retrieveSecret(String secretId, String version) {
            return read(secretId);
        }

        @Override
        public void createSecret(String secretId, String secretValue) {
            values.put(secretId, secretValue);
        }

        @Override
        public String authenticate() {
            return "test-token";
        }

        @Override
        public void close() {
        }
    }

    /** The client is supplied by the test; do not connect to a Conjur server during service startup. */
    private static final class TestPropertiesFunction extends CyberArkVaultPropertiesFunction {
        TestPropertiesFunction(ConjurClient client) {
            super(client);
        }

        @Override
        protected void doStart() {
            // The in-memory Conjur client is already initialized.
        }
    }

    @Test
    void refreshTaskSeesSslOnlySecretLoadedAfterTheTaskStarts() throws Exception {
        InMemoryConjurClient client = new InMemoryConjurClient();
        client.values.put("tls/protocol", "TLSv1.2");

        TestPropertiesFunction function = new TestPropertiesFunction(client);
        DefaultCamelContext camelContext = new DefaultCamelContext();
        function.setCamelContext(camelContext);
        camelContext.getPropertiesComponent().addPropertiesFunction(function);

        DefaultContextReloadStrategy reload = new DefaultContextReloadStrategy();
        camelContext.addService(reload);

        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("application", Map.of(
                "camel.vault.cyberark.refreshEnabled", "true",
                "spring.ssl.bundle.jks.partner.protocol", "{{cyberark:tls/protocol}}")));
        DefaultSslBundleRegistry sslRegistry = new DefaultSslBundleRegistry();
        sslRegistry.registerBundle("partner", SslBundle.systemDefault());

        CyberArkVaultReloadTriggerTask task = new CyberArkVaultReloadTriggerTask();
        task.setCamelContext(camelContext);

        try {
            // Start Camel and the provider task before constructing the SSL listener. This
            // simulates lazy bean creation while keeping the scheduled task fully operational.
            camelContext.start();
            task.start();

            CamelVaultSslBundleSecretRotationAware listener = new CamelVaultSslBundleSecretRotationAware(
                    camelContext, environment, sslRegistry, sslRegistry, new DefaultResourceLoader());
            camelContext.getRegistry().bind("camelVaultSslBundleSecretRotationAware", listener);

            assertEquals(Set.of("tls/protocol"), function.getSecrets(),
                    "the real SSL listener must register SSL-only Conjur secrets with the runtime function");
            assertTrue(function.getLoadedSecretFingerprints().keySet().containsAll(function.getSecrets()),
                    "CyberArk must retain fingerprints for values resolved by the startup listener");
            SslBundle initialBundle = sslRegistry.getBundle("partner");
            assertEquals("TLSv1.2", initialBundle.getProtocol(),
                    "the configured Vault value must be bound into the initial Spring SSL bundle");

            task.run();
            assertEquals(0, reload.getReloadCounter(),
                    "the first poll must use the fingerprint registered by SSL startup resolution as its baseline");

            client.values.put("tls/protocol", "TLSv1.3");
            task.run();

            assertEquals(1, reload.getReloadCounter(),
                    "a change to an SSL-only CyberArk secret must trigger the existing provider refresh task");
            assertTrue(task.getUpdates().containsKey("tls/protocol"));
            assertTrue(function.getLoadedSecretFingerprints().containsKey("tls/protocol"));
            assertNotSame(initialBundle, sslRegistry.getBundle("partner"),
                    "the actual SecretRotationAware listener must publish a new SSL bundle");
            assertEquals("TLSv1.3", sslRegistry.getBundle("partner").getProtocol(),
                    "the refreshed bundle must contain the newly resolved Vault property value");
        } finally {
            task.stop();
            camelContext.stop();
        }
    }

    @Test
    void providerTaskAcknowledgesRotationAndListenerRetryRecoversWithoutAnotherNotification() throws Exception {
        InMemoryConjurClient client = new InMemoryConjurClient();
        client.values.put("tls/protocol", "TLSv1.2");

        TestPropertiesFunction function = new TestPropertiesFunction(client);
        DefaultCamelContext camelContext = new DefaultCamelContext();
        function.setCamelContext(camelContext);
        camelContext.getPropertiesComponent().addPropertiesFunction(function);

        DefaultContextReloadStrategy reload = new DefaultContextReloadStrategy();
        camelContext.addService(reload);

        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("application", Map.of(
                "camel.vault.cyberark.refreshEnabled", "true",
                "spring.ssl.bundle.jks.partner.protocol", "{{cyberark:tls/protocol}}")));
        DefaultSslBundleRegistry sslRegistry = new DefaultSslBundleRegistry();
        sslRegistry.registerBundle("partner", SslBundle.systemDefault());

        CyberArkVaultReloadTriggerTask task = new CyberArkVaultReloadTriggerTask();
        task.setCamelContext(camelContext);

        try {
            // Start the real provider task before creating the listener. The listener's
            // constructor registers its real Camel startup callback and resolves the
            // SSL-only property after Camel has already started.
            camelContext.start();
            task.start();

            CamelVaultSslBundleSecretRotationAware listener = new CamelVaultSslBundleSecretRotationAware(
                    camelContext, environment, sslRegistry, sslRegistry, new DefaultResourceLoader());
            camelContext.getRegistry().bind("camelVaultSslBundleSecretRotationAware", listener);

            assertEquals(Set.of("tls/protocol"), function.getSecrets(),
                    "the real SSL listener must register the SSL-only secret with CyberArk");
            SslBundle initialBundle = sslRegistry.getBundle("partner");
            assertEquals("TLSv1.2", initialBundle.getProtocol(),
                    "the startup callback must publish the initial Vault-backed value");

            // Establish the provider task's initial fingerprint baseline.
            task.run();
            assertEquals(0, reload.getReloadCounter());

            client.values.put("tls/protocol", "TLSv1.3");
            int readsBeforeRotation = client.getReadCount();
            // One read is the provider task's fingerprint poll. The next read is
            // the listener resolving the changed SSL property during tryReload().
            // Fail that listener-side read once; its own scheduler must recover it.
            client.failAfterSuccessfulReads(1);

            task.run();

            assertTrue(task.getUpdates().containsKey("tls/protocol"),
                    "the actual CyberArk refresh task must detect the changed fingerprint");
            assertEquals(1, reload.getReloadCounter(),
                    "the provider task must invoke the context reload and the real SecretRotationAware listener");
            assertEquals(1, client.getTransientFailureCount(),
                    "the SSL listener must encounter the injected transient read failure");
            assertEquals(0, task.getFailedReloads(),
                    "the listener must return normally after scheduling its independent retry, allowing the "
                            + "provider task to acknowledge this notification");

            // Do not call task.run() again and do not send another provider event.
            // The extra read and bundle replacement must come from the listener's
            // scheduled retry, not from CyberArk polling the same fingerprint again.
            long deadline = System.nanoTime() + 10_000_000_000L;
            int expectedMinimumReads = readsBeforeRotation + 3; // poll + failed resolve + retry resolve
            while (System.nanoTime() < deadline
                    && (client.getReadCount() < expectedMinimumReads
                            || !"TLSv1.3".equals(sslRegistry.getBundle("partner").getProtocol()))) {
                Thread.sleep(25);
            }

            assertTrue(client.getReadCount() >= expectedMinimumReads,
                    "the independent listener retry must perform another Conjur read without a provider poll");
            assertNotSame(initialBundle, sslRegistry.getBundle("partner"),
                    "the scheduled retry must replace the active bundle");
            assertEquals("TLSv1.3", sslRegistry.getBundle("partner").getProtocol(),
                    "the bundle must eventually contain the rotated secret value");
            assertEquals(0, task.getFailedReloads(),
                    "the provider notification was already acknowledged; recovery must not need another task run");
        } finally {
            task.stop();
            camelContext.stop();
        }
    }

}
