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

import org.apache.camel.CamelContext;
import org.apache.camel.main.MainShutdownStrategy;
import org.apache.camel.support.LifecycleStrategySupport;
import org.springframework.context.ApplicationContext;

/**
 * Controller to keep the main running and perform graceful shutdown when the JVM is stopped.
 */
public class CamelMainRunController {

    private final CamelSpringBootApplicationController controller;
    private final Thread daemon;

    public CamelMainRunController(ApplicationContext applicationContext, CamelContext camelContext) {
        // this Main is only used to keep the JVM running: do not register the MainListener beans on this controller,
        // they are already notified via the controller created by CamelAutoConfiguration, and do not start or stop the
        // CamelContext, it is stopped by whoever stops it (and by Spring Boot on shutdown)
        controller = new CamelSpringBootApplicationController(applicationContext, false, false);
        controller.setCamelContext(camelContext);
        // end the thread once a stop of Camel (such as by camel stop, JMX or Java code) has ended, and not when it
        // starts: the thread keeps the JVM running until the graceful shutdown of Camel has completed, as nothing else
        // waits for it (Spring Boot does not stop a CamelContext that is already stopping)
        final MainShutdownStrategy shutdownStrategy = controller.getMainShutdownStrategy();
        if (camelContext instanceof SpringBootCamelContext sbc) {
            // also when the stop failed, or a lifecycle strategy or event notifier failed
            sbc.addStopTask(shutdownStrategy::shutdown);
        } else {
            // another CamelContext (such as the <camelContext> of camel-spring-boot-xml): end the wait when its
            // lifecycle strategies are told it has stopped (first, so a failing one cannot skip it), then the thread
            // waits until the rest of the stop has ended. A stop that fails before does not end the thread, nor does
            // one that fails with an error after it, and such a CamelContext can be started again (such as from JMX)
            // while the application is ending
            camelContext.getLifecycleStrategies().add(0, new LifecycleStrategySupport() {
                @Override
                public void onContextStopped(CamelContext context) {
                    shutdownStrategy.shutdown();
                }
            });
        }

        daemon = new Thread(new DaemonTask(), "CamelMainRunController");
    }

    public void start() {
        // avoid starting twice such as suspending and resuming a camel context, and do not restart the thread when
        // a camel context that was stopped (which ends the thread) is started again: stopping the camel context ends
        // the application, also when it is restarted (such as from JMX), unless something else keeps the JVM running
        if (daemon.getState() == Thread.State.NEW) {
            daemon.start();
        }
    }

    public MainShutdownStrategy getMainShutdownStrategy() {
        return controller.getMainShutdownStrategy();
    }

    public Runnable getMainCompleteTask() {
        return controller.getMainCompletedTask();
    }

    private final class DaemonTask implements Runnable {
        @Override
        public void run() {
            controller.run();
        }
    }
}
