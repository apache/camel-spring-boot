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

import java.io.InputStream;
import java.net.URL;
import java.util.Enumeration;
import java.util.jar.Manifest;

import org.apache.camel.cli.connector.CliWebSocketClient;
import org.apache.camel.spi.CliConnectorFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.SpringBootVersion;
import org.springframework.boot.autoconfigure.AutoConfigureBefore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.support.AbstractApplicationContext;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "camel.cli.enabled", matchIfMissing = true)
@AutoConfigureBefore(name = "org.apache.camel.spring.boot.CamelAutoConfiguration") // configure early to have Camel CLI
                                                                                   // during startup
@EnableConfigurationProperties({ CliConnectorConfiguration.class })
public class CliConnectorAutoConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(CliConnectorAutoConfiguration.class);

    @Bean
    @ConditionalOnMissingBean(CliConnectorFactory.class)
    public CliConnectorFactory cliConnectorFactory(AbstractApplicationContext applicationContext,
            CliConnectorConfiguration config) {

        CliConnectorFactory answer = new SpringCliConnectorFactory(applicationContext);
        answer.setEnabled(config.getEnabled());
        answer.setRuntime("Spring Boot");
        answer.setRuntimeVersion(SpringBootVersion.getVersion());
        warnIfSslBundleIgnored(config, applicationContext.getClassLoader());

        // if packaged as fat-jar then we need to know what was the main class that started this integration
        try {
            Enumeration<URL> en = this.getClass().getClassLoader().getResources("META-INF/MANIFEST.MF");
            while (en.hasMoreElements()) {
                URL u = en.nextElement();
                try (InputStream is = u.openStream()) {
                    Manifest manifest = new Manifest(is);
                    String sc = manifest.getMainAttributes().getValue("Start-Class");
                    if (sc != null) {
                        answer.setRuntimeStartClass(sc);
                        break;
                    }
                }
            }
        } catch (Exception e) {
            // ignore
        }

        return answer;
    }

    /**
     * The SSL bundle is only used by the Spring WebSocket client: without it, a wss:// tool is trusted with the JVM
     * default trust store, and the TLS failure would not say why.
     */
    private static void warnIfSslBundleIgnored(CliConnectorConfiguration config, ClassLoader classLoader) {
        String bundle = config.getWebsocket().getSslBundle();
        if (!"websocket".equalsIgnoreCase(config.getTransport()) || bundle == null || bundle.isBlank()) {
            return;
        }
        String reason = null;
        if ("jdk".equalsIgnoreCase(config.getWebsocket().getClient())) {
            reason = "camel.cli.websocket.client=jdk";
        } else if (!OnSpringWebSocketClientCondition.isAvailable(classLoader)) {
            reason = "the application has no spring-websocket and Jakarta WebSocket implementation";
        }
        if (reason != null) {
            LOG.warn("camel.cli.websocket.ssl-bundle={} is ignored: the JDK WebSocket client is used ({}),"
                     + " which trusts the JVM default trust store",
                    bundle, reason);
        }
    }

    /**
     * The Spring WebSocket client for the websocket transport, when the application has spring-websocket and a Jakarta
     * WebSocket implementation (such as Tomcat with spring-boot-starter-websocket). Otherwise Camel uses the JDK client.
     */
    @Configuration(proxyBeanMethods = false)
    @Conditional(OnSpringWebSocketClientCondition.class)
    static class SpringWebSocketClientConfiguration {

        @Bean
        @ConditionalOnMissingBean(CliWebSocketClient.class)
        public CliWebSocketClient cliWebSocketClient(
                CliConnectorConfiguration config, ObjectProvider<SslBundles> sslBundles, ApplicationContext context) {
            String name = config.getWebsocket().getSslBundle();
            if (name == null || name.isBlank()) {
                return new SpringCliWebSocketClient();
            }
            SslBundles bundles = sslBundles.getIfAvailable();
            if (bundles == null) {
                throw new IllegalStateException(
                        "camel.cli.websocket.ssl-bundle=" + name + " but there are no SSL bundles (spring.ssl.bundle)");
            }
            SslBundle bundle = bundles.getBundle(name);
            if (!OnSpringWebSocketClientCondition.isSslContextUsed(context.getClassLoader())) {
                if ("websocket".equalsIgnoreCase(config.getTransport())) {
                    LOG.warn("camel.cli.websocket.ssl-bundle={} is ignored: the Jetty WebSocket client does not use it, and"
                             + " trusts the JVM default trust store",
                            name);
                }
                // do not check options that have no effect
                return new SpringCliWebSocketClient(bundle.createSslContext());
            }
            return new SpringCliWebSocketClient(
                    SslBundleOptions.of(name, bundle, bundle::createSslContext).apply(bundle.createSslContext()));
        }
    }
}
