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

import jakarta.activation.DataHandler;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.camel.Exchange;
import org.apache.camel.InvalidPayloadException;
import org.apache.camel.Message;
import org.apache.camel.NoTypeConversionAvailableException;
import org.apache.camel.RuntimeCamelException;
import org.apache.camel.StreamCache;
import org.apache.camel.TypeConverter;
import org.apache.camel.attachment.AttachmentHelper;
import org.apache.camel.attachment.AttachmentMessage;
import org.apache.camel.attachment.CamelFileDataSource;
import org.apache.camel.attachment.DefaultAttachmentMessage;
import org.apache.camel.component.platform.http.PlatformHttpEndpoint;
import org.apache.camel.converter.stream.CachedOutputStream;
import org.apache.camel.http.base.HttpHelper;
import org.apache.camel.http.common.DefaultHttpBinding;
import org.apache.camel.http.common.HttpConstants;
import org.apache.camel.support.ExchangeHelper;
import org.apache.camel.support.SynchronizationAdapter;
import org.apache.camel.util.FileUtil;
import org.apache.camel.util.IOHelper;
import org.apache.camel.util.URISupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.server.PathContainer;
import org.springframework.http.server.RequestPath;
import org.springframework.web.filter.FormContentFilter;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import org.springframework.web.multipart.support.StandardMultipartHttpServletRequest;
import org.springframework.web.util.ServletRequestPathUtils;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Serializable;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

public class SpringBootPlatformHttpBinding extends DefaultHttpBinding {
    private static final Logger LOG = LoggerFactory.getLogger(SpringBootPlatformHttpBinding.class);

    private boolean streaming;
    private boolean deleteUploadedFilesOnEnd = true;
    private static final String CONTENT_TYPE_FORM_URLENCODED = "application/x-www-form-urlencoded";
    // names instead of Camel's Method enum, as Spring MVC also maps methods that the enum does not have (QUERY)
    private static final List<String> METHODS_WITH_BODY_ALLOWED = List.of("POST", "PUT", "PATCH", "DELETE");
    private static final List<String> METHODS_WITH_REQUEST_ALREADY_READ = List.of("PUT", "PATCH", "DELETE");
    private static final FormReader FORM_READER = new FormReader();

    protected void populateRequestParameters(HttpServletRequest request, Message message) {
        super.populateRequestParameters(request, message);
        PlatformHttpEndpoint endpoint = (PlatformHttpEndpoint) message.getExchange().getFromEndpoint();
        String consumerPath = endpoint.getPath();
        if (consumerPath != null && consumerPath.startsWith("/")) {
            consumerPath = consumerPath.substring(1);
        }
        if (consumerPath == null || !useRestMatching(consumerPath)) {
            return;
        }
        String path = getMatchedPath(request);
        // skip leading slash
        if (path != null && path.startsWith("/")) {
            path = path.substring(1);
        }
        if (path != null) {
            HttpHelper.evalPlaceholders(message.getHeaders(), path, consumerPath);
        }
    }

    private boolean useRestMatching(String path) {
        return path.indexOf('{') > -1;
    }

    /**
     * The request path to evaluate the rest placeholders of the consumer path against.
     * <p/>
     * Spring matches the request against the {@link RequestPath} it parses from the request, whose segments are
     * percent-decoded and stripped of matrix parameters. Evaluating the placeholders against that same path makes the
     * headers agree with the path the request was actually matched on, and matches the decoded values the vertx engine
     * provides.
     * <p/>
     * The path is parsed again instead of reading the one Spring cached in the request, because the request is serviced
     * on another thread and the dispatch that cached it may already have removed it by then.
     *
     * @param  request the current request
     * @return         the path the placeholders are evaluated against
     */
    private String getMatchedPath(HttpServletRequest request) {
        try {
            // pathWithinApplication has the context-path (and any servlet path prefix) removed, which is the
            // same part getRawPath skips
            return toMatchedValue(ServletRequestPathUtils.parse(request).pathWithinApplication());
        } catch (Exception e) {
            LOG.debug("Cannot parse request path of {}, using the raw path instead", request.getRequestURI(), e);
            return getRawPath(request);
        }
    }

