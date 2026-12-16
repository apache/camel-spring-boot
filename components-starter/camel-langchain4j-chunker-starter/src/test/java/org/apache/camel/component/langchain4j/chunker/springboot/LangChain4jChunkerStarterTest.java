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
package org.apache.camel.component.langchain4j.chunker.springboot;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.apache.camel.Exchange;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.component.mock.MockEndpoint;
import org.apache.camel.spring.boot.CamelAutoConfiguration;
import org.apache.camel.test.spring.junit6.CamelSpringBootTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.annotation.DirtiesContext;

import static org.assertj.core.api.Assertions.assertThat;

@DirtiesContext
@CamelSpringBootTest
@SpringBootTest(classes = { CamelAutoConfiguration.class, LangChain4jChunkerStarterTest.TestConfiguration.class })
public class LangChain4jChunkerStarterTest {

    private static final String TEXT = "One red fox. Two red foxes. Three red foxes. Four red foxes.";

    // the example of the Chunk EIP page: the second segment repeats the last sentence of the first one
    private static final List<String> SEGMENTS = List.of(
            "One red fox. Two red foxes.",
            "Two red foxes. Three red foxes.",
            "Four red foxes.");

    @Autowired
    ProducerTemplate template;

    @Test
    public void chunksTextIntoAnOrderedListOfSegments() {
        List<?> segments = template.requestBody("direct:chunk", TEXT, List.class);

        assertThat(segments).isEqualTo(SEGMENTS);
    }

    @Test
    public void chunksAStreamBody() {
        // a stream that is not a ByteArrayInputStream, as a network or file stream would be
        Exchange out = template.request("direct:chunk", e -> e.getMessage().setBody(
                new BufferedInputStream(new ByteArrayInputStream(TEXT.getBytes(StandardCharsets.UTF_8)))));

        // stream caching is enabled, so the chunker reads a copy of the stream cache of the body
        assertThat(out.getMessage().getHeader("bodyType")).isEqualTo("InputStreamCache");
        assertThat(out.getMessage().getBody(List.class)).isEqualTo(SEGMENTS);
    }

    @Test
    public void splitsTheSegmentsAfterTheChunker() throws Exception {
        MockEndpoint segment = template.getCamelContext().getEndpoint("mock:segment", MockEndpoint.class);
        segment.expectedBodiesReceived(SEGMENTS.toArray());

        template.sendBody("direct:chunkAndSplit", TEXT);

        segment.assertIsSatisfied();
    }

    @Configuration
    public static class TestConfiguration {

        @Bean
        public RouteBuilder routeBuilder() {
            return new RouteBuilder() {
                @Override
                public void configure() {
                    from("direct:chunk")
                            .process(e -> e.getMessage().setHeader("bodyType",
                                    e.getMessage().getBody().getClass().getSimpleName()))
                            .chunk(chunker().recursive().maxSegmentSize(32).maxOverlap(14).end());

                    from("direct:chunkAndSplit")
                            .chunk(chunker().recursive().maxSegmentSize(32).maxOverlap(14).end())
                            .split(body())
                                .to("mock:segment");
                }
            };
        }
    }
}
