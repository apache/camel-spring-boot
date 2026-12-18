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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.apache.camel.CamelContext;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.main.BaseMainSupport;
import org.apache.camel.main.MainListenerSupport;
import org.apache.camel.main.SimpleMainShutdownStrategy;
import org.apache.camel.spi.CamelEvent;
import org.apache.camel.spi.OnCamelContextStopped;
import org.apache.camel.spi.OnCamelContextStopping;
import org.apache.camel.support.EventNotifierSupport;
import org.apache.camel.support.service.ServiceSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.StaticApplicationContext;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The thread of the main run controller (camel.main.run-controller=true) must end when the CamelContext is stopped,
 * such as by camel stop, otherwise it keeps the JVM running. It must only end its wait, once the stop has ended (the
 * graceful shutdown has completed, or the stop failed): the CamelContext is stopped by whoever stopped it.
 */
public class CamelMainRunControllerTest {

    private final StaticApplicationContext applicationContext = new StaticApplicationContext();
    private CamelContext camelContext;
    private CamelMainRunController controller;

    private CamelSpringBootApplicationController mainController;

    @BeforeEach
    public void setUp() {
        applicationContext.refresh();
        // the CamelContext that Spring Boot creates (CamelAutoConfiguration)
        mainController = new CamelSpringBootApplicationController(applicationContext);
        camelContext = new SpringBootCamelContext(applicationContext, false, mainController);
    }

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
    public void testRunControllerWaitsUntilCamelContextHasStopped() throws Exception {
        BlockingStopService service = new BlockingStopService();
        camelContext.addService(service);
        Thread thread = startWithRunController();

        CompletableFuture<Void> stop = CompletableFuture.runAsync(camelContext::stop);
        try {
            assertTrue(service.stopping.await(20, TimeUnit.SECONDS));
            // Camel is still stopping: the thread must keep the JVM running until the graceful shutdown has completed
            assertTrue(controller.getMainShutdownStrategy().isRunAllowed());
            assertTrue(thread.isAlive());
        } finally {
            service.release.countDown();
        }

        stop.get(20, TimeUnit.SECONDS);
        await().atMost(20, TimeUnit.SECONDS).until(() -> !thread.isAlive());
        assertFalse(controller.getMainShutdownStrategy().isRunAllowed());
        assertTrue(camelContext.isStopped());
    }

    @Test
    public void testRunControllerWaitsUntilTheStopHasEnded() throws Exception {
        // the stopped event is notified after the lifecycle strategies are called (onContextStopped)
        BlockingStoppedEventNotifier notifier = new BlockingStoppedEventNotifier();
        camelContext.build();
        camelContext.getManagementStrategy().addEventNotifier(notifier);
        Thread thread = startWithRunController();

        CompletableFuture<Void> stop = CompletableFuture.runAsync(camelContext::stop);
        try {
            assertTrue(notifier.stopped.await(20, TimeUnit.SECONDS));
            assertTrue(controller.getMainShutdownStrategy().isRunAllowed());
            assertTrue(thread.isAlive());
        } finally {
            notifier.release.countDown();
        }

        stop.get(20, TimeUnit.SECONDS);
        await().atMost(20, TimeUnit.SECONDS).until(() -> !thread.isAlive());
    }

    @Test
    public void testFailingStoppedCallbackEndsRunController() {
        // called before the lifecycle strategies added later
        camelContext.getRegistry().bind("stopped", (OnCamelContextStopped) context -> {
            throw new IllegalStateException("Forced");
        });
        Thread thread = startWithRunController();

        camelContext.stop();

        // otherwise the application would never end
        await().atMost(20, TimeUnit.SECONDS).until(() -> !thread.isAlive());
    }

    @Test
    public void testFailedStopEndsRunController() {
        mainController.getMain().addMainListener(new MainListenerSupport() {
            @Override
            public void beforeStop(BaseMainSupport main) {
                throw new IllegalStateException("Forced");
            }
        });
        Thread thread = startWithRunController();

        // the stop fails
        assertThrows(RuntimeException.class, camelContext::stop);

        // otherwise the application would never end
        await().atMost(20, TimeUnit.SECONDS).until(() -> !thread.isAlive());
    }

    @Test
    public void testStopFailingWithErrorEndsRunController() {
        mainController.getMain().addMainListener(new MainListenerSupport() {
            @Override
            public void beforeStop(BaseMainSupport main) {
                throw new AssertionError("Forced");
            }
        });
        Thread thread = startWithRunController();

        // the CamelContext stays stopping
        assertThrows(AssertionError.class, camelContext::stop);

        // otherwise the application would never end
        await().atMost(20, TimeUnit.SECONDS).until(() -> !thread.isAlive());
    }

