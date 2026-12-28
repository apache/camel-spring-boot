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

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;

import org.apache.camel.Exchange;
import org.apache.camel.ExchangePattern;
import org.apache.camel.Message;
import org.apache.camel.Processor;
import org.apache.camel.Suspendable;
import org.apache.camel.SuspendableService;
import org.apache.camel.component.platform.http.PlatformHttpEndpoint;
import org.apache.camel.component.platform.http.cookie.CookieConfiguration;
import org.apache.camel.component.platform.http.cookie.CookieHandler;
import org.apache.camel.component.platform.http.spi.PlatformHttpConsumer;
import org.apache.camel.http.common.HttpBinding;
import org.apache.camel.http.common.HttpHelper;
import org.apache.camel.support.DefaultConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.filter.ServerHttpObservationFilter;
import org.springframework.web.util.DisconnectedClientHelper;
import org.springframework.web.util.WebUtils;

public class SpringBootPlatformHttpConsumer extends DefaultConsumer implements PlatformHttpConsumer, Suspendable, SuspendableService {

    private static final Logger LOG = LoggerFactory.getLogger(SpringBootPlatformHttpConsumer.class);

    private HttpBinding binding;
    private final boolean handleWriteResponseError;
    private final CookieConfiguration cookieConfiguration;
    private final Executor executor;
    private final boolean shutdownExecutor;

    public SpringBootPlatformHttpConsumer(PlatformHttpEndpoint endpoint, Processor processor) {
        this(endpoint, processor, Executors.newSingleThreadExecutor(), true);
    }

    public SpringBootPlatformHttpConsumer(PlatformHttpEndpoint endpoint, Processor processor, Executor executor) {
        this(endpoint, processor, Objects.requireNonNull(executor, "executor"), false);
    }

    private SpringBootPlatformHttpConsumer(PlatformHttpEndpoint endpoint, Processor processor, Executor executor,
                                           boolean shutdownExecutor) {
        super(endpoint, processor);
        SpringBootPlatformHttpBinding httpBinding = new SpringBootPlatformHttpBinding();
        httpBinding.setStreaming(endpoint.isUseStreaming());
        this.binding = httpBinding;
        this.binding.setHeaderFilterStrategy(endpoint.getHeaderFilterStrategy());
        this.binding.setMuteException(endpoint.isMuteException());
        this.binding.setFileNameExtWhitelist(endpoint.getFileNameExtWhitelist());
        this.handleWriteResponseError = endpoint.isHandleWriteResponseError();
        this.cookieConfiguration = endpoint.getCookieConfiguration();
        this.executor = executor;
        this.shutdownExecutor = shutdownExecutor;
    }

    @Override
    protected void doStop() throws Exception {
        super.doStop();
        if (shutdownExecutor && executor instanceof ExecutorService executorService) {
            executorService.shutdown();
        }
    }

    /**
     * Used for testing purposes
     */
    void setBinding(HttpBinding binding) {
        this.binding = binding;
    }

    /**
     * Whether the temporary copies of multipart file uploads are deleted when the exchange is done being routed.
     */
    public void setDeleteUploadedFilesOnEnd(boolean deleteUploadedFilesOnEnd) {
        if (binding instanceof SpringBootPlatformHttpBinding springBootBinding) {
            springBootBinding.setDeleteUploadedFilesOnEnd(deleteUploadedFilesOnEnd);
        }
    }

    @Override
    public PlatformHttpEndpoint getEndpoint() {
        return (PlatformHttpEndpoint) super.getEndpoint();
    }

