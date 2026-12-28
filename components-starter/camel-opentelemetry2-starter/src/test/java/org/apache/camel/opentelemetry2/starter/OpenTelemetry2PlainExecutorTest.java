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
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.context.TestPropertySource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An executor bean of the application replaces the one of Spring Boot. spring.task.execution.propagate-context has no
 * effect on an executor that the application creates without the builder of Spring Boot.
 */
@TestPropertySource(properties = "spring.task.execution.propagate-context=true")
@Import(OpenTelemetry2PlainExecutorTest.ExecutorConfiguration.class)
class OpenTelemetry2PlainExecutorTest extends OpenTelemetry2TestSupport {

    @Test
    void routeStartsItsOwnTrace() {
        String thread = callRoute(null);

        assertTrue(thread.startsWith("plain-"), thread);
        assertEquals(SpanId.getInvalid(), camelServerSpan().getParentSpanId());
        assertNotEquals(springServerSpan().getTraceId(), camelServerSpan().getTraceId());
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ExecutorConfiguration {

        @Bean
        ThreadPoolTaskExecutor plainExecutor() {
            ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
            executor.setThreadNamePrefix("plain-");
            return executor;
        }
    }
}
