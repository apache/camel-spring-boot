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

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import org.apache.camel.component.aws.secretsmanager.SecretsManagerPropertiesFunction;
import org.apache.camel.test.infra.aws.common.services.AWSService;
import org.apache.camel.test.infra.aws2.services.AWSServiceFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.CreateSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.DeleteSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.PutSecretValueRequest;

class CamelVaultSslBundleAwsTest {

    @RegisterExtension
    static AWSService service = AWSServiceFactory.createSecretsManagerService();

    @Test
    void rotatesRealPemMaterialAndUsesTheNewCertificateOnTlsHandshake() throws Exception {
        Properties connection = service.getConnectionProperties();
        try (SecretsManagerClient client = SecretsManagerClient.builder()
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        connection.getProperty("aws.access.key"), connection.getProperty("aws.secret.key"))))
                .region(Region.of(connection.getProperty("aws.region")))
                .endpointOverride(URI.create(connection.getProperty("aws.protocol") + "://"
                        + connection.getProperty("aws.host")))
                .build()) {
            String prefix = "camel-tls-" + UUID.randomUUID().toString().replace("-", "");
            String certificateSecret = prefix + "-cert";
            String privateKeySecret = prefix + "-key";
            List<String> created = new ArrayList<>();
            try {
                client.createSecret(CreateSecretRequest.builder().name(certificateSecret)
                        .secretString(readFixture("certificate-a.pem")).build());
                created.add(certificateSecret);
                client.createSecret(CreateSecretRequest.builder().name(privateKeySecret)
                        .secretString(readFixture("private-key-a.pem")).build());
                created.add(privateKeySecret);

                CamelVaultSslBundleTestSupport.assertSslBundleRefresh(
                        "{{aws:" + certificateSecret + "}}", "{{aws:" + privateKeySecret + "}}",
                        new SecretsManagerPropertiesFunction(client),
                        () -> client.putSecretValue(PutSecretValueRequest.builder().secretId(certificateSecret)
                                .secretString("not a PEM certificate").build()),
                        () -> {
                            client.putSecretValue(PutSecretValueRequest.builder().secretId(certificateSecret)
                                    .secretString(readFixture("certificate-b.pem")).build());
                            client.putSecretValue(PutSecretValueRequest.builder().secretId(privateKeySecret)
                                    .secretString(readFixture("private-key-b.pem")).build());
                        });
            } finally {
                for (String secret : created) {
                    client.deleteSecret(DeleteSecretRequest.builder().secretId(secret)
                            .forceDeleteWithoutRecovery(true).build());
                }
            }
        }
    }

    private static String readFixture(String name) {
        try (var input = new org.springframework.core.io.ClassPathResource("camel-vault-ssl/" + name).getInputStream()) {
            return new String(input.readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Cannot read TLS test fixture " + name, e);
        }
    }
}
