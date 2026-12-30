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
package org.apache.camel.component.http.springboot;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLContext;

import org.apache.camel.CamelContext;
import org.apache.camel.Component;
import org.apache.camel.Ordered;
import org.apache.camel.component.http.HttpComponent;
import org.apache.camel.spi.ComponentCustomizer;
import org.apache.camel.spring.boot.CamelAutoConfiguration;
import org.apache.camel.support.jsse.SSLContextParameters;
import org.apache.hc.client5.http.io.HttpClientConnectionManager;
import org.apache.hc.core5.http.ssl.TLS;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.NestedExceptionUtils;

import jakarta.annotation.PostConstruct;

/**
 * Auto-configuration for Spring Boot SSL Bundle support in Camel HTTP component.
 * <p>
 * This configuration bridges Spring Boot SSL Bundles to Camel's HTTP component,
 * enabling centralized SSL configuration and optional certificate hot-reload.
 * The key material, the trust material, the protocol and the options (ciphers and
 * enabled protocols) of the bundle are used.
 * <p>
 * When hot-reload is enabled and certificates are rotated, the connection manager
 * is recreated so new connections use the updated certificates.
 * <p>
 * <b>Activation:</b> Enabled when property {@code camel.component.http.ssl-bundle} is configured.
 * The application does not start when there is no bundle with that name.
 * <p>
 * <b>Hot-Reload:</b> Opt-in feature controlled by {@code camel.component.http.ssl-bundle-hot-reload}.
 *
 * @see HttpComponentSslBundleConfigurationProperties
 * @see org.springframework.boot.ssl.SslBundles
 */
@AutoConfiguration(after = {CamelAutoConfiguration.class, HttpComponentAutoConfiguration.class, SslAutoConfiguration.class})
@ConditionalOnClass({SslBundles.class, HttpComponent.class})
@ConditionalOnBean(CamelContext.class)
@ConditionalOnProperty(prefix = "camel.component.http", name = "ssl-bundle")
@EnableConfigurationProperties(HttpComponentSslBundleConfigurationProperties.class)
// no other bean needs this one: with spring.main.lazy-initialization the bundle would never be applied
@Lazy(false)
public class HttpComponentSslBundleAutoConfiguration implements SmartInitializingSingleton {

    private static final Logger LOG = LoggerFactory.getLogger(HttpComponentSslBundleAutoConfiguration.class);

    private final ObjectProvider<SslBundles> sslBundlesProvider;
    private final ObjectProvider<CamelContext> camelContextProvider;
    private final HttpComponentSslBundleConfigurationProperties configuration;

    // the parameters of the bundle in use, null when no bundle is set
    private final AtomicReference<SSLContextParameters> bundleParameters = new AtomicReference<>();
    // the components always have this object: an endpoint gets the bundle that is in use when it is created
    private final SSLContextParameters componentParameters = new SSLContextParameters() {
        @Override
        public SSLContext createSSLContext(CamelContext ctx) throws GeneralSecurityException, IOException {
            return bundleParameters.get().createSSLContext(ctx);
        }
    };
    private final Map<String, HttpComponent> components = new ConcurrentHashMap<>();

    public HttpComponentSslBundleAutoConfiguration(
            ObjectProvider<SslBundles> sslBundlesProvider,
            // not the context: a component can be created while the context is still being created
            ObjectProvider<CamelContext> camelContextProvider,
            HttpComponentSslBundleConfigurationProperties configuration) {
        this.sslBundlesProvider = sslBundlesProvider;
        this.camelContextProvider = camelContextProvider;
        this.configuration = configuration;
    }

    /**
     * Applies the SSL bundle when the HTTP components are created. The beans of the application are created before this
     * configuration, and one of them can already get an endpoint, such as with {@code @EndpointInject}. An endpoint keeps
     * the connection manager that it is created with, so the component must have the bundle before that.
     * <p>
     * Camel gets all the customizers when it creates any component. The method is static, and the configuration is only
     * looked up for the HTTP components, as this checks the bundle, which a bean may still have to register.
     */
    @Bean
    static ComponentCustomizer configureHttpComponentSslBundle(
            ObjectProvider<HttpComponentSslBundleAutoConfiguration> autoConfiguration) {
        return new ComponentCustomizer() {
            @Override
            public void configure(String name, Component target) {
                autoConfiguration.getObject().applySslBundle(name, (HttpComponent) target);
            }

            @Override
            public boolean isEnabled(String name, Component target) {
                return ("http".equals(name) || "https".equals(name)) && target instanceof HttpComponent;
            }

            @Override
            public int getOrder() {
                // after the one with the camel.component.http options, as the bundle replaces the ssl-context-parameters
                return Ordered.LOWEST;
            }
        };
    }

