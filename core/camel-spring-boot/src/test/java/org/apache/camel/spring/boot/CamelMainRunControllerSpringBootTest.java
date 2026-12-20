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
package org.apache.camel.spring.boot;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.camel.CamelContext;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.spi.OnCamelContextStopping;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With camel.main.run-controller=true, stopping the CamelContext (such as by camel stop) ends the thread of the run
 * controller that Spring Boot started once Camel has stopped, so it no longer keeps the JVM running.
 */
public class CamelMainRunControllerSpringBootTest {

    private static volatile CountDownLatch inflight = new CountDownLatch(0);

    @Configuration
    @EnableAutoConfiguration
    public static class App {
        @Bean
        RouteBuilder route() {
            return new RouteBuilder() {
                @Override
                public void configure() {
                    from("direct:start").to("mock:result");
                    from("direct:inflight").process(e -> assertTrue(inflight.await(20, TimeUnit.SECONDS)));
                }
            };
        }

        @Bean
        StoppingCounter stoppingCounter() {
            return new StoppingCounter();
        }
    }

    @Test
    public void testStoppingCamelContextEndsRunController() {
        Set<Thread> before = CamelMainRunControllerTest.runControllerThreads();
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(App.class)
                .web(WebApplicationType.NONE)
                .properties("camel.main.run-controller=true")
                .run()) {
            Thread thread = awaitRunControllerThread(before);

            ctx.getBean(CamelContext.class).stop();

            await().atMost(20, TimeUnit.SECONDS).until(() -> !thread.isAlive());
            // the thread does not stop the CamelContext a second time (closing the application context below does, so
            // check before)
            assertEquals(1, ctx.getBean(StoppingCounter.class).count.get());
        }
    }

    @Test
    public void testRunControllerWaitsUntilCamelContextHasStopped() throws Exception {
        assertRunControllerWaitsUntilCamelContextHasStopped();
    }

    @Test
    public void testRunControllerWaitsUntilCamelContextHasStoppedWithDurationMaxSeconds() throws Exception {
        // the duration is not reached: Camel is stopped before, by someone else
        assertRunControllerWaitsUntilCamelContextHasStopped("camel.main.duration-max-seconds=600");
    }

    private void assertRunControllerWaitsUntilCamelContextHasStopped(String... properties) throws Exception {
        Set<Thread> before = CamelMainRunControllerTest.runControllerThreads();
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(App.class)
                .web(WebApplicationType.NONE)
                .properties("camel.main.run-controller=true")
                .properties(properties)
                .run()) {
            Thread thread = awaitRunControllerThread(before);
            CamelContext camelContext = ctx.getBean(CamelContext.class);
            CamelMainRunControllerTest.BlockingStopService service
                    = new CamelMainRunControllerTest.BlockingStopService();
            camelContext.addService(service);

            CompletableFuture<Void> stop = CompletableFuture.runAsync(camelContext::stop);
            try {
                assertTrue(service.stopping.await(20, TimeUnit.SECONDS));
                // Camel is still stopping: the thread must keep the JVM running until the graceful shutdown has
                // completed (it would otherwise end right away)
                await().during(500, TimeUnit.MILLISECONDS).atMost(20, TimeUnit.SECONDS)
                        .until(() -> CamelMainRunControllerTest.isWaitingForShutdown(thread));
            } finally {
                service.release.countDown();
            }

            stop.get(20, TimeUnit.SECONDS);
            await().atMost(20, TimeUnit.SECONDS).until(() -> !thread.isAlive());
            assertTrue(camelContext.isStopped());
        }
    }

    @Test
    public void testDurationMaxMessagesReachedWhileStoppingDoesNotStopCamelContextTwice() throws Exception {
        inflight = new CountDownLatch(1);
        Set<Thread> before = CamelMainRunControllerTest.runControllerThreads();
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(App.class)
                .web(WebApplicationType.NONE)
                .properties("camel.main.run-controller=true", "camel.main.duration-max-messages=1")
                .run()) {
            Thread thread = awaitRunControllerThread(before);
            CamelContext camelContext = ctx.getBean(CamelContext.class);
            StoppingCounter counter = ctx.getBean(StoppingCounter.class);
            CompletableFuture<Object> exchange = ctx.getBean(ProducerTemplate.class).asyncRequestBody("direct:inflight",
                    "Hello");
            await().atMost(20, TimeUnit.SECONDS).until(() -> camelContext.getInflightRepository().size() == 1);

            CompletableFuture<Void> stop = CompletableFuture.runAsync(camelContext::stop);
            try {
                // once all the lifecycle strategies are told it is stopping
                await().atMost(20, TimeUnit.SECONDS).until(camelContext::isStopping);
                assertEquals(1, counter.count.get());
            } finally {
                // the exchange completes while Camel waits for it to stop gracefully: the maximum number of messages
                // is reached while stopping, which must not stop the CamelContext a second time
                inflight.countDown();
            }

            exchange.get(20, TimeUnit.SECONDS);
            stop.get(20, TimeUnit.SECONDS);
            await().atMost(20, TimeUnit.SECONDS).until(() -> !thread.isAlive());
            await().during(1, TimeUnit.SECONDS).atMost(20, TimeUnit.SECONDS).until(() -> counter.count.get() == 1);
        }
    }

    /**
     * Returns the thread of the run controller of the application once it waits for the shutdown: it is the one that
     * was not there before (other tests of this JVM may have left a thread of their own run controller).
     */
    private static Thread awaitRunControllerThread(Set<Thread> before) {
        return await().atMost(20, TimeUnit.SECONDS).until(() -> {
            List<Thread> started = CamelMainRunControllerTest.runControllerThreads().stream()
                    .filter(t -> !before.contains(t))
                    .toList();
            return started.size() == 1 && CamelMainRunControllerTest.isWaitingForShutdown(started.get(0))
                    ? started.get(0) : null;
        }, t -> t != null);
    }

    public static class StoppingCounter implements OnCamelContextStopping {

        private final AtomicInteger count = new AtomicInteger();

        @Override
        public void onContextStopping(CamelContext context) {
            count.incrementAndGet();
        }
    }
}
