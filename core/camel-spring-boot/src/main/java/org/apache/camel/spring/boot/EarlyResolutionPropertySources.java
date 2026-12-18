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

import java.util.Locale;
import java.util.Properties;

import org.slf4j.Logger;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertySource;
import org.springframework.boot.origin.OriginTrackedValue;
import org.springframework.core.env.PropertySource;

/**
 * Helpers for early property resolution listeners that inject a flat {@link Properties} override via
 * {@code PropertySources.addFirst}.
 * <p/>
 * Spring iterates property sources in precedence order (highest first). When the same key appears in multiple
 * sources, callers must retain the first resolved value so the override map reflects Spring's normal precedence
 * after it is added with {@code addFirst}.
 */
public final class EarlyResolutionPropertySources {

    private EarlyResolutionPropertySources() {
    }

    /**
     * Returns the string value from a property source entry, including {@link OriginTrackedValue} wrappers.
     */
    public static String asString(Object value) {
        if (value instanceof OriginTrackedValue originTrackedValue
                && originTrackedValue.getValue() instanceof String stringValue) {
            return stringValue;
        }
        if (value instanceof String stringValue) {
            return stringValue;
        }
        return null;
    }

    /**
     * Stores a resolved value only when the key is not already present, preserving highest-precedence values
     * collected while iterating property sources.
     */
    public static void putIfAbsent(Properties props, Object key, String resolvedValue) {
        props.putIfAbsent(key.toString(), resolvedValue);
    }

    /**
     * Converts an enumerable Spring SSL bundle environment-variable name to the canonical
     * property name used by Spring Boot's SSL bundle binder.
     */
    public static String canonicalSslBundlePropertyName(String name) {
        if (name == null || !name.regionMatches(
                true, 0, "SPRING_SSL_BUNDLE_", 0, "SPRING_SSL_BUNDLE_".length())) {
            return name;
        }

        String canonical = name.toLowerCase(Locale.ROOT).replace('_', '.');

        // Spring Boot accepts both its canonical environment-variable format and
        // its legacy underscore format for dashed property elements.
        canonical = canonical.replace(
                ".keystore.privatekeypassword", ".keystore.private-key-password");
        canonical = canonical.replace(
                ".keystore.private.key.password", ".keystore.private-key-password");
        canonical = canonical.replace(
                ".truststore.privatekeypassword", ".truststore.private-key-password");
        canonical = canonical.replace(
                ".truststore.private.key.password", ".truststore.private-key-password");

        canonical = canonical.replace(".keystore.privatekey", ".keystore.private-key");
        canonical = canonical.replace(".keystore.private.key", ".keystore.private-key");
        canonical = canonical.replace(".truststore.privatekey", ".truststore.private-key");
        canonical = canonical.replace(".truststore.private.key", ".truststore.private-key");

        return canonical;
    }

    /**
     * Checks a property source using Spring Boot's configuration-property mapper.
     * This includes the canonical and legacy system-environment aliases used by Binder.
     */
    public static boolean containsCanonicalProperty(PropertySource<?> propertySource, String propertyName) {
        ConfigurationPropertySource configurationPropertySource =
                ConfigurationPropertySource.from(propertySource);
        ConfigurationPropertyName configurationPropertyName = ConfigurationPropertyName.ofIfValid(propertyName);
        if (configurationPropertyName == null) {
            // Adapt relaxed names such as camelCase to Boot's canonical dashed form.
            configurationPropertyName = ConfigurationPropertyName.adapt(propertyName, '.');
        }

        if (configurationPropertySource != null && configurationPropertyName != null
                && configurationPropertySource.getConfigurationProperty(configurationPropertyName) != null) {
            return true;
        }

        // Keep the raw lookup as a final fallback for custom property sources whose lookup
        // aliases are not fully represented by Boot's configuration-property adapter.
        return propertySource.getProperty(propertyName) != null;
    }

    /**
     * Returns whether a property source with higher precedence defines the same key.
     * <p/>
     * Spring Boot's configuration-property adapter is used to recognise environment-variable
     * aliases and other property-source forms consistently with Binder. The synthetic
     * {@code configurationProperties} source is skipped because it aggregates the underlying
     * sources.
     */
    public static boolean hasHigherPrecedenceProperty(
            Iterable<PropertySource<?>> propertySources, PropertySource<?> currentPropertySource, Object key) {
        for (PropertySource<?> propertySource : propertySources) {
            if (propertySource == currentPropertySource) {
                return false;
            }
            if (!"configurationProperties".equals(propertySource.getName())
                    && containsCanonicalProperty(propertySource, key.toString())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Logs and returns {@code true} when early resolution should be skipped because a higher-precedence source
     * already defines the key.
     */
    public static boolean shouldSkipBecauseHigherPrecedenceDefines(
            Iterable<PropertySource<?>> propertySources, PropertySource<?> currentPropertySource, Object key,
            Logger log) {
        if (hasHigherPrecedenceProperty(propertySources, currentPropertySource, key)) {
            log.debug(
                    "Skipping early resolution for property {} from property source {} because a "
                            + "higher-precedence property source already defines it",
                    key, currentPropertySource.getName());
            return true;
        }
        return false;
    }
}
