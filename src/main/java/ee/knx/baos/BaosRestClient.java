package ee.knx.baos;

import ee.knx.http.HttpClients;
import ee.knx.json.Json;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

/**
 * Minimal Java 21 HTTP client for the Weinzierl KNX IP BAOS 777 REST API (/rest/).
 * Reads credentials from secret.json and automatically manages session tokens.
 */
public final class BaosRestClient implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(BaosRestClient.class.getName());
    private static final int MAX_RESPONSE_BYTES = 256 * 1024;
    private static final int MAX_ERROR_BODY_CHARS = 512;

    public record DeviceInfo(
            @Nullable String name,
            @Nullable String buildVersion,
            @Nullable String systemTime,
            @Nullable String timeMode,
            @Nullable String timezone,
            @Nullable Boolean busConnected,
            @Nullable Integer configuredDatapoints,
            @Nullable Integer maxDatapoints
    ) {}

    public record BaosDatapoint(
            int id,
            @Nullable String datapointType,
            List<String> addresses,
            boolean writableHint
    ) {}

    public record BaosTimer(
            int id,
            String description,
            boolean enabled,
            String triggerType,
            String schedule,
            List<String> daysOfWeek,
            @Nullable Integer hour,
            @Nullable Integer minute,
            @Nullable Integer second,
            @Nullable String startDate,
            @Nullable Integer targetDpId,
            @Nullable Object targetValue,
            @Nullable Map<String, @Nullable Object> rawConfiguration
    ) {}

    public record RoomGroup(int id, String name, @Nullable Integer parentId) {}

    public record StructuredView(
            @Nullable String apartmentName,
            List<RoomGroup> groups,
            Map<String, String> roomDisplayNames
    ) {}

    private final String baseUrl;
    private final Path secretFile;
    private final HttpClient http;
    private final boolean ownsHttpClient;
    private final Object authLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicReference<@Nullable String> token = new AtomicReference<>();

    private @Nullable CompletableFuture<String> inFlightLogin;
    private volatile @Nullable String lastError;
    private volatile boolean connected;

    public BaosRestClient(String baseUrl, Path secretFile) {
        this(baseUrl, secretFile, null);
    }

    public BaosRestClient(String baseUrl, Path secretFile, @Nullable HttpClient sharedHttp) {
        this.baseUrl = HttpClients.normalizeBaseUrl(baseUrl, null);
        this.secretFile = secretFile;
        this.ownsHttpClient = (sharedHttp == null);
        this.http = sharedHttp != null
                ? sharedHttp
                : HttpClients.createBoundedClient(Duration.ofSeconds(5));
    }

    public boolean isConnected() {
        return connected;
    }

    public @Nullable String lastError() {
        return lastError;
    }

    public String baseUrl() {
        return baseUrl;
    }

    public Map<Integer, BaosDatapoint> discoverDatapoints() throws IOException {
        Map<String, @Nullable Object> descResp = getJson("/rest/datapoints/descriptions");
        Map<String, @Nullable Object> addrResp = getJson("/rest/datapoints/addresses");

        Map<Integer, List<String>> addrMap = new LinkedHashMap<>();
        List<@Nullable Object> addrList = Json.asList(addrResp.get("datapoints_addresses"));
        if (addrList != null) {
            for (Object item : addrList) {
                Map<String, @Nullable Object> m = Json.asObject(item);
                if (m == null) continue;
                Integer id = BaosTimerCodec.safeInt(m.get("id"));
                List<@Nullable Object> addrs = Json.asList(m.get("addresses"));
                if (id != null) {
                    List<String> gaList = new ArrayList<>();
                    if (addrs != null) {
                        for (Object a : addrs) {
                            if (a != null) gaList.add(a.toString());
                        }
                    }
                    addrMap.put(id, gaList);
                }
            }
        }

        Map<Integer, BaosDatapoint> result = new LinkedHashMap<>();
        List<@Nullable Object> descList = Json.asList(descResp.get("datapoints_descriptions"));
        if (descList != null) {
            for (Object item : descList) {
                Map<String, @Nullable Object> m = Json.asObject(item);
                if (m == null) continue;
                Integer id = BaosTimerCodec.safeInt(m.get("id"));
                if (id == null) continue;
                String dpt = Json.asString(m.get("datapoint_type"));
                result.put(id, new BaosDatapoint(id, dpt, addrMap.getOrDefault(id, List.of()), inferWritable(m)));
            }
        }
        return result;
    }

    public StructuredView discoverStructuredView() throws IOException {
        Map<String, @Nullable Object> roomsResp = getJson("/rest/structured/views/rooms");
        Map<String, @Nullable Object> functionsResp = null;
        try {
            functionsResp = request("GET", "/rest/structured/functions", null);
        } catch (IOException ignored) {
        }
        return BaosStructuredViewParser.extract(roomsResp, functionsResp);
    }

    private static boolean inferWritable(Map<String, @Nullable Object> desc) {
        Object flagsObj = desc.get("communication_flags");
        if (flagsObj == null) flagsObj = desc.get("flags");
        Map<String, @Nullable Object> flags = Json.asObject(flagsObj);
        if (flags != null) {
            if (Boolean.TRUE.equals(BaosTimerCodec.safeBoolean(flags.get("is_transmit")))) {
                return true;
            }
            if (Boolean.TRUE.equals(BaosTimerCodec.safeBoolean(flags.get("transmit")))) {
                return true;
            }
        }
        return false;
    }

    public Map<Integer, @Nullable Object> readAllValues() throws IOException {
        Map<String, @Nullable Object> resp = getJson("/rest/datapoints/values");
        Map<Integer, @Nullable Object> values = new LinkedHashMap<>();
        List<@Nullable Object> list = Json.asList(resp.get("datapoints_values"));
        if (list != null) {
            for (Object item : list) {
                Map<String, @Nullable Object> m = Json.asObject(item);
                if (m == null) continue;
                Integer id = BaosTimerCodec.safeInt(m.get("id"));
                if (id != null) {
                    values.put(id, m.get("value"));
                }
            }
        }
        return values;
    }

    public void writeDatapoint(int dpId, Object value) throws IOException {
        LOG.info("BAOS REST WRITE DP " + dpId + " = " + value);
        Map<String, Object> dpEntry = new LinkedHashMap<>();
        dpEntry.put("id", dpId);
        dpEntry.put("value", value);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("datapoints_values", List.of(dpEntry));
        payload.put("command", 3); // SetValue & SendOnBus
        putJson("/rest/datapoints/values", payload);
    }

    public DeviceInfo getDeviceInfo() throws IOException {
        Map<String, @Nullable Object> devResp = getJson("/rest/device");
        Map<String, @Nullable Object> dev = Json.asObject(devResp.get("device"));
        Map<String, @Nullable Object> dt = getJson("/rest/device/datetime");
        Map<String, @Nullable Object> serverResp = getJson("/rest/serveritems/values");

        Boolean busConnected = null;
        Integer configuredDps = null;
        Integer maxDps = null;
        List<@Nullable Object> items = Json.asList(serverResp.get("serveritems_values"));
        if (items != null) {
            for (Object o : items) {
                Map<String, @Nullable Object> m = Json.asObject(o);
                if (m == null) continue;
                String name = Json.asString(m.get("name"));
                if ("BusConnectionState".equals(name)) {
                    busConnected = BaosTimerCodec.safeBoolean(m.get("value"));
                } else if ("ConfiguredDatapoints".equals(name)) {
                    configuredDps = BaosTimerCodec.safeInt(m.get("value"));
                } else if ("MaxDatapoints".equals(name)) {
                    maxDps = BaosTimerCodec.safeInt(m.get("value"));
                }
            }
        }

        return new DeviceInfo(
                dev != null ? Json.asString(dev.get("name")) : null,
                dev != null ? Json.asString(dev.get("build_version")) : null,
                Json.asString(dt.get("system_time")),
                Json.asString(dt.get("mode")),
                Json.asString(dt.get("timezone")),
                busConnected,
                configuredDps,
                maxDps
        );
    }

    public List<BaosTimer> getTimers() throws IOException {
        Map<String, @Nullable Object> resp = getJson("/rest/timers");
        List<@Nullable Object> rawTimers = Json.asList(resp.get("timers"));
        List<BaosTimer> timers = new ArrayList<>();
        if (rawTimers == null) {
            return timers;
        }
        for (Object item : rawTimers) {
            Map<String, @Nullable Object> t = Json.asObject(item);
            if (t == null) continue;
            timers.add(BaosTimerCodec.parseTimer(t));
        }
        timers.sort(Comparator.comparingInt(BaosTimer::id));
        return timers;
    }

    public @Nullable Integer createWeeklyTimer(
            String description, int dpId, Object targetValue, List<String> daysOfWeek,
            int hour, int minute, int second
    ) throws IOException {
        Map<String, Object> payload = BaosTimerCodec.buildWeeklyTimerPayload(
                description, dpId, targetValue, daysOfWeek, hour, minute, second,
                BaosTimerCodec.defaultPastStartDateTime());
        Map<String, @Nullable Object> resp = postJson("/rest/timers", payload);
        List<@Nullable Object> created = Json.asList(resp.get("timers"));
        if (created != null && !created.isEmpty()) {
            Map<String, @Nullable Object> first = Json.asObject(created.get(0));
            if (first != null) {
                return BaosTimerCodec.safeInt(first.get("id"));
            }
        }
        return null;
    }

    public void updateWeeklyTimer(
            int timerId, String description, int dpId, Object targetValue, List<String> daysOfWeek,
            int hour, int minute, int second
    ) throws IOException {
        Map<String, @Nullable Object> existing = getJson("/rest/timers/" + timerId);
        BaosTimer parsed = BaosTimerCodec.parseTimer(existing);
        Map<String, @Nullable Object> payload = BaosTimerCodec.buildUpdateWeeklyTimerPayload(
                timerId, parsed.enabled(), description, dpId, targetValue,
                daysOfWeek, hour, minute, second, parsed.startDate());
        putJson("/rest/timers", payload);
    }

    public void setTimerEnabled(int timerId, boolean enabled) throws IOException {
        Map<String, @Nullable Object> existing = getJson("/rest/timers/" + timerId);
        Map<String, @Nullable Object> cfg = Json.asObject(existing.get("configuration"));
        if (cfg == null) {
            throw new IOException("Timer " + timerId + " has no configuration");
        }
        putJson("/rest/timers", BaosTimerCodec.buildUpdateTimerEnabledPayload(timerId, enabled, cfg));
    }

    public void deleteTimer(int timerId) throws IOException {
        request("DELETE", "/rest/timers/" + timerId, null);
    }

    public Map<String, @Nullable Object> getJson(String path) throws IOException {
        return request("GET", path, null);
    }

    public Map<String, @Nullable Object> postJson(
            String path, Map<String, ? extends @Nullable Object> payload) throws IOException {
        return request("POST", path, payload);
    }

    public Map<String, @Nullable Object> putJson(
            String path, Map<String, ? extends @Nullable Object> payload) throws IOException {
        return request("PUT", path, payload);
    }

    private Map<String, @Nullable Object> request(
            String method, String path, @Nullable Map<String, ? extends @Nullable Object> payload) throws IOException {
        if (closed.get()) {
            throw new IOException("BAOS REST client is closed");
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            String currentToken = ensureToken();
            String body = payload != null ? Json.stringify(payload) : null;

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + path))
                    .timeout(Duration.ofSeconds(8))
                    .header("Authorization", "Token token=" + currentToken);

            if (body != null) {
                reqBuilder.header("Content-Type", "application/json");
                reqBuilder.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            } else {
                reqBuilder.method(method, HttpRequest.BodyPublishers.noBody());
            }

            HttpClients.BoundedResponse resp;
            try {
                resp = HttpClients.sendBounded(http, reqBuilder.build(), MAX_RESPONSE_BYTES,
                        "BAOS REST " + method + " " + path);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("BAOS REST request interrupted", ie);
            } catch (IOException ex) {
                this.connected = false;
                this.lastError = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                throw ex;
            }

            int code = resp.statusCode();
            if (code == 401) {
                token.compareAndSet(currentToken, null);
                if (attempt == 0) {
                    continue;
                }
            }
            if (code < 200 || code >= 300) {
                String err = "BAOS REST " + method + " " + path + " returned HTTP " + code
                        + ": " + truncate(resp.body(), MAX_ERROR_BODY_CHARS);
                if (code >= 500 || code == 401) {
                    this.connected = false;
                    this.lastError = err;
                }
                throw new IOException(err);
            }
            String respBody = resp.body() == null ? "" : resp.body().trim();
            if (respBody.isEmpty()) {
                this.connected = true;
                this.lastError = null;
                return Map.of();
            }
            Object parsed;
            try {
                parsed = Json.parse(respBody);
            } catch (IllegalArgumentException parseEx) {
                String err = "Invalid JSON from BAOS REST " + path + ": " + parseEx.getMessage();
                throw new IOException(err, parseEx);
            }
            this.connected = true;
            this.lastError = null;
            if (parsed == null) {
                return Map.of();
            }
            if (parsed instanceof Map<?, ?>) {
                Map<String, @Nullable Object> obj = Json.asObject(parsed);
                return obj != null ? obj : Map.of();
            }
            return Map.of("value", parsed);
        }
        throw new IOException("BAOS REST authentication failed after retry");
    }

    private String ensureToken() throws IOException {
        if (closed.get()) {
            throw new IOException("BAOS REST client is closed");
        }
        String t = token.get();
        if (t != null && !t.isBlank()) {
            return t;
        }
        CompletableFuture<String> loginFuture;
        boolean leader;
        synchronized (authLock) {
            if (closed.get()) {
                throw new IOException("BAOS REST client is closed");
            }
            t = token.get();
            if (t != null && !t.isBlank()) {
                return t;
            }
            if (inFlightLogin != null) {
                loginFuture = inFlightLogin;
                leader = false;
            } else {
                loginFuture = new CompletableFuture<>();
                inFlightLogin = loginFuture;
                leader = true;
            }
        }
        if (!leader) {
            try {
                return loginFuture.get(15, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("BAOS login interrupted", ie);
            } catch (TimeoutException te) {
                throw new IOException("Timed out waiting for BAOS login", te);
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause();
                if (cause instanceof IOException ioe) {
                    throw ioe;
                }
                throw new IOException("BAOS login failed", cause);
            }
        }
        try {
            String tok = performLogin();
            boolean wasClosed = false;
            synchronized (authLock) {
                if (inFlightLogin == loginFuture) {
                    inFlightLogin = null;
                }
                if (closed.get()) {
                    wasClosed = true;
                } else {
                    token.set(tok);
                    this.connected = true;
                    this.lastError = null;
                }
            }
            if (wasClosed) {
                logoutQuietly(tok);
                IOException closedEx = new IOException("BAOS REST client is closed");
                loginFuture.completeExceptionally(closedEx);
                throw closedEx;
            }
            loginFuture.complete(tok);
            LOG.info("Authenticated to BAOS REST API at " + baseUrl);
            return tok;
        } catch (Throwable ex) {
            synchronized (authLock) {
                if (inFlightLogin == loginFuture) {
                    inFlightLogin = null;
                }
            }
            loginFuture.completeExceptionally(ex);
            if (ex instanceof IOException ioe) {
                throw ioe;
            }
            if (ex instanceof RuntimeException re) {
                throw re;
            }
            if (ex instanceof Error err) {
                throw err;
            }
            throw new IOException("BAOS login failed", ex);
        }
    }

    private String performLogin() throws IOException {
        if (!Files.exists(secretFile)) {
            String err = "Credentials file not found: " + secretFile.toAbsolutePath();
            this.connected = false;
            this.lastError = err;
            throw new IOException(err);
        }
        String secretJson = Files.readString(secretFile, StandardCharsets.UTF_8).trim();
        Map<String, @Nullable Object> creds;
        try {
            creds = Json.parseObject(secretJson);
        } catch (IllegalArgumentException parseEx) {
            String err = "Invalid JSON in credentials file: " + parseEx.getMessage();
            this.connected = false;
            this.lastError = err;
            throw new IOException(err, parseEx);
        }
        String username = Json.asString(creds.get("username"));
        String password = Json.asString(creds.get("password"));
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            String err = "secret.json must contain non-blank username and password";
            this.connected = false;
            this.lastError = err;
            throw new IOException(err);
        }
        Map<String, Object> loginPayload = new LinkedHashMap<>();
        loginPayload.put("username", username);
        loginPayload.put("password", password);
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/rest/login"))
                .timeout(Duration.ofSeconds(8))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(loginPayload), StandardCharsets.UTF_8))
                .build();
        try {
            HttpClients.BoundedResponse resp = HttpClients.sendBounded(http, req, MAX_RESPONSE_BYTES,
                    "BAOS REST POST /rest/login");
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                String err = "BAOS login failed with HTTP " + resp.statusCode();
                this.connected = false;
                this.lastError = err;
                throw new IOException(err);
            }
            String tok = parseLoginToken(resp.body());
            if (tok.isBlank() || hasControlChars(tok)) {
                String err = tok.isBlank()
                        ? "BAOS login returned an empty token"
                        : "BAOS login returned invalid token characters";
                this.connected = false;
                this.lastError = err;
                throw new IOException(err);
            }
            return tok;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("BAOS login interrupted", ie);
        } catch (IOException ex) {
            this.connected = false;
            this.lastError = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            throw ex;
        }
    }

    private static String parseLoginToken(@Nullable String body) {
        String raw = body == null ? "" : body.trim();
        if (raw.startsWith("\"")) {
            try {
                Object parsed = Json.parse(raw);
                if (parsed instanceof String s) {
                    return s.trim();
                }
            } catch (IllegalArgumentException ignored) {
            }
        }
        return raw;
    }

    private static boolean hasControlChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                return true;
            }
        }
        return false;
    }

    private static String truncate(@Nullable String s, int maxChars) {
        if (s == null) return "";
        if (s.length() <= maxChars) return s;
        return s.substring(0, maxChars) + "...(truncated)";
    }

    private void logoutQuietly(@Nullable String tok) {
        if (tok == null || tok.isBlank()) {
            return;
        }
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/rest/logout"))
                    .timeout(Duration.ofSeconds(3))
                    .header("Authorization", "Token token=" + tok)
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            http.send(req, HttpResponse.BodyHandlers.discarding());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        this.connected = false;
        String currentToken = token.getAndSet(null);
        CompletableFuture<String> pending;
        synchronized (authLock) {
            pending = inFlightLogin;
            inFlightLogin = null;
        }
        if (pending != null) {
            pending.completeExceptionally(new IOException("BAOS REST client closed"));
        }
        try {
            logoutQuietly(currentToken);
        } finally {
            if (ownsHttpClient) {
                HttpClients.close(http);
            }
        }
    }
}
