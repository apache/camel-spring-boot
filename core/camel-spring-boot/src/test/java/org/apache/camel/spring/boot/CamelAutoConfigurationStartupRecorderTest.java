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

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.spi.FactoryFinder;
import org.apache.camel.spi.StartupStepRecorder;
import org.apache.camel.support.startup.DefaultStartupStepRecorder;
import org.junit.jupiter.api.Test;

/**
 * The startup recorder values off and jfr are aliases of false and java-flight-recorder.
 */
class CamelAutoConfigurationStartupRecorderTest {

    @Test
    void offDisablesTheRecorder() throws Exception {
        assertRecorderDisabled("off");
    }

    @Test
    void falseDisablesTheRecorder() throws Exception {
        assertRecorderDisabled("false");
    }

    @Test
    void jfrInstallsTheDiscoveredRecorder() throws Exception {
        assertDiscoveredRecorderInstalled("jfr");
    }

    @Test
    void javaFlightRecorderInstallsTheDiscoveredRecorder() throws Exception {
        assertDiscoveredRecorderInstalled("java-flight-recorder");
    }

    private static void assertRecorderDisabled(String value) throws Exception {
        try (DefaultCamelContext context = new DefaultCamelContext(false)) {
            context.getCamelContextExtension().getStartupStepRecorder().setEnabled(true);

            CamelConfigurationProperties config = new CamelConfigurationProperties();
            config.getMain().setStartupRecorder(value);
            CamelAutoConfiguration.configureStartupRecorder(context, config);

            assertThat(context.getCamelContextExtension().getStartupStepRecorder().isEnabled()).isFalse();
        }
    }

    private static void assertDiscoveredRecorderInstalled(String value) throws Exception {
        try (DefaultCamelContext context = new DefaultCamelContext(false)) {
            context.getCamelContextExtension().setBootstrapFactoryFinder(new StartupRecorderFactoryFinder());

            CamelConfigurationProperties config = new CamelConfigurationProperties();
            config.getMain().setStartupRecorder(value);
            CamelAutoConfiguration.configureStartupRecorder(context, config);

            assertThat(context.getCamelContextExtension().getStartupStepRecorder())
                    .isInstanceOf(FakeFlightRecorder.class);
        }
    }

    public static final class FakeFlightRecorder extends DefaultStartupStepRecorder {
    }

    /**
     * Stands in for the classpath discovery of camel-jfr.
     */
    private static final class StartupRecorderFactoryFinder implements FactoryFinder {

        @Override
        public String getResourcePath() {
            return DEFAULT_PATH;
        }

        @Override
        public Optional<Object> newInstance(String key) {
            return Optional.empty();
        }

        @Override
        public <T> Optional<T> newInstance(String key, Class<T> type) {
            if (StartupStepRecorder.FACTORY.equals(key)) {
                return Optional.of(type.cast(new FakeFlightRecorder()));
            }
            return Optional.empty();
        }

        @Override
        public Optional<Class<?>> findClass(String key) {
            return Optional.empty();
        }

        @Override
        public Optional<Class<?>> findOptionalClass(String key) {
            return Optional.empty();
        }

        @Override
        public void clear() {
        }
    }
}
