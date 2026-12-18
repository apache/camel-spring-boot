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

import org.apache.camel.CamelContext;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.ssl.SslBundleRegistry;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.io.ResourceLoader;

/**
 * Auto-configuration that connects Camel Vault secret rotation to Spring Boot SSL bundle updates.
 */
@AutoConfiguration(after = { CamelAutoConfiguration.class, SslAutoConfiguration.class })
@ConditionalOnBean({ CamelContext.class, SslBundles.class, SslBundleRegistry.class })
public class CamelVaultSslBundleAutoConfiguration {

    @Bean
    @Lazy(false)
    @ConditionalOnMissingBean(CamelVaultSslBundleSecretRotationAware.class)
    CamelVaultSslBundleSecretRotationAware camelVaultSslBundleSecretRotationAware(
            CamelContext camelContext,
            ConfigurableEnvironment environment,
            SslBundles sslBundles,
            SslBundleRegistry registry,
            ResourceLoader resourceLoader) {
        return new CamelVaultSslBundleSecretRotationAware(
                camelContext, environment, sslBundles, registry, resourceLoader);
    }
}
