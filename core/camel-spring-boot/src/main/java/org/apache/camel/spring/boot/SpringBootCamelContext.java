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

import org.apache.camel.RuntimeCamelException;
import org.apache.camel.cluster.CamelClusterService;
import org.apache.camel.main.MainListener;
import org.apache.camel.spring.SpringCamelContext;
import org.apache.camel.util.StopWatch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The {@link org.apache.camel.CamelContext} created by Spring Boot.
 */
public class SpringBootCamelContext extends SpringCamelContext implements SmartInitializingSingleton {

    private static final Logger LOG = LoggerFactory.getLogger(SpringBootCamelContext.class);

    private final StopWatch stopWatch = new StopWatch();
    private final boolean warnOnEarlyShutdown;
    private final CamelSpringBootApplicationController controller;
    private final ReentrantLock reentrantLock = new ReentrantLock();
    private final List<Runnable> stopTasks = new CopyOnWriteArrayList<>();

    public SpringBootCamelContext(ApplicationContext applicationContext, boolean warnOnEarlyShutdown,
                                  CamelSpringBootApplicationController controller) {
        super(applicationContext);
        this.warnOnEarlyShutdown = warnOnEarlyShutdown;
        this.controller = controller;
    }

    /**
     * Adds the cluster services that were not found when this CamelContext was configured. A cluster service is
     * CamelContextAware, so when Spring creates it first, this CamelContext is created and configured while the cluster
     * service is still in creation, and a lookup by type leaves out such a bean.
     */
    @Override
    public void afterSingletonsInstantiated() {
        Set<CamelClusterService> present = hasServices(CamelClusterService.class);
        for (CamelClusterService service : getRegistry().findByType(CamelClusterService.class)) {
            if (!present.contains(service)) {
                try {
                    addService(service);
                } catch (Exception e) {
                    throw RuntimeCamelException.wrapRuntimeCamelException(e);
                }
            }
        }
    }

    @Override
    protected void doStart() throws Exception {
        if (getApplicationContext() instanceof ConfigurableApplicationContext ac && ac.isClosed()) {
            // such as a restart from JMX while the application is ending: Spring stops its lifecycle beans after it is
            // marked closed, and does not stop this CamelContext if it is not running then, so once started it would
            // keep running until the JVM halts, killing its in-flight exchanges. Checked once this CamelContext is
            // starting, so that Spring either sees it running and stops it, or it sees Spring closing
            throw new IllegalStateException(
                    "Cannot start CamelContext: the Spring application context is closing");
        }
        var listeners = controller.getMain().getMainListeners();
        if (!listeners.isEmpty()) {
            for (MainListener listener : listeners) {
                listener.beforeStart(controller.getMain());
            }
        }

        stopWatch.restart();
        super.doStart();

        if (!listeners.isEmpty()) {
            for (MainListener listener : listeners) {
                listener.afterStart(controller.getMain());
            }
        }
    }

    @Override
    public void stop() {
        // not when called again while this CamelContext is stopping (such as from a callback of the stop, on the
        // stopping thread, which returns without waiting): only once the stop has ended, also when it failed
        boolean stopping = isStopping();
        try {
            super.stop();
        } finally {
            if (!stopping) {
                for (Runnable task : stopTasks) {
                    task.run();
                }
            }
        }
    }

    /**
     * Adds a task to run each time a stop of this CamelContext has ended, whether the CamelContext stopped (its
     * graceful shutdown, lifecycle strategies, event notifiers and {@link MainListener#afterStop} have completed),
     * failed to stop, or was already stopped.
     */
    void addStopTask(Runnable task) {
        stopTasks.add(task);
    }

    @Override
    protected void doStop() throws Exception {
        reentrantLock.lock();
        try {
            var listeners = controller.getMain().getMainListeners();
            if (!listeners.isEmpty()) {
                for (MainListener listener : listeners) {
                    listener.beforeStop(controller.getMain());
                }
            }

            // if we are stopping very quickly then its likely because the user may not have either spring-boot-web
            // or enabled Camel's main controller, so lets log a WARN about this.
            long taken = stopWatch.taken();
            if (warnOnEarlyShutdown && taken < 1200) { // give it a bit of slack
                String cp = System.getProperty("java.class.path");
                boolean junit = cp != null && cp.contains("junit-");
                boolean starterWeb = cp != null && cp.contains("spring-boot-starter-web");
                if (!junit && !starterWeb) {
                    LOG.warn(
                            "CamelContext has only been running for less than a second. If you intend to run Camel for a longer time "
                                    + "then you can set the property camel.main.run-controller=true in application.properties"
                                    + " or add spring-boot-starter-web JAR to the classpath.");
                }
            }
            super.doStop();

            if (!listeners.isEmpty()) {
                for (MainListener listener : listeners) {
                    listener.afterStop(controller.getMain());
                }
            }
        } finally {
            reentrantLock.unlock();
        }
    }
}
