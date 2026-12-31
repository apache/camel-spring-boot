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
package org.apache.camel.spring.boot.cluster;

import org.apache.camel.CamelContext;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.cluster.CamelClusterMember;
import org.apache.camel.cluster.CamelClusterService;
import org.apache.camel.cluster.CamelClusterView;
import org.apache.camel.spring.boot.CamelAutoConfiguration;
import org.apache.camel.support.cluster.AbstractCamelClusterService;
import org.apache.camel.support.cluster.AbstractCamelClusterView;
import org.junit.jupiter.api.Test;
import org.springframework.boot.LazyInitializationBeanFactoryPostProcessor;
import org.springframework.boot.LazyInitializationExcludeFilter;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The cluster service bean is a service of the CamelContext, whichever of the two Spring creates first (CAMEL-29102).
 */
class ClusterServiceDiscoveryTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(CamelAutoConfiguration.class));

    @Test
    void clusterServiceCreatedBeforeTheCamelContext() {
        runner.withUserConfiguration(ClusterServiceConfiguration.class).run(context -> assertClusterService(context
                .getBean(CamelContext.class), context.getBean(CamelClusterService.class)));
    }

    @Test
    void clusterServiceCreatedAfterTheCamelContext() {
        runner.withUserConfiguration(RouteConfiguration.class, ClusterServiceConfiguration.class)
                .run(context -> assertClusterService(context.getBean(CamelContext.class),
                        context.getBean(CamelClusterService.class)));
    }

    @Test
    void clusterServiceWithLazyInitialization() {
        runner.withUserConfiguration(ClusterServiceConfiguration.class)
                // spring.main.lazy-initialization=true, which only a SpringApplication applies
                .withInitializer(context -> context
                        .addBeanFactoryPostProcessor(new LazyInitializationBeanFactoryPostProcessor()))
                // nothing else needs the CamelContext here, so it would not be created before the test asks for it
                .withBean(LazyInitializationExcludeFilter.class,
                        () -> LazyInitializationExcludeFilter.forBeanTypes(CamelContext.class))
                .run(context -> assertClusterService(context.getBean(CamelContext.class),
                        context.getBean(CamelClusterService.class)));
    }

    @Test
    void noClusterService() {
        runner.run(context -> assertThat(context.getBean(CamelContext.class).hasServices(CamelClusterService.class))
                .isEmpty());
    }

    private static void assertClusterService(CamelContext camelContext, CamelClusterService service) {
        assertThat(camelContext.isStarted()).isTrue();
        assertThat(camelContext.hasServices(CamelClusterService.class)).containsExactly(service);
        assertThat(((MyClusterService) service).isStarted()).isTrue();
        assertThat(service.getCamelContext()).isSameAs(camelContext);
    }

    @Configuration
    static class ClusterServiceConfiguration {

        @Bean
        CamelClusterService myClusterService() {
            return new MyClusterService();
        }
    }

    @Configuration
    static class RouteConfiguration {

        @Bean
        RouteBuilder myRoute() {
            return new RouteBuilder() {
                @Override
                public void configure() {
                    from("direct:start").to("mock:result");
                }
            };
        }
    }

    private static class MyClusterService extends AbstractCamelClusterService<MyClusterView> {

        @Override
        protected MyClusterView createView(String namespace) {
            return new MyClusterView(this, namespace);
        }
    }

    private static class MyClusterView extends AbstractCamelClusterView {

        MyClusterView(CamelClusterService service, String namespace) {
            super(service, namespace);
        }

        @Override
        public Optional<CamelClusterMember> getLeader() {
            return Optional.empty();
        }

        @Override
        public CamelClusterMember getLocalMember() {
            return null;
        }

        @Override
        public List<CamelClusterMember> getMembers() {
            return Collections.emptyList();
        }

        @Override
        protected void doStart() {
            // no cluster to join
        }

        @Override
        protected void doStop() {
            // no cluster to leave
        }
    }
}
