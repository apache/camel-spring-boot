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
package org.apache.camel.component.amqp.springboot;

import jakarta.jms.ConnectionFactory;

import org.apache.camel.CamelContext;
import org.apache.camel.component.amqp.AMQPComponent;
import org.apache.camel.component.jms.JmsComponent;
import org.apache.camel.component.jms.springboot.JmsComponentAutoConfiguration;
import org.apache.camel.component.jms.springboot.JmsComponentConverter;
import org.apache.camel.spi.ComponentCustomizer;
import org.apache.camel.spring.boot.CamelAutoConfiguration;
import org.apache.camel.test.spring.junit6.CamelSpringBootTest;
import org.apache.qpid.jms.JmsConnectionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.annotation.DirtiesContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AMQPComponent extends JmsComponent: the options under camel.component.jms must not be applied to the amqp component,
 * and each component must end up with its own connection factory whatever the order the customizers run in
 * (CAMEL-28427).
 */
@DirtiesContext
@CamelSpringBootTest
@SpringBootTest(classes = { CamelAutoConfiguration.class, JmsComponentConverter.class,
        JmsComponentAutoConfiguration.class, AMQPComponentConverter.class, AMQPComponentAutoConfiguration.class,
        AMQPComponentCustomizerTest.TestConfiguration.class },
                properties = { "camel.component.jms.connection-factory = #jmsConnectionFactory",
                        "camel.component.jms.client-id = only-for-jms",
                        "camel.component.jms.concurrent-consumers = 7",
                        "camel.component.amqp.connection-factory = #amqpConnectionFactory" })
public class AMQPComponentCustomizerTest {

    @Autowired
    CamelContext context;

    @Autowired
    @Qualifier("jmsConnectionFactory")
    ConnectionFactory jmsConnectionFactory;

    @Autowired
    @Qualifier("amqpConnectionFactory")
    ConnectionFactory amqpConnectionFactory;

    @Autowired
    @Qualifier("configureJmsComponent")
    ComponentCustomizer jmsCustomizer;

    @Autowired
    @Qualifier("configureAMQPComponent")
    ComponentCustomizer amqpCustomizer;

    @Test
    public void testEachComponentGetsItsOwnOptions() {
        JmsComponent jms = context.getComponent("jms", JmsComponent.class);
        assertSame(jmsConnectionFactory, jms.getConfiguration().getConnectionFactory());
        assertEquals("only-for-jms", jms.getConfiguration().getClientId());
        assertEquals(7, jms.getConfiguration().getConcurrentConsumers());

        AMQPComponent amqp = context.getComponent("amqp", AMQPComponent.class);
        assertSame(amqpConnectionFactory, amqp.getConfiguration().getConnectionFactory());
        assertNull(amqp.getConfiguration().getClientId(), "camel.component.jms.client-id was applied to amqp");
        assertEquals(1, amqp.getConfiguration().getConcurrentConsumers(),
                "camel.component.jms.concurrent-consumers was applied to amqp");
    }

    @Test
    public void testCustomizerSelectionDoesNotDependOnTheOrder() {
        // the customizers run in no particular order, so check which one is enabled for which component
        assertTrue(jmsCustomizer.isEnabled("jms", new JmsComponent()));
        assertFalse(jmsCustomizer.isEnabled("amqp", new AMQPComponent()));
        assertTrue(amqpCustomizer.isEnabled("amqp", new AMQPComponent()));
        assertFalse(amqpCustomizer.isEnabled("jms", new JmsComponent()));
    }

    @Configuration
    public static class TestConfiguration {

        @Bean
        public ConnectionFactory jmsConnectionFactory() {
            return new JmsConnectionFactory("amqp://jms-broker:5672");
        }

        @Bean
        public ConnectionFactory amqpConnectionFactory() {
            return new JmsConnectionFactory("amqp://amqp-broker:5672");
        }
    }
}
