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

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.restassured.RestAssured;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import org.apache.camel.CamelContext;
import org.apache.camel.Exchange;
import org.apache.camel.Message;
import org.apache.camel.Processor;
import org.apache.camel.RuntimeCamelException;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.component.platform.http.PlatformHttpComponent;
import org.apache.camel.component.platform.http.PlatformHttpEndpoint;
import org.apache.camel.component.platform.http.spi.PlatformHttpConsumer;
import org.apache.camel.component.platform.http.spi.PlatformHttpEngine;
import org.apache.camel.spring.boot.CamelAutoConfiguration;
import org.apache.camel.test.spring.junit6.CamelSpringBootTest;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.filter.ServerHttpObservationFilter;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The exception of a failed route is on the HTTP server observation of Spring, as it is for an exception that Spring MVC
 * turns into a 5xx response. The exchanges are pooled, so the exception must be read before the exchange is released.
 */
@EnableAutoConfiguration
@CamelSpringBootTest
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = { CamelAutoConfiguration.class,
        SpringBootPlatformHttpFailedObservationTest.class,
        SpringBootPlatformHttpFailedObservationTest.TestConfiguration.class,
        PlatformHttpComponentAutoConfiguration.class, SpringBootPlatformHttpAutoConfiguration.class },
              properties = { "camel.main.exchange-factory=pooled" })
public class SpringBootPlatformHttpFailedObservationTest {

    private static final String OBSERVATION_ATTRIBUTE
            = ServerHttpObservationFilter.CURRENT_OBSERVATION_CONTEXT_ATTRIBUTE;

    @Autowired
    private Environment env;

    @Autowired
    private CamelContext camelContext;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private RecordingObservationHandler observations;

    @BeforeEach
    void setUp() {
        RestAssured.port = env.getRequiredProperty("local.server.port", Integer.class);
    }

    @Test
    void routeFailureIsRecorded() {
        get("/fails", 500);

        assertRecorded("/fails", RouteFailedException.class);
    }

    @Test
    void routeFailureIsAKeyOfTheMetric() {
        get("/fails-metric", 500);

        assertThat(getMetricTags("/fails-metric")).containsExactlyInAnyOrder(
                Tag.of("error", "RouteFailedException"), Tag.of("exception", "RouteFailedException"),
                Tag.of("method", "GET"), Tag.of("outcome", "SERVER_ERROR"), Tag.of("status", "500"),
                Tag.of("uri", "/fails-metric"));
    }

    @Test
    void metricOfASuccessfulRequestIsNotChanged() {
        get("/ok-metric", 200);

        assertThat(getMetricTags("/ok-metric")).containsExactlyInAnyOrder(
                Tag.of("error", "none"), Tag.of("exception", "none"),
                Tag.of("method", "GET"), Tag.of("outcome", "SUCCESS"), Tag.of("status", "200"),
                Tag.of("uri", "/ok-metric"));
    }

    private List<Tag> getMetricTags(String uri) {
        return Awaitility.await().atMost(10, TimeUnit.SECONDS).until(
                () -> meterRegistry.find("http.server.requests").tag("uri", uri).timer(), Objects::nonNull)
                .getId().getTags();
    }

    @Test
    void routeFailureIsRecordedWhenTheExceptionIsNotMuted() {
        get("/fails-not-muted", 500);

        assertRecorded("/fails-not-muted", RouteFailedException.class);
    }

    @Test
    void timeoutOfTheRouteIsRecorded() {
        get("/fails-timeout", 504);

        assertRecorded("/fails-timeout", TimeoutException.class);
    }

    @Test
    void failureToCreateTheExchangeIsRecorded() {
        get("/binding-read-fails", 500);

        assertRecorded("/binding-read-fails", BindingFailedException.class);
    }

    @Test
    void failureToWriteTheResponseIsRecorded() {
        // there is no type converter for the body
        get("/write-fails", 500);

        assertRecorded("/write-fails", IOException.class);
    }

    @Test
    void failureOfTheRouteIsRecordedWhenItsResponseCannotBeWritten() {
        get("/binding-write-of-failure-fails", 500);

        assertRecorded("/binding-write-of-failure-fails", RouteFailedException.class);
    }

    @Test
    void routeFailureIsRecordedWhenASubclassWrapsTheResponse() {
        get("/wrapped-fails", 500);

        assertRecorded("/wrapped-fails", RouteFailedException.class);
    }

    @Test
    void successIsNotRecorded() {
        get("/ok", 200);

        assertNotRecorded("/ok");
    }

    @Test
    void handledExceptionIsNotRecorded() {
        get("/handled", 500);

        assertNotRecorded("/handled");
    }

    @Test
    void errorResponseWithoutAnExceptionIsNotRecorded() {
        get("/unavailable", 503);

        assertNotRecorded("/unavailable");
    }

