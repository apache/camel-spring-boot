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
package org.apache.camel.spring.boot.util;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.Map;

import org.apache.camel.Endpoint;
import org.apache.camel.Exchange;
import org.apache.camel.Expression;
import org.apache.camel.Predicate;
import org.apache.camel.spi.DataFormat;
import org.apache.camel.spi.annotations.Component;
import org.apache.camel.spi.annotations.Dataformat;
import org.apache.camel.spi.annotations.Language;
import org.apache.camel.support.DefaultComponent;
import org.apache.camel.support.LanguageSupport;
import org.apache.camel.support.service.ServiceSupport;
import org.junit.jupiter.api.Test;
import org.mockito.MockMakers;
import org.mockito.Mockito;
import org.springframework.aop.framework.ProxyFactory;

import static org.apache.camel.spring.boot.util.CustomizerTargetHelper.isComponentOfType;
import static org.apache.camel.spring.boot.util.CustomizerTargetHelper.isDataFormatOfType;
import static org.apache.camel.spring.boot.util.CustomizerTargetHelper.isLanguageOfType;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.withSettings;

/**
 * The customizer of a starter configures the instances of its class and of the subclasses that are not a component,
 * data format or language of their own (CAMEL-28427).
 */
public class CustomizerTargetHelperTest {

    @Test
    public void testComponentOfItsOwnClass() {
        assertTrue(isComponentOfType(new ParentComponent(), ParentComponent.class));
        assertTrue(isComponentOfType(new ChildComponent(), ChildComponent.class));
    }

    @Test
    public void testSubclassThatIsAComponentOfItsOwnIsLeftToItsStarter() {
        // like AMQPComponent, which extends JmsComponent
        assertFalse(isComponentOfType(new ChildComponent(), ParentComponent.class));
        // like XJComponent, which extends XsltSaxonComponent, which extends XsltComponent
        assertFalse(isComponentOfType(new GrandChildComponent(), ParentComponent.class));
        assertFalse(isComponentOfType(new GrandChildComponent(), ChildComponent.class));
        assertTrue(isComponentOfType(new GrandChildComponent(), GrandChildComponent.class));
    }

    @Test
    public void testSubclassThatIsNotAComponentOfItsOwn() {
        // a subclass written by the application, or a proxy, is still configured by the starter of its superclass
        assertTrue(isComponentOfType(new UserParentComponent(), ParentComponent.class));
        assertTrue(isComponentOfType(new ParentComponent() {
        }, ParentComponent.class));
        assertTrue(isComponentOfType(new UserChildComponent(), ChildComponent.class));
        assertFalse(isComponentOfType(new UserChildComponent(), ParentComponent.class));
        // an intermediate class without the annotation does not hide a component of its own below it
        assertTrue(isComponentOfType(new IntermediateComponent(), ParentComponent.class));
        assertFalse(isComponentOfType(new ChildOfIntermediateComponent(), ParentComponent.class));
        assertTrue(isComponentOfType(new ChildOfIntermediateComponent(), ChildOfIntermediateComponent.class));
    }

    @Test
    public void testProxies() {
        // a Spring class-based proxy does not copy the annotations of the class it extends
        ProxyFactory factory = new ProxyFactory(new ChildComponent());
        factory.setProxyTargetClass(true);
        ChildComponent springProxy = (ChildComponent) factory.getProxy();
        assertTrue(isComponentOfType(springProxy, ChildComponent.class));
        assertFalse(isComponentOfType(springProxy, ParentComponent.class));

        // a Mockito subclass mock copies them
        ChildComponent mock = Mockito.mock(ChildComponent.class, withSettings().mockMaker(MockMakers.SUBCLASS));
        assertTrue(mock.getClass().isAnnotationPresent(Component.class));
        assertTrue(isComponentOfType(mock, ChildComponent.class));
        assertFalse(isComponentOfType(mock, ParentComponent.class));
    }

