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
package org.apache.camel.component.platform.http.springboot;

import io.restassured.RestAssured;
import io.restassured.specification.RequestSpecification;
import jakarta.activation.DataHandler;
import org.apache.camel.Exchange;
import org.apache.camel.attachment.AttachmentMessage;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.spring.boot.CamelAutoConfiguration;
import org.apache.camel.test.spring.junit6.CamelSpringBootTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.web.SecurityFilterChain;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A form can send several files under one field name, as with an input of type file that has the multiple attribute.
 */
@EnableAutoConfiguration
@CamelSpringBootTest
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = { CamelAutoConfiguration.class,
        SpringBootPlatformHttpSameFieldNameUploadTest.class,
        SpringBootPlatformHttpSameFieldNameUploadTest.TestConfiguration.class,
        PlatformHttpComponentAutoConfiguration.class, SpringBootPlatformHttpAutoConfiguration.class })
public class SpringBootPlatformHttpSameFieldNameUploadTest {

    @Autowired
    private Environment env;

    @BeforeEach
    void setUp() {
        RestAssured.port = env.getRequiredProperty("local.server.port", Integer.class);
    }

    @Test
    void allFilesAreBound() {
        assertEquals("size=3 files=a.txt:A files[1]=b.txt:B files[2]=c.txt:C body=false",
                upload("/upload", given().multiPart("files", "a.txt", "A".getBytes())
                        .multiPart("files", "b.txt", "B".getBytes())
                        .multiPart("files", "c.txt", "C".getBytes())));
    }

    @Test
    void oneFileIsAlsoTheBody() {
        assertEquals("size=1 files=a.txt:A body=true",
                upload("/upload", given().multiPart("files", "a.txt", "A".getBytes())));
    }

    @Test
    void fileInputWithNoFileChosenHasTheFieldNameAsName() {
        assertEquals("size=1 files=files: body=true",
                upload("/upload", given().multiPart("files", "", new byte[0])));
    }

    @Test
    void fileThatIsNotAcceptedIsNotCounted() {
        assertEquals("size=2 files=a.txt:A files[1]=c.txt:C body=false",
                upload("/text", given().multiPart("files", "a.txt", "A".getBytes())
                        .multiPart("files", "b.exe", "B".getBytes())
                        .multiPart("files", "c.txt", "C".getBytes())));
    }

    @Test
    void bodyIsNotSetWhenOnlyOneOfTheFilesIsAccepted() {
        assertEquals("size=1 files=a.txt:A body=false",
                upload("/text", given().multiPart("files", "a.txt", "A".getBytes())
                        .multiPart("files", "b.exe", "B".getBytes())));
    }

    @Test
    void contentTypeIsNotTakenFromTheFileName() {
        assertEquals("application/octet-stream",
                upload("/contentType", given().multiPart("files", "a.txt", "A".getBytes(), "text/plain")));
    }

    private static String upload(String path, RequestSpecification form) {
        return form.post(path).then().statusCode(200).extract().asString();
    }

    private static void replyWithAttachments(Exchange exchange) throws Exception {
        AttachmentMessage message = exchange.getMessage(AttachmentMessage.class);
        StringBuilder reply = new StringBuilder("size=" + message.getHeader(Exchange.ATTACHMENTS_SIZE));
        for (Map.Entry<String, DataHandler> entry : message.getAttachments().entrySet()) {
            DataHandler data = entry.getValue();
            try (InputStream in = data.getInputStream()) {
                String content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                reply.append(' ').append(entry.getKey()).append('=').append(data.getName()).append(':').append(content);
            }
        }
        message.setBody(reply.append(" body=").append(message.getBody() instanceof Path).toString());
    }

    @Configuration
    public static class TestConfiguration {

        @Bean
        public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
            http.authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                    .csrf(AbstractHttpConfigurer::disable);
            return http.build();
        }

        @Bean
        public RouteBuilder uploadRoute() {
            return new RouteBuilder() {
                @Override
                public void configure() {
                    from("platform-http:/upload")
                            .process(SpringBootPlatformHttpSameFieldNameUploadTest::replyWithAttachments);
                    from("platform-http:/text?fileNameExtWhitelist=txt")
                            .process(SpringBootPlatformHttpSameFieldNameUploadTest::replyWithAttachments);
                    from("platform-http:/contentType")
                            .process(e -> e.getMessage().setBody(e.getMessage(AttachmentMessage.class)
                                    .getAttachment("files").getContentType()));
                }
            };
        }
    }
}
