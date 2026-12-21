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
import java.util.UUID;

import com.azure.security.keyvault.secrets.SecretClient;
import com.azure.security.keyvault.secrets.models.KeyVaultSecret;
import org.apache.camel.component.azure.key.vault.KeyVaultPropertiesFunction;
import org.apache.camel.test.infra.azure.key.vault.clients.AzureKeyVaultClientUtils;
import org.apache.camel.test.infra.azure.key.vault.services.AzureKeyVaultService;
import org.apache.camel.test.infra.azure.key.vault.services.AzureKeyVaultServiceFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.core.io.ClassPathResource;

// Remove once camel-test-infra uses a floci-az image whose amd64 binary runs on x86-64-v2 (CAMEL-28617)
@DisabledIfSystemProperty(named = "ci.env.name", matches = "apache\\.org",
                          disabledReason = "The floci-az image needs x86-64-v3 (AVX2), which the ASF Jenkins agents lack: https://github.com/floci-io/floci-az/issues/1036")
class CamelVaultSslBundleAzureTest {

    @RegisterExtension
    static AzureKeyVaultService service = AzureKeyVaultServiceFactory.createService();

    @Test
    void rotatesRealPemMaterialAndUsesTheNewCertificateOnTlsHandshake() throws Exception {
        SecretClient client = AzureKeyVaultClientUtils.getClient();
        String prefix = "cameltls" + UUID.randomUUID().toString().replace("-", "");
        String certificateSecret = prefix + "cert";
        String privateKeySecret = prefix + "key";
        client.setSecret(new KeyVaultSecret(certificateSecret, readFixture("certificate-a.pem")));
        client.setSecret(new KeyVaultSecret(privateKeySecret, readFixture("private-key-a.pem")));

        KeyVaultPropertiesFunction function = new KeyVaultPropertiesFunction(client);
        CamelVaultSslBundleTestSupport.assertSslBundleRefresh(
                "{{azure:" + certificateSecret + "}}", "{{azure:" + privateKeySecret + "}}",
                function,
                () -> client.setSecret(new KeyVaultSecret(certificateSecret, "not a PEM certificate")),
                () -> client.setSecret(new KeyVaultSecret(certificateSecret, readFixture("certificate-b.pem"))),
                () -> {
                    client.setSecret(new KeyVaultSecret(certificateSecret, readFixture("certificate-b.pem")));
                    client.setSecret(new KeyVaultSecret(privateKeySecret, readFixture("private-key-b.pem")));
                }, function::getSecrets);
    }

    private static String readFixture(String name) {
        try (var input = new ClassPathResource("camel-vault-ssl/" + name).getInputStream()) {
            return new String(input.readAllBytes(), StandardCharsets.US_ASCII);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read TLS test fixture " + name, e);
        }
    }
}