    private static String toMatchedValue(PathContainer path) {
        StringBuilder sb = new StringBuilder(path.value().length());
        for (PathContainer.Element element : path.elements()) {
            if (element instanceof PathContainer.PathSegment segment) {
                // the decoded segment, without its matrix parameters
                sb.append(segment.valueToMatch());
            } else {
                // separator
                sb.append(element.value());
            }
        }
        return sb.toString();
    }

    @Override
    protected void populateAttachments(HttpServletRequest request, Message message) {
        // check if there is multipart files, if so will put it into DataHandler
        if (request instanceof MultipartHttpServletRequest multipartHttpServletRequest) {
            File tmpFolder = (File) request.getServletContext().getAttribute(ServletContext.TEMPDIR);
            // several files can have the same field name, such as the files of <input type="file" multiple>
            List<MultipartFile> multipartFiles = multipartHttpServletRequest.getMultiFileMap().values().stream()
                    .flatMap(List::stream).toList();
            boolean isSingleAttachment = multipartFiles.size() == 1;
            int size = 0;
            AttachmentMessage am = new DefaultAttachmentMessage(message);
            // the uploads are copied out of the servlet container and are therefore owned by Camel, they are
            // deleted again when the exchange is done being routed (unless deleteUploadedFilesOnEnd is turned off)
            final List<Path> uploadedTmpFiles = new ArrayList<>();
            for (MultipartFile multipartFile : multipartFiles) {
                try {
                    String name = multipartFile.getName().replaceAll("[\n\r\t]", "_");
                    String fileName = multipartFile.getOriginalFilename();

                    // the whitelist is evaluated against the submitted file name - the value that is
                    // propagated downstream - and before the upload is written to the servlet temp
                    // directory, so a rejected file never reaches disk
                    if (!isFileNameExtAccepted(fileName)) {
                        LOG.debug(
                                "Cannot add file as attachment: {} because the file is not accepted according to fileNameExtWhitelist: {}",
                                name, getFileNameExtWhitelist());
                        continue;
                    }

                    Path uploadedTmpFile = Paths.get(tmpFolder.getPath(), UUID.randomUUID().toString());
                    multipartFile.transferTo(uploadedTmpFile);
                    uploadedTmpFiles.add(uploadedTmpFile);

                    File uploadedFile = uploadedTmpFile.toFile();
                    // a file input with no file chosen has an empty file name
                    String dataName = fileName != null && !fileName.isEmpty() ? fileName : name;
                    // the content type is detected from the field name, as the one of the file name can make
                    // DataHandler.getContent() decode the content
                    CamelFileDataSource dataSource = new CamelFileDataSource(uploadedFile, name) {
                        @Override
                        public String getName() {
                            return dataName;
                        }
                    };
                    am.addAttachment(AttachmentHelper.uniqueAttachmentName(am, name), new DataHandler(dataSource));
                    size++;

                    // populate body in case there is only one attachment
                    if (isSingleAttachment) {
                        message.setHeader(Exchange.FILE_PATH, uploadedFile.getAbsolutePath());
                        message.setHeader(Exchange.FILE_LENGTH, multipartFile.getSize());
                        // FILE_NAME is a Camel control header consumed by file/ftp producers; the raw
                        // client-supplied multipart filename may contain path segments, so reduce it to a
                        // leaf name (CAMEL-24293)
                        message.setHeader(Exchange.FILE_NAME, FileUtil.stripPath(fileName));
                        if (multipartFile.getContentType() != null) {
                            message.setHeader(Exchange.FILE_CONTENT_TYPE, multipartFile.getContentType());
                        }
                        message.setBody(uploadedTmpFile);
                    }
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }
            message.setHeader(Exchange.ATTACHMENTS_SIZE, size);

            if (deleteUploadedFilesOnEnd && !uploadedTmpFiles.isEmpty()) {
                registerUploadedFilesCleanup(message, uploadedTmpFiles);
            }
        }
    }

    /**
     * Deletes the temporary copies of the uploaded files when the exchange is done being routed.
     * <p/>
     * The attachment {@code DataSource} and, for a single upload, the message body point at those
     * files for as long as the exchange is being routed, so the files can only be deleted on completion.
     */
    private void registerUploadedFilesCleanup(Message message, List<Path> uploadedTmpFiles) {
        Exchange exchange = message.getExchange();
        if (exchange == null) {
            LOG.debug("Cannot delete uploaded temporary files as the message is not associated with an exchange");
            return;
        }
        exchange.getExchangeExtension().addOnCompletion(new SynchronizationAdapter() {
            @Override
            public void onDone(Exchange doneExchange) {
                for (Path uploadedTmpFile : uploadedTmpFiles) {
                    try {
                        if (Files.deleteIfExists(uploadedTmpFile)) {
                            LOG.trace("Deleted uploaded temporary file: {}", uploadedTmpFile);
                        }
                    } catch (IOException e) {
                        LOG.debug("Cannot delete uploaded temporary file: {} due to: {}. This exception is ignored.",
                                uploadedTmpFile, e.getMessage(), e);
                    }
                }
            }
        });
    }

    /**
     * Whether the submitted file name is accepted according to the configured {@code fileNameExtWhitelist}.
     * <p/>
     * The whitelist is a comma separated list of extensions, or {@code *} to accept every file. When a whitelist is
     * configured, a file name that carries no extension is not accepted.
     *
     * @param  fileName the submitted file name, as sent by the client
     * @return          <tt>true</tt> if the file may be added as an attachment
     */
    private boolean isFileNameExtAccepted(String fileName) {
        final String whitelist = getFileNameExtWhitelist();
        if (whitelist == null) {
            return true;
        }
        final String trimmedWhitelist = whitelist.trim();
        if ("*".equals(trimmedWhitelist)) {
            return true;
        }
        // keep the multi-extension semantics of FileUtil.onlyExt so a whitelist such as "tar.gz" works
        final String ext = FileUtil.onlyExt(fileName);
        if (ext == null) {
            return false;
        }
        final String candidate = ext.toLowerCase(Locale.US);
        for (String allowed : trimmedWhitelist.split(",")) {
            if (candidate.equals(allowed.trim().toLowerCase(Locale.US))) {
                return true;
            }
        }
        return false;
    }

    public void setStreaming(boolean streaming) {
        this.streaming = streaming;
    }

    public boolean isDeleteUploadedFilesOnEnd() {
        return deleteUploadedFilesOnEnd;
    }

    /**
     * Whether the temporary copies of multipart file uploads are deleted when the exchange is done being routed.
     */
    public void setDeleteUploadedFilesOnEnd(boolean deleteUploadedFilesOnEnd) {
        this.deleteUploadedFilesOnEnd = deleteUploadedFilesOnEnd;
    }

    public Object parseBody(HttpServletRequest request, Message message) throws IOException {
        if (request instanceof StandardMultipartHttpServletRequest ||
                // In case of Spring FormContentFilter
                requestAlreadyRead(request) ||
                // read in readRequest
                isQueryForm(request) && isPopulateBodyWithForm(message)) {
            return null;
        }

        int len = request.getContentLength();
        if (len == 0) {
            return null;
        }

        Object body = readRequestBody(request, message, len);
        // a form of a QUERY is still there only when FormContentFilter is disabled
        return isQueryForm(request) && isEmpty(body) ? null : body;
    }

    private Object readRequestBody(HttpServletRequest request, Message message, int len) throws IOException {
        if (streaming) {
            // use CachedOutputStream for disk-spoolable large payload support (like Vert.x streaming)
            return super.parseBody(request, message);
        } else {
            // read entire body into byte[] for fast in-memory access (like Vert.x Buffer)
            if (len > 0) {
                // known content-length: single allocation, no internal array copies
                return request.getInputStream().readNBytes(len);
            }
            // unknown content-length (-1): fall back to incremental read
            byte[] body = request.getInputStream().readAllBytes();
            return body.length == 0 ? null : body;
        }
    }

    @Override
    public void readRequest(HttpServletRequest request, Message message) {
        if (isQueryForm(request) && isPopulateBodyWithForm(message)) {
            // like a PUT or a PATCH: the fields of the form are in the parameterMap
            HttpServletRequest form = FORM_READER.read(request);
            super.readRequest(form, message);
            message.setBody(form.getParameterMap());
        } else {
            super.readRequest(request, message);
            populateMultiFormData(request, message);
        }
    }

    private static boolean isPopulateBodyWithForm(Message message) {
        return ((PlatformHttpEndpoint) message.getExchange().getFromEndpoint()).isPopulateBodyWithForm();
    }

    private static void populateMultiFormData(HttpServletRequest request, Message message) {
        if (isPopulateBodyWithForm(message) &&
                METHODS_WITH_BODY_ALLOWED.contains(request.getMethod()) &&
                (message.getBody() instanceof StreamCache || message.getBody() instanceof byte[] ||
                        (message.getBody() == null && !"POST".equals(request.getMethod()))) &&
                isForm(request)) {
            // FormContentFilter is NOT executed for POST requests
            if ("POST".equals(request.getMethod())) {
                String body = message.getBody(String.class);
                try {
                    message.setBody(URISupport.parseQuery(body));
                } catch (URISyntaxException e) {
                    LOG.error("Cannot parse body: {}", body, e);
                    throw new RuntimeCamelException(e);
                }
            } else {
                // FormContentFilter is executed, the request.getReader is already read
                // and the parameters can be found in the parameterMap
                message.setBody(request.getParameterMap());
            }
        }
    }

    private static boolean requestAlreadyRead(HttpServletRequest request) {
        return isForm(request) && METHODS_WITH_REQUEST_ALREADY_READ.contains(request.getMethod());
    }

    private static boolean isQueryForm(HttpServletRequest request) {
        if (!"QUERY".equals(request.getMethod())) {
            return false;
        }
        try {
            // the same check as in FormContentFilter
            return MediaType.APPLICATION_FORM_URLENCODED.includes(MediaType.parseMediaType(request.getContentType()));
        } catch (InvalidMediaTypeException e) {
            return false;
        }
    }

    private static boolean isForm(HttpServletRequest request) {
        return request.getContentType() != null && request.getContentType().contains(CONTENT_TYPE_FORM_URLENCODED);
    }

    private static boolean isEmpty(Object body) {
        return body instanceof byte[] bytes && bytes.length == 0
                || body instanceof StreamCache cache && cache.length() == 0;
    }

    @Override
    protected void doWriteDirectResponse(Message message, HttpServletResponse response, Exchange exchange) throws IOException {
        // if content type is serialized Java object, then serialize and write it to the response
        String contentType = message.getHeader(Exchange.CONTENT_TYPE, String.class);
        if (HttpConstants.CONTENT_TYPE_JAVA_SERIALIZED_OBJECT.equals(contentType)) {
            if (!isAllowJavaSerializedObject() && !isTransferException()) {
                throw new RuntimeCamelException(
                        "Content-type " + HttpConstants.CONTENT_TYPE_JAVA_SERIALIZED_OBJECT + " is not allowed");
            }
            try {
                Object object = message.getMandatoryBody(Serializable.class);
                org.apache.camel.http.common.HttpHelper.writeObjectToServletResponse(response, object);
                return;
            } catch (InvalidPayloadException e) {
                throw new IOException(e);
            }
        }

        // prefer streaming
        InputStream is = null;
        if (checkChunked(message, exchange)) {
            is = message.getBody(InputStream.class);
        } else if (!isText(contentType)) {
            // try to use input stream first, so we can copy directly
            is = exchange.getContext().getTypeConverter().tryConvertTo(InputStream.class, message.getBody());
        }

        if (is != null) {
            ServletOutputStream os = response.getOutputStream();
            if (!checkChunked(message, exchange)) {
                CachedOutputStream stream = new CachedOutputStream(exchange);
                try {
                    // copy directly from input stream to the cached output stream to get the content length
                    int len = copyStream(is, stream, response.getBufferSize());
                    // we need to setup the length if message is not chunked
                    response.setContentLength(len);
                    OutputStream current = stream.getCurrentStream();
                    if (current instanceof ByteArrayOutputStream bos) {
                        if (LOG.isDebugEnabled()) {
                            LOG.debug("Streaming (direct) response in non-chunked mode with content-length {}", len);
                        }
                        bos.writeTo(os);
                    } else {
                        if (LOG.isDebugEnabled()) {
                            LOG.debug("Streaming response in non-chunked mode with content-length {} and buffer size: {}",
                                    len, len);
                        }
                        copyStream(stream.getInputStream(), os, len);
                    }
                } finally {
                    IOHelper.close(is, os);
                    stream.close();
                }
            } else {
                if (LOG.isDebugEnabled()) {
                    LOG.debug("Streaming response in chunked mode with buffer size {}", response.getBufferSize());
                }
                copyStream(is, os, response.getBufferSize());
            }
        } else {
            Object body = message.getBody();
            if (body instanceof String) {
                String data = message.getBody(String.class);
                if (data != null) {
                    // set content length and encoding before we write data
                    String charset = ExchangeHelper.getCharsetName(exchange, true);
                    int len = data.getBytes(charset).length;
                    response.setCharacterEncoding(charset);
                    response.setContentLength(len);
                    if (LOG.isDebugEnabled()) {
                        LOG.debug("Writing response in non-chunked mode as plain text with content-length {} and buffer size: {}",
                                len, response.getBufferSize());
                    }
                    try {
                        response.getWriter().print(data);
                    } finally {
                        response.getWriter().flush();
                    }
                }
            } else if (body instanceof InputStream bodyIS) {
                bodyIS.transferTo(response.getOutputStream());
            } else {
                final TypeConverter tc = exchange.getContext().getTypeConverter();
                // try to convert to ByteBuffer for performance reasons
                final ByteBuffer bb = tc.tryConvertTo(ByteBuffer.class, exchange, body);
                if (bb != null) {
                    writeByteBuffer(response, bb);
                } else {
                    try {
                        final InputStream bodyIS = tc.mandatoryConvertTo(InputStream.class, exchange, body);
                        bodyIS.transferTo(response.getOutputStream());
                    } catch (NoTypeConversionAvailableException e) {
                        throw new IOException(e);
                    }
                }
            }
        }
    }

    private static void writeByteBuffer(HttpServletResponse response, ByteBuffer bb) throws IOException {
        // only write the remaining window of the buffer, the backing array may be
        // larger (sliced or partially consumed buffer) or absent (direct buffer)
        if (bb.hasArray()) {
            response.getOutputStream().write(bb.array(), bb.arrayOffset() + bb.position(), bb.remaining());
        } else {
            byte[] bytes = new byte[bb.remaining()];
            bb.duplicate().get(bytes);
            response.getOutputStream().write(bytes);
        }
    }

    @Override
    protected String getRawPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String contextPath = request.getContextPath() == null ? "" : request.getContextPath();
        if (contextPath.isEmpty() || contextPath.equals("/")) {
            return uri;
        }
        // skip context-path
        return uri.substring(contextPath.length());
    }

    /**
     * Reads a form as Spring's FormContentFilter does, which can be disabled in the application. A form that the filter
     * has already read is left as it is.
     */
    private static class FormReader extends FormContentFilter {

        /**
         * @return the request with the fields of the form as parameters
         */
        HttpServletRequest read(HttpServletRequest request) {
            AtomicReference<HttpServletRequest> answer = new AtomicReference<>();
            try {
                // the filter only passes the response on to the chain
                doFilterInternal(request, null, (req, res) -> answer.set((HttpServletRequest) req));
            } catch (IOException | ServletException e) {
                throw new RuntimeCamelException("Cannot read the form of the request", e);
            }
            return answer.get();
        }
    }
}
