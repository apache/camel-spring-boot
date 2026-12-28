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
package org.apache.camel.spring.boot.actuate.health;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.actuate.autoconfigure.endpoint.condition.ConditionalOnAvailableEndpoint;
import org.springframework.boot.actuate.autoconfigure.endpoint.expose.EndpointExposure;
import org.springframework.boot.actuate.autoconfigure.web.server.ManagementPortType;
import org.springframework.boot.actuate.endpoint.EndpointId;
import org.springframework.boot.actuate.endpoint.web.PathMappedEndpoints;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.boot.web.context.reactive.ReactiveWebApplicationContext;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;

/**
 * Logs at startup the port and the path where the health endpoint is exposed over HTTP.
 */
@AutoConfiguration(afterName = {
        "org.springframework.boot.health.autoconfigure.actuate.endpoint.HealthEndpointAutoConfiguration",
        "org.springframework.boot.actuate.autoconfigure.endpoint.web.WebEndpointAutoConfiguration" })
@ConditionalOnClass({ HealthEndpoint.class, PathMappedEndpoints.class, WebServerInitializedEvent.class })
@ConditionalOnWebApplication
@ConditionalOnBean({ HealthEndpoint.class, PathMappedEndpoints.class })
@ConditionalOnAvailableEndpoint(endpoint = HealthEndpoint.class, exposure = EndpointExposure.WEB)
public class CamelHealthStartupLogAutoConfiguration {

    @Bean
    public HealthStartupLogListener camelHealthStartupLogListener(
            ApplicationContext applicationContext, Environment environment, PathMappedEndpoints endpoints) {
        return new HealthStartupLogListener(applicationContext, environment, endpoints);
    }

    public static class HealthStartupLogListener {

        private static final Logger LOG = LoggerFactory.getLogger(HealthStartupLogListener.class);

        private static final String MANAGEMENT_NAMESPACE = "management";

        private final ApplicationContext applicationContext;
        private final Environment environment;
        private final PathMappedEndpoints endpoints;

        public HealthStartupLogListener(
                ApplicationContext applicationContext, Environment environment, PathMappedEndpoints endpoints) {
            this.applicationContext = applicationContext;
            this.environment = environment;
            this.endpoints = endpoints;
        }

        @EventListener
        public void onWebServerInitialized(WebServerInitializedEvent event) {
            ApplicationContext source = event.getApplicationContext();
            boolean management = MANAGEMENT_NAMESPACE.equals(WebServerApplicationContext.getServerNamespace(source));
            // events of a child context are also published to its parent: only handle our own server, or the
            // management server that we started
            if (management ? source.getParent() != applicationContext : source != applicationContext) {
                return;
            }
            int port = event.getWebServer().getPort();
            if (port < 0) {
                return;
            }
            ManagementPortType type = ManagementPortType.get(environment);
            String prefix;
            if (type == ManagementPortType.DIFFERENT && management) {
                prefix = environment.getProperty("management.server.base-path", "");
            } else if (type == ManagementPortType.SAME && !management) {
                // Spring Boot ignores management.server.base-path when the management port is the application one
                prefix = applicationPath(source);
            } else {
                return;
            }
            String healthPath = endpoints.getPath(EndpointId.of("health"));
            if (healthPath == null) {
                return;
            }
            String path = normalize(prefix) + normalize(healthPath.replaceAll("/{2,}", "/"));
            LOG.info("Health service enabled on port {} with path {}", port, path.isEmpty() ? "/" : path);
        }

        private String applicationPath(ApplicationContext source) {
            if (source instanceof ReactiveWebApplicationContext) {
                return environment.getProperty("spring.webflux.base-path", "");
            }
            return normalize(environment.getProperty("server.servlet.context-path", ""))
                   + normalize(environment.getProperty("spring.mvc.servlet.path", ""));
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
