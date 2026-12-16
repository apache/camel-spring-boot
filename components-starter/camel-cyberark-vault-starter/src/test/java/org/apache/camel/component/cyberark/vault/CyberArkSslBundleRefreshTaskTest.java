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
import org.apache.camel.spi.SecretRotationAware;
import org.apache.camel.support.DefaultContextReloadStrategy;
import org.junit.jupiter.api.Test;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.DefaultResourceLoader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CyberArkSslBundleRefreshTaskTest {

    private static final class InMemoryConjurClient implements ConjurClient {
        private final Map<String, String> values = new ConcurrentHashMap<>();

        @Override
        public String retrieveSecret(String secretId) {
            return values.get(secretId);
        }

        @Override
        public String retrieveSecret(String secretId, String version) {
            return values.get(secretId);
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
        client.values.put("tls/certificate", "certificate-A");
        client.values.put("tls/private-key", "private-key-A");
        client.values.put("tls/ca", "trust-A");

        TestPropertiesFunction function = new TestPropertiesFunction(client);
        DefaultCamelContext camelContext = new DefaultCamelContext();
        function.setCamelContext(camelContext);
        camelContext.getPropertiesComponent().addPropertiesFunction(function);

        DefaultContextReloadStrategy reload = new DefaultContextReloadStrategy();
        camelContext.addService(reload);
        AtomicInteger reloadCallbacks = new AtomicInteger();
        camelContext.getRegistry().bind("testSecretRotationAware",
                (SecretRotationAware) source -> reloadCallbacks.incrementAndGet());

        CyberArkVaultReloadTriggerTask task = new CyberArkVaultReloadTriggerTask();
        task.setCamelContext(camelContext);

        try {
            camelContext.start();
            task.start();

            StandardEnvironment environment = new StandardEnvironment();
            environment.getPropertySources().addFirst(new MapPropertySource("application", Map.of(
                    "spring.ssl.bundle.pem.partner.keystore.certificate", "{{cyberark:tls/certificate}}",
                    "spring.ssl.bundle.pem.partner.keystore.private-key", "{{cyberark:tls/private-key}}",
                    "spring.ssl.bundle.pem.partner.truststore.certificate", "{{cyberark:tls/ca}}")));
            DefaultSslBundleRegistry sslRegistry = new DefaultSslBundleRegistry();
            CamelVaultSslBundleSecretRotationAware listener = new CamelVaultSslBundleSecretRotationAware(
                    camelContext, environment, sslRegistry, sslRegistry, new DefaultResourceLoader());

            // Exercise the after-start registration logic directly. The AWS Spring Boot end-to-end
            // test covers the real application startup callback.
            listener.afterApplicationStart(camelContext);

            assertEquals(Set.of("tls/certificate", "tls/private-key", "tls/ca"), function.getSecrets(),
                    "all SSL-only Conjur secrets must be registered with the runtime properties function");
            assertTrue(function.getLoadedSecretFingerprints().keySet().containsAll(function.getSecrets()),
                    "CyberArk must retain the fingerprints of values loaded by the after-start callback");

            // The task started before the values were loaded, so it must use the function's loaded fingerprints
            // as its baseline on the first poll instead of treating them as untracked secrets.
            client.values.put("tls/certificate", "certificate-B");
            task.run();

            assertEquals(1, reload.getReloadCounter(),
                    "a change to an SSL-only CyberArk secret must trigger the existing provider refresh task");
            assertEquals(1, reloadCallbacks.get());
            assertTrue(task.getUpdates().containsKey("tls/certificate"));
            assertTrue(function.getLoadedSecretFingerprints().containsKey("tls/certificate"));
        } finally {
            task.stop();
            camelContext.stop();
        }
    }
}
