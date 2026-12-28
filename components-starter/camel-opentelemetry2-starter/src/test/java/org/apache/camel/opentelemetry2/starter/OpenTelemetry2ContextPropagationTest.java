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

import io.opentelemetry.api.trace.SpanId;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With spring.task.execution.propagate-context the executor thread of the route has the context of the request.
 */
@TestPropertySource(properties = "spring.task.execution.propagate-context=true")
class OpenTelemetry2ContextPropagationTest extends OpenTelemetry2TestSupport {

    @Test
    void routeSpanIsChildOfTheSpringSpan() {
        String thread = callRoute(null);

        assertTrue(thread.startsWith("task-"), thread);
        assertEquals(SpanId.getInvalid(), springServerSpan().getParentSpanId());
        assertRouteSpanIsChildOfTheSpringSpan();
    }

    @Test
    void bothServerSpansAreInTheTraceOfTheCaller() {
        callRoute(TRACEPARENT);

        assertEquals(REMOTE_TRACE_ID, springServerSpan().getTraceId());
        assertEquals(REMOTE_SPAN_ID, springServerSpan().getParentSpanId());
        assertEquals(REMOTE_TRACE_ID, camelServerSpan().getTraceId());
        // The parent is the span of the caller now, and the span of Spring MVC if CAMEL-28946 changes that
        assertThat(camelServerSpan().getParentSpanId()).isIn(REMOTE_SPAN_ID, springServerSpan().getSpanId());
    }

    @Test
    void invalidTraceparentIsIgnored() {
        callRoute(INVALID_TRACEPARENT);

        assertEquals(SpanId.getInvalid(), springServerSpan().getParentSpanId());
        assertRouteSpanIsChildOfTheSpringSpan();
    }

    private void assertRouteSpanIsChildOfTheSpringSpan() {
        assertEquals(springServerSpan().getTraceId(), camelServerSpan().getTraceId());
        assertEquals(springServerSpan().getSpanId(), camelServerSpan().getParentSpanId());
    }
}
