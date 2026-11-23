package ee.knx.baos;

import ee.knx.json.Json;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Minimal Java 21 HTTP client for the Weinzierl KNX IP BAOS 777 REST API (/rest/).
 * Reads credentials from secret.json and automatically manages session tokens.
 */
public final class BaosRestClient implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(BaosRestClient.class.getName());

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

    private static final DateTimeFormatter ISO_9075 = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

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

    private volatile String token;
    private volatile String lastError;
    private volatile boolean connected;

    public BaosRestClient(String baseUrl, Path secretFile) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.secretFile = secretFile;
        this.http = HttpClient.newBuilder()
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
                Integer id = Json.asInt(m.get("id"));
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
                Integer id = Json.asInt(m.get("id"));
                if (id == null) continue;
                String dpt = Json.asString(m.get("datapoint_type"));
                boolean writableHint = inferWritable(m);
                result.put(id, new BaosDatapoint(id, dpt, addrMap.getOrDefault(id, List.of()), writableHint));
            }
        }
        return result;
    }

    public StructuredView discoverStructuredView() throws IOException {
        Map<String, Object> roomsResp = getJson("/rest/structured/views/rooms");
        Map<String, Object> functionsResp = null;
        try {
            functionsResp = getJson("/rest/structured/functions");
        } catch (IOException ignored) {
        }
        return extractStructuredView(roomsResp, functionsResp);
    }

    public static StructuredView extractStructuredView(
            Map<String, Object> roomsResp,
            Map<String, Object> functionsResp
    ) {
        List<RoomGroup> groups = new ArrayList<>();
        Map<Integer, String> namesById = new LinkedHashMap<>();
        List<Object> rawGroups = roomsResp != null ? Json.asList(roomsResp.get("groups")) : null;
        if (rawGroups != null) {
            for (Object item : rawGroups) {
                Map<String, Object> m = Json.asObject(item);
                if (m == null) continue;
                Integer id = Json.asInt(m.get("id"));
                String name = Json.asString(m.get("name"));
                if (name != null) name = name.trim();
                Integer parent = m.containsKey("parent") ? Json.asInt(m.get("parent"))
                        : (m.containsKey("parent_id") ? Json.asInt(m.get("parent_id")) : null);
                if (id != null && name != null && !name.isEmpty()) {
                    groups.add(new RoomGroup(id, name, parent));
                    namesById.put(id, name);
                }
            }
        }

        Map<String, Integer> roomGroupIds = new LinkedHashMap<>();
        Integer apartmentGroupId = null;

        List<Object> rawFunctions = functionsResp != null ? Json.asList(functionsResp.get("functions")) : null;
        if (rawFunctions != null) {
            for (Object item : rawFunctions) {
                Map<String, Object> fn = Json.asObject(item);
                if (fn == null) continue;
                Integer roomId = Json.asInt(fn.get("room"));
                if (roomId == null || !namesById.containsKey(roomId)) continue;
                List<Object> dps = Json.asList(fn.get("function_datapoints"));
                if (dps == null) continue;
                for (Object dpObj : dps) {
                    Integer dp = Json.asInt(dpObj);
                    if (dp == null) continue;
                    if (dp == 4 || dp == 5) {
                        roomGroupIds.putIfAbsent("vannituba", roomId);
                    } else if (dp == 7 || dp == 8) {
                        roomGroupIds.putIfAbsent("elutuba", roomId);
                    } else if (dp == 10 || dp == 11) {
                        roomGroupIds.putIfAbsent("magamistuba", roomId);
                    } else if ((dp == 1 || dp == 2 || dp == 19 || dp == 20) && apartmentGroupId == null) {
                        apartmentGroupId = roomId;
                    }
                }
            }
        }

        // Only use a BAOS group name as a specific room's display name if that group is dedicated
        // to that single room (not a shared apartment-wide group like "Korter").
        Map<Integer, Integer> groupUsage = new LinkedHashMap<>();
        for (Integer gid : roomGroupIds.values()) {
            groupUsage.merge(gid, 1, Integer::sum);
        }
        Map<String, String> roomDisplayNames = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : roomGroupIds.entrySet()) {
            Integer gid = entry.getValue();
            if (gid.equals(apartmentGroupId) || groupUsage.getOrDefault(gid, 0) > 1) {
                continue;
            }
            String name = namesById.get(gid);
            if (name != null && !name.isBlank()) {
                roomDisplayNames.put(entry.getKey(), name);
            }
        }

        String apartmentName = resolveApartmentName(roomsResp, groups, namesById, apartmentGroupId);
        return new StructuredView(apartmentName, List.copyOf(groups), Map.copyOf(roomDisplayNames));
    }

    private static String resolveApartmentName(
            Map<String, Object> roomsResp,
            List<RoomGroup> groups,
            Map<Integer, String> namesById,
            Integer apartmentGroupId
    ) {
        if (apartmentGroupId != null) {
            String candidate = namesById.get(apartmentGroupId);
            if (candidate != null && !isKnownSpecificRoom(candidate)) {
                return candidate;
            }
        }

        // Check if any group is referenced as a parent by other groups
        for (RoomGroup g : groups) {
            if (g.parentId() != null && namesById.containsKey(g.parentId())) {
                String parentName = namesById.get(g.parentId());
                if (parentName != null && !isKnownSpecificRoom(parentName)) {
                    return parentName;
                }
            }
        }

        // Check for an apartment/general group in /rest/structured/views/rooms
        for (RoomGroup g : groups) {
            if (!isKnownSpecificRoom(g.name())) {
                return g.name();
            }
        }

        // Top-level name if provided by BAOS structured view
        if (roomsResp != null) {
            String topName = Json.asString(roomsResp.get("name"));
            if (topName != null) {
                topName = topName.trim();
                if (!topName.isEmpty() && !"rooms".equalsIgnoreCase(topName)) {
                    return topName;
                }
            }
        }

        return null;
    }

    private static boolean isKnownSpecificRoom(String name) {
        String lower = name.trim().toLowerCase();
        return "vannituba".equals(lower)
                || "bathroom".equals(lower)
                || "elutuba".equals(lower)
                || "living room".equals(lower)
                || "magamistuba".equals(lower)
                || "bedroom".equals(lower);
    }

    private boolean inferWritable(Map<String, Object> desc) {
        Object flagsObj = desc.get("communication_flags");
        if (flagsObj == null) flagsObj = desc.get("flags");
        Map<String, Object> flags = Json.asObject(flagsObj);
        if (flags != null) {
            Boolean transmit = Json.asBoolean(flags.get("transmit"));
            if (Boolean.TRUE.equals(transmit)) {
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
                Integer id = Json.asInt(m.get("id"));
                if (id != null) {
                    values.put(id, m.get("value"));
                }
            }
        }
        return values;
    }

    public void writeDatapoint(int dpId, Object value) throws IOException {
        Map<String, Object> dpEntry = new LinkedHashMap<>();
        dpEntry.put("id", dpId);
        dpEntry.put("value", value);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("datapoints_values", List.of(dpEntry));
        payload.put("command", 3); // SetValue & SendOnBus
        putJson("/rest/datapoints/values", payload);
    }

    public void requestBusRead(int dpId) throws IOException {
        Map<String, Object> dpEntry = new LinkedHashMap<>();
        dpEntry.put("id", dpId);
        dpEntry.put("value", 0);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("datapoints_values", List.of(dpEntry));
        payload.put("command", 4); // ReadNewValueViaBus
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
                    busConnected = Json.asBoolean(m.get("value"));
                } else if ("ConfiguredDatapoints".equals(name)) {
                    configuredDps = Json.asInt(m.get("value"));
                } else if ("MaxDatapoints".equals(name)) {
                    maxDps = Json.asInt(m.get("value"));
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
            timers.add(parseTimer(t));
        }
        timers.sort(Comparator.comparingInt(BaosTimer::id));
        return timers;
    }

    public static BaosTimer parseTimer(Map<String, Object> t) {
        Integer id = Json.asInt(t.get("id"));
        Boolean enabled = Json.asBoolean(t.get("enabled"));
        Map<String, Object> cfg = Json.asObject(t.get("configuration"));
        String desc = cfg != null ? Json.asString(cfg.get("description")) : "";
        Map<String, Object> trig = cfg != null ? Json.asObject(cfg.get("trigger")) : null;
        String trigType = trig != null ? Json.asString(trig.get("type")) : "";
        Map<String, Object> tp = trig != null ? Json.asObject(trig.get("parameters")) : null;

        Integer h = null;
        Integer m = null;
        Integer s = null;
        String startDate = null;
        List<String> days = List.of();
        String schedule = "";
        if (tp != null) {
            h = Json.asInt(tp.get("hour"));
            m = Json.asInt(tp.get("minute"));
            s = Json.asInt(tp.get("second"));
            startDate = Json.asString(tp.get("start_date"));
            String dow = Json.asString(tp.get("day_of_week"));
            if (dow != null && !dow.isBlank()) {
                List<String> parsedDays = new ArrayList<>();
                for (String part : dow.split(",")) {
                    String clean = part.trim().toLowerCase();
                    if (!clean.isEmpty()) parsedDays.add(clean);
                }
                days = List.copyOf(parsedDays);
            }
            schedule = String.format("%02d:%02d:%02d (%s)",
                    h != null ? h : 0,
                    m != null ? m : 0,
                    s != null ? s : 0,
                    dow != null && !dow.isBlank() ? dow : "*");
        }
        Map<String, Object> job = cfg != null ? Json.asObject(cfg.get("job")) : null;
        Map<String, Object> jp = job != null ? Json.asObject(job.get("parameters")) : null;
        Integer targetDp = jp != null ? Json.asInt(jp.get("id")) : null;
        Object targetVal = jp != null ? jp.get("value") : null;

        return new BaosTimer(
                id != null ? id : 0,
                desc != null ? desc : "",
                Boolean.TRUE.equals(enabled),
                trigType != null ? trigType : "",
                schedule,
                days,
                h,
                m,
                s,
                startDate,
                targetDp,
                targetVal,
                cfg
        );
    }

    /**
     * Build the exact BAOS 777 POST /rest/timers payload for a weekly (cron) static-time timer.
     * Active is always true, start_date is now (ISO 9075), end_date is omitted (BAOS 777 rejects/ignores empty end_date),
     * and second is staggered (0..59).
     */
    public static Map<String, Object> buildWeeklyTimerPayload(
            String description,
            int dpId,
            Object targetValue,
            List<String> daysOfWeek,
            int hour,
            int minute,
            int second,
            LocalDateTime startDateTime
    ) {
        Map<String, Object> trigParams = new LinkedHashMap<>();
        trigParams.put("day_of_week", String.join(",", daysOfWeek));
        trigParams.put("start_date", startDateTime.format(ISO_9075));
        trigParams.put("hour", hour);
        trigParams.put("minute", minute);
        trigParams.put("second", Math.floorMod(second, 60));

        Map<String, Object> trigger = new LinkedHashMap<>();
        trigger.put("type", "cron");
        trigger.put("parameters", trigParams);

        Map<String, Object> jobParams = new LinkedHashMap<>();
        jobParams.put("id", dpId);
        jobParams.put("value", targetValue);

        Map<String, Object> job = new LinkedHashMap<>();
        job.put("type", "set_datapoint_value");
        job.put("parameters", jobParams);

        Map<String, Object> configuration = new LinkedHashMap<>();
        configuration.put("description", description);
        configuration.put("trigger", trigger);
        configuration.put("job", job);

        Map<String, Object> timer = new LinkedHashMap<>();
        timer.put("enabled", true);
        timer.put("configuration", configuration);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("timers", List.of(timer));
        return payload;
    }

    public static Map<String, Object> buildUpdateTimerEnabledPayload(
            int timerId,
            boolean enabled,
            Map<String, Object> configuration
    ) {
        // Strip empty end_date ("") if present — BAOS 777 does not fire cron timers that contain end_date: "".
        Map<String, Object> trig = Json.asObject(configuration.get("trigger"));
        Map<String, Object> tp = trig != null ? Json.asObject(trig.get("parameters")) : null;
        if (tp != null && "".equals(tp.get("end_date"))) {
            tp.remove("end_date");
        }

        Map<String, Object> timer = new LinkedHashMap<>();
        timer.put("id", timerId);
        timer.put("enabled", enabled);
        timer.put("configuration", configuration);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("timers", List.of(timer));
        return payload;
    }

    public static Map<String, Object> buildUpdateWeeklyTimerPayload(
            int timerId,
            boolean enabled,
            String description,
            int dpId,
            Object targetValue,
            List<String> daysOfWeek,
            int hour,
            int minute,
            int second,
            String startDate
    ) {
        String effectiveStart = (startDate != null && !startDate.isBlank())
                ? startDate
                : LocalDateTime.now().format(ISO_9075);

        Map<String, Object> trigParams = new LinkedHashMap<>();
        trigParams.put("day_of_week", String.join(",", daysOfWeek));
        trigParams.put("start_date", effectiveStart);
        trigParams.put("hour", hour);
        trigParams.put("minute", minute);
        trigParams.put("second", Math.floorMod(second, 60));

        Map<String, Object> trigger = new LinkedHashMap<>();
        trigger.put("type", "cron");
        trigger.put("parameters", trigParams);

        Map<String, Object> jobParams = new LinkedHashMap<>();
        jobParams.put("id", dpId);
        jobParams.put("value", targetValue);

        Map<String, Object> job = new LinkedHashMap<>();
        job.put("type", "set_datapoint_value");
        job.put("parameters", jobParams);

        Map<String, Object> configuration = new LinkedHashMap<>();
        configuration.put("description", description);
        configuration.put("trigger", trigger);
        configuration.put("job", job);

        return buildUpdateTimerEnabledPayload(timerId, enabled, configuration);
    }

    public Integer createWeeklyTimer(
            String description,
            int dpId,
            Object targetValue,
            List<String> daysOfWeek,
            int hour,
            int minute,
            int second
    ) throws IOException {
        Map<String, Object> payload = buildWeeklyTimerPayload(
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
            int timerId,
            String description,
            int dpId,
            Object targetValue,
            List<String> daysOfWeek,
            int hour,
            int minute,
            int second
    ) throws IOException {
        Map<String, Object> existing = getJson("/rest/timers/" + timerId);
        BaosTimer parsed = parseTimer(existing);
        Map<String, Object> payload = buildUpdateWeeklyTimerPayload(
                timerId,
                parsed.enabled(),
                description,
                dpId,
                targetValue,
                daysOfWeek,
                hour,
                minute,
                second,
                parsed.startDate()
        );
        putJson("/rest/timers", payload);
    }

    public void setTimerEnabled(int timerId, boolean enabled) throws IOException {
        Map<String, Object> existing = getJson("/rest/timers/" + timerId);
        Map<String, Object> cfg = Json.asObject(existing.get("configuration"));
        if (cfg == null) {
            throw new IOException("Timer " + timerId + " has no configuration");
        }
        putJson("/rest/timers", buildUpdateTimerEnabledPayload(timerId, enabled, cfg));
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

            try {
                HttpResponse<String> resp = http.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                int code = resp.statusCode();
                if ((code == 401 || code == 403) && attempt == 0) {
                    synchronized (authLock) {
                        this.token = null;
                    }
                    continue;
                }
                if (code < 200 || code >= 300) {
                    String err = "BAOS REST " + method + " " + path + " returned HTTP " + code + ": " + resp.body();
                    this.connected = false;
                    this.lastError = err;
                    throw new IOException(err);
                }
                this.connected = true;
                this.lastError = null;
                String respBody = resp.body() == null ? "" : resp.body().trim();
                if (respBody.isEmpty()) {
                    return Map.of();
                }
                Object parsed = Json.parse(respBody);
                if (parsed instanceof Map<?, ?>) {
                    return Json.asObject(parsed);
                }
                return Map.of("value", parsed);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("BAOS REST request interrupted", ie);
            } catch (IOException ex) {
                this.connected = false;
                this.lastError = ex.getMessage();
                throw ex;
            }
        }
        throw new IOException("BAOS REST authentication failed after retry");
    }

    private String ensureToken() throws IOException {
        String t = this.token;
        if (t != null && !t.isBlank()) {
            return t;
        }
        synchronized (authLock) {
            if (this.token != null && !this.token.isBlank()) {
                return this.token;
            }
            if (!Files.exists(secretFile)) {
                String err = "Credentials file not found: " + secretFile.toAbsolutePath();
                this.connected = false;
                this.lastError = err;
                throw new IOException(err);
            }
            String secretJson = Files.readString(secretFile, StandardCharsets.UTF_8).trim();
            // Validate JSON before sending
            Map<String, Object> creds = Json.parseObject(secretJson);
            if (!creds.containsKey("username") || !creds.containsKey("password")) {
                throw new IOException("secret.json must contain username and password");
            }
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/rest/login"))
                    .timeout(Duration.ofSeconds(8))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(creds), StandardCharsets.UTF_8))
                    .build();
            try {
                HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    String err = "BAOS login failed with HTTP " + resp.statusCode();
                    this.connected = false;
                    this.lastError = err;
                    throw new IOException(err);
                }
                String tok = resp.body().trim();
                if (tok.startsWith("\"") && tok.endsWith("\"") && tok.length() >= 2) {
                    tok = tok.substring(1, tok.length() - 1);
                }
                this.token = tok;
                this.connected = true;
                this.lastError = null;
                LOG.info("Authenticated to BAOS REST API at " + baseUrl);
                return tok;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("BAOS login interrupted", ie);
            } catch (IOException ex) {
                this.connected = false;
                this.lastError = ex.getMessage();
                throw ex;
            }
        }
    }

    @Override
    public void close() {
        String currentToken = this.token;
        this.token = null;
        if (currentToken != null && !currentToken.isBlank()) {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(baseUrl + "/rest/logout"))
                        .timeout(Duration.ofSeconds(3))
                        .header("Authorization", "Token token=" + currentToken)
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build();
                http.send(req, HttpResponse.BodyHandlers.discarding());
            } catch (Exception ignored) {
            }
        }
    }
}