    @Test
    void failureThatTheBindingMapsToAClientErrorIsNotRecorded() {
        get("/binding-client-error", 400);

        assertNotRecorded("/binding-client-error");
    }

    @Test
    void failureAfterTheResponseIsCommittedIsNotRecorded() {
        get("/binding-committed", 200);

        assertNotRecorded("/binding-committed");
    }

    @Test
    void clientThatIsGoneWhenTheResponseIsWrittenIsNotRecorded() {
        given().get("/binding-client-gone");

        assertNotRecorded("/binding-client-gone");
    }

    @Test
    void clientThatIsGoneWhenTheRouteWritesTheResponseIsNotRecorded() {
        get("/client-gone", 500);

        assertNotRecorded("/client-gone");
    }

    @Test
    void clientThatIsGoneWhenTheRequestIsReadIsNotRecorded() throws Exception {
        try (Socket socket = new Socket("localhost", RestAssured.port)) {
            socket.getOutputStream().write(("POST /echo HTTP/1.1\r\nHost: localhost\r\nContent-Length: 100\r\n\r\nonly a part")
                    .getBytes(StandardCharsets.US_ASCII));
        }

        // the container itself reports the lost connection to the observation, the exception of Camel must not replace it
        ServerRequestObservationContext context = observations.await("/echo");
        assertThat(observations.getErrors(context)).noneMatch(RuntimeCamelException.class::isInstance);
    }

    @Test
    void failureIsNotRecordedOnTheObservationOfAnotherRequest() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/fails-after-reuse");
        request.setAttribute(OBSERVATION_ATTRIBUTE, new ServerRequestObservationContext(request, null));

