package ee.knx.web;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpPrincipal;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * In-memory {@link HttpExchange} implementation for driving {@link WebServer#dispatch(HttpExchange)}
 * directly in unit/integration tests without binding any TCP sockets.
 */
final class InMemoryHttpExchange extends HttpExchange {

    private final String method;
    private final URI uri;
    private final Headers requestHeaders = new Headers();
    private final Headers responseHeaders = new Headers();
    private final InputStream requestBody;
    private final OutputStream responseBody;
    private final ByteArrayOutputStream bufferedResponseBody;
    private final Map<String, Object> attributes = new HashMap<>();
    private final CountDownLatch headersSent = new CountDownLatch(1);

    private volatile int statusCode = -1;

    private InMemoryHttpExchange(
            String method,
            URI uri,
            Map<String, String> headers,
            byte[] reqBody,
            OutputStream streamingOut
    ) {
        this.method = method;
        this.uri = uri;
        if (headers != null) {
            headers.forEach(this.requestHeaders::set);
        }
        this.requestBody = new ByteArrayInputStream(reqBody != null ? reqBody : new byte[0]);
        if (streamingOut != null) {
            this.responseBody = streamingOut;
            this.bufferedResponseBody = null;
        } else {
            this.bufferedResponseBody = new ByteArrayOutputStream();
            this.responseBody = this.bufferedResponseBody;
        }
    }

    static InMemoryHttpExchange buffered(String method, String rawUri, Map<String, String> headers, String body) {
        byte[] bytes = body != null ? body.getBytes(StandardCharsets.UTF_8) : new byte[0];
        return new InMemoryHttpExchange(method, URI.create(rawUri), headers, bytes, null);
    }

    static InMemoryHttpExchange streaming(String method, String rawUri, OutputStream streamingOut) {
        return new InMemoryHttpExchange(method, URI.create(rawUri), Map.of(), new byte[0], streamingOut);
    }

    boolean awaitHeadersSent(long timeoutMs) throws InterruptedException {
        return headersSent.await(timeoutMs, TimeUnit.MILLISECONDS);
    }

    String responseBodyString() {
        if (bufferedResponseBody == null) {
            return "";
        }
        return bufferedResponseBody.toString(StandardCharsets.UTF_8);
    }

    byte[] responseBodyBytes() {
        if (bufferedResponseBody == null) {
            return new byte[0];
        }
        return bufferedResponseBody.toByteArray();
    }

    @Override
    public Headers getRequestHeaders() {
        return requestHeaders;
    }

    @Override
    public Headers getResponseHeaders() {
        return responseHeaders;
    }

    @Override
    public URI getRequestURI() {
        return uri;
    }

    @Override
    public String getRequestMethod() {
        return method;
    }

    @Override
    public HttpContext getHttpContext() {
        return null;
    }

    @Override
    public void close() {
        try {
            responseBody.close();
        } catch (IOException ignored) {
        }
    }

    @Override
    public InputStream getRequestBody() {
        return requestBody;
    }

    @Override
    public OutputStream getResponseBody() {
        return responseBody;
    }

    @Override
    public void sendResponseHeaders(int rCode, long responseLength) {
        this.statusCode = rCode;
        headersSent.countDown();
    }

    @Override
    public InetSocketAddress getRemoteAddress() {
        return InetSocketAddress.createUnresolved("127.0.0.1", 0);
    }

    @Override
    public int getResponseCode() {
        return statusCode;
    }

    @Override
    public InetSocketAddress getLocalAddress() {
        return InetSocketAddress.createUnresolved("127.0.0.1", 0);
    }

    @Override
    public String getProtocol() {
        return "HTTP/1.1";
    }

    @Override
    public Object getAttribute(String name) {
        return attributes.get(name);
    }

    @Override
    public void setAttribute(String name, Object value) {
        attributes.put(name, value);
    }

    @Override
    public void setStreams(InputStream i, OutputStream o) {
        // Not used by WebServer handlers.
    }

    @Override
    public HttpPrincipal getPrincipal() {
        return null;
    }
}
