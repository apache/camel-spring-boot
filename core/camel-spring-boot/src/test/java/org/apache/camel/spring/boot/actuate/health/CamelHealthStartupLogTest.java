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

import java.util.List;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.apache.camel.spring.boot.actuate.health.CamelHealthStartupLogAutoConfiguration.HealthStartupLogListener;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.actuate.endpoint.EndpointFilter;
import org.springframework.boot.actuate.endpoint.web.ExposableWebEndpoint;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The port and the path where the health endpoint is exposed over HTTP must be logged once at startup.
 */
public class CamelHealthStartupLogTest {

    @Configuration
    @EnableAutoConfiguration
    public static class App {
    }

    @Configuration
    @EnableAutoConfiguration
    public static class HealthFilteredApp {

        @Bean
        EndpointFilter<ExposableWebEndpoint> excludeHealth() {
            return endpoint -> !"health".equals(endpoint.getEndpointId().toLowerCaseString());
        }
    }

    @Test
    void logsManagementPortAndPath() {
        run(new String[] { "server.port=0", "management.server.port=0",
                "management.endpoints.web.exposure.include=health",
                "management.endpoints.web.base-path=/observe",
                "management.server.base-path=/mgmt" },
                (ctx, messages) -> {
                    String managementPort = ctx.getEnvironment().getProperty("local.management.port");
                    String applicationPort = ctx.getEnvironment().getProperty("local.server.port");
                    assertThat(managementPort).isNotEqualTo(applicationPort);
                    assertThat(messages)
                            .containsExactly("Health service enabled on port " + managementPort
                                             + " with path /mgmt/observe/health");
                });
    }

    @Test
    void logsDefaultPath() {
        run(new String[] { "server.port=0" },
                (ctx, messages) -> assertThat(messages)
                        .containsExactly("Health service enabled on port "
                                         + ctx.getEnvironment().getProperty("local.server.port")
                                         + " with path /actuator/health"));
    }

    @Test
    void logsContextPathOnTheSamePort() {
        run(new String[] { "server.port=0", "server.servlet.context-path=/app", "spring.mvc.servlet.path=/api",
                "management.server.base-path=/ignored" },
                (ctx, messages) -> assertThat(messages)
                        .containsExactly("Health service enabled on port "
                                         + ctx.getEnvironment().getProperty("local.server.port")
                                         + " with path /app/api/actuator/health"));
    }

    @Test
    void logsPathMapping() {
        run(new String[] { "server.port=0", "management.endpoints.web.path-mapping.health=status" },
                (ctx, messages) -> assertThat(messages)
                        .containsExactly("Health service enabled on port "
                                         + ctx.getEnvironment().getProperty("local.server.port")
                                         + " with path /actuator/status"));
    }

    @Test
    void logsPathMappingWithLeadingSlash() {
        run(new String[] { "server.port=0", "management.endpoints.web.path-mapping.health=/status" },
                (ctx, messages) -> assertThat(messages)
                        .containsExactly("Health service enabled on port "
                                         + ctx.getEnvironment().getProperty("local.server.port")
                                         + " with path /actuator/status"));
    }

    @Test
    void doesNotFailWhenHealthIsNotAWebEndpoint() {
        // PathMappedEndpoints#getPath returns null when an EndpointFilter excludes health
        run(HealthFilteredApp.class, WebApplicationType.SERVLET, new String[] { "server.port=0" },
                (ctx, messages) -> assertThat(messages).isEmpty());
    }

    @Test
    void doesNotLogWhenHealthIsExposedOnlyOverJmx() {
        run(new String[] { "server.port=0", "spring.jmx.enabled=true",
                "management.endpoints.web.exposure.include=info",
                "management.endpoints.jmx.exposure.include=health" },
                (ctx, messages) -> assertThat(messages).isEmpty());
    }

    @Test
    void doesNotLogWhenManagementIsDisabled() {
        run(new String[] { "server.port=0", "management.server.port=-1" },
                (ctx, messages) -> assertThat(messages).isEmpty());
    }

    @Test
    void doesNotLogWithoutWebServer() {
        run(WebApplicationType.NONE, new String[0], (ctx, messages) -> assertThat(messages).isEmpty());
    }

    @Test
    void doesNotLogWithoutWebServerClasses() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(CamelHealthStartupLogAutoConfiguration.class))
                .withClassLoader(new FilteredClassLoader(WebServerInitializedEvent.class))
                .run(ctx -> assertThat(ctx).hasNotFailed().doesNotHaveBean(HealthStartupLogListener.class));
    }

    @Test
    void logsOnceWithParentContext() {
        Logger logger = (Logger) LoggerFactory.getLogger(HealthStartupLogListener.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(App.class)
                .web(WebApplicationType.NONE)
                .child(App.class)
                .web(WebApplicationType.SERVLET)
                .properties("server.port=0", "management.endpoints.web.exposure.include=health")
                .initializers(c -> logger.addAppender(appender))
                .run()) {
            assertThat(messages(appender)).hasSize(1);
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private interface Verifier {
        void verify(ConfigurableApplicationContext ctx, List<String> messages);
    }

    private static void run(String[] properties, Verifier verifier) {
        run(WebApplicationType.SERVLET, properties, verifier);
    }

    private static void run(WebApplicationType type, String[] properties, Verifier verifier) {
        run(App.class, type, properties, verifier);
    }

    private static void run(Class<?> app, WebApplicationType type, String[] properties, Verifier verifier) {
        Logger logger = (Logger) LoggerFactory.getLogger(HealthStartupLogListener.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        // the appender is attached from an initializer, that is after Spring Boot has initialized the logging system,
        // so it sees the whole startup
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(app)
                .web(type)
                .properties(properties)
                .initializers(c -> logger.addAppender(appender))
                .run()) {
            verifier.verify(ctx, messages(appender));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private static List<String> messages(ListAppender<ILoggingEvent> appender) {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }
}
