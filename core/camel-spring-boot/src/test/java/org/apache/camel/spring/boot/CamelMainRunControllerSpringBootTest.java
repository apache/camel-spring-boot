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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.camel.CamelContext;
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

/**
 * With camel.main.run-controller=true, stopping the CamelContext (such as by camel stop) ends the thread of the run
 * controller that Spring Boot started, so it no longer keeps the JVM running.
 */
public class CamelMainRunControllerSpringBootTest {

    @Configuration
    @EnableAutoConfiguration
    public static class App {
        @Bean
        RouteBuilder route() {
            return new RouteBuilder() {
                @Override
                public void configure() {
                    from("direct:start").to("mock:result");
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
        // the thread of this application is the one that was not there before (other tests of this JVM may have left
        // a thread of their own run controller)
        Set<Thread> before = CamelMainRunControllerTest.runControllerThreads();
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(App.class)
                .web(WebApplicationType.NONE)
                .properties("camel.main.run-controller=true")
                .run()) {
            Thread thread = await().atMost(20, TimeUnit.SECONDS).until(() -> {
                List<Thread> started = CamelMainRunControllerTest.runControllerThreads().stream()
                        .filter(t -> !before.contains(t))
                        .toList();
                return started.size() == 1 && CamelMainRunControllerTest.isWaitingForShutdown(started.get(0))
                        ? started.get(0) : null;
            }, t -> t != null);

            ctx.getBean(CamelContext.class).stop();

            await().atMost(20, TimeUnit.SECONDS).until(() -> !thread.isAlive());
            // the thread does not stop the CamelContext a second time (closing the application context below does, so
            // check before)
            assertEquals(1, ctx.getBean(StoppingCounter.class).count.get());
        }
    }

    public static class StoppingCounter implements OnCamelContextStopping {

        private final AtomicInteger count = new AtomicInteger();

        @Override
        public void onContextStopping(CamelContext context) {
            count.incrementAndGet();
        }
    }
}
