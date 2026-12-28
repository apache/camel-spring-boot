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

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanId;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The spans of Camel go through the OpenTelemetry SDK of Spring Boot, with no other configuration and without
 * {@link CamelOpenTelemetry2}. By default the executor thread of the route does not have the context of the request.
 */
class OpenTelemetry2SpringBootSdkTest extends OpenTelemetry2TestSupport {

    @Test
    void camelSpansGoThroughTheSdkOfSpringBoot() {
        callRoute(null);

        SpanData camel = camelServerSpan();
        SpanData spring = springServerSpan();
        assertEquals("org.springframework.boot", camel.getInstrumentationScopeInfo().getName());
        assertEquals(spring.getInstrumentationScopeInfo(), camel.getInstrumentationScopeInfo());
        assertEquals(APPLICATION_NAME, camel.getResource().getAttribute(AttributeKey.stringKey("service.name")));

        List<SpanData> camelSpans = spans().stream().filter(OpenTelemetry2TestSupport::isCamelSpan).toList();
        assertTrue(camelSpans.size() > 1, () -> "No spans inside of the route: " + camelSpans);
        camelSpans.forEach(span -> assertEquals(camel.getTraceId(), span.getTraceId()));
    }

    @Test
    void routeStartsItsOwnTrace() {
        String thread = callRoute(null);

        assertTrue(thread.startsWith("task-"), thread);
        assertEquals(SpanId.getInvalid(), camelServerSpan().getParentSpanId());
        assertNotEquals(springServerSpan().getTraceId(), camelServerSpan().getTraceId());
    }

    @Test
    void routeContinuesTheTraceOfTheCaller() {
        callRoute(TRACEPARENT);

        assertEquals(REMOTE_TRACE_ID, springServerSpan().getTraceId());
        assertEquals(REMOTE_TRACE_ID, camelServerSpan().getTraceId());
        assertEquals(REMOTE_SPAN_ID, camelServerSpan().getParentSpanId());
    }

    @Test
    void invalidTraceparentIsIgnored() {
        callRoute(INVALID_TRACEPARENT);

        assertEquals(SpanId.getInvalid(), springServerSpan().getParentSpanId());
        assertEquals(SpanId.getInvalid(), camelServerSpan().getParentSpanId());
        assertNotEquals(springServerSpan().getTraceId(), camelServerSpan().getTraceId());
    }
}
