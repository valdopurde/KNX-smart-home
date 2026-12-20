package ee.knx.http;

import org.jspecify.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shared HTTP client factory and bounded UTF-8 response reader sized for low-memory hosts (Raspberry Pi 3 B).
 */
public final class HttpClients {

    private static final AtomicInteger THREAD_SEQ = new AtomicInteger(1);

    public record BoundedResponse(int statusCode, String body) {}

    private HttpClients() {}

    /**
     * Creates an HTTP/1.1 {@link HttpClient} backed by a small bounded daemon thread pool (max 2 threads,
     * idle threads expire after 30s) instead of the JDK's unbounded cached thread pool.
     */
    public static HttpClient createBoundedClient(Duration connectTimeout) {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                2, 2, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r, "knx-http-" + THREAD_SEQ.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                }
        );
        executor.allowCoreThreadTimeOut(true);
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(connectTimeout)
                .executor(executor)
                .build();
    }

    public static String normalizeBaseUrl(@Nullable String baseUrl, @Nullable String defaultUrl) {
        String raw = (baseUrl == null || baseUrl.isBlank()) ? defaultUrl : baseUrl.trim();
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Base URL must not be blank");
        }
        return raw.replaceAll("/+$", "");
    }

    public static BoundedResponse sendBounded(
            HttpClient http, HttpRequest req, int maxBytes, String context
    ) throws IOException, InterruptedException {
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("maxBytes must be positive: " + maxBytes);
        }
        HttpResponse<byte[]> resp = http.send(req, info -> new BoundedBytesSubscriber(maxBytes, context));
        byte[] bytes = resp.body();
        String body = bytes != null ? new String(bytes, StandardCharsets.UTF_8) : "";
        return new BoundedResponse(resp.statusCode(), body);
    }

    /**
     * Closes an {@link HttpClient} and shuts down its custom executor if present
     * (JDK {@code HttpClient.close()} only shuts down its default executor).
     */
    public static void close(@Nullable HttpClient client) {
        if (client == null) {
            return;
        }
        try {
            client.close();
        } finally {
            client.executor().ifPresent(ex -> {
                if (ex instanceof ExecutorService es) {
                    es.shutdown();
                }
            });
        }
    }

    private static final class BoundedBytesSubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final int maxBytes;
        private final String context;
        private final CompletableFuture<byte[]> future = new CompletableFuture<>();
        private final ByteArrayOutputStream baos = new ByteArrayOutputStream(1024);
        private Flow.@Nullable Subscription subscription;
        private int total;
        private boolean failed;

        private BoundedBytesSubscriber(int maxBytes, String context) {
            this.maxBytes = maxBytes;
            this.context = context;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (failed) {
                return;
            }
            for (ByteBuffer buf : items) {
                int remaining = buf.remaining();
                if (remaining == 0) {
                    continue;
                }
                if (total + remaining > maxBytes || remaining > maxBytes - total) {
                    failed = true;
                    if (subscription != null) {
                        subscription.cancel();
                    }
                    future.completeExceptionally(new IOException(context + " response exceeded " + maxBytes + " bytes"));
                    return;
                }
                total += remaining;
                byte[] chunk = new byte[remaining];
                buf.get(chunk);
                baos.write(chunk, 0, remaining);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            if (!failed) {
                failed = true;
                future.completeExceptionally(throwable);
            }
        }

        @Override
        public void onComplete() {
            if (!failed) {
                future.complete(baos.toByteArray());
            }
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return future;
        }
    }
}
