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

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.apache.camel.CamelContext;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.main.SimpleMainShutdownStrategy;
import org.apache.camel.spi.OnCamelContextStopping;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.StaticApplicationContext;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The thread of the main run controller (camel.main.run-controller=true) must end when the CamelContext is stopped,
 * such as by camel stop, otherwise it keeps the JVM running. It must only end its wait: the CamelContext is stopped by
 * whoever stopped it.
 */
public class CamelMainRunControllerTest {

    private final CamelContext camelContext = new DefaultCamelContext();
    private final StaticApplicationContext applicationContext = new StaticApplicationContext();
    private CamelMainRunController controller;

    @AfterEach
    public void tearDown() {
        // end the thread, also when a test failed before Camel was stopped
        if (controller != null) {
            controller.getMainShutdownStrategy().shutdown();
        }
        camelContext.stop();
        applicationContext.close();
    }

    @Test
    public void testStoppingCamelContextEndsRunController() {
        AtomicInteger stopping = new AtomicInteger();
        camelContext.getRegistry().bind("stopping", (OnCamelContextStopping) context -> stopping.incrementAndGet());
        Thread thread = startWithRunController();

        camelContext.stop();

        await().atMost(20, TimeUnit.SECONDS).until(() -> !thread.isAlive());
        // the thread does not stop the CamelContext a second time
        assertEquals(1, stopping.get());
    }

    @Test
    public void testRestartingCamelContext() {
        Thread thread = startWithRunController();

        // what a restart from JMX does (ManagedCamelContext.restart)
        camelContext.stop();
        camelContext.start();

        // as with Camel Main, stopping the CamelContext ends the thread, which does not stop the restarted CamelContext
        await().atMost(20, TimeUnit.SECONDS).until(() -> !thread.isAlive());
        assertTrue(camelContext.isStarted());
        // the startup listener of Spring Boot starts the controller again: the thread has ended and is not restarted
        assertDoesNotThrow(controller::start);
    }

    /**
     * Starts Camel and the run controller, and returns the thread of the run controller once it waits for the shutdown.
     */
    private Thread startWithRunController() {
        controller = new CamelMainRunController(applicationContext, camelContext);
        camelContext.start();

        // its thread is the one that was not there before (other tests of this JVM may have left a thread of their own
        // run controller)
        Set<Thread> before = runControllerThreads();
        controller.start();
        List<Thread> started = runControllerThreads().stream()
                .filter(t -> !before.contains(t))
                .toList();
        assertEquals(1, started.size(), () -> "Run controller threads started: " + started);
        Thread thread = started.get(0);

        await().atMost(20, TimeUnit.SECONDS).until(() -> isWaitingForShutdown(thread));
        return thread;
    }

    static Set<Thread> runControllerThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> "CamelMainRunController".equals(t.getName()))
                .collect(Collectors.toSet());
    }

    /**
     * Whether the thread of a run controller waits for the shutdown, so stopping Camel then ends its wait.
     */
    static boolean isWaitingForShutdown(Thread thread) {
        return thread.getState() == Thread.State.WAITING
                && Arrays.stream(thread.getStackTrace())
                        .anyMatch(e -> SimpleMainShutdownStrategy.class.getName().equals(e.getClassName())
                                && "await".equals(e.getMethodName()));
    }
}
