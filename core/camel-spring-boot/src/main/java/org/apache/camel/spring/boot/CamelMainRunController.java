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
import org.apache.camel.main.MainLifecycleStrategy;
import org.apache.camel.main.MainShutdownStrategy;
import org.springframework.context.ApplicationContext;

/**
 * Controller to keep the main running and perform graceful shutdown when the JVM is stopped.
 */
public class CamelMainRunController {

    private final CamelSpringBootApplicationController controller;
    private final Thread daemon;

    public CamelMainRunController(ApplicationContext applicationContext, CamelContext camelContext) {
        // this Main is only used to keep the JVM running: do not register the MainListener beans on this controller,
        // they are already notified via the controller created by CamelAutoConfiguration, and do not stop the
        // CamelContext when it completes, whoever ended the wait stops it (and Spring Boot on shutdown)
        controller = new CamelSpringBootApplicationController(applicationContext, false, false);
        controller.setCamelContext(camelContext);
        // end the thread when Camel is stopped (such as by camel stop, JMX or Java code), as Camel Main does: the
        // CamelSpringMain does not post-process the CamelContext, which would register this lifecycle strategy
        camelContext.addLifecycleStrategy(new MainLifecycleStrategy(controller.getMainShutdownStrategy()));

        daemon = new Thread(new DaemonTask(), "CamelMainRunController");
    }

    public void start() {
        // avoid starting twice such as suspending and resuming a camel context, and do not restart the thread when
        // a camel context that was stopped (which ends the thread) is started again: as with Camel Main, stopping
        // the camel context ends the application, also when it is restarted (such as from JMX)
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
