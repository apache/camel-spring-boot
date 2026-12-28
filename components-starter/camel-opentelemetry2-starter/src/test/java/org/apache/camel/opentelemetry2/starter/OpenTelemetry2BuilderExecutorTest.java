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

import org.junit.jupiter.api.Test;
import org.springframework.boot.task.ThreadPoolTaskExecutorBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.context.TestPropertySource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An executor bean that the application creates with the builder of Spring Boot has the context of the request.
 */
@TestPropertySource(properties = "spring.task.execution.propagate-context=true")
@Import(OpenTelemetry2BuilderExecutorTest.ExecutorConfiguration.class)
class OpenTelemetry2BuilderExecutorTest extends OpenTelemetry2TestSupport {

    @Test
    void routeSpanIsChildOfTheSpringSpan() {
        String thread = callRoute(null);

        assertTrue(thread.startsWith("built-"), thread);
        assertEquals(springServerSpan().getTraceId(), camelServerSpan().getTraceId());
        assertEquals(springServerSpan().getSpanId(), camelServerSpan().getParentSpanId());
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ExecutorConfiguration {

        @Bean
        ThreadPoolTaskExecutor builtExecutor(ThreadPoolTaskExecutorBuilder builder) {
            return builder.threadNamePrefix("built-").build();
        }
    }
}