    /**
     * This method is invoked by Spring Boot when invoking Camel via platform-http.
     *
     * The method is already running asynchronously via AsyncExecutionInterceptor.
     *
     * Returns an empty CompletableFuture as per documentation https://spring.io/guides/gs/async-method
     */
    @ResponseBody
    public CompletableFuture<Void> service(HttpServletRequest request, HttpServletResponse servletResponse) {
        HttpServletResponse response = ObservedResponse.of(request, servletResponse);
        return CompletableFuture.runAsync(() -> {
            LOG.trace("Service: {}", request);
            try {
                handleService(request, response);
            } catch (Exception e) {
                // do not leak exception back to caller
                LOG.warn("Error handling request due to: {}", e.getMessage(), e);
                try {
                    if (!isAsyncRequestNotUsable(e) && !response.isCommitted()) {
                        response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
                    }
                } catch (Exception e1) {
                    // ignore
                }
                // a failure of the route does not get here, so a lost connection is the one to the client
                if (!DisconnectedClientHelper.isClientDisconnectedException(e)) {
                    recordFailure(response, e instanceof ServletException && e.getCause() != null ? e.getCause() : e);
                }
            }
        }, executor);
    }

    protected void handleService(HttpServletRequest request, HttpServletResponse response) throws Exception {
        if (isSuspended()) {
            LOG.debug("Consumer suspended, cannot service request: {}", request);
            response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            return;
        }

        Exchange exchange = createExchange(false);
        try {
            exchange.setPattern(ExchangePattern.InOut);
            HttpHelper.setCharsetFromContentType(request.getContentType(), exchange);
            boolean streaming = getEndpoint().isUseStreaming();
            PlatformHttpMessage msg = new PlatformHttpMessage(request, response, exchange, binding, streaming);
            exchange.setIn(msg);
            msg.init(exchange, binding, request, response);
            String contextPath = getEndpoint().getPath();
            exchange.getIn().setHeader(SpringBootPlatformHttpConstants.CONTEXT_PATH, contextPath);
            if (getEndpoint().isStripUriPrefix()) {
                String httpPath = (String) exchange.getIn().getHeader(Exchange.HTTP_PATH);
                exchange.getIn().setHeader(Exchange.HTTP_PATH,
                        org.apache.camel.http.base.HttpHelper.stripUriPrefix(httpPath, contextPath));
            }
            if (getEndpoint().isUseCookieHandler()) {
                exchange.setProperty(Exchange.COOKIE_HANDLER, new SpringBootCookieHandler(request, response));
            }

            // we want to handle the UoW
            createUoW(exchange);
        } catch (Exception e) {
            // the exchange did not reach afterProcess, so it must be released here
            releaseExchange(exchange, false);
            throw new ServletException(e);
        }
        if (LOG.isTraceEnabled()) {
            LOG.trace("Processing request for exchangeId: {}", exchange.getExchangeId());
        }
        try {
            getProcessor().process(exchange);
        } catch (Exception e) {
            exchange.setException(e);
        } finally {
            afterProcess(response, exchange);
        }
    }

    protected void afterProcess(HttpServletResponse response, Exchange exchange) throws Exception {
        // read it now, as the exchange is released before the response has its final status
        Throwable failure = exchange.getException();
        boolean writeFailure = false;
        boolean asyncCompleted = false;
        try {
            // now lets output to the res
            if (LOG.isTraceEnabled()) {
                LOG.trace("Writing res for exchangeId: {}", exchange.getExchangeId());
            }
            binding.writeResponse(exchange, response);
        } catch (Exception e) {
            if (isAsyncRequestNotUsable(e)) {
                asyncCompleted = true;
                LOG.debug("Async request already completed, response not usable: {}", e.getMessage());
            } else {
                writeFailure = true;
                if (failure == null) {
                    failure = e;
                }
                handleFailure(exchange, e);
            }
        } finally {
            doneUoW(exchange);
            releaseExchange(exchange, false);
        }
        try {
            if (writeFailure && !asyncCompleted && !response.isCommitted()) {
                response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            }
        } catch (Exception e) {
            // ignore
        }
        if (failure != null && !asyncCompleted) {
            recordFailure(response, failure);
        }
    }

    private static void recordFailure(HttpServletResponse response, Throwable failure) {
        ObservedResponse observedResponse = WebUtils.getNativeResponse(response, ObservedResponse.class);
        // a route that writes to the response itself can fail because the client is gone
        if (observedResponse != null && !isAsyncRequestNotUsable(failure)) {
            observedResponse.recordFailure(failure);
        }
    }

