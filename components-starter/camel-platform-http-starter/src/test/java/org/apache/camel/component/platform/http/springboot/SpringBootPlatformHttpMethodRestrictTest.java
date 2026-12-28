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

import io.restassured.RestAssured;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.spring.boot.CamelAutoConfiguration;
import org.apache.camel.test.spring.junit5.CamelSpringBootTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.security.oauth2.client.OAuth2ClientAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.RequestMethod;

import java.util.Set;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@EnableAutoConfiguration(exclude = {OAuth2ClientAutoConfiguration.class, SecurityAutoConfiguration.class})
@CamelSpringBootTest
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = { CamelAutoConfiguration.class,
        SpringBootPlatformHttpMethodRestrictTest.class,
        SpringBootPlatformHttpMethodRestrictTest.TestConfiguration.class,
        PlatformHttpComponentAutoConfiguration.class, SpringBootPlatformHttpAutoConfiguration.class })
public class SpringBootPlatformHttpMethodRestrictTest {

    @Autowired
    private Environment env;

    @Autowired
    private CamelRequestHandlerMapping handlerMapping;

    @BeforeEach
    void setUp() {
        RestAssured.port = env.getRequiredProperty("local.server.port", Integer.class);
    }

    @Test
    void singleMethod() {
        assertServed("GET", "/single");
        assertNotAllowed("POST", "/single");
    }

    @ParameterizedTest
    @ValueSource(strings = { "/list", "/list-spaced", "/list-lower-case", "/list-empty-entry", "/rest-list" })
    void listServesOnlyTheListedMethods(String path) {
        assertServed("GET", path);
        assertServed("POST", path);
        assertNotAllowed("PUT", path);
        assertNotAllowed("DELETE", path);
        assertEquals(Set.of(RequestMethod.GET, RequestMethod.POST), registeredMethods(path));
    }

    @ParameterizedTest
    @ValueSource(strings = { "GET", "POST", "PUT", "PATCH", "DELETE" })
    void allServesEveryMethod(String method) {
        assertServed(method, "/all");
        // the same as in the other HTTP components: one entry with the value all is enough
        assertServed(method, "/listed-all");
        assertServed(method, "/unrestricted");
    }

    @Test
    void allRegistersTheSameMethodsAsNoRestriction() {
        Set<RequestMethod> unrestricted = registeredMethods("/unrestricted");
        assertFalse(unrestricted.isEmpty());
        assertEquals(unrestricted, registeredMethods("/all"));
        assertEquals(unrestricted, registeredMethods("/listed-all"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "GET", "POST", "DELETE" })
    void unknownMethodDoesNotRegisterTheEndpoint(String method) {
        // neither for all methods, nor for the known one (GET)
        given()
                .request(method, "/unknown")
                .then()
                .statusCode(404);
    }

    @Test
    void restDslVerbIsTheOnlyMethod() {
        assertServed("GET", "/rest-dsl");
        assertNotAllowed("POST", "/rest-dsl");
        assertNotAllowed("DELETE", "/rest-dsl");
    }

    private static void assertServed(String method, String path) {
        given()
                .request(method, path)
                .then()
                .statusCode(200)
                .body(equalTo("route"));
    }

    private static void assertNotAllowed(String method, String path) {
        given()
                .request(method, path)
                .then()
                .statusCode(405);
    }

    private Set<RequestMethod> registeredMethods(String path) {
        return handlerMapping.getHandlerMethods().keySet().stream()
                .filter(info -> info.getPatternValues().contains(path))
                .flatMap(info -> info.getMethodsCondition().getMethods().stream())
                .collect(Collectors.toSet());
    }

    @Configuration
    public static class TestConfiguration {

        @Bean
        public RouteBuilder routeBuilder() {
            return new RouteBuilder() {
                @Override
                public void configure() {
                    from("platform-http:/single?httpMethodRestrict=GET").setBody().constant("route");
                    from("platform-http:/list?httpMethodRestrict=GET,POST").setBody().constant("route");
                    from("platform-http:/list-spaced?httpMethodRestrict=GET, POST").setBody().constant("route");
                    from("platform-http:/list-lower-case?httpMethodRestrict=get,post").setBody().constant("route");
                    from("platform-http:/list-empty-entry?httpMethodRestrict=GET,,POST").setBody().constant("route");
                    from("platform-http:/unrestricted").setBody().constant("route");
                    from("platform-http:/all?httpMethodRestrict=all").setBody().constant("route");
                    from("platform-http:/listed-all?httpMethodRestrict=GET, All").setBody().constant("route");
                    from("platform-http:/unknown?httpMethodRestrict=GET,FOO").setBody().constant("route");

                    from("rest:get, post:/rest-list").setBody().constant("route");
                    rest("/rest-dsl").get().to("direct:rest-dsl");
                    from("direct:rest-dsl").setBody().constant("route");
                }
            };
        }
    }
}
