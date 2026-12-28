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
package org.apache.camel.component.spring.cloud.config.springboot;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

import com.sun.net.httpserver.HttpServer;

import org.apache.camel.ProducerTemplate;
import org.apache.camel.builder.RouteBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The refresh must work end to end: the options are bound, the reload task is scheduled, and the reloaded routes use
 * the new value of the Config Server instead of the one that Spring Boot loaded into its environment at startup.
 */
public class SpringCloudConfigRefreshTest {

    private HttpServer configServer;
    private volatile String greeting = "before";
    private volatile String expectedAuthorization;

    @BeforeEach
    void startConfigServer() throws IOException {
        configServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        configServer.createContext("/", exchange -> {
            if (expectedAuthorization != null
                    && !expectedAuthorization.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            // the values of another application or profile must not be used
            boolean expected = exchange.getRequestURI().getPath().startsWith("/orders/prod");
            byte[] body = """
                    {"name": "test", "profiles": ["default"], "propertySources": [
                      {"name": "%s", "source": {"greeting": "%s"}}]}
                    """.formatted(expected ? "orders-prod.yml" : "orders.yml", expected ? greeting : "wrong").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        configServer.start();
    }

    @AfterEach
    void stopConfigServer() {
        configServer.stop(0);
    }

    @Test
    void routesUseTheChangedValueWhenRefreshIsEnabled() {
        assertRoutesUseTheChangedValue("--camel.vault.spring-config.uris=" + serverUri());
    }

    @Test
    void serverAndCredentialsOfSpringBootAreUsed() {
        expectedAuthorization = "Basic "
                + Base64.getEncoder().encodeToString("jack:pw".getBytes(StandardCharsets.UTF_8));

        assertRoutesUseTheChangedValue("--spring.config.import=configserver:" + serverUri(),
                "--spring.cloud.config.username=jack", "--spring.cloud.config.password=pw");
    }

    @Test
    void nextUriIsUsedWhenAServerCannotBeReached() {
        // nothing listens on port 1
        assertRoutesUseTheChangedValue("--camel.vault.spring-config.uris=http://127.0.0.1:1," + serverUri());
    }

    private void assertRoutesUseTheChangedValue(String... args) {
        try (ConfigurableApplicationContext context = run(args)) {
            ProducerTemplate template = context.getBean(ProducerTemplate.class);
            assertEquals("before", context.getEnvironment().getProperty("greeting"));
            assertEquals("before", template.requestBody("direct:start", null, String.class));

            greeting = "after";

            await().atMost(20, TimeUnit.SECONDS).ignoreExceptions()
                    .untilAsserted(() -> assertEquals("after",
                            template.requestBody("direct:start", null, String.class)));
            assertEquals("before", context.getEnvironment().getProperty("greeting"),
                    "the environment keeps the value from startup, so the new value came from the Config Server");
        }
    }

    private ConfigurableApplicationContext run(String... args) {
        return new SpringApplicationBuilder(TestConfiguration.class).web(WebApplicationType.NONE)
                .properties("spring.application.name=orders", "spring.profiles.active=prod", "camel.main.name=my-camel",
                        "camel.vault.spring-config.refresh-enabled=true",
                        "camel.vault.spring-config.refresh-period=200")
                .run(args);
    }

    private String serverUri() {
        InetSocketAddress address = configServer.getAddress();
        return "http://" + address.getAddress().getHostAddress() + ":" + address.getPort();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class TestConfiguration {

        @Bean
        RouteBuilder route() {
            return new RouteBuilder() {
                @Override
                public void configure() {
                    from("direct:start").setBody(constant("{{spring-config:greeting}}"));
                }
            };
        }
    }
}
