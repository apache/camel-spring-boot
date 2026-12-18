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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

import org.apache.camel.component.hashicorp.vault.HashicorpVaultPropertiesFunction;
import org.apache.camel.test.infra.hashicorp.vault.services.HashicorpServiceFactory;
import org.apache.camel.test.infra.hashicorp.vault.services.HashicorpVaultService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.core.io.ClassPathResource;
import org.springframework.vault.authentication.TokenAuthentication;
import org.springframework.vault.client.VaultEndpoint;
import org.springframework.vault.core.VaultKeyValueOperations;
import org.springframework.vault.core.VaultKeyValueOperationsSupport;
import org.springframework.vault.core.VaultTemplate;

class CamelVaultSslBundleHashicorpTest {

    @RegisterExtension
    static HashicorpVaultService service = HashicorpServiceFactory.createService();

    @Test
    void rotatesRealPemMaterialAndUsesTheNewCertificateOnTlsHandshake() throws Exception {
        VaultEndpoint endpoint = new VaultEndpoint();
        endpoint.setHost(service.host());
        endpoint.setPort(service.port());
        endpoint.setScheme("http");
        VaultTemplate client = new VaultTemplate(endpoint, new TokenAuthentication(service.token()));
        VaultKeyValueOperations operations = client.opsForKeyValue(
                "secret", VaultKeyValueOperationsSupport.KeyValueBackend.versioned());
        String prefix = "camel-tls-" + UUID.randomUUID().toString().replace("-", "");
        String certificateSecret = prefix + "-cert";
        String privateKeySecret = prefix + "-key";
        try {
            operations.put(certificateSecret, Map.of("value", readFixture("certificate-a.pem")));
            operations.put(privateKeySecret, Map.of("value", readFixture("private-key-a.pem")));
            HashicorpVaultPropertiesFunction function = new HashicorpVaultPropertiesFunction(client);
            CamelVaultSslBundleTestSupport.assertSslBundleRefresh(
                    "{{hashicorp:secret:" + certificateSecret + "#value}}",
                    "{{hashicorp:secret:" + privateKeySecret + "#value}}",
                    function,
                    () -> operations.put(certificateSecret, Map.of("value", "not a PEM certificate")),
                    () -> operations.put(certificateSecret, Map.of("value", readFixture("certificate-b.pem"))),
                    () -> {
                        operations.put(certificateSecret, Map.of("value", readFixture("certificate-b.pem")));
                        operations.put(privateKeySecret, Map.of("value", readFixture("private-key-b.pem")));
                    }, function::getSecrets);
        } finally {
            try {
                operations.delete(certificateSecret);
            } finally {
                operations.delete(privateKeySecret);
            }
        }
    }

    private static String readFixture(String name) {
        try (var input = new ClassPathResource("camel-vault-ssl/" + name).getInputStream()) {
            return new String(input.readAllBytes(), StandardCharsets.US_ASCII);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read TLS test fixture " + name, e);
        }
    }
}