    @Test
    public void testSubclassWithACopyOfTheAnnotation() {
        assertTrue(isComponentOfType(new CopiedAnnotationComponent(), ChildComponent.class));
        assertFalse(isComponentOfType(new CopiedAnnotationComponent(), ParentComponent.class));
        assertTrue(isLanguageOfType(new CopiedAnnotationLanguage(), ChildLanguage.class));
        assertFalse(isLanguageOfType(new CopiedAnnotationLanguage(), ParentLanguage.class));
        // only a copy of the whole annotation counts, not one with the same name
        assertFalse(isLanguageOfType(new SameNameLanguage(), ChildLanguage.class));
    }

    @Test
    public void testOtherClass() {
        assertFalse(isComponentOfType(new ParentComponent(), ChildComponent.class));
        assertFalse(isComponentOfType(new OtherComponent(), ParentComponent.class));
        assertFalse(isComponentOfType(null, ParentComponent.class));
    }

    @Test
    public void testDataFormat() {
        assertTrue(isDataFormatOfType(new ParentDataFormat(), ParentDataFormat.class));
        assertTrue(isDataFormatOfType(new ChildDataFormat(), ChildDataFormat.class));
        // like SoapDataFormat, which extends JaxbDataFormat
        assertFalse(isDataFormatOfType(new ChildDataFormat(), ParentDataFormat.class));
        assertTrue(isDataFormatOfType(new ParentDataFormat() {
        }, ParentDataFormat.class));
        assertFalse(isDataFormatOfType(new ParentDataFormat(), ChildDataFormat.class));
    }

    @Test
    public void testLanguage() {
        assertTrue(isLanguageOfType(new ParentLanguage(), ParentLanguage.class));
        assertTrue(isLanguageOfType(new ChildLanguage(), ChildLanguage.class));
        // like FileLanguage, which extends SimpleLanguage
        assertFalse(isLanguageOfType(new ChildLanguage(), ParentLanguage.class));
        assertTrue(isLanguageOfType(new ParentLanguage() {
        }, ParentLanguage.class));
        assertFalse(isLanguageOfType(new ParentLanguage(), ChildLanguage.class));
    }

    @Component("parent")
    static class ParentComponent extends DefaultComponent {
        @Override
        protected Endpoint createEndpoint(String uri, String remaining, Map<String, Object> parameters) {
            return null;
        }
    }

    @Component("child")
    static class ChildComponent extends ParentComponent {
    }

    @Component("grand-child")
    static class GrandChildComponent extends ChildComponent {
    }

    // what a proxy class that copies the annotations of the class it extends looks like
    @Component("child")
    static class CopiedAnnotationComponent extends ChildComponent {
    }

    static class UserParentComponent extends ParentComponent {
    }

    static class UserChildComponent extends ChildComponent {
    }

    static class IntermediateComponent extends ParentComponent {
    }

    @Component("child-of-intermediate")
    static class ChildOfIntermediateComponent extends IntermediateComponent {
    }

    @Component("other")
    static class OtherComponent extends DefaultComponent {
        @Override
        protected Endpoint createEndpoint(String uri, String remaining, Map<String, Object> parameters) {
            return null;
        }
    }

    @Dataformat("parent")
    static class ParentDataFormat extends ServiceSupport implements DataFormat {
        @Override
        public void marshal(Exchange exchange, Object graph, OutputStream stream) {
        }

        @Override
        public Object unmarshal(Exchange exchange, InputStream stream) {
            return null;
        }
    }

    @Dataformat("child")
    static class ChildDataFormat extends ParentDataFormat {
    }

    @Language("parent")
    static class ParentLanguage extends LanguageSupport {
        @Override
        public Predicate createPredicate(String expression) {
            return null;
        }

        @Override
        public Expression createExpression(String expression) {
            return null;
        }
    }

    @Language("child")
    static class ChildLanguage extends ParentLanguage {
    }

    @Language("child")
    static class CopiedAnnotationLanguage extends ChildLanguage {
    }

    @Language(value = "child", modelName = "other")
    static class SameNameLanguage extends ChildLanguage {
    }
}
