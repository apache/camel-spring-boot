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
package org.apache.camel.opentelemetry2.starter;

import java.util.List;
import java.util.concurrent.TimeUnit;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.apache.camel.builder.RouteBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Calls a platform-http route over HTTP and collects the spans that the OpenTelemetry SDK of
 * spring-boot-starter-opentelemetry exports. Each request gives two server spans: the one of Spring MVC, and the one of
 * the Camel route, which runs on a thread of a task executor.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
                classes = OpenTelemetry2TestSupport.TestApplication.class,
                properties = {
                        "spring.application.name=" + OpenTelemetry2TestSupport.APPLICATION_NAME,
                        "management.tracing.sampling.probability=1.0",
                        "management.opentelemetry.tracing.export.schedule-delay=20ms",
                        "management.otlp.metrics.export.enabled=false" })
abstract class OpenTelemetry2TestSupport {

    static final String APPLICATION_NAME = "camel-opentelemetry2-test";

    static final String REMOTE_TRACE_ID = "0af7651916cd43dd8448eb211c80319c";
    static final String REMOTE_SPAN_ID = "b7ad6b7169203331";
    static final String TRACEPARENT = "00-" + REMOTE_TRACE_ID + "-" + REMOTE_SPAN_ID + "-01";
    /** The trace id is too short. */
    static final String INVALID_TRACEPARENT = "00-0af76519-" + REMOTE_SPAN_ID + "-01";

    private static final AttributeKey<String> COMPONENT = AttributeKey.stringKey("component");

    @LocalServerPort
    private int port;

    @Autowired
    private InMemorySpanExporter exporter;

    @BeforeEach
    void removeSpansOfPreviousTest() {
        exporter.reset();
    }

    /**
     * Calls the route, and waits until both server spans are exported. The other spans of the request end before them.
     *
     * @param  traceparent the header that the caller sends, or null for none
     * @return             the name of the thread that the route ran on
     */
    String callRoute(String traceparent) {
        String thread = RestClient.create("http://localhost:" + port).get().uri("/hello")
                .headers(headers -> {
                    if (traceparent != null) {
                        headers.set("traceparent", traceparent);
                    }
                })
                .retrieve().body(String.class);
        assertNotNull(thread);
        await().atMost(20, TimeUnit.SECONDS).until(() -> serverSpans(true).size() == 1 && serverSpans(false).size() == 1);
        return thread;
    }

    List<SpanData> spans() {
        return exporter.getFinishedSpanItems();
    }

    SpanData camelServerSpan() {
        return serverSpans(true).get(0);
    }

    SpanData springServerSpan() {
        return serverSpans(false).get(0);
    }

    static boolean isCamelSpan(SpanData span) {
        String component = span.getAttributes().get(COMPONENT);
        return component != null && component.startsWith("camel-");
    }

    private List<SpanData> serverSpans(boolean camel) {
        return spans().stream()
                .filter(span -> span.getKind() == SpanKind.SERVER && isCamelSpan(span) == camel)
                .toList();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class TestApplication {

        /** The batch span processor of Spring Boot exports to it. */
        @Bean
        InMemorySpanExporter inMemorySpanExporter() {
            return InMemorySpanExporter.create();
        }

        @Bean
        RouteBuilder routeBuilder() {
            return new RouteBuilder() {
                @Override
                public void configure() {
                    from("platform-http:/hello")
                            .to("direct:thread");

                    from("direct:thread")
                            .setBody(exchange -> Thread.currentThread().getName());
                }
            };
        }
    }
}