    @Test
    public void testStopCalledAgainWhileStoppingDoesNotEndRunController() throws Exception {
        BlockingStopService service = new BlockingStopService();
        camelContext.addService(service);
        mainController.getMain().addMainListener(new MainListenerSupport() {
            @Override
            public void beforeStop(BaseMainSupport main) {
                // returns without waiting, on the stopping thread, as the CamelContext is stopping
                camelContext.stop();
            }
        });
        Thread thread = startWithRunController();

        CompletableFuture<Void> stop = CompletableFuture.runAsync(camelContext::stop);
        try {
            assertTrue(service.stopping.await(20, TimeUnit.SECONDS));
            assertTrue(controller.getMainShutdownStrategy().isRunAllowed());
            assertTrue(thread.isAlive());
        } finally {
            service.release.countDown();
        }

        stop.get(20, TimeUnit.SECONDS);
        await().atMost(20, TimeUnit.SECONDS).until(() -> !thread.isAlive());
    }

    @Test
    public void testStoppingOtherCamelContextEndsRunController() throws Exception {
        // a CamelContext that is not created by Spring Boot (such as an application's own CamelContext bean, or the
        // <camelContext> of camel-spring-boot-xml)
        camelContext = new DefaultCamelContext();
        BlockingStopService service = new BlockingStopService();
        camelContext.addService(service);
        // a failing callback does not skip the end of the wait
        camelContext.getRegistry().bind("stopped", (OnCamelContextStopped) context -> {
            throw new IllegalStateException("Forced");
        });
        // the stopped event is notified after the lifecycle strategies are called (onContextStopped)
        BlockingStoppedEventNotifier notifier = new BlockingStoppedEventNotifier();
        camelContext.build();
        camelContext.getManagementStrategy().addEventNotifier(notifier);
        Thread thread = startWithRunController();

        CompletableFuture<Void> stop = CompletableFuture.runAsync(camelContext::stop);
        try {
            assertTrue(service.stopping.await(20, TimeUnit.SECONDS));
            assertTrue(controller.getMainShutdownStrategy().isRunAllowed());
        } finally {
            service.release.countDown();
        }
        try {
            assertTrue(notifier.stopped.await(20, TimeUnit.SECONDS));
            // the thread waits until the rest of the stop has ended
            await().during(500, TimeUnit.MILLISECONDS).atMost(20, TimeUnit.SECONDS).until(thread::isAlive);
        } finally {
            notifier.release.countDown();
        }

        stop.get(20, TimeUnit.SECONDS);
        await().atMost(20, TimeUnit.SECONDS).until(() -> !thread.isAlive());
    }

    @Test
    public void testRestartingCamelContext() {
        Thread thread = startWithRunController();

        // what a restart from JMX does (ManagedCamelContext.restart)
        camelContext.stop();
        camelContext.start();

        // stopping the CamelContext ends the thread, which does not stop the restarted CamelContext
        await().atMost(20, TimeUnit.SECONDS).until(() -> !thread.isAlive());
        assertTrue(camelContext.isStarted());
        // the startup listener of Spring Boot starts the controller again: the thread has ended and is not restarted
        assertDoesNotThrow(controller::start);
    }

    @Test
    public void testRestartingCamelContextWhileApplicationIsClosing() {
        Thread thread = startWithRunController();
        camelContext.stop();
        await().atMost(20, TimeUnit.SECONDS).until(() -> !thread.isAlive());

        // the application is ending: a restart (such as from JMX) must not start Camel again, as Spring would not
        // stop it
        applicationContext.close();
        Exception e = assertThrows(RuntimeException.class, camelContext::start);
        assertEquals("Cannot start CamelContext: the Spring application context is closing", e.getCause().getMessage());
        assertFalse(camelContext.isStarted());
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

    /**
     * A service that blocks the stop of the CamelContext until released.
     */
    static final class BlockingStopService extends ServiceSupport {

        final CountDownLatch stopping = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Override
        protected void doStop() throws Exception {
            stopping.countDown();
            assertTrue(release.await(20, TimeUnit.SECONDS));
        }
    }

    /**
     * An event notifier that blocks the stop of the CamelContext, once stopped, until released.
     */
    static final class BlockingStoppedEventNotifier extends EventNotifierSupport {

        final CountDownLatch stopped = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Override
        public boolean isEnabled(CamelEvent event) {
            return event instanceof CamelEvent.CamelContextStoppedEvent;
        }

        @Override
        public void notify(CamelEvent event) throws Exception {
            stopped.countDown();
            assertTrue(release.await(20, TimeUnit.SECONDS));
        }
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
