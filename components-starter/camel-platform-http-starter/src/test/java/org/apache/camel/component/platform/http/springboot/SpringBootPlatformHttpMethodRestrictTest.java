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
import org.apache.camel.test.spring.junit6.CamelSpringBootTest;
import org.junit.jupiter.api.BeforeEach;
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
import org.springframework.web.bind.annotation.RequestMethod;

import java.util.Set;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@EnableAutoConfiguration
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
    void restrictedMethodIsServed() {
        given()
                .get("/restricted")
                .then()
                .statusCode(200)
                .body(equalTo("restricted"));
    }

    @Test
    void nonRestrictedMethodIsRejected() {
        given()
                .post("/restricted")
                .then()
                .statusCode(405);
    }

    @Test
    void restrictWithWhitespaceServesListedMethods() {
        given()
                .get("/restricted-spaced")
                .then()
                .statusCode(200)
                .body(equalTo("spaced"));

        given()
                .post("/restricted-spaced")
                .then()
                .statusCode(200)
                .body(equalTo("spaced"));
    }

    @Test
    void restrictWithWhitespaceMustNotWidenToAllMethods() {
        // before the fix an unresolvable verb (" POST") registered a mapping
        // without any method restriction, so DELETE was served as well
        given()
                .delete("/restricted-spaced")
                .then()
                .statusCode(405);
    }

    @ParameterizedTest
    @ValueSource(strings = { "GET", "POST", "PUT", "PATCH", "DELETE" })
    void allServesEveryMethod(String method) {
        given()
                .request(method, "/all")
                .then()
                .statusCode(200)
                .body(equalTo("all"));

        // the same as in the other HTTP components: one entry with the value all is enough
        given()
                .request(method, "/listed-all")
                .then()
                .statusCode(200)
                .body(equalTo("listed-all"));
    }

    @Test
    void allRegistersTheSameMethodsAsNoRestriction() {
        Set<RequestMethod> unrestricted = registeredMethods("/unrestricted");
        assertFalse(unrestricted.isEmpty());
        assertEquals(unrestricted, registeredMethods("/all"));
        assertEquals(unrestricted, registeredMethods("/listed-all"));
    }

    private Set<RequestMethod> registeredMethods(String path) {
        return handlerMapping.getHandlerMethods().keySet().stream()
                .filter(info -> info.getPatternValues().contains(path))
                .flatMap(info -> info.getMethodsCondition().getMethods().stream())
                .collect(Collectors.toSet());
    }

    @Test
    void emptyEntryIsIgnored() {
        given()
                .post("/restricted-empty-entry")
                .then()
                .statusCode(200)
                .body(equalTo("empty-entry"));

        given()
                .delete("/restricted-empty-entry")
                .then()
                .statusCode(405);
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

    @Configuration
    public static class TestConfiguration {

        @Bean
        public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
            http.authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .csrf(csrf -> csrf.disable());
            return http.build();
        }

        @Bean
        public RouteBuilder routeBuilder() {
            return new RouteBuilder() {
                @Override
                public void configure() {
                    from("platform-http:/restricted?httpMethodRestrict=GET")
                            .setBody().constant("restricted");

                    from("platform-http:/restricted-spaced?httpMethodRestrict=GET, POST")
                            .setBody().constant("spaced");

                    from("platform-http:/unrestricted")
                            .setBody().constant("unrestricted");

                    from("platform-http:/all?httpMethodRestrict=all")
                            .setBody().constant("all");

                    from("platform-http:/listed-all?httpMethodRestrict=GET, All")
                            .setBody().constant("listed-all");

                    from("platform-http:/restricted-empty-entry?httpMethodRestrict=GET,,POST")
                            .setBody().constant("empty-entry");

                    from("platform-http:/unknown?httpMethodRestrict=GET,FOO")
                            .setBody().constant("unknown");
                }
            };
        }
    }
}
