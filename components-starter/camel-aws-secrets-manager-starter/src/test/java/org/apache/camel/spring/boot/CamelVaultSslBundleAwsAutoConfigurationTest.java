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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import org.apache.camel.CamelContext;
import org.apache.camel.component.aws.secretsmanager.SecretsManagerPropertiesFunction;
import org.apache.camel.spi.ContextReloadStrategy;
import org.apache.camel.support.DefaultContextReloadStrategy;
import org.apache.camel.test.infra.aws.common.services.AWSService;
import org.apache.camel.test.infra.aws2.services.AWSLocalContainerInfraService;
import org.apache.camel.test.infra.aws2.services.AWSServiceFactory;
import org.apache.camel.test.infra.aws2.services.AWSTestServices;
import org.apache.camel.test.infra.aws2.services.Service;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundleRegistry;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.ConfigurableApplicationContext;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.CreateSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.DeleteSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.PutSecretValueRequest;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.CreateQueueRequest;
import software.amazon.awssdk.services.sqs.model.DeleteQueueRequest;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CamelVaultSslBundleAwsAutoConfigurationTest {

    /** LocalStack must expose both APIs through the same endpoint used by Camel's AWS refresh task. */
    private static final class SecretsManagerAndSqsService extends AWSLocalContainerInfraService implements AWSService {
        SecretsManagerAndSqsService() {
            super(Service.SECRETS_MANAGER, Service.SQS);
        }
    }

    @RegisterExtension
    static AWSService service = AWSServiceFactory.<AWSService>builder()
            .addRemoteMapping(AWSTestServices.AWSRemoteTestService::new)
            .addLocalMapping(SecretsManagerAndSqsService::new)
            .withPropertyNameFormat("%s-service.instance.type")
            .build();

    @Test
    void autoConfiguredSslBundlesRefreshFromSslOnlySecretsThroughTheAwsSqsTask() throws Exception {
        Properties connection = service.getConnectionProperties();
        URI endpoint = URI.create(connection.getProperty("aws.protocol") + "://" + connection.getProperty("aws.host"));
        AwsBasicCredentials credentials = AwsBasicCredentials.create(
                connection.getProperty("aws.access.key"), connection.getProperty("aws.secret.key"));
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String certificateSecret = "camel-ssl-cert-" + suffix;
        String privateKeySecret = "camel-ssl-key-" + suffix;
        String queueName = "camel-ssl-refresh-" + suffix;
        String legacyEarlyResolutionSecret = "databaseTest/password";
        List<String> createdSecrets = new ArrayList<>();
        String queueUrl = null;

        try (SecretsManagerClient secrets = SecretsManagerClient.builder()
                .credentialsProvider(StaticCredentialsProvider.create(credentials))
                .region(Region.of(connection.getProperty("aws.region")))
                .endpointOverride(endpoint)
                .build();
                SqsClient sqs = SqsClient.builder()
                        .credentialsProvider(StaticCredentialsProvider.create(credentials))
                        .region(Region.of(connection.getProperty("aws.region")))
                        .endpointOverride(endpoint)
                        .build()) {

            // This test module already has application.properties containing this early-resolution test value.
            // Seed it so the real Spring Boot environment-prepared listener can resolve every configured property.
            secrets.createSecret(CreateSecretRequest.builder().name(legacyEarlyResolutionSecret)
                    .secretString("legacy-test-value").build());
            createdSecrets.add(legacyEarlyResolutionSecret);
            secrets.createSecret(CreateSecretRequest.builder().name(certificateSecret)
                    .secretString(readFixture("certificate-a.pem")).build());
            createdSecrets.add(certificateSecret);
            secrets.createSecret(CreateSecretRequest.builder().name(privateKeySecret)
                    .secretString(readFixture("private-key-a.pem")).build());
            createdSecrets.add(privateKeySecret);

            queueUrl = sqs.createQueue(CreateQueueRequest.builder()
                    .queueName(queueName)
                    .attributes(Map.of(QueueAttributeName.VISIBILITY_TIMEOUT, "2"))
                    .build()).queueUrl();

            Map<String, Object> applicationProperties = new HashMap<>();
            applicationProperties.put("camel.component.aws-secrets-manager.early-resolve-properties", "true");
            applicationProperties.put("camel.main.context-reload-enabled", "true");
            applicationProperties.put("camel.vault.aws.accessKey", credentials.accessKeyId());
            applicationProperties.put("camel.vault.aws.secretKey", credentials.secretAccessKey());
            applicationProperties.put("camel.vault.aws.region", connection.getProperty("aws.region"));
            applicationProperties.put("camel.vault.aws.overrideEndpoint", "true");
            applicationProperties.put("camel.vault.aws.uriEndpointOverride", endpoint.toString());
            applicationProperties.put("camel.vault.aws.useSqsNotification", "true");
            applicationProperties.put("camel.vault.aws.sqsQueueUrl", queueUrl);
            applicationProperties.put("camel.vault.aws.refreshEnabled", "true");
            applicationProperties.put("camel.vault.aws.refreshPeriod", "250");
            applicationProperties.put("camel.vault.aws.refreshMaxReloadAttempts", "10");

            // Intentionally do not set camel.vault.aws.secrets. The listener must resolve these after startup,
            // which populates the actual runtime PropertiesFunction's secret set for the provider task.
            applicationProperties.put(
                    "spring.ssl.bundle.pem.partner.keystore.certificate", "{{aws:" + certificateSecret + "}}");
            applicationProperties.put(
                    "spring.ssl.bundle.pem.partner.keystore.private-key", "{{aws:" + privateKeySecret + "}}");
            applicationProperties.put(
                    "spring.ssl.bundle.pem.partner.truststore.certificate", "{{aws:" + certificateSecret + "}}");

            try (ConfigurableApplicationContext applicationContext = new SpringApplicationBuilder(TestApplication.class)
                    .web(WebApplicationType.NONE)
                    .properties(applicationProperties)
                    .run()) {

                assertNotNull(applicationContext.getBean(CamelVaultSslBundleSecretRotationAware.class),
                        "the SSL bundle rotation listener must be created by Spring Boot auto-configuration");

                CamelContext camelContext = applicationContext.getBean(CamelContext.class);
                SslBundleRegistry registry = applicationContext.getBean(SslBundleRegistry.class);
                SslBundles sslBundles = applicationContext.getBean(SslBundles.class);
                SecretsManagerPropertiesFunction propertiesFunction
                        = (SecretsManagerPropertiesFunction) camelContext.getPropertiesComponent()
                                .getPropertiesFunction("aws");
                assertTrue(propertiesFunction.getSecrets().containsAll(List.of(certificateSecret, privateKeySecret)),
                        "the after-start callback must register both SSL-only secret names with the runtime function");

                DefaultContextReloadStrategy reload = (DefaultContextReloadStrategy) camelContext
                        .hasService(ContextReloadStrategy.class);
                assertNotNull(reload, "the provider refresh task requires Camel's context reload strategy");
                SslBundle initialBundle = sslBundles.getBundle("partner");
                assertNotNull(initialBundle);
                assertTrue(CamelVaultSslBundleTestSupport.serialNumber(readFixture("certificate-a.pem"))
                                .equals(CamelVaultSslBundleTestSupport.peerCertificateSerialNumber(initialBundle)),
                        "the initial Spring Boot bundle must present certificate A");

                // Rotate only the certificate. The provider task must detect the SSL-only secret without a
                // configured secrets list, and the listener must reject the certificate/key mismatch.
                secrets.putSecretValue(PutSecretValueRequest.builder().secretId(certificateSecret)
                        .secretString(readFixture("certificate-b.pem")).build());
                sendSecretUpdate(sqs, queueUrl, certificateSecret);

                Awaitility.await().pollInterval(Duration.ofMillis(100)).atMost(Duration.ofSeconds(10))
                        .untilAsserted(() -> assertTrue(reload.getFailedCounter() > 0,
                                "the real AWS refresh task must trigger a failed reload for a mismatched key pair"));
                assertSame(initialBundle, sslBundles.getBundle("partner"),
                        "the active bundle must remain unchanged after the mismatched rotation");

                // Complete the pair. The SQS notification is deliberately left unacknowledged after the failed
                // reload and is retried by the provider task after the queue visibility timeout.
                secrets.putSecretValue(PutSecretValueRequest.builder().secretId(privateKeySecret)
                        .secretString(readFixture("private-key-b.pem")).build());

                Awaitility.await().pollInterval(Duration.ofMillis(100)).atMost(Duration.ofSeconds(15))
                        .until(() -> sslBundles.getBundle("partner") != initialBundle);
                SslBundle rotatedBundle = sslBundles.getBundle("partner");
                assertTrue(CamelVaultSslBundleTestSupport.serialNumber(readFixture("certificate-b.pem"))
                                .equals(CamelVaultSslBundleTestSupport.peerCertificateSerialNumber(rotatedBundle)),
                        "a new TLS handshake must present certificate B after the retry succeeds");
            }
        } finally {
            if (queueUrl != null) {
                try (SqsClient sqs = SqsClient.builder()
                        .credentialsProvider(StaticCredentialsProvider.create(credentials))
                        .region(Region.of(connection.getProperty("aws.region")))
                        .endpointOverride(endpoint)
                        .build()) {
                    sqs.deleteQueue(DeleteQueueRequest.builder().queueUrl(queueUrl).build());
                }
            }
            try (SecretsManagerClient secrets = SecretsManagerClient.builder()
                    .credentialsProvider(StaticCredentialsProvider.create(credentials))
                    .region(Region.of(connection.getProperty("aws.region")))
                    .endpointOverride(endpoint)
                    .build()) {
                for (String secret : createdSecrets) {
                    secrets.deleteSecret(DeleteSecretRequest.builder().secretId(secret)
                            .forceDeleteWithoutRecovery(true).build());
                }
            }
        }
    }

    private static void sendSecretUpdate(SqsClient sqs, String queueUrl, String secretId) {
        String message = "{\"detail\":{\"eventSource\":\"secretsmanager.amazonaws.com\","
                + "\"eventName\":\"PutSecretValue\",\"requestParameters\":{\"secretId\":\"" + secretId
                + "\"},\"eventTime\":\"" + Instant.now() + "\"}}";
        sqs.sendMessage(SendMessageRequest.builder().queueUrl(queueUrl).messageBody(message).build());
    }

    private static String readFixture(String name) {
        try (var input = new org.springframework.core.io.ClassPathResource("camel-vault-ssl/" + name).getInputStream()) {
            return new String(input.readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Cannot read TLS test fixture " + name, e);
        }
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApplication {
    }
}
