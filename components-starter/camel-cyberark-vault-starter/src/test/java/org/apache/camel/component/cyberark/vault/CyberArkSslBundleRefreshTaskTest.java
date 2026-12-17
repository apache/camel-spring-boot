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
}
