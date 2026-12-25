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
package org.apache.camel.component.jasypt.springboot;

import java.util.LinkedHashMap;
import java.util.Map;

import org.jasypt.encryption.StringEncryptor;
import org.jasypt.encryption.pbe.StandardPBEStringEncryptor;
import org.jasypt.iv.RandomIvGenerator;
import org.jasypt.salt.RandomSaltGenerator;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.bootstrap.DefaultBootstrapContext;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.boot.origin.OriginTrackedValue;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that the starter is configured with the {@code camel.security.jasypt} options, the same keys as Camel Main
 * uses, both when Spring Boot binds them and when they are read early, before the application context exists.
 */
public class JasyptSecurityPrefixTest {

    private static final String ALGORITHM = "PBEWITHHMACSHA256ANDAES_256";

    /**
     * Set as a JVM system property and as an environment variable by the surefire configuration of this module.
     */
    private static final String PASSWORD_NAME = "JASYPT_ENCRYPTION_PASSWORD";

    private static final String PASSWORD = "mainpassword";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JasyptEncryptedPropertiesAutoconfiguration.class));

    @Test
    public void optionsBindFromSecurityPrefix() {
        runner.withPropertyValues(
                "camel.security.jasypt.password=secret",
                "camel.security.jasypt.algorithm=PBEWithMD5AndDES",
                "camel.security.jasypt.early-decryption-enabled=true",
                "camel.security.jasypt.iv-generator-class-name=org.jasypt.iv.NoIvGenerator",
                "camel.security.jasypt.salt-generator-class-name=org.jasypt.salt.ZeroSaltGenerator",
                "camel.security.jasypt.provider-name=SunJCE",
                "camel.security.jasypt.random-iv-generator-algorithm=NativePRNG",
                "camel.security.jasypt.random-salt-generator-algorithm=NativePRNG").run(context -> {
                    JasyptEncryptedPropertiesConfiguration config
                            = context.getBean(JasyptEncryptedPropertiesConfiguration.class);
                    assertThat(config.getPassword()).isEqualTo("secret");
                    assertThat(config.getAlgorithm()).isEqualTo("PBEWithMD5AndDES");
                    assertThat(config.isEarlyDecryptionEnabled()).isTrue();
                    assertThat(config.getIvGeneratorClassName()).isEqualTo("org.jasypt.iv.NoIvGenerator");
                    assertThat(config.getSaltGeneratorClassName()).isEqualTo("org.jasypt.salt.ZeroSaltGenerator");
                    assertThat(config.getProviderName()).isEqualTo("SunJCE");
                    assertThat(config.getRandomIvGeneratorAlgorithm()).isEqualTo("NativePRNG");
                    assertThat(config.getRandomSaltGeneratorAlgorithm()).isEqualTo("NativePRNG");
                });
    }

    @Test
    public void enabledFalseOnSecurityPrefixDisablesTheStarter() {
        runner.withPropertyValues("camel.security.jasypt.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(StringEncryptor.class));
    }

    @Test
    public void componentPrefixIsNoLongerRead() {
        runner.withPropertyValues(
                "camel.security.jasypt.password=secret",
                "camel.component.jasypt.algorithm=PBEWithMD5AndDES",
                "camel.component.jasypt.enabled=false").run(context -> {
                    assertThat(context).hasSingleBean(StringEncryptor.class);
                    assertThat(context.getBean(JasyptEncryptedPropertiesConfiguration.class).getAlgorithm())
                            .isEqualTo(ALGORITHM);
                });
    }

    @Test
    public void earlyDecryptionReadsSystemPropertyPasswordFromSecurityPrefix() {
        assertEarlyDecryption("sys:" + PASSWORD_NAME);
    }

    @Test
    public void earlyDecryptionReadsEnvironmentVariablePasswordFromSecurityPrefix() {
        assertEarlyDecryption("sysenv:" + PASSWORD_NAME);
    }

    private static void assertEarlyDecryption(String passwordReference) {
        StandardPBEStringEncryptor encryptor = new StandardPBEStringEncryptor();
        encryptor.setAlgorithm(ALGORITHM);
        encryptor.setPassword(PASSWORD);
        encryptor.setIvGenerator(new RandomIvGenerator());
        encryptor.setSaltGenerator(new RandomSaltGenerator());
        String encrypted = "ENC(" + encryptor.encrypt("8082") + ")";

        Map<String, Object> source = new LinkedHashMap<>();
        source.put("camel.security.jasypt.early-decryption-enabled", OriginTrackedValue.of("true"));
        source.put("camel.security.jasypt.password", OriginTrackedValue.of(passwordReference));
        source.put("my.port", OriginTrackedValue.of(encrypted));
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addLast(new MapPropertySource("test", source));

        new SpringBootJasyptPropertiesParser().onApplicationEvent(new ApplicationEnvironmentPreparedEvent(
                new DefaultBootstrapContext(), new SpringApplication(), new String[0], environment));

        assertThat(environment.getProperty("my.port")).isEqualTo("8082");
    }
}
