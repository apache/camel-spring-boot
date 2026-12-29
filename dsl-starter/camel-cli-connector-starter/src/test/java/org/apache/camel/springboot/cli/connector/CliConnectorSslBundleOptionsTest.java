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
package org.apache.camel.springboot.cli.connector;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;

import org.apache.camel.cli.connector.CliWebSocketClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * Tests that the options of the SSL bundle (ciphers and enabled protocols) are applied to the connections of the Spring
 * WebSocket client, with a real TLS server that records what was negotiated.
 */
@ExtendWith(OutputCaptureExtension.class)
class CliConnectorSslBundleOptionsTest {

    private static final String TLS12_CIPHER = "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256";
    private static final String TLS13_CIPHER = "TLS_AES_128_GCM_SHA256";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SslAutoConfiguration.class, CliConnectorAutoConfiguration.class))
            .withPropertyValues(
                    "spring.ssl.bundle.jks.tool.truststore.location=classpath:localhost.p12",
                    "spring.ssl.bundle.jks.tool.truststore.password=changeit",
                    "camel.cli.websocket.ssl-bundle=tool");

    private final ToolServer tool = new ToolServer();

    @AfterEach
    void stopTool() throws Exception {
        tool.close();
    }

    @Test
    void bundleWithoutOptionsKeepsTheDefaults() throws Exception {
        tool.tls("TLSv1.2", "TLSv1.3").start();

        runner.run(context -> {
            connect(context);
            assertThat(tool.negotiated).startsWith("TLSv1.3 ");

            SslBundle bundle = context.getBean(SslBundles.class).getBundle("tool");
            SSLContext plain = bundle.createSslContext();
            SSLContext actual = ((SpringCliWebSocketClient) context.getBean(CliWebSocketClient.class)).getSslContext();
            assertThat(actual.getDefaultSSLParameters().getProtocols())
                    .containsExactly(plain.getDefaultSSLParameters().getProtocols());
            assertThat(actual.getDefaultSSLParameters().getCipherSuites())
                    .containsExactly(plain.getDefaultSSLParameters().getCipherSuites());
        });
    }

    @Test
    void emptyOptionsKeepTheDefaults() throws Exception {
        tool.tls("TLSv1.2", "TLSv1.3").start();

        runner.withPropertyValues(
                "spring.ssl.bundle.jks.tool.options.enabled-protocols=",
                "spring.ssl.bundle.jks.tool.options.ciphers=")
                .run(context -> {
                    connect(context);
                    assertThat(tool.negotiated).startsWith("TLSv1.3 ");
                });
    }

    @Test
    void enabledProtocolsAllowOnlyTls12() throws Exception {
        tool.tls("TLSv1.2", "TLSv1.3").start();

        runner.withPropertyValues("spring.ssl.bundle.jks.tool.options.enabled-protocols=TLSv1.2").run(context -> {
            connect(context);
            assertThat(tool.negotiated).startsWith("TLSv1.2 ");
        });
    }

    @Test
    void enabledProtocolsAllowOnlyTls13() throws Exception {
        tool.tls("TLSv1.2", "TLSv1.3").start();

        runner.withPropertyValues("spring.ssl.bundle.jks.tool.options.enabled-protocols=TLSv1.3").run(context -> {
            connect(context);
            assertThat(tool.negotiated).startsWith("TLSv1.3 ");
        });
    }

    @Test
    void failsWhenTheToolOnlyHasTls12AndTheBundleOnlyTls13() throws Exception {
        tool.tls("TLSv1.2").start();

        runner.withPropertyValues("spring.ssl.bundle.jks.tool.options.enabled-protocols=TLSv1.3")
                .run(context -> assertThatThrownBy(() -> connect(context))
                        .hasStackTraceContaining(SSLHandshakeException.class.getName()));
        assertThat(tool.negotiated).isNull();
    }

    @Test
    void failsWhenTheToolOnlyHasTls13AndTheBundleOnlyTls12() throws Exception {
        tool.tls("TLSv1.3").start();

        runner.withPropertyValues("spring.ssl.bundle.jks.tool.options.enabled-protocols=TLSv1.2")
                .run(context -> assertThatThrownBy(() -> connect(context))
                        .hasStackTraceContaining(SSLHandshakeException.class.getName()));
        assertThat(tool.negotiated).isNull();
    }

    @Test
    void appliesTheCiphers() throws Exception {
        tool.tls("TLSv1.2", "TLSv1.3").start();

        runner.withPropertyValues("spring.ssl.bundle.jks.tool.options.ciphers=" + TLS13_CIPHER).run(context -> {
            connect(context);
            assertThat(tool.negotiated).isEqualTo("TLSv1.3 " + TLS13_CIPHER);
        });
        runner.withPropertyValues("spring.ssl.bundle.jks.tool.options.ciphers=" + TLS12_CIPHER).run(context -> {
            connect(context);
            assertThat(tool.negotiated).isEqualTo("TLSv1.2 " + TLS12_CIPHER);
        });
    }

    @Test
    void leavesOutACipherThatIsDisabledInTheJdk(CapturedOutput output) throws Exception {
        tool.tls("TLSv1.2", "TLSv1.3").start();
        String disabled = disabledCipher();

        runner.withPropertyValues("spring.ssl.bundle.jks.tool.options.ciphers=" + disabled + "," + TLS12_CIPHER)
                .run(context -> {
                    connect(context);
                    assertThat(tool.negotiated).isEqualTo("TLSv1.2 " + TLS12_CIPHER);
                    connect(context);
                });
        // not for each connection
        assertThat(output.getAll().lines().filter(line -> line.contains("WARN") && line.contains(disabled)))
                .singleElement().asString().contains("SSL bundle tool");
    }

    @Test
    void ciphersKeepTheProtocolOfTheBundle() throws Exception {
        tool.tls("TLSv1.2", "TLSv1.3").start();

        runner.withPropertyValues(
                "spring.ssl.bundle.jks.tool.protocol=TLSv1.2",
                "spring.ssl.bundle.jks.tool.options.ciphers=" + TLS13_CIPHER + "," + TLS12_CIPHER).run(context -> {
                    connect(context);
                    assertThat(tool.negotiated).isEqualTo("TLSv1.2 " + TLS12_CIPHER);
                });
    }

    @Test
    void failsToStartOnAnUnsupportedProtocol() {
        runner.withPropertyValues("spring.ssl.bundle.jks.tool.options.enabled-protocols=TLSv1.2,TLSv9")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("TLSv9"));
    }

    @Test
    void failsToStartOnAnUnsupportedCipher() {
        runner.withPropertyValues("spring.ssl.bundle.jks.tool.options.ciphers=" + TLS13_CIPHER + ",UNKNOWN")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("UNKNOWN"));
    }

    @Test
    void failsToStartOnAProtocolThatTheJdkOnlyKnowsButDoesNotSupport() {
        // the setter of the JDK accepts it, and a connection never uses it
        runner.withPropertyValues("spring.ssl.bundle.jks.tool.options.enabled-protocols=TLSv1.2,DTLSv1.2")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("[DTLSv1.2]"));
    }

    @Test
    void failsToStartWhenAllTheCiphersAreDisabledInTheJdk() throws Exception {
        String disabled = disabledCipher();

        runner.withPropertyValues("spring.ssl.bundle.jks.tool.options.ciphers=" + disabled)
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("disabled in the JDK: [" + disabled + "]"));
    }

    @Test
    void failsToStartWhenTheOtherCiphersDoNotFitTheEnabledProtocols() throws Exception {
        runner.withPropertyValues(
                "spring.ssl.bundle.jks.tool.options.enabled-protocols=TLSv1.2",
                "spring.ssl.bundle.jks.tool.options.ciphers=" + disabledCipher() + "," + TLS13_CIPHER)
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("The options of the SSL bundle tool cannot be applied"));
    }

    @Test
    void failsToStartOnAnUnsupportedCipherNextToADisabledOne() throws Exception {
        runner.withPropertyValues(
                "spring.ssl.bundle.jks.tool.options.ciphers=" + disabledCipher() + "," + TLS13_CIPHER + ",UNKNOWN")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("UNKNOWN"));
    }

    @Test
    void failsToStartWhenNoCipherFitsTheEnabledProtocols() {
        runner.withPropertyValues(
                "spring.ssl.bundle.jks.tool.options.enabled-protocols=TLSv1.2",
                "spring.ssl.bundle.jks.tool.options.ciphers=" + TLS13_CIPHER)
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("The options of the SSL bundle tool cannot be applied"));
    }

    /**
     * A cipher that the JDK knows but has disabled. The JDK does not list these, so derive the name from the supported ones.
     */
    private static String disabledCipher() throws Exception {
        SSLContext sslContext = SSLContext.getDefault();
        List<String> supported = List.of(sslContext.getSupportedSSLParameters().getCipherSuites());
        return supported.stream()
                .flatMap(name -> Stream.of("_RSA_", "_ECDH_RSA_", "_ECDH_anon_", "_DH_anon_")
                        .map(type -> name.replace("_ECDHE_RSA_", type)))
                .filter(name -> !supported.contains(name) && isKnown(sslContext, name))
                .findFirst().orElseThrow();
    }

    private static boolean isKnown(SSLContext sslContext, String cipher) {
        try {
            sslContext.createSSLEngine().setEnabledCipherSuites(new String[] { cipher });
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private void connect(ApplicationContext context) throws Exception {
        context.getBean(CliWebSocketClient.class)
                .connect(URI.create(tool.url()), Map.of(), mock(CliWebSocketClient.Listener.class))
                .toCompletableFuture().get(20, TimeUnit.SECONDS)
                .close(1000, "bye");
    }
}
