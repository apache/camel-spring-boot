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
package org.apache.camel.component.platform.http.springboot;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.stream.Stream;

import org.apache.camel.builder.RouteBuilder;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The address of the request in the Camel headers when Spring handles the forwarded headers of a proxy (the framework
 * strategy). The proxy is example.org, and maps /shop to the context path of the application. The path of the route and
 * its path parameters are the same in each case.
 */
public class SpringBootPlatformHttpForwardedHeadersTest {

    private static final String STRATEGY = "server.request.header.forwarded.strategy=framework";
    private static final String RFC_7239 = "server.request.header.forwarded.naming=rfc-7239";

    private static final String[] X_FORWARDED = {
            "X-Forwarded-Host", "example.org", "X-Forwarded-Proto", "https", "X-Forwarded-Prefix", "/shop" };
    private static final String[] FORWARDED = { "Forwarded", "host=standard.example.org;proto=http" };

    @Test
    void forwardedHeadersAreNotUsedByDefault() throws Exception {
        assertThat(request(X_FORWARDED)).isEqualTo("""
                url: http://localhost:port/ctx/orders/John%20Doe
                uri: /ctx/orders/John%20Doe
                path: /orders/John%20Doe
                name: John Doe
                X-Forwarded-Host: example.org
                """);
    }

    @Test
    void prefixIsNotUsedByDefault() throws Exception {
        assertThat(request(X_FORWARDED, STRATEGY)).isEqualTo("""
                url: https://example.org/ctx/orders/John%20Doe
                uri: /ctx/orders/John%20Doe
                path: /orders/John%20Doe
                name: John Doe
                X-Forwarded-Host:
                """);
    }

    @Test
    void deprecatedStrategyPropertyDoesNotUseThePrefix() throws Exception {
        assertThat(request(X_FORWARDED, "server.forward-headers-strategy=framework"))
                .isEqualTo(request(X_FORWARDED, STRATEGY));
    }

    @Test
    void prefixReplacesTheContextPath() throws Exception {
        assertThat(request(X_FORWARDED, STRATEGY, "server.request.header.forwarded.use-prefix=true")).isEqualTo("""
                url: https://example.org/shop/orders/John%20Doe
                uri: /shop/orders/John%20Doe
                path: /orders/John%20Doe
                name: John Doe
                X-Forwarded-Host:
                """);
    }

    @Test
    void standardHeaderIsNotUsedByDefault() throws Exception {
        assertThat(request(FORWARDED, STRATEGY)).startsWith("url: http://localhost:port/ctx/orders/John%20Doe\n");
        assertThat(request(both(), STRATEGY)).startsWith("url: https://example.org/ctx/orders/John%20Doe\n");
    }

    @Test
    void standardHeaderIsUsedWithTheNamingOfTheRfc() throws Exception {
        assertThat(request(X_FORWARDED, STRATEGY, RFC_7239)).startsWith("url: http://localhost:port/ctx/orders/John%20Doe\n");
        assertThat(request(both(), STRATEGY, RFC_7239)).isEqualTo("""
                url: http://standard.example.org/ctx/orders/John%20Doe
                uri: /ctx/orders/John%20Doe
                path: /orders/John%20Doe
                name: John Doe
                X-Forwarded-Host:
                """);
    }

    private static String[] both() {
        return Stream.of(X_FORWARDED, FORWARDED).flatMap(Stream::of).toArray(String[]::new);
    }

    /**
     * Starts the application with the properties, and returns what the route sees of a request with the headers.
     */
    private static String request(String[] headers, String... properties) throws Exception {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(TestConfiguration.class)
                // on a cloud platform, the web server handles the headers by default
                .properties("server.port=0", "server.servlet.context-path=/ctx", "spring.main.cloud-platform=none")
                .properties(properties).run()) {
            String port = context.getEnvironment().getRequiredProperty("local.server.port");
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/ctx/orders/John%20Doe"))
                    .headers(headers).build();
            HttpResponse<String> response
                    = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            return response.body().replace("localhost:" + port, "localhost:port");
        }
    }

    @Configuration
    @EnableAutoConfiguration
    static class TestConfiguration {

        @Bean
        SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
            http.authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                    .csrf(csrf -> csrf.disable());
            return http.build();
        }

        @Bean
        RouteBuilder routeBuilder() {
            return new RouteBuilder() {
                @Override
                public void configure() {
                    from("platform-http:/orders/{name}").process(e -> {
                        StringBuilder seen = new StringBuilder();
                        seen.append("url: ").append(e.getMessage().getHeader("CamelHttpUrl")).append('\n');
                        seen.append("uri: ").append(e.getMessage().getHeader("CamelHttpUri")).append('\n');
                        seen.append("path: ").append(e.getMessage().getHeader("CamelHttpPath")).append('\n');
                        seen.append("name: ").append(e.getMessage().getHeader("name")).append('\n');
                        // the filter of Spring removes the forwarded headers
                        String host = e.getMessage().getHeader("X-Forwarded-Host", "", String.class);
                        seen.append(("X-Forwarded-Host: " + host).trim()).append('\n');
                        e.getMessage().setBody(seen.toString());
                    });
                }
            };
        }
    }
}