        assertThat(service(request).getStatus()).isEqualTo(500);
        assertThat(Collections.list(request.getAttributeNames())).containsExactly(OBSERVATION_ATTRIBUTE);
    }

    @Test
    void requestWithoutAnObservationIsNotChanged() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/fails-without-observation");

        MockHttpServletResponse response = service(request);

        assertThat(response.getStatus()).isEqualTo(500);
        assertThat(Collections.list(request.getAttributeNames())).containsExactly("response");
        assertThat(request.getAttribute("response")).isSameAs(response);
    }

    private MockHttpServletResponse service(MockHttpServletRequest request) throws Exception {
        SpringBootPlatformHttpConsumer consumer = (SpringBootPlatformHttpConsumer) camelContext
                .getComponent("platform-http", PlatformHttpComponent.class).getHttpEndpoints().stream()
                .filter(model -> request.getRequestURI().equals(model.getUri())).findFirst().orElseThrow().getConsumer();
        MockHttpServletResponse response = new MockHttpServletResponse();
        consumer.service(request, response).get(10, TimeUnit.SECONDS);
        return response;
    }

    private static void get(String uri, int expectedStatus) {
        given().get(uri).then().statusCode(expectedStatus);
    }

    private void assertRecorded(String uri, Class<? extends Exception> expected) {
        ServerRequestObservationContext context = observations.await(uri);
        assertThat(context.getError()).isExactlyInstanceOf(expected);
        // the tracing handlers mark the span as failed when they are notified, and not from the error of the context
        assertThat(observations.getErrors(context)).containsExactly(context.getError());
    }

    private void assertNotRecorded(String uri) {
        ServerRequestObservationContext context = observations.await(uri);
        assertThat(context.getError()).isNull();
        assertThat(observations.getErrors(context)).isEmpty();
    }

    static class RouteFailedException extends Exception {

        RouteFailedException() {
            super("forced by the test");
        }
    }

    static class BindingFailedException extends RuntimeException {

        BindingFailedException() {
            super("forced by the test");
        }
    }

    /**
     * Keeps the observations of the HTTP requests that are complete.
     */
    static class RecordingObservationHandler implements ObservationHandler<ServerRequestObservationContext> {

        private final List<ServerRequestObservationContext> stopped = new CopyOnWriteArrayList<>();

        @Override
        public boolean supportsContext(Observation.Context context) {
            return context instanceof ServerRequestObservationContext;
        }

        @Override
        public void onError(ServerRequestObservationContext context) {
            // Tomcat also reports a sendError to the filter, but without an exception
            if (context.getError() != null) {
                getErrors(context).add(context.getError());
            }
        }

        @Override
        public void onStop(ServerRequestObservationContext context) {
            stopped.add(context);
        }

        List<Throwable> getErrors(ServerRequestObservationContext context) {
            return context.computeIfAbsent(RecordingObservationHandler.class, k -> new CopyOnWriteArrayList<>());
        }

        ServerRequestObservationContext await(String uri) {
            // the observation stops after the client has the response. The uri key is /error after a sendError
            return Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> stopped.stream()
                    .filter(c -> uri.equals(c.getHighCardinalityKeyValue("http.url").getValue())).findFirst().orElse(null),
                    Objects::nonNull);
        }
    }

    /**
     * An engine with a custom binding for the endpoints that start with /binding.
     */
    static class TestEngine extends SpringBootPlatformHttpEngine {

        TestEngine(int port) {
            super(port);
        }

        @Override
        public PlatformHttpConsumer createConsumer(PlatformHttpEndpoint endpoint, Processor processor) {
            if (endpoint.getPath().startsWith("/wrapped")) {
                return new SpringBootPlatformHttpConsumer(endpoint, processor) {
                    @Override
                    protected void handleService(HttpServletRequest request, HttpServletResponse response)
                            throws Exception {
                        super.handleService(request, new HttpServletResponseWrapper(response));
                    }
                };
            }
            SpringBootPlatformHttpConsumer consumer
                    = (SpringBootPlatformHttpConsumer) super.createConsumer(endpoint, processor);
            if (endpoint.getPath().startsWith("/binding")) {
                consumer.setBinding(new TestBinding(endpoint.getPath()));
            }
            return consumer;
        }
    }

    static class TestBinding extends SpringBootPlatformHttpBinding {

        private final String path;

        TestBinding(String path) {
            this.path = path;
        }

        @Override
        public void readRequest(HttpServletRequest request, Message message) {
            if ("/binding-read-fails".equals(path)) {
                throw new BindingFailedException();
            }
            super.readRequest(request, message);
        }

        @Override
        public void writeResponse(Exchange exchange, HttpServletResponse response) throws IOException {
            switch (path) {
                case "/binding-client-error" -> response.setStatus(400);
                case "/binding-committed" -> {
                    response.flushBuffer();
                    throw new IOException("forced by the test");
                }
                case "/binding-client-gone" -> {
                    response.setStatus(500);
                    throw new AsyncRequestNotUsableException("forced by the test");
                }
                case "/binding-write-of-failure-fails" -> throw new IOException("forced by the test");
                default -> super.writeResponse(exchange, response);
            }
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
        public RecordingObservationHandler recordingObservationHandler() {
            return new RecordingObservationHandler();
        }

        @Bean(name = "platform-http-engine")
        public PlatformHttpEngine testEngine() {
            return new TestEngine(8080);
        }

        @Bean
        public RouteBuilder routeBuilder() {
            return new RouteBuilder() {
                @Override
                public void configure() {
                    from("platform-http:/fails").throwException(new RouteFailedException());
                    from("platform-http:/fails-after-reuse").process(e -> {
                        // as if the request timed out, and the container uses the object for the next request
                        HttpServletRequest request
                                = e.getMessage().getHeader("CamelHttpServletRequest", HttpServletRequest.class);
                        request.setAttribute(OBSERVATION_ATTRIBUTE, new ServerRequestObservationContext(request, null));
                    }).throwException(new RouteFailedException());
                    from("platform-http:/fails-without-observation").process(e -> {
                        HttpServletRequest request
                                = e.getMessage().getHeader("CamelHttpServletRequest", HttpServletRequest.class);
                        request.setAttribute("response", e.getMessage().getHeader("CamelHttpServletResponse"));
                    }).throwException(new RouteFailedException());
                    from("platform-http:/wrapped-fails").throwException(new RouteFailedException());
                    from("platform-http:/client-gone")
                            .throwException(new AsyncRequestNotUsableException("forced by the test"));
                    from("platform-http:/fails-metric").throwException(new RouteFailedException());
                    from("platform-http:/fails-not-muted?muteException=false").throwException(new RouteFailedException());
                    from("platform-http:/fails-timeout").throwException(new TimeoutException("forced by the test"));
                    from("platform-http:/write-fails").process(e -> e.getMessage().setBody(new Object()));
                    from("platform-http:/ok-metric").setBody().constant("ok");
                    from("platform-http:/ok").setBody().constant("ok");
                    from("platform-http:/echo").setBody().body();
                    from("platform-http:/unavailable").setHeader(Exchange.HTTP_RESPONSE_CODE).constant(503);
                    from("platform-http:/handled")
                            .onException(RouteFailedException.class).handled(true)
                                .setHeader(Exchange.HTTP_RESPONSE_CODE).constant(500)
                            .end()
                            .throwException(new RouteFailedException());

                    from("platform-http:/binding-read-fails").setBody().constant("ok");
                    from("platform-http:/binding-client-error").throwException(new RouteFailedException());
                    from("platform-http:/binding-committed").throwException(new RouteFailedException());
                    from("platform-http:/binding-client-gone").throwException(new RouteFailedException());
                    from("platform-http:/binding-write-of-failure-fails").throwException(new RouteFailedException());
                }
            };
        }
    }
}
