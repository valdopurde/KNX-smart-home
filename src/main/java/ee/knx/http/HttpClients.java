package ee.knx.http;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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

    public static String normalizeBaseUrl(String baseUrl, String defaultUrl) {
        String raw = (baseUrl == null || baseUrl.isBlank()) ? defaultUrl : baseUrl.trim();
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Base URL must not be blank");
        }
        return raw.replaceAll("/+$", "");
    }

    public static BoundedResponse sendBounded(
            HttpClient http, HttpRequest req, int maxBytes, String context
    ) throws IOException, InterruptedException {
        HttpResponse<InputStream> resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = resp.body()) {
            if (in == null) {
                return new BoundedResponse(resp.statusCode(), "");
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(4096, maxBytes));
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = in.read(buf)) >= 0) {
                total += n;
                if (total > maxBytes) {
                    throw new IOException(context + " response exceeded " + maxBytes + " bytes");
                }
                baos.write(buf, 0, n);
            }
            return new BoundedResponse(resp.statusCode(), baos.toString(StandardCharsets.UTF_8));
        }
    }
}
