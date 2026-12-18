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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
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
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.ClassPathResource;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.CreateSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.DeleteSecretRequest;
import software.amazon.awssdk.services.secretsmanager.model.PutSecretValueRequest;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.CreateQueueRequest;
import software.amazon.awssdk.services.sqs.model.CreateQueueResponse;
import software.amazon.awssdk.services.sqs.model.DeleteQueueRequest;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CamelVaultSslBundleAwsTest {

    /** LocalStack exposes both APIs through one endpoint; TestService enables dynamic host-port allocation. */
    private static final class SecretsManagerAndSqsTestService
            extends AWSLocalContainerInfraService implements AWSService {
        SecretsManagerAndSqsTestService() {
            super(Service.SECRETS_MANAGER, Service.SQS);
        }
    }

    @RegisterExtension
    static AWSService service = AWSServiceFactory.<AWSService>builder()
            .addRemoteMapping(AWSTestServices.AWSRemoteTestService::new)
            .addLocalMapping(SecretsManagerAndSqsTestService::new)
            .withPropertyNameFormat("%s-service.instance.type")
            .build();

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

                SecretsManagerPropertiesFunction function = new SecretsManagerPropertiesFunction(client);
                CamelVaultSslBundleTestSupport.assertSslBundleRefresh(
                        "{{aws:" + certificateSecret + "}}", "{{aws:" + privateKeySecret + "}}",
                        function,
                        () -> client.putSecretValue(PutSecretValueRequest.builder().secretId(certificateSecret)
                                .secretString("not a PEM certificate").build()),
                        () -> client.putSecretValue(PutSecretValueRequest.builder().secretId(certificateSecret)
                                .secretString(readFixture("certificate-b.pem")).build()),
                        () -> {
                            client.putSecretValue(PutSecretValueRequest.builder().secretId(certificateSecret)
                                    .secretString(readFixture("certificate-b.pem")).build());
                            client.putSecretValue(PutSecretValueRequest.builder().secretId(privateKeySecret)
                                    .secretString(readFixture("private-key-b.pem")).build());
                        }, function::getSecrets);
            } finally {
                for (String secret : created) {
                    client.deleteSecret(DeleteSecretRequest.builder().secretId(secret)
                            .forceDeleteWithoutRecovery(true).build());
                }
            }
        }
    }

    @Test
    void refreshesThroughSpringBootAutoConfigurationAndTheAwsRefreshTask() throws Exception {
        Properties connection = service.getConnectionProperties();
        URI endpoint = URI.create(connection.getProperty("aws.protocol") + "://"
                + connection.getProperty("aws.host"));

        try (SecretsManagerClient client = SecretsManagerClient.builder()
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        connection.getProperty("aws.access.key"), connection.getProperty("aws.secret.key"))))
                .region(Region.of(connection.getProperty("aws.region")))
                .endpointOverride(endpoint)
                .build();
                SqsClient sqs = SqsClient.builder()
                        .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                                connection.getProperty("aws.access.key"), connection.getProperty("aws.secret.key"))))
                        .region(Region.of(connection.getProperty("aws.region")))
                        .endpointOverride(endpoint)
                        .build()) {

            String prefix = "camel-tls-spring-boot-" + UUID.randomUUID().toString().replace("-", "");
            String certificateSecret = prefix + "-cert";
            String privateKeySecret = prefix + "-key";
            String certificateA = readFixture("certificate-a.pem");
            String privateKeyA = readFixture("private-key-a.pem");
            String certificateB = readFixture("certificate-b.pem");
            String privateKeyB = readFixture("private-key-b.pem");
            List<String> created = new ArrayList<>();

            client.createSecret(CreateSecretRequest.builder().name(certificateSecret)
                    .secretString(certificateA).build());
            created.add(certificateSecret);
            client.createSecret(CreateSecretRequest.builder().name(privateKeySecret)
                    .secretString(privateKeyA).build());
            created.add(privateKeySecret);

            CreateQueueResponse queue = sqs.createQueue(CreateQueueRequest.builder()
                    .queueName(prefix)
                    .attributes(Map.of(QueueAttributeName.VISIBILITY_TIMEOUT, "1"))
                    .build());
            String queueUrl = queue.queueUrl();

            try {
                Map<String, Object> applicationProperties = new HashMap<>();
                applicationProperties.put("spring.main.web-application-type", "none");
                applicationProperties.put("camel.main.routes-include-pattern", "false");
                applicationProperties.put("spring.main.lazy-initialization", "true");
                applicationProperties.put("camel.main.context-reload-enabled", "true");
                applicationProperties.put("camel.component.aws-secrets-manager.early-resolve-properties", "true");
                applicationProperties.put("camel.vault.aws.accessKey", connection.getProperty("aws.access.key"));
                applicationProperties.put("camel.vault.aws.secretKey", connection.getProperty("aws.secret.key"));
                applicationProperties.put("camel.vault.aws.region", connection.getProperty("aws.region"));
                applicationProperties.put("camel.vault.aws.overrideEndpoint", "true");
                applicationProperties.put("camel.vault.aws.uriEndpointOverride", endpoint.toString());
                applicationProperties.put("camel.vault.aws.useSqsNotification", "true");
                applicationProperties.put("camel.vault.aws.sqsQueueUrl", queueUrl);
                applicationProperties.put("camel.vault.aws.refreshEnabled", "true");
                applicationProperties.put("camel.vault.aws.refreshPeriod", "250");

                // Deliberately omit camel.vault.aws.secrets. The SSL listener must register these
                // SSL-only secret lookups with the runtime PropertiesFunction after Camel starts.
                applicationProperties.put(
                        "spring.ssl.bundle.pem.partner.keystore.certificate", "{{aws:" + certificateSecret + "}}");
                applicationProperties.put(
                        "spring.ssl.bundle.pem.partner.keystore.private-key", "{{aws:" + privateKeySecret + "}}");
                applicationProperties.put(
                        "spring.ssl.bundle.pem.partner.truststore.certificate", "{{aws:" + certificateSecret + "}}");

                try (ConfigurableApplicationContext applicationContext
                        = new SpringApplicationBuilder(TestApplication.class)
                                .web(WebApplicationType.NONE)
                                .properties(applicationProperties)
                                // Override the shared test application.properties fixture. Its Vault secret
                                // belongs to EarlyResolvedPropertiesTest and is not created by this LocalStack test.
                                .run("--early.resolved.property=integration-test-override")) {

                    assertEquals("integration-test-override",
                            applicationContext.getEnvironment().getProperty("early.resolved.property"),
                            "the unrelated shared test fixture must not be resolved from LocalStack");

                    CamelContext camelContext = applicationContext.getBean(CamelContext.class);
                    SslBundles sslBundles = applicationContext.getBean(SslBundles.class);
                    SecretsManagerPropertiesFunction runtimeFunction
                            = (SecretsManagerPropertiesFunction) camelContext.getPropertiesComponent()
                                    .getPropertiesFunction("aws");
                    assertTrue(runtimeFunction.getSecrets().containsAll(List.of(certificateSecret, privateKeySecret)),
                            "the startup listener must register SSL-only secret names with the runtime AWS function");
                    SslBundle initialBundle = sslBundles.getBundle("partner");

                    DefaultContextReloadStrategy reloadStrategy = (DefaultContextReloadStrategy) camelContext
                            .hasService(ContextReloadStrategy.class);
                    assertNotNull(reloadStrategy, "context reload must be enabled for Vault secret refresh");

                    assertEquals(CamelVaultSslBundleTestSupport.serialNumber(certificateA),
                            CamelVaultSslBundleTestSupport.peerCertificateSerialNumber(initialBundle),
                            "the initial Spring Boot bundle must present certificate A");

                    // Rotate only the certificate. The new certificate and old private key do not match.
                    // The provider refresh task must trigger Camel reload, and the listener must reject
                    // the invalid pair while leaving the active bundle unchanged.
                    int failuresBeforeMismatchedPair = reloadStrategy.getFailedCounter();
                    client.putSecretValue(PutSecretValueRequest.builder().secretId(certificateSecret)
                            .secretString(certificateB).build());
                    sendSecretUpdate(sqs, queueUrl, certificateSecret);

                    Awaitility.await().atMost(Duration.ofSeconds(20)).untilAsserted(
                            () -> assertTrue(reloadStrategy.getFailedCounter() > failuresBeforeMismatchedPair,
                                    "a mismatched PEM certificate/private-key pair must fail the reload"));

                    assertSame(initialBundle, sslBundles.getBundle("partner"),
                            "a failed key-pair verification must retain the active bundle");

                    // Complete the rotation. The provider refresh task must discover the new key event
                    // and the listener must publish the now-valid certificate B/private-key B pair.
                    client.putSecretValue(PutSecretValueRequest.builder().secretId(privateKeySecret)
                            .secretString(privateKeyB).build());
                    sendSecretUpdate(sqs, queueUrl, privateKeySecret);

                    Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(
                            () -> assertNotSame(initialBundle, sslBundles.getBundle("partner"),
                                    "the refreshed SSL bundle must be published by the provider refresh task"));

                    SslBundle rotatedBundle = sslBundles.getBundle("partner");
                    assertEquals(CamelVaultSslBundleTestSupport.serialNumber(certificateB),
                            CamelVaultSslBundleTestSupport.peerCertificateSerialNumber(rotatedBundle),
                            "a new TLS handshake must present certificate B");
                }
            } finally {
                sqs.deleteQueue(DeleteQueueRequest.builder().queueUrl(queueUrl).build());
                for (String secret : created) {
                    client.deleteSecret(DeleteSecretRequest.builder().secretId(secret)
                            .forceDeleteWithoutRecovery(true).build());
                }
            }
        }
    }

    @Test
    void rotatesBase64Pkcs12KeystoreAndTruststoreThroughSpringBootAndAwsRefreshTask() throws Exception {
        Properties connection = service.getConnectionProperties();
        URI endpoint = URI.create(connection.getProperty("aws.protocol") + "://"
                + connection.getProperty("aws.host"));

        try (SecretsManagerClient client = SecretsManagerClient.builder()
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        connection.getProperty("aws.access.key"), connection.getProperty("aws.secret.key"))))
                .region(Region.of(connection.getProperty("aws.region")))
                .endpointOverride(endpoint)
                .build();
                SqsClient sqs = SqsClient.builder()
                        .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                                connection.getProperty("aws.access.key"), connection.getProperty("aws.secret.key"))))
                        .region(Region.of(connection.getProperty("aws.region")))
                        .endpointOverride(endpoint)
                        .build()) {

            String prefix = "camel-tls-pkcs12-" + UUID.randomUUID().toString().replace("-", "");
            String keystoreSecret = prefix + "-keystore";
            String truststoreSecret = prefix + "-truststore";
            String passwordSecret = prefix + "-password";
            String password = "camel-pkcs12-test-password";

            String certificateA = readFixture("certificate-a.pem");
            String privateKeyA = readFixture("private-key-a.pem");
            String certificateB = readFixture("certificate-b.pem");
            String privateKeyB = readFixture("private-key-b.pem");

            String keystoreA = createBase64Pkcs12(certificateA, privateKeyA, password);
            String truststoreA = createBase64TrustStore(certificateA, password);
            String keystoreB = createBase64Pkcs12(certificateB, privateKeyB, password);
            String truststoreB = createBase64TrustStore(certificateB, password);

            CreateQueueResponse queue = sqs.createQueue(CreateQueueRequest.builder()
                    .queueName(prefix)
                    .attributes(Map.of(QueueAttributeName.VISIBILITY_TIMEOUT, "1"))
                    .build());
            String queueUrl = queue.queueUrl();

            List<String> created = new ArrayList<>();

            try {
                client.createSecret(CreateSecretRequest.builder().name(keystoreSecret)
                        .secretString(keystoreA).build());
                created.add(keystoreSecret);

                client.createSecret(CreateSecretRequest.builder().name(truststoreSecret)
                        .secretString(truststoreA).build());
                created.add(truststoreSecret);

                client.createSecret(CreateSecretRequest.builder().name(passwordSecret)
                        .secretString(password).build());
                created.add(passwordSecret);

                Map<String, Object> applicationProperties = new HashMap<>();
                applicationProperties.put("spring.main.web-application-type", "none");
                applicationProperties.put("camel.main.routes-include-pattern", "false");
                applicationProperties.put("spring.main.lazy-initialization", "true");
                applicationProperties.put("camel.main.context-reload-enabled", "true");
                applicationProperties.put("camel.component.aws-secrets-manager.early-resolve-properties", "true");
                applicationProperties.put("camel.vault.aws.accessKey", connection.getProperty("aws.access.key"));
                applicationProperties.put("camel.vault.aws.secretKey", connection.getProperty("aws.secret.key"));
                applicationProperties.put("camel.vault.aws.region", connection.getProperty("aws.region"));
                applicationProperties.put("camel.vault.aws.overrideEndpoint", "true");
                applicationProperties.put("camel.vault.aws.uriEndpointOverride", endpoint.toString());
                applicationProperties.put("camel.vault.aws.useSqsNotification", "true");
                applicationProperties.put("camel.vault.aws.sqsQueueUrl", queueUrl);
                applicationProperties.put("camel.vault.aws.refreshEnabled", "true");
                applicationProperties.put("camel.vault.aws.refreshPeriod", "250");

                // Deliberately omit camel.vault.aws.secrets. The eager SSL listener must
                // register every SSL-only Vault secret with the runtime provider function.
                applicationProperties.put(
                        "spring.ssl.bundle.jks.partner.keystore.location",
                        "base64:{{aws:" + keystoreSecret + "}}");
                applicationProperties.put(
                        "spring.ssl.bundle.jks.partner.keystore.password",
                        "{{aws:" + passwordSecret + "}}");
                applicationProperties.put(
                        "spring.ssl.bundle.jks.partner.keystore.type", "PKCS12");

                applicationProperties.put(
                        "spring.ssl.bundle.jks.partner.truststore.location",
                        "base64:{{aws:" + truststoreSecret + "}}");
                applicationProperties.put(
                        "spring.ssl.bundle.jks.partner.truststore.password",
                        "{{aws:" + passwordSecret + "}}");
                applicationProperties.put(
                        "spring.ssl.bundle.jks.partner.truststore.type", "PKCS12");

                try (ConfigurableApplicationContext applicationContext
                        = new SpringApplicationBuilder(TestApplication.class)
                                .web(WebApplicationType.NONE)
                                .properties(applicationProperties)
                                .run("--early.resolved.property=integration-test-override")) {

                    CamelContext camelContext = applicationContext.getBean(CamelContext.class);
                    SslBundles sslBundles = applicationContext.getBean(SslBundles.class);

                    SecretsManagerPropertiesFunction runtimeFunction
                            = (SecretsManagerPropertiesFunction) camelContext.getPropertiesComponent()
                                    .getPropertiesFunction("aws");

                    assertTrue(runtimeFunction.getSecrets().containsAll(
                            List.of(keystoreSecret, truststoreSecret, passwordSecret)),
                            "lazy initialization must not prevent automatic SSL-only secret registration");

                    SslBundle initialBundle = sslBundles.getBundle("partner");

                    assertEquals(CamelVaultSslBundleTestSupport.serialNumber(certificateA),
                            CamelVaultSslBundleTestSupport.peerCertificateSerialNumber(initialBundle),
                            "the initial Base64 PKCS12 bundle must present certificate A");

                    // Update the keystore and truststore before notifying the provider.
                    client.putSecretValue(PutSecretValueRequest.builder().secretId(keystoreSecret)
                            .secretString(keystoreB).build());
                    client.putSecretValue(PutSecretValueRequest.builder().secretId(truststoreSecret)
                            .secretString(truststoreB).build());

                    sendSecretUpdate(sqs, queueUrl, keystoreSecret);
                    sendSecretUpdate(sqs, queueUrl, truststoreSecret);

                    Awaitility.await().atMost(Duration.ofSeconds(45)).untilAsserted(
                            () -> assertEquals(CamelVaultSslBundleTestSupport.serialNumber(certificateB),
                                    CamelVaultSslBundleTestSupport.peerCertificateSerialNumber(
                                            sslBundles.getBundle("partner")),
                                    "the refreshed Base64 PKCS12 bundle must present certificate B"));

                    assertNotSame(initialBundle, sslBundles.getBundle("partner"));
                }
            } finally {
                sqs.deleteQueue(DeleteQueueRequest.builder().queueUrl(queueUrl).build());
                for (String secret : created) {
                    client.deleteSecret(DeleteSecretRequest.builder().secretId(secret)
                            .forceDeleteWithoutRecovery(true).build());
                }
            }
        }
    }

    private static String createBase64Pkcs12(
            String certificatePem, String privateKeyPem, String password) throws Exception {
        X509Certificate certificate = parseCertificatePem(certificatePem);

        String encodedKey = privateKeyPem
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replaceAll("\\s", "");

        PrivateKey privateKey = KeyFactory.getInstance("RSA").generatePrivate(
                new PKCS8EncodedKeySpec(Base64.getDecoder().decode(encodedKey)));

        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, password.toCharArray());
        keyStore.setKeyEntry("partner", privateKey, password.toCharArray(),
                new Certificate[] { certificate });

        try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            keyStore.store(output, password.toCharArray());
            return Base64.getEncoder().encodeToString(output.toByteArray());
        }
    }

    private static String createBase64TrustStore(String certificatePem, String password) throws Exception {
        KeyStore trustStore = KeyStore.getInstance("PKCS12");
        trustStore.load(null, password.toCharArray());
        trustStore.setCertificateEntry("partner", parseCertificatePem(certificatePem));

        try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            trustStore.store(output, password.toCharArray());
            return Base64.getEncoder().encodeToString(output.toByteArray());
        }
    }

    private static X509Certificate parseCertificatePem(String certificatePem) throws Exception {
        String encodedCertificate = certificatePem
                .replace("-----BEGIN CERTIFICATE-----", "")
                .replace("-----END CERTIFICATE-----", "")
                .replaceAll("\\s", "");

        byte[] bytes = Base64.getDecoder().decode(encodedCertificate);

        try (ByteArrayInputStream input = new ByteArrayInputStream(bytes)) {
            return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(input);
        }
    }

    private static void sendSecretUpdate(SqsClient sqs, String queueUrl, String secretId) {
        String body = "{\"detail\":{\"eventSource\":\"secretsmanager.amazonaws.com\","
                + "\"eventName\":\"PutSecretValue\","
                + "\"requestParameters\":{\"secretId\":\"" + secretId + "\"},"
                + "\"eventTime\":\"" + Instant.now() + "\"}}";
        sqs.sendMessage(SendMessageRequest.builder().queueUrl(queueUrl).messageBody(body).build());
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApplication {
    }

    private static String readFixture(String name) {
        try (var input = new ClassPathResource("camel-vault-ssl/" + name).getInputStream()) {
            return new String(input.readAllBytes(), StandardCharsets.US_ASCII);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read TLS test fixture " + name, e);
        }
    }
}
