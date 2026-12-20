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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.google.api.gax.core.NoCredentialsProvider;
import com.google.api.gax.grpc.InstantiatingGrpcChannelProvider;
import com.google.cloud.secretmanager.v1.ProjectName;
import com.google.cloud.secretmanager.v1.Replication;
import com.google.cloud.secretmanager.v1.Secret;
import com.google.cloud.secretmanager.v1.SecretManagerServiceClient;
import com.google.cloud.secretmanager.v1.SecretManagerServiceSettings;
import com.google.cloud.secretmanager.v1.SecretName;
import com.google.cloud.secretmanager.v1.SecretPayload;
import com.google.protobuf.ByteString;
import io.grpc.ManagedChannelBuilder;
import org.apache.camel.component.google.secret.manager.GoogleSecretManagerPropertiesFunction;
import org.apache.camel.test.infra.google.secret.manager.services.GoogleSecretManagerService;
import org.apache.camel.test.infra.google.secret.manager.services.GoogleSecretManagerServiceFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.core.io.ClassPathResource;

// Remove once camel-test-infra uses a floci-gcp image whose amd64 binary runs on x86-64-v2 (CAMEL-28617)
@DisabledIfSystemProperty(named = "ci.env.name", matches = "apache\\.org",
                          disabledReason = "The floci-gcp image needs x86-64-v3 (AVX2), which the ASF Jenkins agents lack: https://github.com/floci-io/floci-gcp/issues/1009")
class CamelVaultSslBundleGoogleTest {

    @RegisterExtension
    static GoogleSecretManagerService service = GoogleSecretManagerServiceFactory.createService();

    @Test
    void rotatesRealPemMaterialAndUsesTheNewCertificateOnTlsHandshake() throws Exception {
        SecretManagerServiceSettings settings = SecretManagerServiceSettings.newBuilder()
                .setTransportChannelProvider(InstantiatingGrpcChannelProvider.newBuilder()
                        .setEndpoint(service.endpoint())
                        .setChannelConfigurator(ManagedChannelBuilder::usePlaintext)
                        .build())
                .setCredentialsProvider(NoCredentialsProvider.create())
                .build();
        try (SecretManagerServiceClient client = SecretManagerServiceClient.create(settings)) {
            String projectId = service.projectId();
            String prefix = "camel-tls-" + UUID.randomUUID().toString().replace("-", "");
            String certificateSecret = prefix + "-cert";
            String privateKeySecret = prefix + "-key";
            List<String> created = new ArrayList<>();
            try {
                Secret certificate = createSecret(client, projectId, certificateSecret);
                created.add(certificateSecret);
                client.addSecretVersion(certificate.getName(), payload(readFixture("certificate-a.pem")));
                Secret privateKey = createSecret(client, projectId, privateKeySecret);
                created.add(privateKeySecret);
                client.addSecretVersion(privateKey.getName(), payload(readFixture("private-key-a.pem")));

                GoogleSecretManagerPropertiesFunction function
                        = new GoogleSecretManagerPropertiesFunction(client, projectId);
                CamelVaultSslBundleTestSupport.assertSslBundleRefresh(
                        "{{gcp:" + certificateSecret + "}}", "{{gcp:" + privateKeySecret + "}}",
                        function,
                        () -> client.addSecretVersion(certificate.getName(), payload("not a PEM certificate")),
                        () -> client.addSecretVersion(certificate.getName(), payload(readFixture("certificate-b.pem"))),
                        () -> {
                            client.addSecretVersion(certificate.getName(), payload(readFixture("certificate-b.pem")));
                            client.addSecretVersion(privateKey.getName(), payload(readFixture("private-key-b.pem")));
                        }, function::getSecrets);
            } finally {
                for (String secret : created) {
                    client.deleteSecret(SecretName.of(projectId, secret));
                }
            }
        }
    }

    private static Secret createSecret(SecretManagerServiceClient client, String projectId, String name) {
        return client.createSecret(ProjectName.of(projectId), name,
                Secret.newBuilder().setReplication(Replication.newBuilder()
                        .setAutomatic(Replication.Automatic.newBuilder().build()).build()).build());
    }

    private static SecretPayload payload(String value) {
        return SecretPayload.newBuilder().setData(ByteString.copyFromUtf8(value)).build();
    }

    private static String readFixture(String name) {
        try (var input = new ClassPathResource("camel-vault-ssl/" + name).getInputStream()) {
            return new String(input.readAllBytes(), StandardCharsets.US_ASCII);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read TLS test fixture " + name, e);
        }
    }
}
