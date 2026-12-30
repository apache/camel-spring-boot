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

import org.apache.camel.CamelContext;
import org.apache.camel.test.spring.junit6.CamelSpringBootTest;
import org.apache.camel.vault.SpringCloudConfigConfiguration;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;

@DirtiesContext
@CamelSpringBootTest
@EnableAutoConfiguration
@SpringBootTest(classes = { SpringCloudConfigVaultConfigurationTest.class }, properties = {
        "camel.vault.spring-config.uris=http://config-server:8888",
        "camel.vault.spring-config.username=myUsername",
        "camel.vault.spring-config.password=myPassword",
        "camel.vault.spring-config.token=myToken",
        "camel.vault.spring-config.label=myLabel",
        "camel.vault.spring-config.profile=myProfile",
        "camel.vault.spring-config.refresh-enabled=true",
        "camel.vault.spring-config.refresh-period=60000" })
public class SpringCloudConfigVaultConfigurationTest {

    @Autowired
    private CamelContext camelContext;

    @Test
    public void testSpringCloudConfigVault() throws Exception {
        SpringCloudConfigConfiguration config = camelContext.getVaultConfiguration().springConfig();
        Assertions.assertEquals("http://config-server:8888", config.getUris());
        Assertions.assertEquals("myUsername", config.getUsername());
        Assertions.assertEquals("myPassword", config.getPassword());
        Assertions.assertEquals("myToken", config.getToken());
        Assertions.assertEquals("myLabel", config.getLabel());
        Assertions.assertEquals("myProfile", config.getProfile());
        Assertions.assertTrue(config.isRefreshEnabled());
        Assertions.assertEquals(60000, config.getRefreshPeriod());
    }
}
