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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;

import org.apache.camel.support.jsse.CipherSuitesParameters;
import org.apache.camel.support.jsse.SSLContextParameters;
import org.apache.camel.support.jsse.SecureSocketProtocolsParameters;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslOptions;
import org.springframework.util.ObjectUtils;

/**
 * Applies the options of an SSL bundle (ciphers and enabled protocols) to the sockets and engines that its
 * {@link SSLContext} creates: the options are not part of the context.
 * <p>
 * There is a copy of this class in camel-cli-connector-starter: change both.
 */
final class SslBundleOptions extends SSLContextParameters {

    private static final Logger LOG = LoggerFactory.getLogger(SslBundleOptions.class);

    private final boolean specified;

    private SslBundleOptions(SslOptions options) {
        // an empty property is the same as no property
        specified = !ObjectUtils.isEmpty(options.getCiphers()) || !ObjectUtils.isEmpty(options.getEnabledProtocols());
    }

    /**
     * Checks the options of the bundle, once for all the contexts. Ciphers that are disabled in the JDK are left out, with
     * a warning.
     *
     * @param  bundleName               the name of the bundle, for the messages
     * @param  bundle                   the bundle that has the options
     * @param  factory                  creates a context as the connections do. Not called when the bundle has no options.
     * @throws IllegalArgumentException if the JDK does not know one of the ciphers, does not support one of the protocols,
     *                                  or cannot connect with them
     */
    static SslBundleOptions of(String bundleName, SslBundle bundle, Callable<SSLContext> factory) {
        SslBundleOptions answer = new SslBundleOptions(bundle.getOptions());
        if (answer.specified) {
            SSLContext sslContext = create(bundleName, factory);
            try {
                answer.configure(bundleName, bundle.getOptions(), sslContext);
                // fails when there is no cipher for one of the protocols. This only prepares the first message.
                SSLEngine engine = answer.apply(sslContext).createSSLEngine();
                engine.setUseClientMode(true);
                engine.beginHandshake();
            } catch (IllegalArgumentException | SSLException e) {
                throw new IllegalArgumentException(
                        "The options of the SSL bundle " + bundleName + " cannot be applied: " + e.getMessage(), e);
            }
        }
        return answer;
    }

    private static SSLContext create(String bundleName, Callable<SSLContext> factory) {
        try {
            return factory.call();
        } catch (Exception e) {
            throw new IllegalStateException("Cannot create the SSLContext of the SSL bundle " + bundleName, e);
        }
    }

    /**
     * @param  sslContext a context created from the bundle
     * @return            a context that applies the options, or the given one when the bundle has none
     */
    SSLContext apply(SSLContext sslContext) {
        if (!specified) {
            return sslContext;
        }
        return new SSLContextDecorator(new SSLContextSpiDecorator(
                sslContext, getSSLEngineConfigurers(sslContext), getSSLSocketFactoryConfigurers(sslContext),
                getSSLServerSocketFactoryConfigurers(sslContext)));
    }

    private void configure(String bundleName, SslOptions options, SSLContext sslContext) {
        // an option that is not set has the client default of the context: what a new engine has are the server defaults
        SSLParameters defaults = sslContext.getDefaultSSLParameters();
        SSLParameters supported = sslContext.getSupportedSSLParameters();
        SSLEngine engine = sslContext.createSSLEngine();
        // the setters fail on an unknown name, but accept one that the JDK knows, does not support and would never use
        engine.setEnabledProtocols(firstNonEmpty(options.getEnabledProtocols(), defaults.getProtocols()));
        engine.setEnabledCipherSuites(firstNonEmpty(options.getCiphers(), defaults.getCipherSuites()));

        List<String> protocols = List.of(engine.getEnabledProtocols());
        List<String> unsupported = without(protocols, supported.getProtocols());
        if (!unsupported.isEmpty()) {
            throw new IllegalArgumentException("Unsupported protocols: " + unsupported);
        }

        List<String> ciphers = List.of(engine.getEnabledCipherSuites());
        List<String> disabled = without(ciphers, supported.getCipherSuites());
        if (disabled.size() == ciphers.size()) {
            throw new IllegalArgumentException("All the ciphers are disabled in the JDK: " + disabled);
        }
        if (!disabled.isEmpty()) {
            LOG.warn("The SSL bundle {} has ciphers that are disabled in the JDK, these are left out: {}", bundleName, disabled);
        }

        SecureSocketProtocolsParameters protocolsParameters = new SecureSocketProtocolsParameters();
        protocolsParameters.setSecureSocketProtocol(protocols);
        setSecureSocketProtocols(protocolsParameters);
        CipherSuitesParameters ciphersParameters = new CipherSuitesParameters();
        ciphersParameters.setCipherSuite(without(ciphers, disabled.toArray(new String[0])));
        setCipherSuites(ciphersParameters);
    }

    private static List<String> without(List<String> names, String[] others) {
        List<String> answer = new ArrayList<>(names);
        answer.removeAll(Arrays.asList(others));
        return answer;
    }

    private static String[] firstNonEmpty(String[] first, String[] second) {
        return ObjectUtils.isEmpty(first) ? second : first;
    }
}
