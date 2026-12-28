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

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import io.restassured.RestAssured;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.camel.Processor;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.component.platform.http.PlatformHttpEndpoint;
import org.apache.camel.component.platform.http.spi.PlatformHttpConsumer;
import org.apache.camel.component.platform.http.spi.PlatformHttpEngine;
import org.apache.camel.component.platform.http.springboot.SpringBootPlatformHttpFailedObservationTest.RecordingObservationHandler;
import org.apache.camel.component.platform.http.springboot.SpringBootPlatformHttpFailedObservationTest.RouteFailedException;
import org.apache.camel.spring.boot.CamelAutoConfiguration;
import org.apache.camel.test.spring.junit6.CamelSpringBootTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A route that fails after its request timed out must not record its exception: that request is complete, and the
 * container may use the request object for the next request already.
 */
@EnableAutoConfiguration
@CamelSpringBootTest
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = { CamelAutoConfiguration.class,
        SpringBootPlatformHttpFailedObservationTimeoutTest.class,
        SpringBootPlatformHttpFailedObservationTimeoutTest.TestConfiguration.class,
        PlatformHttpComponentAutoConfiguration.class, SpringBootPlatformHttpAutoConfiguration.class },
              properties = { "camel.component.platform-http.request-timeout=2000" })
public class SpringBootPlatformHttpFailedObservationTimeoutTest {

    @Autowired
    private Environment env;

    @Autowired
    private RecordingObservationHandler observations;

    @BeforeEach
    void setUp() {
        RestAssured.port = env.getRequiredProperty("local.server.port", Integer.class);
    }

    @Test
    void failureAfterTheTimeoutIsNotRecorded() {
        given().get("/late").then().statusCode(503);
        // the route of the first request fails while this one is in progress
        given().get("/next").then().statusCode(200);

        ServerRequestObservationContext late = observations.await("/late");
        // Spring reports the timeout itself, and it can do so more than once
        assertThat(observations.getErrors(late)).isNotEmpty().hasOnlyElementsOfType(AsyncRequestTimeoutException.class);
        ServerRequestObservationContext next = observations.await("/next");
        assertThat(observations.getErrors(next)).isEmpty();
    }

    @Configuration
    public static class TestConfiguration {

        private final CyclicBarrier bothInProgress = new CyclicBarrier(2);
        private final Map<String, CompletableFuture<Void>> requests = new ConcurrentHashMap<>();

        @Bean
        public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
            http.authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                    .csrf(csrf -> csrf.disable());
            return http.build();
        }

        @Bean
        public RecordingObservationHandler recordingObservationHandler() {
            return new RecordingObservationHandler();
        }

        @Bean(name = "platform-http-engine")
        public PlatformHttpEngine testEngine() {
            return new SpringBootPlatformHttpEngine(8080) {
                @Override
                public PlatformHttpConsumer createConsumer(PlatformHttpEndpoint endpoint, Processor processor) {
                    return new SpringBootPlatformHttpConsumer(endpoint, processor) {
                        @Override
                        public CompletableFuture<Void> service(HttpServletRequest request, HttpServletResponse response) {
                            CompletableFuture<Void> answer = super.service(request, response);
                            requests.put(endpoint.getPath(), answer);
                            return answer;
                        }
                    };
                }
            };
        }

        @Bean
        public RouteBuilder routeBuilder() {
            return new RouteBuilder() {
                @Override
                public void configure() {
                    from("platform-http:/late")
                            .process(e -> bothInProgress.await(10, TimeUnit.SECONDS))
                            .throwException(new RouteFailedException());
                    from("platform-http:/next")
                            .process(e -> {
                                bothInProgress.await(10, TimeUnit.SECONDS);
                                requests.get("/late").get(10, TimeUnit.SECONDS);
                            })
                            .setBody().constant("ok");
                }
            };
        }
    }
}
