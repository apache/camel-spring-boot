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
package org.apache.camel.component.file.remote.springboot;

import org.apache.camel.CamelContext;
import org.apache.camel.component.file.remote.FtpComponent;
import org.apache.camel.component.file.remote.FtpsComponent;
import org.apache.camel.spi.ComponentCustomizer;
import org.apache.camel.spring.boot.CamelAutoConfiguration;
import org.apache.camel.test.spring.junit6.CamelSpringBootTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.annotation.DirtiesContext;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FtpsComponent extends FtpComponent, and both starters are in camel-ftp-starter: the options under
 * camel.component.ftp must not be applied to the ftps component (CAMEL-28427).
 */
@DirtiesContext
@CamelSpringBootTest
@SpringBootTest(classes = { CamelAutoConfiguration.class, FtpComponentAutoConfiguration.class,
        FtpsComponentAutoConfiguration.class, FtpsComponentCustomizerTest.TestConfiguration.class },
                properties = { "camel.component.ftp.lazy-start-producer = true",
                        "camel.component.ftps.bridge-error-handler = true" })
public class FtpsComponentCustomizerTest {

    @Autowired
    CamelContext context;

    @Autowired
    @Qualifier("configureFtpComponent")
    ComponentCustomizer ftpCustomizer;

    @Autowired
    @Qualifier("configureFtpsComponent")
    ComponentCustomizer ftpsCustomizer;

    @Test
    public void testEachComponentGetsItsOwnOptions() {
        FtpComponent ftp = context.getComponent("ftp", FtpComponent.class);
        assertTrue(ftp.isLazyStartProducer());
        assertFalse(ftp.isBridgeErrorHandler());

        FtpsComponent ftps = context.getComponent("ftps", FtpsComponent.class);
        assertTrue(ftps.isBridgeErrorHandler());
        assertFalse(ftps.isLazyStartProducer(), "camel.component.ftp.lazy-start-producer was applied to ftps");
    }

    @Test
    public void testCustomizerSelectionDoesNotDependOnTheOrder() {
        // the customizers run in no particular order, so check which one is enabled for which component
        assertTrue(ftpCustomizer.isEnabled("ftp", new FtpComponent()));
        assertFalse(ftpCustomizer.isEnabled("ftps", new FtpsComponent()));
        assertTrue(ftpsCustomizer.isEnabled("ftps", new FtpsComponent()));
        assertFalse(ftpsCustomizer.isEnabled("ftp", new FtpComponent()));
    }

    @Test
    public void testSubclassBeanWithItsOwnNameIsStillConfigured() {
        // a subclass written by the application is not a component of its own, so camel.component.ftp applies
        FtpComponent myFtp = context.getComponent("myftp", FtpComponent.class);
        assertTrue(myFtp instanceof MyFtpComponent);
        assertTrue(myFtp.isLazyStartProducer());
        assertFalse(myFtp.isBridgeErrorHandler());
    }

    public static class MyFtpComponent extends FtpComponent {
    }

    @Configuration
    public static class TestConfiguration {

        @Bean("myftp")
        public MyFtpComponent myFtp() {
            return new MyFtpComponent();
        }
    }
}