    static boolean isAsyncRequestNotUsable(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if ("org.springframework.web.context.request.async.AsyncRequestNotUsableException"
                    .equals(t.getClass().getName())) {
                return true;
            }
        }
        return false;
    }

    private void handleFailure(Exchange exchange, Throwable failure) {
        getExceptionHandler().handleException(
                "Failed writing HTTP response url: " + getEndpoint().getPath() + " due to: " + failure.getMessage(),
                failure);
        if (handleWriteResponseError) {
            Exception existing = exchange.getException();
            if (existing != null) {
                failure.addSuppressed(existing);
            }
            exchange.setProperty(Exchange.EXCEPTION_CAUGHT, failure);
            exchange.setException(failure);
        }
    }

    /**
     * The response to a request that has an HTTP server observation. It records a failure on that observation, as Spring
     * MVC does for an exception that it turns into a 5xx response.
     */
    private static final class ObservedResponse extends HttpServletResponseWrapper {

        private final HttpServletRequest request;
        private final Object observation;

        private ObservedResponse(HttpServletRequest request, HttpServletResponse response, Object observation) {
            super(response);
            this.request = request;
            this.observation = observation;
        }

        /**
         * Returns the response itself when the request has no observation.
         */
        static HttpServletResponse of(HttpServletRequest request, HttpServletResponse response) {
            Object observation = currentObservation(request);
            return observation == null ? response : new ObservedResponse(request, response, observation);
        }

        /**
         * The observation filter reads the failure when the async request completes, so this must be called before the
         * future of the request completes.
         */
        void recordFailure(Throwable failure) {
            try {
                // after an async timeout, the container can already use the request object for another request
                if (getStatus() / 100 == 5 && currentObservation(request) == observation) {
                    ServerHttpObservationFilter.recordHandledException(request, failure);
                }
            } catch (Exception e) {
                // the container does not allow access to the request after an async timeout
                LOG.debug("Cannot record the failure on the HTTP server observation: {}", e.getMessage(), e);
            }
        }

        private static Object currentObservation(HttpServletRequest request) {
            return ServerHttpObservationFilter.findObservationContext(request).orElse(null);
        }
    }

    class SpringBootCookieHandler implements CookieHandler {

        private final HttpServletRequest request;
        private final HttpServletResponse response;

        public SpringBootCookieHandler(HttpServletRequest request, HttpServletResponse response) {
            this.request = request;
            this.response = response;
        }

        @Override
        public void addCookie(String cookieName, String cookieValue) {
            Cookie cookie = new Cookie(cookieName, cookieValue);
            cookie.setPath(cookieConfiguration.getCookiePath());
            cookie.setDomain(cookieConfiguration.getCookieDomain());
            cookie.setSecure(cookieConfiguration.isCookieSecure());
            cookie.setHttpOnly(cookieConfiguration.isCookieHttpOnly());
            cookie.setAttribute("SameSite", cookieConfiguration.getCookieSameSite().getValue());
            if (cookieConfiguration.getCookieMaxAge() != null) {
                cookie.setMaxAge(Math.toIntExact(cookieConfiguration.getCookieMaxAge()));
            }
            response.addCookie(cookie);
        }

        @Override
        public String removeCookie(String cookieName) {
            Cookie cookieToRemove = new Cookie(cookieName, "");
            cookieToRemove.setPath(cookieConfiguration.getCookiePath());
            // set max age to 0 to delete the cookie
            cookieToRemove.setMaxAge(0);
            response.addCookie(cookieToRemove);
            return getCookieValue(cookieName);
        }

        @Override
        public String getCookieValue(String cookieName) {
            Cookie[] cookie = request.getCookies();
            // ensure cookies are not null
            if (cookie != null) {
                for (Cookie c : cookie) {
                    if (c.getName().equals(cookieName)) {
                        return c.getValue();
                    }
                }
            }
            return null;
        }
    }
}


