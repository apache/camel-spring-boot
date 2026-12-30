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
package org.apache.camel.component.http.springboot;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.security.UnrecoverableKeyException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.stream.Stream;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import org.apache.camel.CamelContext;
import org.apache.camel.component.http.HttpComponent;
import org.apache.camel.spi.ComponentCustomizer;
import org.apache.camel.spring.boot.CamelAutoConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundleRegistry;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.ssl.SslOptions;
import org.springframework.boot.ssl.jks.JksSslStoreBundle;
import org.springframework.boot.ssl.jks.JksSslStoreDetails;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests that the options of the SSL bundle (ciphers and enabled protocols) are applied to the connections of the HTTP
 * component, with a real TLS server that answers with what was negotiated.
 */
@ExtendWith(OutputCaptureExtension.class)
class HttpComponentSslBundleOptionsTest {

    private static final String STORE = "classpath:localhost.p12";
    private static final String TLS12_CIPHER = "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256";
    private static final String TLS13_CIPHER = "TLS_AES_128_GCM_SHA256";

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    SslAutoConfiguration.class,
                    CamelAutoConfiguration.class,
                    HttpComponentAutoConfiguration.class,
                    HttpComponentSslBundleAutoConfiguration.class))
            .withPropertyValues(
                    "spring.ssl.bundle.jks.client.truststore.location=" + STORE,
                    "spring.ssl.bundle.jks.client.truststore.password=changeit",
                    "camel.component.http.ssl-bundle=client");

    private HttpsServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void bundleWithoutOptionsKeepsTheDefaults() throws Exception {
        startServer("TLSv1.2", "TLSv1.3");
        SSLContext plain = clientBundle(SslOptions.NONE).createSslContext();

        contextRunner.run(context -> {
            assertThat(request(context, "/")).startsWith("TLSv1.3 ");

            SSLParameters actual = sslContext(context).getDefaultSSLParameters();
            assertThat(actual.getProtocols()).containsExactly(plain.getDefaultSSLParameters().getProtocols());
            assertThat(actual.getCipherSuites()).containsExactly(plain.getDefaultSSLParameters().getCipherSuites());
        });
    }

    @Test
    void emptyOptionsKeepTheDefaults() throws Exception {
        startServer("TLSv1.2", "TLSv1.3");

        contextRunner.withPropertyValues(
                "spring.ssl.bundle.jks.client.options.enabled-protocols=",
                "spring.ssl.bundle.jks.client.options.ciphers=")
                .run(context -> assertThat(request(context, "/")).startsWith("TLSv1.3 "));
    }

    @Test
    void enabledProtocolsAllowOnlyTls12() throws Exception {
        startServer("TLSv1.2", "TLSv1.3");

        contextRunner.withPropertyValues("spring.ssl.bundle.jks.client.options.enabled-protocols=TLSv1.2")
                .run(context -> assertThat(request(context, "/")).startsWith("TLSv1.2 "));
    }

    @Test
    void enabledProtocolsAllowOnlyTls13() throws Exception {
        startServer("TLSv1.2", "TLSv1.3");

        contextRunner.withPropertyValues("spring.ssl.bundle.jks.client.options.enabled-protocols=TLSv1.3")
                .run(context -> assertThat(request(context, "/")).startsWith("TLSv1.3 "));
    }

    @Test
    void failsWhenTheServerOnlyHasTls12AndTheBundleOnlyTls13() throws Exception {
        startServer("TLSv1.2");

        contextRunner.withPropertyValues("spring.ssl.bundle.jks.client.options.enabled-protocols=TLSv1.3")
                .run(context -> assertThatThrownBy(() -> request(context, "/"))
                        // not the root cause: the server of Java 21 closes the connection without an alert
                        .hasCauseInstanceOf(SSLHandshakeException.class));
    }

    @Test
    void failsWhenTheServerOnlyHasTls13AndTheBundleOnlyTls12() throws Exception {
        startServer("TLSv1.3");

        contextRunner.withPropertyValues("spring.ssl.bundle.jks.client.options.enabled-protocols=TLSv1.2")
                .run(context -> assertThatThrownBy(() -> request(context, "/"))
                        .hasCauseInstanceOf(SSLHandshakeException.class));
    }

    @Test
    void appliesTheCiphers() throws Exception {
        startServer("TLSv1.2", "TLSv1.3");

        contextRunner.withPropertyValues("spring.ssl.bundle.jks.client.options.ciphers=" + TLS13_CIPHER)
                .run(context -> assertThat(request(context, "/")).isEqualTo("TLSv1.3 " + TLS13_CIPHER));
        contextRunner.withPropertyValues("spring.ssl.bundle.jks.client.options.ciphers=" + TLS12_CIPHER)
                .run(context -> assertThat(request(context, "/")).isEqualTo("TLSv1.2 " + TLS12_CIPHER));
    }

    @Test
    void leavesOutACipherThatIsDisabledInTheJdk(CapturedOutput output) throws Exception {
        startServer("TLSv1.2", "TLSv1.3");
        String disabled = disabledCipher();

        contextRunner.withPropertyValues(
                "spring.ssl.bundle.jks.client.options.ciphers=" + disabled + "," + TLS12_CIPHER)
                .run(context -> {
                    assertThat(request(context, "/1")).isEqualTo("TLSv1.2 " + TLS12_CIPHER);
                    assertThat(request(context, "/2")).isEqualTo("TLSv1.2 " + TLS12_CIPHER);
                    assertThat(sslContext(context).createSSLEngine().getEnabledCipherSuites())
                            .containsExactly(TLS12_CIPHER);
                });
        // not for each endpoint
        assertThat(output.getAll().lines().filter(line -> line.contains("WARN") && line.contains(disabled)))
                .singleElement().asString().contains("SSL bundle client");
    }

    @Test
    void appliesTheCiphersAndTheEnabledProtocols() throws Exception {
        startServer("TLSv1.2", "TLSv1.3");

        contextRunner.withPropertyValues(
                "spring.ssl.bundle.jks.client.options.ciphers=" + TLS13_CIPHER + "," + TLS12_CIPHER,
                "spring.ssl.bundle.jks.client.options.enabled-protocols=TLSv1.2")
                .run(context -> assertThat(request(context, "/")).isEqualTo("TLSv1.2 " + TLS12_CIPHER));
    }

    @Test
    void ciphersKeepTheProtocolOfTheBundle() throws Exception {
        startServer("TLSv1.2", "TLSv1.3");

        contextRunner.withPropertyValues(
                "spring.ssl.bundle.jks.client.protocol=TLSv1.2",
                "spring.ssl.bundle.jks.client.options.ciphers=" + TLS13_CIPHER + "," + TLS12_CIPHER)
                .run(context -> assertThat(request(context, "/")).isEqualTo("TLSv1.2 " + TLS12_CIPHER));
    }

    @Test
    void optionsAreAppliedWithSystemProperties() throws Exception {
        startServer("TLSv1.2", "TLSv1.3");

        contextRunner.withSystemProperties("https.protocols=TLSv1.3")
                .withPropertyValues(
                        "camel.component.http.use-system-properties=true",
                        "spring.ssl.bundle.jks.client.options.enabled-protocols=TLSv1.2")
                .run(context -> assertThat(request(context, "/")).startsWith("TLSv1.2 "));
    }

    @Test
    void failsToStartOnAnUnsupportedProtocol() {
        contextRunner.withPropertyValues("spring.ssl.bundle.jks.client.options.enabled-protocols=TLSv1.2,TLSv9")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("TLSv9"));
    }

    @Test
    void failsToStartOnAnUnsupportedCipher() {
        contextRunner.withPropertyValues("spring.ssl.bundle.jks.client.options.ciphers=" + TLS13_CIPHER + ",UNKNOWN")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("UNKNOWN"));
    }

    @Test
    void failsToStartOnAProtocolThatTheJdkOnlyKnowsButDoesNotSupport() {
        // the setter of the JDK accepts it, and a connection never uses it
        contextRunner.withPropertyValues("spring.ssl.bundle.jks.client.options.enabled-protocols=TLSv1.2,DTLSv1.2")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("[DTLSv1.2]"));
    }

    @Test
    void failsToStartWhenAllTheCiphersAreDisabledInTheJdk() throws Exception {
        String disabled = disabledCipher();

        contextRunner.withPropertyValues("spring.ssl.bundle.jks.client.options.ciphers=" + disabled)
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("disabled in the JDK: [" + disabled + "]"));
    }

    @Test
    void failsToStartWhenTheOtherCiphersDoNotFitTheEnabledProtocols() throws Exception {
        contextRunner.withPropertyValues(
                "spring.ssl.bundle.jks.client.options.enabled-protocols=TLSv1.2",
                "spring.ssl.bundle.jks.client.options.ciphers=" + disabledCipher() + "," + TLS13_CIPHER)
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("The options of the SSL bundle client cannot be applied"));
    }

    @Test
    void failsToStartOnAnUnsupportedCipherNextToADisabledOne() throws Exception {
        contextRunner.withPropertyValues(
                "spring.ssl.bundle.jks.client.options.ciphers=" + disabledCipher() + "," + TLS13_CIPHER + ",UNKNOWN")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("UNKNOWN"));
    }

    @Test
    void failsToStartWhenNoCipherFitsTheEnabledProtocols() {
        contextRunner.withPropertyValues(
                "spring.ssl.bundle.jks.client.options.enabled-protocols=TLSv1.2",
                "spring.ssl.bundle.jks.client.options.ciphers=" + TLS13_CIPHER)
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("The options of the SSL bundle client cannot be applied"));
    }

    @Test
    void failsToStartWhenHttpClientUsesNoneOfTheEnabledProtocols() {
        // the JDK knows it, but HttpClient would replace it with TLSv1.2
        contextRunner.withPropertyValues("spring.ssl.bundle.jks.client.options.enabled-protocols=TLSv1.1")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("HttpClient supports none of the enabled protocols [TLSv1.1]"));
    }

    @Test
    void hotReloadAppliesTheChangedOptions() throws Exception {
        startServer("TLSv1.2", "TLSv1.3");

        contextRunner.withPropertyValues(
                "camel.component.http.ssl-bundle-hot-reload=true",
                "spring.ssl.bundle.jks.client.options.enabled-protocols=TLSv1.3")
                .run(context -> {
                    // an endpoint keeps its connection manager, so each request is to another one
                    SslBundleRegistry registry = context.getBean(SslBundleRegistry.class);
                    assertThat(request(context, "/1")).startsWith("TLSv1.3 ");

                    registry.updateBundle("client", clientBundle(SslOptions.of(null, new String[] { "TLSv1.2" })));
                    assertThat(request(context, "/2")).startsWith("TLSv1.2 ");

                    registry.updateBundle("client",
                            clientBundle(SslOptions.of(new String[] { TLS13_CIPHER }, (String[]) null)));
                    assertThat(request(context, "/3")).isEqualTo("TLSv1.3 " + TLS13_CIPHER);

                    registry.updateBundle("client", clientBundle(
                            SslOptions.of(new String[] { disabledCipher(), TLS12_CIPHER }, (String[]) null)));
                    assertThat(request(context, "/4")).isEqualTo("TLSv1.2 " + TLS12_CIPHER);

                    registry.updateBundle("client", clientBundle(SslOptions.NONE));
                    assertThat(request(context, "/5")).startsWith("TLSv1.3 ");
                    assertThat(sslContext(context).getDefaultSSLParameters().getCipherSuites()).containsExactly(
                            clientBundle(SslOptions.NONE).createSslContext().getDefaultSSLParameters().getCipherSuites());
                });
    }

    @Test
    void anUpdateWhileTheApplicationStartsIsApplied() throws Exception {
        startServer("TLSv1.2", "TLSv1.3");

        contextRunner.withBean(UpdateAtStartup.class).withPropertyValues(
                "test.url=https://127.0.0.1:" + server.getAddress().getPort(),
                "camel.component.http.ssl-bundle-hot-reload=true",
                "spring.ssl.bundle.jks.client.options.enabled-protocols=TLSv1.3")
                .run(context -> {
                    assertThat(request(context, "/before")).startsWith("TLSv1.3 ");
                    assertThat(request(context, "/after")).startsWith("TLSv1.2 ");
                    assertThat(request(context, "/started")).startsWith("TLSv1.2 ");
                });
    }

    @Test
    void anUpdateWhileTheComponentIsCreatedIsApplied() throws Exception {
        startServer("TLSv1.2", "TLSv1.3");

        contextRunner.withUserConfiguration(UpdateWithTheComponent.class).withPropertyValues(
                "camel.component.http.ssl-bundle-hot-reload=true",
                "spring.ssl.bundle.jks.client.options.enabled-protocols=TLSv1.3")
                .run(context -> assertThat(request(context, "/")).startsWith("TLSv1.2 "));
    }

    @Test
    void hotReloadKeepsTheBundleInUseWhenTheChangedOptionsCannotBeApplied(CapturedOutput output) throws Exception {
        startServer("TLSv1.2", "TLSv1.3");

        contextRunner.withPropertyValues(
                "camel.component.http.ssl-bundle-hot-reload=true",
                "spring.ssl.bundle.jks.client.options.enabled-protocols=TLSv1.2")
                .run(context -> {
                    SslBundleRegistry registry = context.getBean(SslBundleRegistry.class);
                    SslBundle unknown = clientBundle(SslOptions.of(null, new String[] { "TLSv1.3", "TLSv9" }));
                    SslBundle unusable = clientBundle(
                            SslOptions.of(new String[] { TLS13_CIPHER }, new String[] { "TLSv1.2" }));
                    SslBundle disabled = clientBundle(
                            SslOptions.of(new String[] { disabledCipher() }, (String[]) null));
                    // these managers have an SSLContext of their own, which the HTTP component does not use
                    SslBundle unknownProtocol = SslBundle.of(null, null,
                            SslOptions.of(new String[] { TLS13_CIPHER }, (String[]) null), "TLSv9",
                            SslBundle.systemDefault().getManagers());

                    // called after the handler of the HTTP starter, so an exception of that one would skip it
                    List<SslBundle> updates = new ArrayList<>();
                    context.getBean(SslBundles.class).addBundleUpdateHandler("client", updates::add);

                    assertUpdateIsLogged(registry, unknown, output, "TLSv9");
                    assertUpdateIsLogged(registry, unusable, output, "SSL bundle client cannot be applied: ");
                    assertUpdateIsLogged(registry, disabled, output, "disabled in the JDK");
                    assertUpdateIsLogged(registry, unknownProtocol, output, NoSuchAlgorithmException.class.getName());
                    assertThat(updates).containsExactly(unknown, unusable, disabled, unknownProtocol);
                    assertThat(request(context, "/after")).startsWith("TLSv1.2 ");
                });
    }

    @Test
    void hotReloadDoesNotLogTheContentOfAStore(CapturedOutput output) throws Exception {
        String content = Base64.getEncoder().encodeToString(new ClassPathResource("localhost.p12").getContentAsByteArray());
        SslBundle wrongPassword = SslBundle.of(
                new JksSslStoreBundle(null, new JksSslStoreDetails("PKCS12", null, "base64:" + content, "wrong")), null,
                SslOptions.of(null, new String[] { "TLSv1.3" }));

        contextRunner.withPropertyValues("camel.component.http.ssl-bundle-hot-reload=true").run(context -> {
            assertUpdateIsLogged(context.getBean(SslBundleRegistry.class), wrongPassword, output,
                    UnrecoverableKeyException.class.getName());
            assertThat(output).doesNotContain(content.substring(0, 40));
        });
    }

    /**
     * A bean that updates the bundle between two endpoints. It is created before the auto-configuration of the bundle.
     */
    static class UpdateAtStartup {

        UpdateAtStartup(CamelContext camelContext, SslBundleRegistry registry, @Value("${test.url}") String url) {
            camelContext.getEndpoint(url + "/before");
            registry.updateBundle("client", clientBundle(SslOptions.of(null, new String[] { "TLSv1.2" })));
            camelContext.getEndpoint(url + "/after");
        }
    }

    /**
     * Updates the bundle while the http component is created, which must not get this component again.
     */
    @Configuration(proxyBeanMethods = false)
    static class UpdateWithTheComponent {

        @Bean
        ComponentCustomizer updatingCustomizer(SslBundleRegistry registry) {
            return (name, component) -> {
                if ("http".equals(name)) {
                    registry.updateBundle("client", clientBundle(SslOptions.of(null, new String[] { "TLSv1.2" })));
                }
            };
        }
    }

    private static void assertUpdateIsLogged(
            SslBundleRegistry registry, SslBundle bundle, CapturedOutput output, String reason) {
        int start = output.length();
        registry.updateBundle("client", bundle);
        assertThat(output.toString().substring(start)).contains("ERROR",
                "The updated SSL bundle 'client' cannot be applied, the HTTP components keep the previous one", reason);
    }

    private String request(ApplicationContext context, String path) {
        // not localhost: after a failed handshake HttpClient tries the next address of the host, and reports that failure
        return context.getBean(CamelContext.class).createProducerTemplate().requestBody(
                "https://127.0.0.1:" + server.getAddress().getPort() + path, null, String.class);
    }

    private static SSLContext sslContext(ApplicationContext context) throws Exception {
        CamelContext camelContext = context.getBean(CamelContext.class);
        return camelContext.getComponent("https", HttpComponent.class).getSslContextParameters()
                .createSSLContext(camelContext);
    }

    private static SslBundle clientBundle(SslOptions options) {
        return SslBundle.of(new JksSslStoreBundle(null, storeDetails()), null, options);
    }

    private static JksSslStoreDetails storeDetails() {
        return JksSslStoreDetails.forLocation(STORE).withPassword("changeit");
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

    private void startServer(String... protocols) throws Exception {
        SSLContext sslContext = SslBundle.of(new JksSslStoreBundle(storeDetails(), null)).createSslContext();
        server = HttpsServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(sslContext) {
            @Override
            public void configure(HttpsParameters params) {
                SSLParameters sslParameters = getSSLContext().getDefaultSSLParameters();
                sslParameters.setProtocols(protocols);
                params.setSSLParameters(sslParameters);
            }
        });
        server.createContext("/", exchange -> {
            SSLSession session = ((HttpsExchange) exchange).getSSLSession();
            byte[] body = (session.getProtocol() + " " + session.getCipherSuite()).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }
}
