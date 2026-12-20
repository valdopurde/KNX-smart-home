package ee.knx.shelly;

import ee.knx.http.HttpClients;
import ee.knx.json.Json;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Zero-dependency HTTP RPC client for Shelly Plug S Gen3 ({@code GET /rpc/Switch.GetStatus?id=0}).
 */
public final class ShellyPlugClient implements SmartPlugClient {

    public static final String DEFAULT_BASE_URL = "http://192.168.0.190";
    private static final String SWITCH_STATUS_PATH = "/rpc/Switch.GetStatus?id=0";
    private static final int MAX_RESPONSE_BYTES = 64 * 1024;

    private final String baseUrl;
    private final URI statusUri;
    private final HttpClient http;
    private final boolean ownsHttpClient;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public ShellyPlugClient(@Nullable String baseUrl) {
        this(baseUrl, null);
    }

    public ShellyPlugClient(@Nullable String baseUrl, @Nullable HttpClient sharedHttp) {
        this.baseUrl = HttpClients.normalizeBaseUrl(baseUrl, DEFAULT_BASE_URL);
        this.statusUri = URI.create(this.baseUrl + SWITCH_STATUS_PATH);
        this.ownsHttpClient = (sharedHttp == null);
        this.http = sharedHttp != null
                ? sharedHttp
                : HttpClients.createBoundedClient(Duration.ofSeconds(4));
    }

    @Override
    public PlugStatus readStatus() throws IOException {
        if (closed.get()) {
            throw new IOException("Shelly plug client is closed");
        }
        HttpRequest req = HttpRequest.newBuilder(statusUri)
                .timeout(Duration.ofSeconds(5))
                .header("Accept", "application/json")
                .GET()
                .build();
        try {
            HttpClients.BoundedResponse resp = HttpClients.sendBounded(
                    http, req, MAX_RESPONSE_BYTES, "Shelly plug GET " + SWITCH_STATUS_PATH);
            if (resp.statusCode() != 200) {
                throw new IOException("Shelly plug HTTP " + resp.statusCode() + " from " + statusUri);
            }
            Map<String, @Nullable Object> obj = Json.parseObject(resp.body());
            Boolean output = Json.asBoolean(obj.get("output"));
            Double apower = Json.asDouble(obj.get("apower"));
            if (apower == null || !Double.isFinite(apower)) {
                throw new IOException("Shelly response missing finite numeric 'apower' field");
            }
            return new PlugStatus(output == null || output, apower);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while polling Shelly plug", ie);
        } catch (IllegalArgumentException parseEx) {
            throw new IOException("Invalid JSON from Shelly plug: " + parseEx.getMessage(), parseEx);
        }
    }

    @Override
    public String baseUrl() {
        return baseUrl;
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true) && ownsHttpClient) {
            HttpClients.close(http);
        }
    }
}
