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
package org.apache.camel.springboot.cli.connector;

import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;

import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.ClassUtils;

/**
 * Matches when the Spring WebSocket client can be used: spring-websocket, and a Jakarta WebSocket implementation (such
 * as Tomcat's), not only the Jakarta WebSocket API, which some applications have without an implementation. Not when
 * <tt>camel.cli.websocket.client=jdk</tt> asks for the JDK client.
 */
class OnSpringWebSocketClientCondition extends SpringBootCondition {

    static final String CLIENT_CLASS = "org.springframework.web.socket.client.standard.StandardWebSocketClient";
    static final String PROVIDER_CLASS = "jakarta.websocket.ContainerProvider";
    // does not use the SSLContext of the ClientEndpointConfig (Jetty 12.1), as Tomcat, Undertow and Tyrus do
    private static final String JETTY_PACKAGE = "org.eclipse.jetty.";

    @Override
    public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
        if ("jdk".equalsIgnoreCase(context.getEnvironment().getProperty("camel.cli.websocket.client"))) {
            return ConditionOutcome.noMatch("camel.cli.websocket.client=jdk");
        }
        String missing = missing(context.getClassLoader());
        return missing == null
                ? ConditionOutcome.match("Spring WebSocket client and a Jakarta WebSocket implementation found")
                : ConditionOutcome.noMatch(missing);
    }

    /**
     * Whether the Spring WebSocket client can be used.
     */
    static boolean isAvailable(ClassLoader classLoader) {
        return missing(classLoader) == null;
    }

    /**
     * Whether the Jakarta WebSocket implementation connects with the SSLContext that the Spring WebSocket client has.
     */
    static boolean isSslContextUsed(ClassLoader classLoader) {
        try {
            Class<?> provider = findProvider(classLoader);
            return provider == null || !provider.getName().startsWith(JETTY_PACKAGE);
        } catch (ClassNotFoundException | ServiceConfigurationError | LinkageError e) {
            return true;
        }
    }

    /**
     * The provider that ContainerProvider.getWebSocketContainer() uses, looked up without creating it, or null.
     */
    private static Class<?> findProvider(ClassLoader classLoader) throws ClassNotFoundException {
        Class<?> provider = ClassUtils.forName(PROVIDER_CLASS, classLoader);
        return ServiceLoader.load(provider, classLoader).stream().findFirst().map(ServiceLoader.Provider::type).orElse(null);
    }

    private static String missing(ClassLoader classLoader) {
        if (!ClassUtils.isPresent(CLIENT_CLASS, classLoader)) {
            return "spring-websocket not found";
        }
        if (!ClassUtils.isPresent(PROVIDER_CLASS, classLoader)) {
            return "Jakarta WebSocket API not found";
        }
        try {
            if (findProvider(classLoader) == null) {
                return "no Jakarta WebSocket implementation (" + PROVIDER_CLASS + " service) found";
            }
        } catch (ClassNotFoundException | ServiceConfigurationError | LinkageError e) {
            return "no usable Jakarta WebSocket implementation: " + e;
        }
        return null;
    }
}
