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

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.apache.camel.CamelContext;
import org.apache.camel.Endpoint;
import org.apache.camel.EndpointInject;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.component.http.HttpComponent;
import org.apache.camel.spi.CamelContextCustomizer;
import org.apache.camel.support.jsse.SSLContextParameters;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.io.HttpClientConnectionManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.LazyInitializationBeanFactoryPostProcessor;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionEvaluationReport;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.ssl.NoSuchSslBundleException;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundleRegistry;
import org.springframework.boot.ssl.jks.JksSslStoreBundle;
import org.springframework.boot.ssl.jks.JksSslStoreDetails;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests the SSL bundle of the HTTP component with the bundles that Spring Boot creates from the spring.ssl.bundle
 * properties, and with all the auto-configurations in their real order.
 */
@ExtendWith(OutputCaptureExtension.class)
class HttpComponentSslBundlePropertiesTest {

    private static final String STORE = "classpath:localhost.p12";
    private static final String PASSWORD = "changeit";

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(Application.class);

    private final ApplicationContextRunner bundleContextRunner = contextRunner.withPropertyValues(
            "spring.ssl.bundle.jks.client.truststore.location=" + STORE,
            "spring.ssl.bundle.jks.client.truststore.password=" + PASSWORD);

    private HttpsServer server;

    @BeforeEach
    void startServer() throws Exception {
        SSLContext sslContext = SslBundle.of(new JksSslStoreBundle(
                JksSslStoreDetails.forLocation(STORE).withPassword(PASSWORD), null)).createSslContext();
        server = HttpsServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(sslContext));
        server.createContext("/", exchange -> {
            byte[] body = "Hello".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void theBundleReachesTheComponents(CapturedOutput output) {
        bundleContextRunner.withPropertyValues("camel.component.http.ssl-bundle=client").run(context -> {
            assertThat(output).doesNotContain("is not used by");
            assertThat(ConditionEvaluationReport.get(context.getSourceApplicationContext().getBeanFactory())
                    .getConditionAndOutcomesBySource().get(HttpComponentSslBundleAutoConfiguration.class.getName())
                    .isFullMatch()).isTrue();
            assertThat(component(context, "http").getSslContextParameters()).isNotNull();
            assertThat(component(context, "https").getSslContextParameters()).isNotNull();

            assertThat(request(context, "https")).isEqualTo("Hello");
            // an endpoint of a component that has SSLContextParameters uses https
            assertThat(request(context, "http")).isEqualTo("Hello");
        });
    }

    @Test
    void theBundleIsUsedByAnEndpointThatIsInjectedIntoABean() {
        ApplicationContextRunner injectedContextRunner = bundleContextRunner.withBean(Client.class)
                .withPropertyValues("test.url=" + url("https"));

        injectedContextRunner.withPropertyValues("camel.component.http.ssl-bundle=client").run(context -> {
            assertThat(context.getBean(Client.class).call()).isEqualTo("Hello");
            assertThat(request(context, "https")).isEqualTo("Hello");
        });
        // the endpoint is created before the configuration of the bundle, which is still checked
        injectedContextRunner.withPropertyValues("camel.component.http.ssl-bundle=other")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .isInstanceOf(NoSuchSslBundleException.class).hasMessageContaining("other"));
    }

    @Test
    void theBundleReplacesTheSslContextParametersForAnInjectedEndpoint() {
        bundleContextRunner.withBean(Client.class).withBean("empty", SSLContextParameters.class, SSLContextParameters::new)
                .withPropertyValues(
                        "test.url=" + url("https"),
                        "camel.component.http.ssl-context-parameters=#bean:empty",
                        "camel.component.http.ssl-bundle=client")
                .run(context -> assertThat(context.getBean(Client.class).call()).isEqualTo("Hello"));
    }

    @Test
    void theBundleIsUsedByAnEndpointThatIsCreatedWithTheCamelContext() {
        bundleContextRunner.withBean(CamelContextCustomizer.class, () -> camelContext -> camelContext.getEndpoint(url("https")))
                .withPropertyValues("camel.component.http.ssl-bundle=client")
                .run(context -> assertThat(request(context, "https")).isEqualTo("Hello"));
    }

    @Test
    void aBeanCanRegisterTheBundleAfterItUsesAnotherComponent() {
        contextRunner.withUserConfiguration(LateBundle.class).withPropertyValues("camel.component.http.ssl-bundle=late")
                .run(context -> assertThat(request(context, "https")).isEqualTo("Hello"));
    }

    @Test
    void theServerIsNotTrustedWithoutTheBundle() {
        bundleContextRunner.run(context -> {
            assertThat(context).doesNotHaveBean(HttpComponentSslBundleAutoConfiguration.class);
            assertThatThrownBy(() -> request(context, "https")).hasCauseInstanceOf(SSLHandshakeException.class);
        });
    }

    @Test
    void failsToStartWhenTheBundleDoesNotExist() {
        bundleContextRunner.withPropertyValues("camel.component.http.ssl-bundle=other")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .isInstanceOf(NoSuchSslBundleException.class).hasMessageContaining("other"));
    }

