package ee.knx.baos;

import ee.knx.json.Json;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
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
            String name,
            String buildVersion,
            String systemTime,
            String timeMode,
            String timezone,
            Boolean busConnected,
            Integer configuredDatapoints,
            Integer maxDatapoints
    ) {}

    public record BaosDatapoint(
            int id,
            String datapointType,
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
            Integer hour,
            Integer minute,
            Integer second,
            String startDate,
            Integer targetDpId,
            Object targetValue,
            Map<String, Object> rawConfiguration
    ) {}

    public record RoomGroup(int id, String name, Integer parentId) {}

    public record StructuredView(
            String apartmentName,
            List<RoomGroup> groups,
            Map<String, String> roomDisplayNames
    ) {}

    private final String baseUrl;
    private final Path secretFile;
    private final HttpClient http;
    private final Object authLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicReference<String> token = new AtomicReference<>();

    private CompletableFuture<String> inFlightLogin;
    private volatile String lastError;
    private volatile boolean connected;

    public BaosRestClient(String baseUrl, Path secretFile) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.secretFile = secretFile;
        this.http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    public boolean isConnected() {
        return connected;
    }

    public String lastError() {
        return lastError;
    }

    public String baseUrl() {
        return baseUrl;
    }

    public Map<Integer, BaosDatapoint> discoverDatapoints() throws IOException {
        Map<String, Object> descResp = getJson("/rest/datapoints/descriptions");
        Map<String, Object> addrResp = getJson("/rest/datapoints/addresses");

        Map<Integer, List<String>> addrMap = new LinkedHashMap<>();
        List<Object> addrList = Json.asList(addrResp.get("datapoints_addresses"));
        if (addrList != null) {
            for (Object item : addrList) {
                Map<String, Object> m = Json.asObject(item);
                if (m == null) continue;
                Integer id = BaosTimerCodec.safeInt(m.get("id"));
                List<Object> addrs = Json.asList(m.get("addresses"));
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
        List<Object> descList = Json.asList(descResp.get("datapoints_descriptions"));
        if (descList != null) {
            for (Object item : descList) {
                Map<String, Object> m = Json.asObject(item);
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
        Map<String, Object> roomsResp = getJson("/rest/structured/views/rooms");
        Map<String, Object> functionsResp = null;
        try {
            functionsResp = request("GET", "/rest/structured/functions", null, false);
        } catch (IOException ignored) {
        }
        return BaosStructuredViewParser.extract(roomsResp, functionsResp);
    }

    public static StructuredView extractStructuredView(
            Map<String, Object> roomsResp,
            Map<String, Object> functionsResp
    ) {
        return BaosStructuredViewParser.extract(roomsResp, functionsResp);
    }

    private static boolean inferWritable(Map<String, Object> desc) {
        Object flagsObj = desc.get("communication_flags");
        if (flagsObj == null) flagsObj = desc.get("flags");
        Map<String, Object> flags = Json.asObject(flagsObj);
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

    public Map<Integer, Object> readAllValues() throws IOException {
        Map<String, Object> resp = getJson("/rest/datapoints/values");
        Map<Integer, Object> values = new LinkedHashMap<>();
        List<Object> list = Json.asList(resp.get("datapoints_values"));
        if (list != null) {
            for (Object item : list) {
                Map<String, Object> m = Json.asObject(item);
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
        Map<String, Object> devResp = getJson("/rest/device");
        Map<String, Object> dev = Json.asObject(devResp.get("device"));
        Map<String, Object> dt = getJson("/rest/device/datetime");
        Map<String, Object> serverResp = getJson("/rest/serveritems/values");

        Boolean busConnected = null;
        Integer configuredDps = null;
        Integer maxDps = null;
        List<Object> items = Json.asList(serverResp.get("serveritems_values"));
        if (items != null) {
            for (Object o : items) {
                Map<String, Object> m = Json.asObject(o);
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
        Map<String, Object> resp = getJson("/rest/timers");
        List<Object> rawTimers = Json.asList(resp.get("timers"));
        List<BaosTimer> timers = new ArrayList<>();
        if (rawTimers == null) {
            return timers;
        }
        for (Object item : rawTimers) {
            Map<String, Object> t = Json.asObject(item);
            if (t == null) continue;
            timers.add(BaosTimerCodec.parseTimer(t));
        }
        timers.sort(Comparator.comparingInt(BaosTimer::id));
        return timers;
    }

    public static BaosTimer parseTimer(Map<String, Object> t) {
        return BaosTimerCodec.parseTimer(t);
    }

    public static Map<String, Object> buildWeeklyTimerPayload(
            String description, int dpId, Object targetValue, List<String> daysOfWeek,
            int hour, int minute, int second, LocalDateTime startDateTime
    ) {
        return BaosTimerCodec.buildWeeklyTimerPayload(
                description, dpId, targetValue, daysOfWeek, hour, minute, second, startDateTime);
    }

    public static Map<String, Object> buildUpdateTimerEnabledPayload(
            int timerId, boolean enabled, Map<String, Object> configuration
    ) {
        return BaosTimerCodec.buildUpdateTimerEnabledPayload(timerId, enabled, configuration);
    }

    public static Map<String, Object> buildUpdateWeeklyTimerPayload(
            int timerId, boolean enabled, String description, int dpId, Object targetValue,
            List<String> daysOfWeek, int hour, int minute, int second, String startDate
    ) {
        return BaosTimerCodec.buildUpdateWeeklyTimerPayload(
                timerId, enabled, description, dpId, targetValue, daysOfWeek, hour, minute, second, startDate);
    }

    public Integer createWeeklyTimer(
            String description, int dpId, Object targetValue, List<String> daysOfWeek,
            int hour, int minute, int second
    ) throws IOException {
        Map<String, Object> payload = BaosTimerCodec.buildWeeklyTimerPayload(
                description, dpId, targetValue, daysOfWeek, hour, minute, second, LocalDateTime.now());
        Map<String, Object> resp = postJson("/rest/timers", payload);
        List<Object> created = Json.asList(resp.get("timers"));
        if (created != null && !created.isEmpty()) {
            Map<String, Object> first = Json.asObject(created.get(0));
            if (first != null) {
                return Json.asInt(first.get("id"));
            }
        }
        return null;
    }

    public void updateWeeklyTimer(
            int timerId, String description, int dpId, Object targetValue, List<String> daysOfWeek,
            int hour, int minute, int second
    ) throws IOException {
        Map<String, Object> existing = getJson("/rest/timers/" + timerId);
        BaosTimer parsed = BaosTimerCodec.parseTimer(existing);
        Map<String, Object> payload = BaosTimerCodec.buildUpdateWeeklyTimerPayload(
                timerId, parsed.enabled(), description, dpId, targetValue,
                daysOfWeek, hour, minute, second, parsed.startDate());
        putJson("/rest/timers", payload);
    }

    public void setTimerEnabled(int timerId, boolean enabled) throws IOException {
        Map<String, Object> existing = getJson("/rest/timers/" + timerId);
        Map<String, Object> cfg = Json.asObject(existing.get("configuration"));
        if (cfg == null) {
            throw new IOException("Timer " + timerId + " has no configuration");
        }
        putJson("/rest/timers", BaosTimerCodec.buildUpdateTimerEnabledPayload(timerId, enabled, cfg));
    }

    public void deleteTimer(int timerId) throws IOException {
        request("DELETE", "/rest/timers/" + timerId, null);
    }

    public Map<String, Object> getJson(String path) throws IOException {
        return request("GET", path, null);
    }

    public Map<String, Object> postJson(String path, Map<String, Object> payload) throws IOException {
        return request("POST", path, payload);
    }

    public Map<String, Object> putJson(String path, Map<String, Object> payload) throws IOException {
        return request("PUT", path, payload);
    }

    private Map<String, Object> request(String method, String path, Map<String, Object> payload) throws IOException {
        return request(method, path, payload, true);
    }

    private Map<String, Object> request(
            String method, String path, Map<String, Object> payload, boolean updateConnectionOn4xx
    ) throws IOException {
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

            BoundedResponse resp;
            try {
                resp = sendBounded(reqBuilder.build(), method + " " + path);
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
                if (updateConnectionOn4xx || code >= 500) {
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
                if (updateConnectionOn4xx) {
                    this.connected = false;
                    this.lastError = err;
                }
                throw new IOException(err, parseEx);
            }
            this.connected = true;
            this.lastError = null;
            if (parsed instanceof Map<?, ?>) {
                return Json.asObject(parsed);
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
                return loginFuture.get();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("BAOS login interrupted", ie);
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
            synchronized (authLock) {
                if (inFlightLogin == loginFuture) {
                    inFlightLogin = null;
                }
                if (closed.get()) {
                    IOException closedEx = new IOException("BAOS REST client is closed");
                    loginFuture.completeExceptionally(closedEx);
                    throw closedEx;
                }
                token.set(tok);
                this.connected = true;
                this.lastError = null;
            }
            loginFuture.complete(tok);
            LOG.info("Authenticated to BAOS REST API at " + baseUrl);
            return tok;
        } catch (IOException ex) {
            synchronized (authLock) {
                if (inFlightLogin == loginFuture) {
                    inFlightLogin = null;
                }
            }
            loginFuture.completeExceptionally(ex);
            throw ex;
        } catch (RuntimeException ex) {
            synchronized (authLock) {
                if (inFlightLogin == loginFuture) {
                    inFlightLogin = null;
                }
            }
            loginFuture.completeExceptionally(ex);
            throw ex;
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
        Map<String, Object> creds;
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
            BoundedResponse resp = sendBounded(req, "POST /rest/login");
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                String err = "BAOS login failed with HTTP " + resp.statusCode();
                this.connected = false;
                this.lastError = err;
                throw new IOException(err);
            }
            String tok = resp.body() == null ? "" : resp.body().trim();
            if (tok.startsWith("\"") && tok.endsWith("\"") && tok.length() >= 2) {
                tok = tok.substring(1, tok.length() - 1).trim();
            }
            if (tok.isBlank()) {
                String err = "BAOS login returned an empty token";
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

    private record BoundedResponse(int statusCode, String body) {}

    private BoundedResponse sendBounded(HttpRequest req, String context) throws IOException, InterruptedException {
        HttpResponse<InputStream> resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = resp.body()) {
            if (in == null) {
                return new BoundedResponse(resp.statusCode(), "");
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(4096, MAX_RESPONSE_BYTES));
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = in.read(buf)) >= 0) {
                total += n;
                if (total > MAX_RESPONSE_BYTES) {
                    throw new IOException("BAOS REST " + context + " response exceeded " + MAX_RESPONSE_BYTES + " bytes");
                }
                baos.write(buf, 0, n);
            }
            return new BoundedResponse(resp.statusCode(), baos.toString(StandardCharsets.UTF_8));
        }
    }

    private static String truncate(String s, int maxChars) {
        if (s == null) return "";
        if (s.length() <= maxChars) return s;
        return s.substring(0, maxChars) + "...(truncated)";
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
            if (currentToken != null && !currentToken.isBlank()) {
                try {
                    HttpRequest req = HttpRequest.newBuilder()
                            .uri(URI.create(baseUrl + "/rest/logout"))
                            .timeout(Duration.ofSeconds(3))
                            .header("Authorization", "Token token=" + currentToken)
                            .POST(HttpRequest.BodyPublishers.noBody())
                            .build();
                    http.send(req, HttpResponse.BodyHandlers.discarding());
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } catch (Exception ignored) {
                }
            }
        } finally {
            http.close();
        }
    }
}
