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
import java.util.stream.Collectors;

import org.apache.camel.CamelContext;
import org.apache.camel.impl.DefaultCamelContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.StaticApplicationContext;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The thread of the main run controller (camel.main.run-controller=true) must end when the CamelContext is stopped,
 * such as by camel stop, otherwise it keeps the JVM running.
 */
public class CamelMainRunControllerTest {

    private final CamelContext camelContext = new DefaultCamelContext();
    private final StaticApplicationContext applicationContext = new StaticApplicationContext();

    @AfterEach
    public void tearDown() {
        camelContext.stop();
        applicationContext.close();
    }

    @Test
    public void testStoppingCamelContextEndsRunController() {
        CamelMainRunController controller = new CamelMainRunController(applicationContext, camelContext);
        camelContext.start();
        Thread thread = startRunController(controller);

        camelContext.stop();

        await().atMost(20, TimeUnit.SECONDS).until(() -> !thread.isAlive());
    }

    @Test
    public void testStartingStoppedCamelContextAgain() {
        CamelMainRunController controller = new CamelMainRunController(applicationContext, camelContext);
        camelContext.start();
        Thread thread = startRunController(controller);
        camelContext.stop();
        // the thread stops the CamelContext too while ending: wait until it is done before starting again
        await().atMost(20, TimeUnit.SECONDS).until(() -> !thread.isAlive());

        // the thread has ended and cannot be started again
        camelContext.start();
        assertDoesNotThrow(controller::start);
    }

    /**
     * Starts the run controller and returns its thread: the one that was not there before (other tests of this JVM may
     * have left a thread of their own run controller).
     */
    private static Thread startRunController(CamelMainRunController controller) {
        Set<Thread> before = runControllerThreads();
        controller.start();
        List<Thread> started = runControllerThreads().stream()
                .filter(t -> !before.contains(t))
                .toList();
        assertEquals(1, started.size(), () -> "Run controller threads started: " + started);
        return started.get(0);
    }

    private static Set<Thread> runControllerThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> "CamelMainRunController".equals(t.getName()))
                .collect(Collectors.toSet());
    }
}
