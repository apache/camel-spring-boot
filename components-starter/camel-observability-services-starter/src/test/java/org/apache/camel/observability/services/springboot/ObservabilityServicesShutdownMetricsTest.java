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
package org.apache.camel.observability.services.springboot;

import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.jvm.convention.JvmCpuLoadMeterConvention;
import io.micrometer.core.instrument.binder.jvm.convention.micrometer.MicrometerJvmCpuLoadMeterConvention;
import io.micrometer.core.instrument.binder.jvm.convention.otel.OpenTelemetryJvmCpuLoadMeterConvention;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The names of the JVM and CPU meters depend on management.observations.conventions. The default of
 * camel.metrics.log-metrics-on-shutdown-filters has the Micrometer names, as in the other runtimes. The docs have the
 * filter for the OpenTelemetry names.
 */
@ExtendWith(OutputCaptureExtension.class)
public class ObservabilityServicesShutdownMetricsTest {

    private static final String OPEN_TELEMETRY = "--management.observations.conventions=open-telemetry";

    /** A sample such as #METRIC-START#jvm_memory_used_bytes{area="heap"} 1.0, but not the HELP and TYPE lines. */
    private static final Pattern JVM_OR_PROCESS_SAMPLE = Pattern.compile("#METRIC-START#((?:jvm|process)_\\w+)[{ ]");

    @Test
    public void defaultFilterSelectsTheMicrometerNames(CapturedOutput output) {
        runAndStop(new MicrometerJvmCpuLoadMeterConvention());

        assertEquals(Set.of("process_cpu_usage", "jvm_memory_max_bytes", "jvm_memory_used_bytes"),
                loggedOnShutdown(output));
    }

    @Test
    public void documentedFilterSelectsTheOpenTelemetryNames(CapturedOutput output) {
        runAndStop(new OpenTelemetryJvmCpuLoadMeterConvention(), OPEN_TELEMETRY,
                "--camel.metrics.log-metrics-on-shutdown-filters=app.info,camel.exchanges.*,"
                        + "jvm.cpu.recent_utilization,jvm.memory.limit,jvm.memory.used");

        assertEquals(Set.of("jvm_cpu_recent_utilization", "jvm_memory_limit_bytes", "jvm_memory_used_bytes"),
                loggedOnShutdown(output));
    }

    private static void runAndStop(JvmCpuLoadMeterConvention cpuLoad, String... args) {
        try (ConfigurableApplicationContext context
                = new SpringApplicationBuilder(ObservabilityServicesTestApplication.class)
                        .web(WebApplicationType.NONE)
                        .run(args)) {
            MeterRegistry registry = context.getBean(MeterRegistry.class);
            // Micrometer registers the CPU load only where the JVM exposes it. On other hosts this gauge stands in for
            // it, and then the test only checks that the filter has its name.
            if (registry.find(cpuLoad.getName()).gauge() == null) {
                Gauge.builder(cpuLoad.getName(), () -> 0.5).register(registry);
            }
        }
    }

    private static Set<String> loggedOnShutdown(CapturedOutput output) {
        Set<String> names = new TreeSet<>();
        Matcher matcher = JVM_OR_PROCESS_SAMPLE.matcher(output.getOut());
        while (matcher.find()) {
            names.add(matcher.group(1));
        }
        return names;
    }
}
