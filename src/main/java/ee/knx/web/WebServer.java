package ee.knx.web;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import ee.knx.json.Json;
import ee.knx.model.RoomId;
import ee.knx.service.ApartmentController;
import ee.knx.service.co2.Co2AutoControlService;
import ee.knx.service.vallox.ValloxService;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Lightweight embedded Java 21 HTTP server using virtual threads.
 * Serves the static web UI, REST API, and SSE live event stream.
 */
public final class WebServer implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(WebServer.class.getName());
    private static final int MAX_JSON_BODY_BYTES = 64 * 1024;
    private static final Set<String> STATIC_ALLOWLIST = Set.of(
            "/index.html",
            "/favicon.svg",
            "/css/base.css",
            "/css/dashboard.css",
            "/css/views.css",
            "/js/api.js",
            "/js/bus-monitor.js",
            "/js/dashboard.js",
            "/js/gateway-info.js",
            "/js/main.js",
            "/js/schedule-chart.js",
            "/js/schedule-data.js",
            "/js/settings.js",
            "/js/timer-kinds.js",
            "/js/timer-modal.js",
            "/js/timers.js",
            "/js/ui.js"
    );

    private record CachedAsset(byte[] bytes, String contentType, String etag) {}
    private record StaticAssetsBundle(Map<String, CachedAsset> assets, String uiHash) {}

    private final HttpServer server;
    private final ExecutorService executor;
    private final ApartmentController controller;
    private final SseHub sseHub;
    private final Map<String, CachedAsset> staticAssets;
    private final String uiHash;

    public WebServer(String bindAddress, int port, ApartmentController controller, SseHub sseHub) throws IOException {
        this.controller = controller;
        this.sseHub = sseHub;
        StaticAssetsBundle bundle = loadStaticAssets();
        this.staticAssets = bundle.assets();
        this.uiHash = bundle.uiHash();
        this.controller.setUiHash(this.uiHash);
        this.server = HttpServer.create(new InetSocketAddress(bindAddress, port), 0);
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.server.setExecutor(executor);

        server.createContext("/api/", this::handleApi);
        server.createContext("/", this::handleStatic);
    }

    public String uiHash() {
        return uiHash;
    }

    public void start() {
        server.start();
        InetSocketAddress addr = server.getAddress();
        LOG.info("KNX Control UI listening on http://" + addr.getHostString() + ":" + addr.getPort());
    }

    public int port() {
        return server.getAddress().getPort();
    }

    private void handleApi(HttpExchange ex) {
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getPath();
        try {
            if ("GET".equals(method) && "/api/state".equals(path)) {
                boolean slim = "1".equals(queryParam(ex, "slim")) || "true".equalsIgnoreCase(queryParam(ex, "slim"));
                sendJson(ex, 200, slim ? controller.sseInitialSnapshot() : controller.snapshot());
                return;
            }
            if ("GET".equals(method) && "/api/logs".equals(path)) {
                long tgSeq = parseLongQueryParam(ex, "tgSeq", 0L);
                long vxSeq = parseLongQueryParam(ex, "vxSeq", 0L);
                long co2Seq = parseLongQueryParam(ex, "co2Seq", 0L);
                long appSeq = parseLongQueryParam(ex, "appSeq", 0L);
                sendJson(ex, 200, controller.logsSnapshot(tgSeq, vxSeq, co2Seq, appSeq));
                return;
            }
            if ("GET".equals(method) && "/api/events".equals(path)) {
                handleSse(ex);
                return;
            }
            if ("POST".equals(method) && "/api/events/close".equals(path)) {
                String cid = sanitizeClientId(queryParam(ex, "cid"));
                boolean closed = cid != null && sseHub.unregisterById(cid);
                sendJson(ex, 200, Map.of("ok", true, "closed", closed));
                return;
            }
            if ("GET".equals(method) && "/api/health".equals(path)) {
                sendJson(ex, 200, Map.of("status", "ok"));
                return;
            }
            if (path.startsWith("/api/apartment/") && handleApartmentRoute(ex, method, path)) {
                return;
            }
            if ((path.equals("/api/fireplace") || path.startsWith("/api/fireplace/"))
                    && handleFireplaceRoute(ex, method, path)) {
                return;
            }
            if ("POST".equals(method) && path.startsWith("/api/rooms/")) {
                handleRoomAction(ex, path);
                return;
            }
            if ("/api/timers".equals(path) && "POST".equals(method)) {
                handleCreateTimer(ex);
                return;
            }
            if (path.startsWith("/api/timers/")) {
                handleTimerItem(ex, method, path);
                return;
            }
            if (path.startsWith("/api/vallox/") && handleValloxRoute(ex, method, path)) {
                return;
            }
            if ("/api/cooling-timers".equals(path) && "POST".equals(method)) {
                handleCreateCoolingTimer(ex);
                return;
            }
            if (path.startsWith("/api/cooling-timers/")) {
                handleCoolingTimerItem(ex, method, path);
                return;
            }
            if ("/api/vallox-temp-timers".equals(path) && "POST".equals(method)) {
                handleCreateValloxTempTimer(ex);
                return;
            }
            if (path.startsWith("/api/vallox-temp-timers/")) {
                handleValloxTempTimerItem(ex, method, path);
                return;
            }
            if ("POST".equals(method) && path.startsWith("/api/ga/") && handleGaRoute(ex, path)) {
                return;
            }
            sendError(ex, 404, "Endpoint not found: " + method + " " + path);
        } catch (IllegalArgumentException iae) {
            sendErrorQuietly(ex, 400, iae.getMessage());
        } catch (IOException ioe) {
            LOG.log(Level.WARNING, "API I/O error on " + method + " " + path + ": " + ioe.getMessage());
            sendErrorQuietly(ex, 502, ioe.getMessage() != null ? ioe.getMessage() : "Gateway communication error");
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Unexpected API error on " + method + " " + path, e);
            sendErrorQuietly(ex, 500, "Internal server error");
        }
    }

    private boolean handleApartmentRoute(HttpExchange ex, String method, String path) throws IOException {
        if (!"POST".equals(method)) {
            return false;
        }
        switch (path) {
            case "/api/apartment/ventilation" -> {
                Map<String, Object> body = readJsonBody(ex);
                Boolean home = Json.asBoolean(body.get("home"));
                if (home == null) {
                    sendError(ex, 400, "Missing boolean field 'home'");
                    return true;
                }
                controller.setVentilation(home);
                sendJson(ex, 200, Map.of("ok", true, "home", home));
                return true;
            }
            case "/api/apartment/cooling" -> {
                ValloxService.CoolingStatus status = controller.startVentilationCooling();
                sendOk(ex, 200, status);
                return true;
            }
            case "/api/apartment/cooling/extend" -> {
                ValloxService.CoolingStatus status = controller.extendVentilationCooling();
                sendOk(ex, 200, status);
                return true;
            }
            case "/api/apartment/boost" -> {
                ValloxService.BoostStatus status = controller.startVentilationBoost();
                sendOk(ex, 200, status);
                return true;
            }
            case "/api/apartment/boost/extend" -> {
                ValloxService.BoostStatus status = controller.extendVentilationBoost();
                sendOk(ex, 200, status);
                return true;
            }
            case "/api/apartment/fireplace" -> {
                ValloxService.FireplaceStatus status = controller.startVentilationFireplace();
                sendOk(ex, 200, status);
                return true;
            }
            case "/api/apartment/co2-auto" -> {
                Map<String, Object> body = readJsonBody(ex);
                Boolean enabled = Json.asBoolean(body.get("enabled"));
                if (enabled == null) {
                    sendError(ex, 400, "Missing boolean field 'enabled'");
                    return true;
                }
                Co2AutoControlService.AutoStatus status = controller.setCo2AutoEnabled(enabled);
                sendOk(ex, 200, status);
                return true;
            }
            case "/api/apartment/fireplace-auto" -> {
                Map<String, Object> body = readJsonBody(ex);
                Boolean enabled = Json.asBoolean(body.get("enabled"));
                if (enabled == null) {
                    sendError(ex, 400, "Missing boolean field 'enabled'");
                    return true;
                }
                boolean nextEnabled = controller.setFireplaceAutoEnabled(enabled);
                sendJson(ex, 200, Map.of("ok", true, "enabled", nextEnabled));
                return true;
            }
            case "/api/apartment/comfort" -> {
                Map<String, Object> body = readJsonBody(ex);
                Boolean on = Json.asBoolean(body.get("on"));
                if (on == null) {
                    sendError(ex, 400, "Missing boolean field 'on'");
                    return true;
                }
                controller.setComfortMode(on);
                sendJson(ex, 200, Map.of("ok", true, "on", on));
                return true;
            }
            case "/api/apartment/all-mode" -> {
                Map<String, Object> body = readJsonBody(ex);
                Boolean home = Json.asBoolean(body.get("home"));
                if (home == null) {
                    sendError(ex, 400, "Missing boolean field 'home'");
                    return true;
                }
                Boolean incVent = body.containsKey("includeVentilation")
                        ? Json.asBoolean(body.get("includeVentilation"))
                        : Boolean.TRUE;
                Boolean incComfort = body.containsKey("includeComfort")
                        ? Json.asBoolean(body.get("includeComfort"))
                        : Boolean.FALSE;
                List<String> written = controller.setAllMode(
                        home,
                        Boolean.TRUE.equals(incVent),
                        Boolean.TRUE.equals(incComfort));
                Map<String, Object> resp = new LinkedHashMap<>();
                resp.put("home", home);
                resp.put("written", written);
                sendOk(ex, 200, resp);
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    private boolean handleFireplaceRoute(HttpExchange ex, String method, String path) throws IOException {
        if ("/api/fireplace/on".equals(path) && ("GET".equals(method) || "POST".equals(method))) {
            ApartmentController.FireplaceApiOutcome outcome = controller.handleFireplaceApiCommand(true);
            Map<String, Object> resp = Json.toMap(outcome.status());
            if (outcome.accepted()) {
                resp.put("durationMinutes", ValloxService.API_FIREPLACE_DURATION_MINUTES);
            }
            resp.put("accepted", outcome.accepted());
            resp.put("ignored", !outcome.accepted());
            sendOk(ex, 200, resp);
            return true;
        }
        if ("/api/fireplace/off".equals(path) && ("GET".equals(method) || "POST".equals(method))) {
            ApartmentController.FireplaceApiOutcome outcome = controller.handleFireplaceApiCommand(false);
            Map<String, Object> resp = Json.toMap(outcome.status());
            resp.put("accepted", outcome.accepted());
            resp.put("ignored", !outcome.accepted());
            sendOk(ex, 200, resp);
            return true;
        }
        if ("/api/fireplace".equals(path) && "GET".equals(method)) {
            Map<String, Object> resp = Json.toMap(controller.valloxService().evaluateFireplace());
            resp.put("automaticEnabled", controller.isFireplaceAutoEnabled());
            sendOk(ex, 200, resp);
            return true;
        }
        if ("/api/fireplace".equals(path) && "POST".equals(method)) {
            Map<String, Object> body = readJsonBody(ex);
            Boolean enabled = body.containsKey("enabled")
                    ? Json.asBoolean(body.get("enabled"))
                    : Json.asBoolean(body.get("on"));
            if (enabled == null) {
                sendError(ex, 400, "Missing boolean field 'enabled' (or use /api/fireplace/on and /api/fireplace/off)");
                return true;
            }
            ApartmentController.FireplaceApiOutcome outcome = controller.handleFireplaceApiCommand(enabled);
            Map<String, Object> resp = Json.toMap(outcome.status());
            if (enabled && outcome.accepted()) {
                resp.put("durationMinutes", ValloxService.API_FIREPLACE_DURATION_MINUTES);
            }
            resp.put("accepted", outcome.accepted());
            resp.put("ignored", !outcome.accepted());
            sendOk(ex, 200, resp);
            return true;
        }
        return false;
    }

    private boolean handleValloxRoute(HttpExchange ex, String method, String path) throws IOException {
        if (!"POST".equals(method)) {
            return false;
        }
        if ("/api/vallox/target-temp".equals(path)) {
            Map<String, Object> body = readJsonBody(ex);
            Double val = body.containsKey("value")
                    ? Json.asDouble(body.get("value"))
                    : Json.asDouble(body.get("targetTemp"));
            if (val == null) {
                sendError(ex, 400, "Missing numeric field 'value'");
                return true;
            }
            var updated = controller.setValloxHomeAwayTargetTemp(val);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("value", updated.homeTargetTempC());
            resp.put("homeTargetTempC", updated.homeTargetTempC());
            resp.put("awayTargetTempC", updated.awayTargetTempC());
            sendOk(ex, 200, resp);
            return true;
        }
        if ("/api/vallox/mode-settings".equals(path)) {
            Map<String, Object> body = readJsonBody(ex);
            String mode = Json.asString(body.get("mode"));
            Integer fanSpeedPct = body.containsKey("fanSpeedPct") ? Json.asInt(body.get("fanSpeedPct")) : null;
            Integer extractFanPct = body.containsKey("extractFanPct") ? Json.asInt(body.get("extractFanPct")) : null;
            Integer supplyFanPct = body.containsKey("supplyFanPct") ? Json.asInt(body.get("supplyFanPct")) : null;
            Double targetTempC = body.containsKey("targetTempC") ? Json.asDouble(body.get("targetTempC")) : null;
            var updated = controller.updateValloxModeSettings(
                    mode, fanSpeedPct, extractFanPct, supplyFanPct, targetTempC);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("mode", mode);
            resp.put("homeSpeedPct", updated.homeSpeedPct());
            resp.put("homeTargetTempC", updated.homeTargetTempC());
            resp.put("awaySpeedPct", updated.awaySpeedPct());
            resp.put("awayTargetTempC", updated.awayTargetTempC());
            resp.put("boostSpeedPct", updated.boostSpeedPct());
            resp.put("boostTargetTempC", updated.boostTargetTempC());
            resp.put("extraExtractFanPct", updated.extraExtractFanPct());
            resp.put("extraSupplyFanPct", updated.extraSupplyFanPct());
            resp.put("extraTargetTempC", updated.extraTargetTempC());
            resp.put("fireplaceExtractFanPct", updated.fireplaceExtractFanPct());
            resp.put("fireplaceSupplyFanPct", updated.fireplaceSupplyFanPct());
            sendOk(ex, 200, resp);
            return true;
        }
        return false;
    }

    private boolean handleGaRoute(HttpExchange ex, String path) throws IOException {
        if ("/api/ga/read".equals(path)) {
            Map<String, Object> body = readJsonBody(ex);
            String ga = Json.asString(body.get("ga"));
            if (ga == null || ga.isBlank()) {
                controller.refreshAll();
                sendJson(ex, 200, Map.of("ok", true, "scope", "all"));
            } else {
                controller.readSingleGroupAddress(ga.trim());
                sendJson(ex, 200, Map.of("ok", true, "ga", ga.trim()));
            }
            return true;
        }
        if ("/api/ga/write".equals(path)) {
            Map<String, Object> body = readJsonBody(ex);
            String ga = Json.asString(body.get("ga"));
            Object val = body.get("value");
            if (ga == null || ga.isBlank() || val == null) {
                sendError(ex, 400, "Fields 'ga' and 'value' are required");
                return true;
            }
            controller.writeGroupAddress(ga.trim(), val);
            sendJson(ex, 200, Map.of("ok", true, "ga", ga.trim(), "value", val));
            return true;
        }
        return false;
    }

    private void handleRoomAction(HttpExchange ex, String path) throws IOException {
        String rest = path.substring("/api/rooms/".length());
        String[] parts = rest.split("/", -1);
        if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
            sendError(ex, 404, "Invalid room endpoint: " + path);
            return;
        }
        RoomId room = RoomId.fromId(parts[0]);
        if (room == null || room == RoomId.APARTMENT) {
            sendError(ex, 404, "Unknown room: " + parts[0]);
            return;
        }
        String action = parts[1];
        Map<String, Object> body = readJsonBody(ex);
        switch (action) {
            case "setpoint" -> {
                Double val = Json.asDouble(body.get("value"));
                if (val == null) {
                    sendError(ex, 400, "Missing numeric field 'value'");
                    return;
                }
                controller.setRoomSetpoint(room, val);
                sendJson(ex, 200, Map.of("ok", true, "room", room.id(), "setpoint", val));
            }
            case "mode" -> {
                Boolean home = Json.asBoolean(body.get("home"));
                if (home == null) {
                    sendError(ex, 400, "Missing boolean field 'home'");
                    return;
                }
                controller.setRoomMode(room, home);
                sendJson(ex, 200, Map.of("ok", true, "room", room.id(), "home", home));
            }
            default -> sendError(ex, 404, "Unknown room action: " + action);
        }
    }

    private record TimerCommonFields(String name, List<String> days, int hour, int minute) {}
    private record BaosTimerFields(TimerCommonFields common, int dpId, Object value) {}
    private record CoolingTimerFields(TimerCommonFields common, int durationMinutes) {}
    private record ValloxTempTimerFields(TimerCommonFields common, double targetTemp) {}

    private interface TimerItemOps {
        void update(int id, Map<String, Object> body) throws IOException;
        void setEnabled(int id, boolean enabled) throws IOException;
        void delete(int id) throws IOException;
    }

    private static TimerCommonFields parseTimerCommon(Map<String, Object> body, String requiredMsg) {
        String name = Json.asString(body.get("name"));
        Integer hour = Json.asInt(body.get("hour"));
        Integer minute = Json.asInt(body.get("minute"));
        List<Object> rawDays = Json.asList(body.get("days"));
        if (name == null || hour == null || minute == null || rawDays == null) {
            throw new IllegalArgumentException(requiredMsg);
        }
        List<String> days = rawDays.stream().map(String::valueOf).toList();
        return new TimerCommonFields(name, days, hour, minute);
    }

    private static BaosTimerFields parseBaosTimerBody(Map<String, Object> body) {
        String msg = "Fields 'name', 'dpId', 'value', 'days', 'hour', and 'minute' are required";
        TimerCommonFields c = parseTimerCommon(body, msg);
        Integer dpId = Json.asInt(body.get("dpId"));
        Object value = body.get("value");
        if (dpId == null || value == null) {
            throw new IllegalArgumentException(msg);
        }
        return new BaosTimerFields(c, dpId, value);
    }

    private static CoolingTimerFields parseCoolingTimerBody(Map<String, Object> body) {
        String msg = "Fields 'name', 'durationMinutes', 'days', 'hour', and 'minute' are required";
        TimerCommonFields c = parseTimerCommon(body, msg);
        Integer duration = Json.asInt(body.get("durationMinutes"));
        if (duration == null) {
            throw new IllegalArgumentException(msg);
        }
        return new CoolingTimerFields(c, duration);
    }

    private static ValloxTempTimerFields parseValloxTempTimerBody(Map<String, Object> body) {
        String msg = "Fields 'name', 'targetTemp', 'days', 'hour', and 'minute' are required";
        TimerCommonFields c = parseTimerCommon(body, msg);
        Double targetTemp = body.containsKey("targetTemp")
                ? Json.asDouble(body.get("targetTemp"))
                : Json.asDouble(body.get("value"));
        if (targetTemp == null) {
            throw new IllegalArgumentException(msg);
        }
        return new ValloxTempTimerFields(c, targetTemp);
    }

    private void handleTimerCrudItem(
            HttpExchange ex, String method, String path, String prefix, String idLabel, TimerItemOps ops
    ) throws IOException {
        String rest = path.substring(prefix.length());
        String[] parts = rest.split("/", -1);
        if (parts.length == 0 || parts[0].isEmpty()) {
            sendError(ex, 404, "Endpoint not found: " + method + " " + path);
            return;
        }
        int timerId;
        try {
            timerId = Integer.parseInt(parts[0]);
        } catch (NumberFormatException nfe) {
            sendError(ex, 400, "Invalid " + idLabel + ": " + parts[0]);
            return;
        }
        if (parts.length == 1 && "PUT".equals(method)) {
            ops.update(timerId, readJsonBody(ex));
            sendJson(ex, 200, Map.of("ok", true, "id", timerId));
            return;
        }
        if (parts.length == 1 && "DELETE".equals(method)) {
            ops.delete(timerId);
            sendJson(ex, 200, Map.of("ok", true, "deletedId", timerId));
            return;
        }
        if (parts.length == 2 && "enabled".equals(parts[1]) && "POST".equals(method)) {
            Map<String, Object> body = readJsonBody(ex);
            Boolean enabled = Json.asBoolean(body.get("enabled"));
            if (enabled == null) {
                sendError(ex, 400, "Missing boolean field 'enabled'");
                return;
            }
            ops.setEnabled(timerId, enabled);
            sendJson(ex, 200, Map.of("ok", true, "id", timerId, "enabled", enabled));
            return;
        }
        sendError(ex, 404, "Endpoint not found: " + method + " " + path);
    }

    private void handleCreateTimer(HttpExchange ex) throws IOException {
        BaosTimerFields f = parseBaosTimerBody(readJsonBody(ex));
        int id = controller.createWeeklyTimer(
                f.common().name(), f.dpId(), f.value(), f.common().days(), f.common().hour(), f.common().minute());
        sendJson(ex, 201, Map.of("ok", true, "id", id));
    }

    private void handleTimerItem(HttpExchange ex, String method, String path) throws IOException {
        handleTimerCrudItem(ex, method, path, "/api/timers/", "timer id", new TimerItemOps() {
            @Override
            public void update(int id, Map<String, Object> body) throws IOException {
                BaosTimerFields f = parseBaosTimerBody(body);
                controller.updateWeeklyTimer(
                        id, f.common().name(), f.dpId(), f.value(), f.common().days(), f.common().hour(), f.common().minute());
            }

            @Override
            public void setEnabled(int id, boolean enabled) throws IOException {
                controller.setTimerEnabled(id, enabled);
            }

            @Override
            public void delete(int id) throws IOException {
                controller.deleteTimer(id);
            }
        });
    }

    private void handleCreateCoolingTimer(HttpExchange ex) throws IOException {
        CoolingTimerFields f = parseCoolingTimerBody(readJsonBody(ex));
        int id = controller.createCoolingTimer(
                f.common().name(), f.durationMinutes(), f.common().days(), f.common().hour(), f.common().minute());
        sendJson(ex, 201, Map.of("ok", true, "id", id));
    }

    private void handleCoolingTimerItem(HttpExchange ex, String method, String path) throws IOException {
        handleTimerCrudItem(ex, method, path, "/api/cooling-timers/", "cooling timer id", new TimerItemOps() {
            @Override
            public void update(int id, Map<String, Object> body) {
                CoolingTimerFields f = parseCoolingTimerBody(body);
                controller.updateCoolingTimer(
                        id, f.common().name(), f.durationMinutes(), f.common().days(), f.common().hour(), f.common().minute());
            }

            @Override
            public void setEnabled(int id, boolean enabled) {
                controller.setCoolingTimerEnabled(id, enabled);
            }

            @Override
            public void delete(int id) {
                controller.deleteCoolingTimer(id);
            }
        });
    }

    private void handleCreateValloxTempTimer(HttpExchange ex) throws IOException {
        ValloxTempTimerFields f = parseValloxTempTimerBody(readJsonBody(ex));
        int id = controller.createValloxTempTimer(
                f.common().name(), f.targetTemp(), f.common().days(), f.common().hour(), f.common().minute());
        sendJson(ex, 201, Map.of("ok", true, "id", id));
    }

    private void handleValloxTempTimerItem(HttpExchange ex, String method, String path) throws IOException {
        handleTimerCrudItem(ex, method, path, "/api/vallox-temp-timers/", "Vallox temp timer id", new TimerItemOps() {
            @Override
            public void update(int id, Map<String, Object> body) {
                ValloxTempTimerFields f = parseValloxTempTimerBody(body);
                controller.updateValloxTempTimer(
                        id, f.common().name(), f.targetTemp(), f.common().days(), f.common().hour(), f.common().minute());
            }

            @Override
            public void setEnabled(int id, boolean enabled) {
                controller.setValloxTempTimerEnabled(id, enabled);
            }

            @Override
            public void delete(int id) {
                controller.deleteValloxTempTimer(id);
            }
        });
    }

    private void handleSse(HttpExchange ex) throws IOException {
        if (!sseHub.canAcceptClient()) {
            sendError(ex, 503, "Too many live SSE clients");
            return;
        }
        // Build initial snapshot (state + 7-day temp/cell log, omitting unused Logs tab buffers)
        // BEFORE committing 200 headers so any error returns a clean HTTP error.
        String initialStateJson = Json.stringify(controller.sseInitialSnapshotForJoiningClient(), 8192);

        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", "text/event-stream; charset=utf-8");
        h.set("Cache-Control", "no-cache, no-transform");
        h.set("Connection", "keep-alive");
        h.set("X-Accel-Buffering", "no");
        ex.sendResponseHeaders(200, 0);

        OutputStream out = ex.getResponseBody();
        String clientId = sanitizeClientId(queryParam(ex, "cid"));
        SseHub.Client client = sseHub.tryRegister(clientId, out, "state", initialStateJson);
        if (client == null) {
            ex.close();
            return;
        }
        try {
            client.awaitClose();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Exception ex2) {
            LOG.log(Level.FINE, "SSE connection ended: " + ex2.getMessage());
        } finally {
            sseHub.unregister(client);
            ex.close();
        }
    }

    private void handleStatic(HttpExchange ex) {
        try {
            String method = ex.getRequestMethod();
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                sendError(ex, 405, "Method not allowed");
                return;
            }
            String reqPath = ex.getRequestURI().getPath();
            if ("/".equals(reqPath) || reqPath.isEmpty()) {
                reqPath = "/index.html";
            }
            if (reqPath.contains("..") || reqPath.contains("\\")) {
                sendError(ex, 400, "Invalid path");
                return;
            }
            CachedAsset asset = staticAssets.get(reqPath);
            if (asset == null) {
                sendError(ex, 404, "Not found");
                return;
            }
            Headers h = ex.getResponseHeaders();
            h.set("Content-Type", asset.contentType());
            h.set("Cache-Control", "no-cache");
            h.set("ETag", asset.etag());
            h.set("X-Content-Type-Options", "nosniff");
            h.set("X-Frame-Options", "DENY");

            String ifNoneMatch = ex.getRequestHeaders().getFirst("If-None-Match");
            if (etagMatches(ifNoneMatch, asset.etag())) {
                ex.sendResponseHeaders(304, -1);
                return;
            }
            if ("HEAD".equals(method)) {
                h.set("Content-Length", String.valueOf(asset.bytes().length));
                ex.sendResponseHeaders(200, -1);
            } else {
                ex.sendResponseHeaders(200, asset.bytes().length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(asset.bytes());
                }
            }
        } catch (IOException ioe) {
            LOG.log(Level.FINE, "Static response I/O error: " + ioe.getMessage());
        } finally {
            ex.close();
        }
    }

    private static StaticAssetsBundle loadStaticAssets() throws IOException {
        Map<String, byte[]> rawByPath = new LinkedHashMap<>();
        MessageDigest assetDigest;
        MessageDigest bundleDigest;
        try {
            assetDigest = MessageDigest.getInstance("SHA-256");
            bundleDigest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
        List<String> sortedPaths = STATIC_ALLOWLIST.stream().sorted().toList();
        for (String path : sortedPaths) {
            try (InputStream is = WebServer.class.getResourceAsStream("/static" + path)) {
                if (is == null) {
                    LOG.warning("Missing static web asset on classpath: /static" + path);
                    continue;
                }
                byte[] bytes = is.readAllBytes();
                rawByPath.put(path, bytes);
                bundleDigest.update(path.getBytes(StandardCharsets.UTF_8));
                bundleDigest.update((byte) 0);
                bundleDigest.update(bytes);
                bundleDigest.update((byte) 0);
            }
        }
        String uiHash = HexFormat.of().formatHex(bundleDigest.digest(), 0, 8);

        Map<String, CachedAsset> map = new LinkedHashMap<>();
        for (Map.Entry<String, byte[]> entry : rawByPath.entrySet()) {
            String path = entry.getKey();
            byte[] bytes = entry.getValue();
            if ("/index.html".equals(path)) {
                bytes = injectUiHashIntoIndexHtml(bytes, uiHash);
            }
            byte[] hash = assetDigest.digest(bytes);
            String etag = "\"" + HexFormat.of().formatHex(hash, 0, 8) + "\"";
            map.put(path, new CachedAsset(bytes, contentTypeFor(path), etag));
        }
        return new StaticAssetsBundle(Map.copyOf(map), uiHash);
    }

    private static byte[] injectUiHashIntoIndexHtml(byte[] rawBytes, String uiHash) {
        String html = new String(rawBytes, StandardCharsets.UTF_8);
        String rendered = html
                .replace("__UI_HASH__", uiHash)
                .replace("href=\"/css/base.css\"", "href=\"/css/base.css?v=" + uiHash + "\"")
                .replace("href=\"/css/dashboard.css\"", "href=\"/css/dashboard.css?v=" + uiHash + "\"")
                .replace("href=\"/css/views.css\"", "href=\"/css/views.css?v=" + uiHash + "\"")
                .replace("src=\"/js/main.js\"", "src=\"/js/main.js?v=" + uiHash + "\"");
        return rendered.getBytes(StandardCharsets.UTF_8);
    }

    private static boolean etagMatches(String ifNoneMatch, String etag) {
        if (ifNoneMatch == null || ifNoneMatch.isBlank()) {
            return false;
        }
        String trimmed = ifNoneMatch.trim();
        if ("*".equals(trimmed)) {
            return true;
        }
        for (String part : trimmed.split(",")) {
            String token = part.trim();
            if (token.startsWith("W/")) {
                token = token.substring(2).trim();
            }
            if (token.equals(etag)) {
                return true;
            }
        }
        return false;
    }

    private static String sanitizeClientId(String raw) {
        if (raw == null || raw.isBlank() || raw.length() > 64) {
            return null;
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '-' || c == '_';
            if (!ok) {
                return null;
            }
        }
        return raw;
    }

    private static String queryParam(HttpExchange ex, String key) {
        String rawQuery = ex.getRequestURI().getRawQuery();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return null;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            if (key.equals(k)) {
                return eq >= 0 ? pair.substring(eq + 1) : "";
            }
        }
        return null;
    }

    private static long parseLongQueryParam(HttpExchange ex, String key, long def) {
        String raw = queryParam(ex, key);
        if (raw == null || raw.isBlank()) {
            return def;
        }
        try {
            return Math.max(0L, Long.parseLong(raw.trim()));
        } catch (NumberFormatException nfe) {
            return def;
        }
    }

    private static Map<String, Object> readJsonBody(HttpExchange ex) throws IOException {
        byte[] raw = ex.getRequestBody().readNBytes(MAX_JSON_BODY_BYTES + 1);
        if (raw.length > MAX_JSON_BODY_BYTES) {
            throw new IllegalArgumentException("Request body exceeds maximum size of " + MAX_JSON_BODY_BYTES + " bytes");
        }
        String text = new String(raw, StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) {
            return Map.of();
        }
        return Json.parseObject(text);
    }

    private static void sendOk(HttpExchange ex, int status, Record body) {
        sendOk(ex, status, Json.toMap(body));
    }

    private static void sendOk(HttpExchange ex, int status, Map<String, Object> body) {
        Map<String, Object> resp = new LinkedHashMap<>(body);
        resp.put("ok", true);
        sendJson(ex, status, resp);
    }

    private static void sendJson(HttpExchange ex, int status, Object obj) {
        byte[] bytes = Json.stringify(obj).getBytes(StandardCharsets.UTF_8);
        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", "application/json; charset=utf-8");
        h.set("Cache-Control", "no-store");
        h.set("X-Content-Type-Options", "nosniff");
        h.set("X-Frame-Options", "DENY");
        try {
            ex.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        } catch (IOException ioe) {
            LOG.log(Level.FINE, "JSON response I/O error: " + ioe.getMessage());
        } finally {
            ex.close();
        }
    }

    private static void sendError(HttpExchange ex, int status, String message) {
        sendJson(ex, status, Map.of("ok", false, "error", message != null ? message : "Error"));
    }

    private static void sendErrorQuietly(HttpExchange ex, int status, String message) {
        sendError(ex, status, message);
    }

    private static String contentTypeFor(String path) {
        if (path.endsWith(".html"))
            return "text/html; charset=utf-8";
        if (path.endsWith(".css"))
            return "text/css; charset=utf-8";
        if (path.endsWith(".js"))
            return "application/javascript; charset=utf-8";
        if (path.endsWith(".svg"))
            return "image/svg+xml";
        if (path.endsWith(".json"))
            return "application/json; charset=utf-8";
        if (path.endsWith(".ico"))
            return "image/x-icon";
        return "application/octet-stream";
    }

    @Override
    public void close() {
        server.stop(1);
        executor.shutdownNow();
    }
}