    @Test
    void failsToStartWhenNoBundleIsDefined() {
        contextRunner.withPropertyValues("camel.component.http.ssl-bundle=client")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .isInstanceOf(NoSuchSslBundleException.class).hasMessageContaining("client"));
    }

    @Test
    void failsToStartWithoutTheAutoConfigurationOfTheBundles() {
        bundleContextRunner.withPropertyValues(
                "spring.autoconfigure.exclude=" + SslAutoConfiguration.class.getName(),
                "camel.component.http.ssl-bundle=client")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .isInstanceOf(IllegalStateException.class).hasMessage(
                                "camel.component.http.ssl-bundle=client but there are no SSL bundles (spring.ssl.bundle)"));
    }

    @Test
    void anEmptyNameIsTheSameAsNoBundle() {
        bundleContextRunner.withPropertyValues("camel.component.http.ssl-bundle=").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(component(context, "http").getSslContextParameters()).isNull();
            assertThat(component(context, "https").getSslContextParameters()).isNull();
        });
    }

    @Test
    void theBundleIsUsedWithLazyInitialization() {
        ApplicationContextRunner lazyContextRunner = bundleContextRunner.withInitializer(
                context -> context.addBeanFactoryPostProcessor(new LazyInitializationBeanFactoryPostProcessor()));

        lazyContextRunner.withPropertyValues("camel.component.http.ssl-bundle=client")
                .run(context -> assertThat(request(context, "https")).isEqualTo("Hello"));
        lazyContextRunner.withPropertyValues("camel.component.http.ssl-bundle=other")
                .run(context -> assertThat(context).hasFailed().getFailure().rootCause()
                        .isInstanceOf(NoSuchSslBundleException.class));
    }

    @Test
    void warnsWhenTheComponentHasItsOwnConnectionManager(CapturedOutput output) {
        bundleContextRunner.withBean("manager", HttpClientConnectionManager.class, PoolingHttpClientConnectionManager::new)
                .withPropertyValues(
                        "camel.component.http.client-connection-manager=#bean:manager",
                        "camel.component.http.ssl-bundle=client")
                .run(context -> {
                    assertThat(output).contains("camel.component.http.ssl-bundle=client is not used by the http component");
                    assertThat(output).contains("camel.component.http.ssl-bundle=client is not used by the https component");
                    assertThatThrownBy(() -> request(context, "https")).hasCauseInstanceOf(SSLHandshakeException.class);
                });
    }

    private String request(ApplicationContext context, String scheme) {
        // not localhost: after a failed handshake HttpClient tries the next address of the host, and reports that failure
        return context.getBean(CamelContext.class).createProducerTemplate().requestBody(url(scheme), null, String.class);
    }

    private String url(String scheme) {
        return scheme + "://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    private static HttpComponent component(ApplicationContext context, String name) {
        return context.getBean(CamelContext.class).getComponent(name, HttpComponent.class);
    }

    @Configuration(proxyBeanMethods = false)
    static class LateBundle {

        @Bean
        Endpoint endpoint(CamelContext camelContext, SslBundleRegistry registry) {
            Endpoint endpoint = camelContext.getEndpoint("direct:init");
            registry.registerBundle("late", SslBundle.of(new JksSslStoreBundle(
                    null, JksSslStoreDetails.forLocation(STORE).withPassword(PASSWORD))));
            return endpoint;
        }
    }

    static class Client {
        @EndpointInject("{{test.url}}")
        ProducerTemplate template;

        String call() {
            return template.requestBody((Object) null, String.class);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class Application {
    }
}