    /**
     * Checks the SSL bundle and optionally registers the hot-reload handler. This must not get the components, as it can be
     * called while one of them is created.
     */
    @PostConstruct
    public void configureSslBundle() {
        String bundleName = configuration.getSslBundle();
        if (bundleName == null || bundleName.isBlank()) {
            return;
        }
        // not a condition of this class: the option would be ignored without a word
        SslBundles sslBundles = sslBundlesProvider.getIfAvailable();
        if (sslBundles == null) {
            throw new IllegalStateException(
                    "camel.component.http.ssl-bundle=" + bundleName + " but there are no SSL bundles (spring.ssl.bundle)");
        }
        // the handler first, and then the bundle only if there was no update yet, so that none is lost
        if (configuration.isSslBundleHotReload()) {
            sslBundles.addBundleUpdateHandler(bundleName, updatedBundle -> onBundleUpdate(bundleName, updatedBundle));
            LOG.info("SSL bundle hot-reload enabled for bundle: {}", bundleName);
        }
        bundleParameters.compareAndSet(null, createSslContextParameters(bundleName, sslBundles.getBundle(bundleName)));
    }

    /**
     * Configures the SSL bundle on the HTTP components. They are created if no bean has used them before.
     */
    @Override
    public void afterSingletonsInstantiated() {
        if (bundleParameters.get() != null) {
            configureComponent("http");
            configureComponent("https");
        }
    }

    /**
     * Applies SSL bundle configuration to a named HTTP component.
     *
     * @param name the component name (http or https)
     */
    private void configureComponent(String name) {
        HttpComponent component = camelContextProvider.getObject().getComponent(name, HttpComponent.class);
        if (component != null) {
            String bundleName = configuration.getSslBundle();
            if (component.getClientConnectionManager() != null) {
                LOG.warn("camel.component.http.ssl-bundle={} is not used by the {} component: its clientConnectionManager has"
                         + " a TLS configuration of its own", bundleName, name);
            }
            LOG.info("Configuring {} component with SSL bundle: {}", name, bundleName);
            applySslBundle(name, component);
        }
    }

    private void applySslBundle(String name, HttpComponent component) {
        if (bundleParameters.get() != null) {
            component.setSslContextParameters(componentParameters);
            components.put(name, component);
        }
    }

    /**
     * Handles SSL bundle update notifications by recreating connection managers.
     * This ensures new connections use the updated certificates and options.
     * When the options of the updated bundle cannot be applied, the components keep the previous bundle. This only logs
     * an error, as an exception would keep the other update handlers of the bundle from being called.
     *
     * @param bundleName    the name of the updated bundle
     * @param updatedBundle the newly updated SSL bundle
     */
    private void onBundleUpdate(String bundleName, SslBundle updatedBundle) {
        try {
            bundleParameters.set(createSslContextParameters(bundleName, updatedBundle));
        } catch (RuntimeException e) {
            // not the whole exception: Spring Boot has the location of a store in it, and that of a base64: one is its content
            LOG.error("The updated SSL bundle '{}' cannot be applied, the HTTP components keep the previous one: {} (cause: {})",
                    bundleName, e.getMessage(), NestedExceptionUtils.getMostSpecificCause(e).toString());
            return;
        }
        LOG.info("SSL bundle '{}' updated, recreating connection managers", bundleName);

        components.forEach((name, component) -> {
            HttpClientConnectionManager mgr = component.getClientConnectionManager();
            if (mgr != null) {
                try {
                    mgr.close();
                } catch (Exception e) {
                    LOG.debug("Error closing connection manager for {}: {}", name, e.getMessage());
                }
            }
            component.setClientConnectionManager(null);
            component.setSslContextParameters(componentParameters);
        });
    }

    /**
     * Creates SSLContextParameters from the bundle's key and trust managers, protocol and options.
     *
     * @param  bundleName               the SSL bundle name for the error messages
     * @param  bundle                   the SSL bundle
     * @return                          the parameters for the HTTP components
     * @throws IllegalArgumentException if the options of the bundle cannot be applied
     */
    private SSLContextParameters createSslContextParameters(String bundleName, SslBundle bundle) {
        checkHttpClientProtocols(bundleName, bundle);
        // now, and not on the first connection
        SslBundleOptions options = SslBundleOptions.of(bundleName, bundle, () -> createSslContext(bundle));
        return new SSLContextParameters() {
            @Override
            public SSLContext createSSLContext(CamelContext ctx) throws GeneralSecurityException {
                return options.apply(createSslContext(bundle));
            }
        };
    }

    private static SSLContext createSslContext(SslBundle bundle) throws GeneralSecurityException {
        SSLContext sslContext = SSLContext.getInstance(bundle.getProtocol());
        sslContext.init(
            bundle.getManagers().getKeyManagers(),
            bundle.getManagers().getTrustManagers(),
            new SecureRandom());
        return sslContext;
    }

    /**
     * HttpClient removes the protocols before TLSv1.2, and uses TLSv1.2 when none is left.
     */
    private static void checkHttpClientProtocols(String bundleName, SslBundle bundle) {
        String[] protocols = bundle.getOptions().getEnabledProtocols();
        if (protocols != null && protocols.length > 0 && Arrays.stream(protocols).noneMatch(TLS::isSecure)) {
            throw new IllegalArgumentException(
                    "The options of the SSL bundle " + bundleName + " cannot be applied: HttpClient supports none of the"
                                               + " enabled protocols " + Arrays.toString(protocols));
        }
    }
}
