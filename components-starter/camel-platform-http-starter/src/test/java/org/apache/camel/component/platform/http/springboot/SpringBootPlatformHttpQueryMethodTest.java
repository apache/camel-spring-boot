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

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collection;
import java.util.Map;
import java.util.TreeMap;

import org.apache.camel.Exchange;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.spring.boot.CamelAutoConfiguration;
import org.apache.camel.test.spring.junit6.CamelSpringBootTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.firewall.HttpFirewall;
import org.springframework.security.web.firewall.StrictHttpFirewall;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The QUERY method (RFC 10008), which Spring MVC maps since Spring Framework 7.1. Spring's FormContentFilter reads the
 * form of a QUERY, as it does for PUT, PATCH and DELETE.
 */
@EnableAutoConfiguration
@CamelSpringBootTest
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = { CamelAutoConfiguration.class,
        SpringBootPlatformHttpQueryMethodTest.class, SpringBootPlatformHttpQueryMethodTest.TestConfiguration.class,
        PlatformHttpComponentAutoConfiguration.class, SpringBootPlatformHttpAutoConfiguration.class })
public class SpringBootPlatformHttpQueryMethodTest {

    private static final String JSON = "{\"name\":\"camel\"}";
    private static final String FORM = "name=camel&tag=a&tag=b%26c&city=K%C3%B8benhavn+K";
    private static final String FORM_AS_MAP
            = "map {city=[K\u00f8benhavn K], name=[camel], tag=[a, b&c]}, header camel";

    @Autowired
    private Environment env;

    @ParameterizedTest
    @ValueSource(strings = { "/any", "/any-raw", "/any-streaming", "/any-raw-streaming", "/query-only" })
    void jsonBody(String path) throws Exception {
        String expected = "text " + JSON + ", header null";
        assertResponse(200, expected, query(path, "application/json", BodyPublishers.ofString(JSON)));
        assertResponse(200, expected, query(path, "application/json", chunked(JSON)));
    }

    @ParameterizedTest
    @ValueSource(strings = { "/any", "/any-streaming", "/query-only" })
    void formBody(String path) throws Exception {
        assertResponse(200, FORM_AS_MAP, query(path, "application/x-www-form-urlencoded", BodyPublishers.ofString(FORM)));
        assertResponse(200, FORM_AS_MAP, query(path, "application/x-www-form-urlencoded", chunked(FORM)));
    }

    @Test
    void formBodyAndQueryString() throws Exception {
        assertResponse(200, "map {name=[camel], page=[1], tag=[q, a]}, header camel",
                query("/any?page=1&tag=q", "application/x-www-form-urlencoded", BodyPublishers.ofString("name=camel&tag=a")));
    }

    @ParameterizedTest
    @ValueSource(strings = { "Application/X-WWW-Form-Urlencoded", "application/x-www-form-urlencoded;charset=ISO-8859-1" })
    void formContentType(String contentType) throws Exception {
        String encoded = contentType.endsWith("ISO-8859-1") ? "caf%E9" : "caf%C3%A9";
        assertResponse(200, "map {name=[caf\u00e9]}, header caf\u00e9",
                query("/any", contentType, BodyPublishers.ofString("name=" + encoded)));
    }

    @Test
    void otherContentTypeIsNotAForm() throws Exception {
        assertResponse(200, "text name=camel, header null",
                query("/any", "application/x-www-form-urlencoded+json", BodyPublishers.ofString("name=camel")));
    }

    @Test
    void formFieldsAsHeaders() throws Exception {
        // the header filter applies, and a field does not replace a path variable
        assertResponse(200, "id 42, name camel, CamelFileName ", query("/headers/42", "application/x-www-form-urlencoded",
                BodyPublishers.ofString("id=43&name=camel&CamelFileName=form.txt")));
    }

    @ParameterizedTest
    @ValueSource(strings = { "/any-raw", "/any-raw-streaming" })
    void formBodyWithoutPopulateBodyWithForm(String path) throws Exception {
        String expected = rawForm(FORM);
        assertResponse(200, expected, query(path, "application/x-www-form-urlencoded", BodyPublishers.ofString(FORM)));
        assertResponse(200, expected, query(path, "application/x-www-form-urlencoded", chunked(FORM)));
    }

    @ParameterizedTest
    @ValueSource(strings = { "/any", "/any-streaming" })
    void emptyForm(String path) throws Exception {
        String expected = "map {}, header null";
        assertResponse(200, expected, query(path, "application/x-www-form-urlencoded", BodyPublishers.noBody()));
        assertResponse(200, expected, query(path, "application/x-www-form-urlencoded", chunked("")));
    }

