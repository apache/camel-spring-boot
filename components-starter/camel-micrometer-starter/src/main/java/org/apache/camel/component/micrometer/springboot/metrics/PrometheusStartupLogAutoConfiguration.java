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
package org.apache.camel.component.micrometer.springboot.metrics;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.actuate.autoconfigure.endpoint.condition.ConditionalOnAvailableEndpoint;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.prometheus.PrometheusScrapeEndpoint;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;

/**
 * Logs at startup the port and the path where the Prometheus scrape endpoint is exposed.
 */
@AutoConfiguration(afterName = {
        "org.springframework.boot.micrometer.metrics.autoconfigure.export.prometheus.PrometheusMetricsExportAutoConfiguration",
        "org.springframework.boot.actuate.autoconfigure.endpoint.web.WebEndpointAutoConfiguration" })
@ConditionalOnClass(PrometheusScrapeEndpoint.class)
@ConditionalOnBean(PrometheusScrapeEndpoint.class)
@ConditionalOnAvailableEndpoint(endpoint = PrometheusScrapeEndpoint.class)
public class PrometheusStartupLogAutoConfiguration {

    @Bean
    public PrometheusStartupLogListener prometheusStartupLogListener(Environment environment) {
        return new PrometheusStartupLogListener(environment);
    }

    public static class PrometheusStartupLogListener {

        private static final Logger LOG = LoggerFactory.getLogger(PrometheusStartupLogListener.class);

        private static final String MANAGEMENT_NAMESPACE = "management";

        private final Environment environment;

        public PrometheusStartupLogListener(Environment environment) {
            this.environment = environment;
        }

        @EventListener
        public void onWebServerInitialized(WebServerInitializedEvent event) {
            Integer managementPort = environment.getProperty("management.server.port", Integer.class);
            if (managementPort != null && managementPort < 0) {
                // management endpoints are disabled
                return;
            }
            String namespace = WebServerApplicationContext.getServerNamespace(event.getApplicationContext());
            int port = event.getWebServer().getPort();
            boolean management = MANAGEMENT_NAMESPACE.equals(namespace);
            if (!management && managementPort != null && managementPort != port) {
                // management endpoints are served by another web server
                return;
            }
            LOG.info("MicrometerPrometheus enabled on port {} with path {}", port,
                    path());
        }

        private String path() {
            String managementBasePath = environment.getProperty("management.server.base-path", "");
            String basePath = environment.getProperty("management.endpoints.web.base-path", "/actuator");
            String mapping = environment.getProperty("management.endpoints.web.path-mapping.prometheus", "prometheus");
            return normalize(managementBasePath) + normalize(basePath) + normalize(mapping);
        }

        private static String normalize(String path) {
            String answer = path.trim();
            while (answer.endsWith("/")) {
                answer = answer.substring(0, answer.length() - 1);
            }
            if (!answer.isEmpty() && !answer.startsWith("/")) {
                answer = "/" + answer;
            }
            return answer;
        }
    }
}
