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
package org.apache.camel.spring.boot.vault;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "camel.vault.spring-config")
public class SpringCloudConfigVaultConfigurationProperties {

    /**
     * The password for the HTTP basic authentication to the Spring Cloud Config Server.
     */
    private String password;

    /**
     * The user name for the HTTP basic authentication to the Spring Cloud Config Server, used when password is set.
     */
    private String username = "user";

    /**
     * The token that Camel sends to the Spring Cloud Config Server in the X-Config-Token header, which the server passes
     * on to its backend, such as HashiCorp Vault.
     */
    private String token;

    /**
     * Comma separated list of Spring Config Server URIs
     */
    private String uris = "http://localhost:8888";

    /**
     * The label of the configuration to read, such as a git branch. When not set, the default label of the Config
     * Server.
     */
    private String label;

    /**
     * The profile of the configuration to read. When not set, the active profiles of Spring Boot. Camel reads the
     * configuration of the application in spring.application.name.
     */
    private String profile;

    /**
     * Whether to reload the CamelContext when a property that the spring-config: property placeholders have read changes
     * on the Spring Cloud Config Server, which Camel checks every refreshPeriod.
     */
    private boolean refreshEnabled;

    /**
     * The period (millis) between the checks of the Spring Cloud Config Server for changed properties.
     */
    private long refreshPeriod = 30000;

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getToken() {
        return token;
    }

    public void setToken(String token) {
        this.token = token;
    }

    public String getUris() {
        return uris;
    }

    public void setUris(String uris) {
        this.uris = uris;
    }

    public String getLabel() {
        return label;
    }

    public void setLabel(String label) {
        this.label = label;
    }

    public String getProfile() {
        return profile;
    }

    public void setProfile(String profile) {
        this.profile = profile;
    }

    public boolean isRefreshEnabled() {
        return refreshEnabled;
    }

    public void setRefreshEnabled(boolean refreshEnabled) {
        this.refreshEnabled = refreshEnabled;
    }

    public long getRefreshPeriod() {
        return refreshPeriod;
    }

    public void setRefreshPeriod(long refreshPeriod) {
        this.refreshPeriod = refreshPeriod;
    }
}