    @Test
    void otherMethodsAreRestricted() throws Exception {
        assertEquals(405, query("/get-only", "application/json", BodyPublishers.ofString(JSON)).statusCode());
        assertEquals(405, send("GET", "/query-only", "application/json", BodyPublishers.noBody()).statusCode());
        assertEquals(405, send("POST", "/query-only", "application/json", BodyPublishers.ofString(JSON)).statusCode());
    }

    @ParameterizedTest
    @ValueSource(strings = { "/any-consumes", "/query-consumes" })
    void consumes(String path) throws Exception {
        assertResponse(200, "text " + JSON + ", header null",
                query(path, "application/json", BodyPublishers.ofString(JSON)));

        assertUnsupportedMediaType(query(path, "text/plain", BodyPublishers.ofString(JSON)));
        assertUnsupportedMediaType(query(path, "application/x-www-form-urlencoded", BodyPublishers.ofString(FORM)));
        assertUnsupportedMediaType(query(path, null, BodyPublishers.ofString(JSON)));
        assertUnsupportedMediaType(query(path, null, chunked(JSON)));
    }

    /**
     * The message body for a form when populateBodyWithForm is false: the filter has read the form, and the fields are
     * only in the message headers.
     */
    protected String rawForm(String form) {
        return "null, header camel";
    }

    private static BodyPublisher chunked(String body) {
        return BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    }

    private static void assertResponse(int status, String body, HttpResponse<String> response) {
        assertEquals(status, response.statusCode());
        assertEquals(body, response.body());
    }

    private static void assertUnsupportedMediaType(HttpResponse<String> response) {
        assertEquals(415, response.statusCode());
        // Spring MVC tells the client which content types a QUERY can have
        assertEquals("application/json", response.headers().firstValue("Accept-Query").orElse(null));
    }

    private HttpResponse<String> query(String path, String contentType, BodyPublisher body) throws Exception {
        return send("QUERY", path, contentType, body);
    }

    private HttpResponse<String> send(String method, String path, String contentType, BodyPublisher body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + env.getRequiredProperty("local.server.port") + path))
                .version(HttpClient.Version.HTTP_1_1)
                .method(method, body);
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), BodyHandlers.ofString());
        }
    }

    @Configuration
    public static class TestConfiguration {

        @Bean
        public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
            http.authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .csrf(csrf -> csrf.disable());
            return http.build();
        }

        @Bean
        public HttpFirewall httpFirewall() {
            // the default firewall of Spring Security answers a QUERY with 400
            StrictHttpFirewall firewall = new StrictHttpFirewall();
            firewall.setUnsafeAllowAnyHttpMethod(true);
            return firewall;
        }

        @Bean
        public RouteBuilder routeBuilder() {
            return new RouteBuilder() {
                @Override
                public void configure() {
                    from("platform-http:/any").process(this::describeBody);
                    from("platform-http:/any-raw?populateBodyWithForm=false").process(this::describeBody);
                    from("platform-http:/any-streaming?useStreaming=true").process(this::describeBody);
                    from("platform-http:/any-raw-streaming?useStreaming=true&populateBodyWithForm=false")
                            .process(this::describeBody);
                    from("platform-http:/headers/{id}")
                            .setBody(simple("id ${header.id}, name ${header.name}, CamelFileName ${header.CamelFileName}"))
                            .removeHeaders("*");
                    from("platform-http:/any-consumes?consumes=application/json").process(this::describeBody);
                    from("platform-http:/query-only?httpMethodRestrict=QUERY").process(this::describeBody);
                    from("platform-http:/query-consumes?httpMethodRestrict=QUERY&consumes=application/json")
                            .process(this::describeBody);
                    from("platform-http:/get-only?httpMethodRestrict=GET").process(this::describeBody);
                }

                private void describeBody(Exchange exchange) {
                    Object body = exchange.getMessage().getBody();
                    String answer;
                    if (body == null) {
                        answer = "null";
                    } else if (body instanceof Map<?, ?> form) {
                        Map<String, Object> fields = new TreeMap<>();
                        form.forEach((name, value) -> fields.put(name.toString(), values(value)));
                        answer = "map " + fields;
                    } else {
                        answer = "text " + exchange.getMessage().getBody(String.class);
                    }
                    answer += ", header " + exchange.getMessage().getHeader("name");
                    exchange.getMessage().removeHeaders("*");
                    exchange.getMessage().setBody(answer);
                }

                private Collection<?> values(Object value) {
                    // the parameter map of the request has arrays, a form that Camel has parsed has text or a list
                    if (value instanceof Object[] array) {
                        return Arrays.asList(array);
                    }
                    return value instanceof Collection<?> collection ? collection : Arrays.asList(value);
                }
            };
        }
    }
}
