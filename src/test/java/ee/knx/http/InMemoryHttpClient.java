package ee.knx.http;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * In-memory {@link HttpClient} test double that dispatches requests directly to a handler
 * without opening any network sockets, while still exercising {@link HttpResponse.BodyHandler}
 * and {@link HttpResponse.BodySubscriber} streaming (including bounded response limits).
 */
public final class InMemoryHttpClient extends HttpClient {

    private static final int CHUNK_SIZE = 16 * 1024;

    @FunctionalInterface
    public interface Handler {
        StubResponse handle(StubRequest request) throws IOException;
    }

    public record StubRequest(String method, URI uri, HttpHeaders headers, String body) {
        public String header(String name) {
            return headers.firstValue(name).orElse(null);
        }
    }

    public record StubResponse(int statusCode, String body, Map<String, List<String>> headers) {
        public static StubResponse json(int statusCode, String body) {
            return new StubResponse(statusCode, body != null ? body : "",
                    Map.of("Content-Type", List.of("application/json")));
        }
    }

    private final Handler handler;

    public InMemoryHttpClient(Handler handler) {
        this.handler = handler;
    }

    @Override
    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler)
            throws IOException, InterruptedException {
        String reqBody = readRequestBody(request);
        StubResponse stub = handler.handle(new StubRequest(
                request.method(), request.uri(), request.headers(), reqBody));
        HttpHeaders respHeaders = HttpHeaders.of(stub.headers(), (k, v) -> true);
        HttpResponse.ResponseInfo info = new HttpResponse.ResponseInfo() {
            @Override
            public int statusCode() {
                return stub.statusCode();
            }

            @Override
            public HttpHeaders headers() {
                return respHeaders;
            }

            @Override
            public Version version() {
                return Version.HTTP_1_1;
            }
        };

        HttpResponse.BodySubscriber<T> subscriber = responseBodyHandler.apply(info);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        subscriber.onSubscribe(new Flow.Subscription() {
            @Override
            public void request(long n) {
                // Push model: chunks are delivered immediately below.
            }

            @Override
            public void cancel() {
                cancelled.set(true);
            }
        });

        byte[] respBytes = stub.body().getBytes(StandardCharsets.UTF_8);
        if (respBytes.length > 0) {
            for (int off = 0; off < respBytes.length && !cancelled.get(); off += CHUNK_SIZE) {
                int len = Math.min(CHUNK_SIZE, respBytes.length - off);
                subscriber.onNext(List.of(ByteBuffer.wrap(respBytes, off, len).slice()));
            }
        }
        if (!cancelled.get()) {
            subscriber.onComplete();
        }

        T body;
        try {
            body = subscriber.getBody().toCompletableFuture().get();
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof IOException ioe) {
                throw ioe;
            }
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new IOException("Response body read failed", cause);
        }

        return new StubHttpResponse<>(stub.statusCode(), request, respHeaders, body);
    }

    private static String readRequestBody(HttpRequest request) throws IOException, InterruptedException {
        Optional<HttpRequest.BodyPublisher> publisherOpt = request.bodyPublisher();
        if (publisherOpt.isEmpty()) {
            return "";
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        CompletableFuture<byte[]> done = new CompletableFuture<>();
        publisherOpt.get().subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer item) {
                byte[] chunk = new byte[item.remaining()];
                item.get(chunk);
                baos.write(chunk, 0, chunk.length);
            }

            @Override
            public void onError(Throwable throwable) {
                done.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                done.complete(baos.toByteArray());
            }
        });
        try {
            return new String(done.get(), StandardCharsets.UTF_8);
        } catch (ExecutionException ee) {
            throw new IOException("Failed to read request body", ee.getCause());
        }
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
            HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler) {
        try {
            return CompletableFuture.completedFuture(send(request, responseBodyHandler));
        } catch (Exception ex) {
            return CompletableFuture.failedFuture(ex);
        }
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
            HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler,
            HttpResponse.PushPromiseHandler<T> pushPromiseHandler) {
        return sendAsync(request, responseBodyHandler);
    }

    @Override
    public Optional<CookieHandler> cookieHandler() {
        return Optional.empty();
    }

    @Override
    public Optional<Duration> connectTimeout() {
        return Optional.empty();
    }

    @Override
    public Redirect followRedirects() {
        return Redirect.NEVER;
    }

    @Override
    public Optional<ProxySelector> proxy() {
        return Optional.empty();
    }

    @Override
    public SSLContext sslContext() {
        return null;
    }

    @Override
    public SSLParameters sslParameters() {
        return new SSLParameters();
    }

    @Override
    public Optional<Authenticator> authenticator() {
        return Optional.empty();
    }

    @Override
    public Version version() {
        return Version.HTTP_1_1;
    }

    @Override
    public Optional<Executor> executor() {
        return Optional.empty();
    }

    private record StubHttpResponse<T>(
            int statusCode,
            HttpRequest request,
            HttpHeaders headers,
            T body
    ) implements HttpResponse<T> {
        @Override
        public Optional<HttpResponse<T>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public Optional<SSLSession> sslSession() {
            return Optional.empty();
        }

        @Override
        public URI uri() {
            return request.uri();
        }

        @Override
        public Version version() {
            return Version.HTTP_1_1;
        }
    }
}
