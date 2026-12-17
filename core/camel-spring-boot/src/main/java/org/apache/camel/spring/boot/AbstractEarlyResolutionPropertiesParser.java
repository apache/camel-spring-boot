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

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.camel.RuntimeCamelException;
import org.apache.camel.spi.PropertiesFunction;
import org.apache.camel.support.service.ServiceHelper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.core.env.PropertySource;

/**
 * Base class for the early-resolution listeners used by the Camel vault and secrets starters.
 * <p/>
 * These listeners run on {@link ApplicationEnvironmentPreparedEvent}, before the application context exists, so
 * they cannot use dependency injection or conditional auto-configuration. This class owns the parts that are the
 * same for every component: reading the guard property, walking the property sources, matching placeholders,
 * resolving them and registering the resolved values. Subclasses contribute only the component-specific client
 * construction and naming.
 * <p/>
 * A property value outside {@code spring.ssl.bundle.*} is an early-resolution candidate only when the entire
 * value is a single placeholder. This preserves Camel's normal resolution of embedded placeholders in other
 * properties. SSL bundle properties may contain one Vault placeholder surrounded by literal text, for example
 * {@code base64:{{aws:keystore}}}. Values containing multiple Vault placeholders remain unsupported by early
 * resolution.
 */
public abstract class AbstractEarlyResolutionPropertiesParser
        implements ApplicationListener<ApplicationEnvironmentPreparedEvent> {

    /**
     * Lets an operator tolerate resolution failures instead of aborting startup.
     */
    public static final String IGNORE_RESOLUTION_FAILURES = "camel.vault.ignore-resolution-failures";

    private static final String SUFFIX = "}}";
    private static final Pattern SPRING_VAULT_FALLBACK = Pattern.compile(
            "\\$\\{([^}:]+):((?:[^{}]|\\{(?!\\{))*)(\\{\\{[^{}]+\\}\\})((?:[^{}]|\\{(?!\\{))*)\\}");

    private static final Logger LOG = LoggerFactory.getLogger(AbstractEarlyResolutionPropertiesParser.class);

    /**
     * The property that enables early resolution for this component, for example
     * {@code camel.component.aws-secrets-manager.early-resolve-properties}.
     */
    protected abstract String getEarlyResolutionProperty();

    /**
     * The name of the property source holding the resolved values, for example
     * {@code overridden-camel-aws-secrets-manager-properties}. These names are observable through
     * {@code /actuator/env}, so they must not change.
     */
    protected abstract String getOverridePropertySourceName();

    /**
     * Builds the component client and its resolver. Called only after the guard property is enabled, so that
     * client construction and its configuration validation never run for applications that did not opt in.
     */
    protected abstract PropertiesFunction createPropertiesFunction(ConfigurableEnvironment environment);

    /**
     * Releases what the properties function holds, such as its client, once the properties are resolved, also when
     * they could not be. A failure to release is logged and ignored.
     * <p/>
     * By default, stops the function when it is a Camel {@code Service}: the properties functions of the Camel vaults
     * close their client when they stop, also when they were never started. A parser whose function is shared with
     * something else can override this to do nothing.
     */
    protected void release(PropertiesFunction propertiesFunction) {
        ServiceHelper.stopService(propertiesFunction);
    }

    /**
     * Wording used in diagnostics to name where a value was being resolved from.
     */
    protected String getSourceDescription() {
        return "the vault";
    }

    @Override
    public final void onApplicationEvent(ApplicationEnvironmentPreparedEvent event) {
        ConfigurableEnvironment environment = event.getEnvironment();
        if (!Boolean.parseBoolean(environment.getProperty(getEarlyResolutionProperty()))) {
            return;
        }

        PropertiesFunction propertiesFunction = createPropertiesFunction(environment);
        try {
            resolve(environment, propertiesFunction);
        } finally {
            try {
                release(propertiesFunction);
            } catch (RuntimeException e) {
                // neither hides the error of the resolution nor aborts a startup whose properties are resolved
                LOG.warn("Failed to release the {} properties function. This exception is ignored.",
                        propertiesFunction.getName(), e);
            }
        }
    }

    /**
     * Resolves a Spring placeholder whose default is a Vault expression without asking Spring to parse the
     * nested double-brace syntax. If the Spring property is present (including an empty value), its value wins
     * and the Vault function is not called. Otherwise only the Vault fallback is retained for early resolution.
     */
    static String resolveSpringVaultFallbacks(String value, ConfigurableEnvironment environment) {
        Matcher matcher = SPRING_VAULT_FALLBACK.matcher(value);
        StringBuffer resolved = new StringBuffer();
        while (matcher.find()) {
            String configuredValue = environment.getProperty(matcher.group(1));
            String vaultFallback = matcher.group(2) + matcher.group(3) + matcher.group(4);
            String replacement = configuredValue != null ? configuredValue : vaultFallback;
            matcher.appendReplacement(resolved, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(resolved);
        return resolved.toString();
    }

    private void resolve(ConfigurableEnvironment environment, PropertiesFunction propertiesFunction) {
        // an unresolved placeholder would otherwise stay in the property value and become the effective
        // secret, so resolution failures abort startup unless the operator opts back into the old behaviour
        final boolean ignoreResolutionFailures
                = Boolean.parseBoolean(environment.getProperty(IGNORE_RESOLUTION_FAILURES));

        LOG.debug("Early resolving properties using the {} function", propertiesFunction.getName());

        final String prefix = "{{" + propertiesFunction.getName() + ":";
        final Properties props = new Properties();
        final Map<String, RuntimeCamelException> failures = new LinkedHashMap<>();

        for (PropertySource<?> propertySource : environment.getPropertySources()) {
            // This synthetic source aggregates the concrete sources below and must not be
            // resolved independently (doing so can bypass source precedence).
            if ("configurationProperties".equals(propertySource.getName())) {
                continue;
            }
            if (propertySource instanceof EnumerablePropertySource<?> enumerable) {
                for (String sourceKey : enumerable.getPropertyNames()) {
                    String key = EarlyResolutionPropertySources.canonicalSslBundlePropertyName(sourceKey);
                    String stringValue = EarlyResolutionPropertySources.asString(propertySource.getProperty(sourceKey));
                    if (stringValue == null) {
                        continue;
                    }

                    boolean sslBundleProperty = key.startsWith("spring.ssl.bundle.");
                    String candidateValue = sslBundleProperty
                            ? resolveSpringVaultFallbacks(stringValue, environment) : stringValue;

                    int placeholderStart = candidateValue.indexOf(prefix);
                    int placeholderEnd = placeholderStart < 0
                            ? -1 : candidateValue.indexOf(SUFFIX, placeholderStart + prefix.length());
                    int firstPlaceholderStart = candidateValue.indexOf("{{");
                    int secondPlaceholderStart = firstPlaceholderStart < 0
                            ? -1 : candidateValue.indexOf("{{", firstPlaceholderStart + 2);

                    // Ordinary properties retain the original startsWith/endsWith contract:
                    // every character between the outer delimiters belongs to the function remainder.
                    // SSL bundle properties instead resolve the first Vault expression so literal
                    // prefixes/suffixes (including JSON braces) remain outside the lookup.
                    boolean ordinaryWholeValue = !sslBundleProperty
                            && candidateValue.startsWith(prefix)
                            && candidateValue.endsWith(SUFFIX);

                    if (placeholderStart >= 0 && placeholderStart == firstPlaceholderStart
                            && secondPlaceholderStart < 0
                            && placeholderEnd > placeholderStart + prefix.length()
                            && (sslBundleProperty || ordinaryWholeValue)) {
                        if (EarlyResolutionPropertySources.shouldSkipBecauseHigherPrecedenceDefines(
                                environment.getPropertySources(), propertySource, key, LOG)) {
                            continue;
                        }

                        int remainderEnd = sslBundleProperty
                                ? placeholderEnd : candidateValue.length() - SUFFIX.length();
                        String remainder = candidateValue.substring(
                                placeholderStart + prefix.length(), remainderEnd);
                        LOG.debug("Resolving and overriding property {}", key);
                        try {
                            String resolved = propertiesFunction.apply(remainder);
                            if (resolved == null) {
                                throw new RuntimeCamelException(
                                        "The " + propertiesFunction.getName()
                                                + " properties function returned no value for the configured property");
                            }
                            String resolvedValue = sslBundleProperty
                                    ? candidateValue.substring(0, placeholderStart) + resolved
                                            + candidateValue.substring(placeholderEnd + SUFFIX.length())
                                    : resolved;
                            EarlyResolutionPropertySources.putIfAbsent(props, key, resolvedValue);
                        } catch (Exception e) {
                            if (ignoreResolutionFailures) {
                                LOG.warn("Failed to resolve property {} from {}; the placeholder is left "
                                         + "unresolved because {} is enabled ({})",
                                        key, getSourceDescription(), IGNORE_RESOLUTION_FAILURES,
                                        e.getClass().getSimpleName());
                            } else {
                                failures.put(key, new RuntimeCamelException(
                                        "Failed to resolve property " + key + " from " + getSourceDescription()
                                                + " (" + e.getClass().getSimpleName() + ")."));
                            }
                        }
                    }
                }
            }
        }

        if (!failures.isEmpty()) {
            RuntimeCamelException aggregated = new RuntimeCamelException(
                    "Failed to resolve " + failures.size() + " property placeholder(s) from "
                            + getSourceDescription() + ": " + String.join(", ", failures.keySet())
                            + ". Startup is aborted so that the unresolved placeholders cannot "
                            + "become the effective values; set " + IGNORE_RESOLUTION_FAILURES
                            + "=true to continue anyway.");
            failures.values().forEach(aggregated::addSuppressed);
            throw aggregated;
        }

        environment.getPropertySources()
                .addFirst(new PropertiesPropertySource(getOverridePropertySourceName(), props));
    }
}
