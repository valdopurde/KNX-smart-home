package ee.knx.web;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import ee.knx.json.Json;
import ee.knx.model.RoomId;
import ee.knx.service.ApartmentController;
import ee.knx.service.CoolingService;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

    private final HttpServer server;
    private final ExecutorService executor;
    private final ApartmentController controller;
    private final SseHub sseHub;

    public WebServer(String bindAddress, int port, ApartmentController controller, SseHub sseHub) throws IOException {
        this.controller = controller;
        this.sseHub = sseHub;
        this.server = HttpServer.create(new InetSocketAddress(bindAddress, port), 0);
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.server.setExecutor(executor);

        server.createContext("/api/", this::handleApi);
        server.createContext("/", this::handleStatic);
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
                sendJson(ex, 200, controller.snapshot());
                return;
            }
            if ("GET".equals(method) && "/api/events".equals(path)) {
                handleSse(ex);
                return;
            }
            if ("GET".equals(method) && "/api/health".equals(path)) {
                sendJson(ex, 200, Map.of("status", "ok"));
                return;
            }
            if ("POST".equals(method) && "/api/apartment/ventilation".equals(path)) {
                Map<String, Object> body = readJsonBody(ex);
                Boolean home = Json.asBoolean(body.get("home"));
                if (home == null) {
                    sendError(ex, 400, "Missing boolean field 'home'");
                    return;
                }
                controller.setVentilation(home);
                sendJson(ex, 200, Map.of("ok", true, "home", home));
                return;
            }
            if ("POST".equals(method) && "/api/apartment/cooling".equals(path)) {
                CoolingService.CoolingStatus status = controller.startVentilationCooling();
                Map<String, Object> resp = new LinkedHashMap<>(status.toMap());
                resp.put("ok", true);
                sendJson(ex, 200, resp);
                return;
            }
            if ("POST".equals(method) && "/api/apartment/fireplace".equals(path)) {
                CoolingService.FireplaceStatus status = controller.startVentilationFireplace();
                Map<String, Object> resp = new LinkedHashMap<>(status.toMap());
                resp.put("ok", true);
                sendJson(ex, 200, resp);
                return;
            }
            if (("/api/fireplace/on".equals(path) && ("GET".equals(method) || "POST".equals(method)))) {
                CoolingService.FireplaceStatus status = controller.enableFireplaceFromApi();
                Map<String, Object> resp = new LinkedHashMap<>(status.toMap());
                resp.put("ok", true);
                resp.put("durationMinutes", CoolingService.API_FIREPLACE_DURATION_MINUTES);
                sendJson(ex, 200, resp);
                return;
            }
            if (("/api/fireplace/off".equals(path) && ("GET".equals(method) || "POST".equals(method)))) {
                CoolingService.FireplaceStatus status = controller.disableFireplaceFromApi();
                Map<String, Object> resp = new LinkedHashMap<>(status.toMap());
                resp.put("ok", true);
                sendJson(ex, 200, resp);
                return;
            }
            if ("/api/fireplace".equals(path) && "GET".equals(method)) {
                Map<String, Object> resp = new LinkedHashMap<>(controller.coolingService().evaluateFireplace().toMap());
                resp.put("ok", true);
                sendJson(ex, 200, resp);
                return;
            }
            if ("/api/fireplace".equals(path) && "POST".equals(method)) {
                Map<String, Object> body = readJsonBody(ex);
                Boolean enabled = body.containsKey("enabled")
                        ? Json.asBoolean(body.get("enabled"))
                        : Json.asBoolean(body.get("on"));
                if (enabled == null) {
                    sendError(ex, 400, "Missing boolean field 'enabled' (or use /api/fireplace/on and /api/fireplace/off)");
                    return;
                }
                CoolingService.FireplaceStatus status = enabled
                        ? controller.enableFireplaceFromApi()
                        : controller.disableFireplaceFromApi();
                Map<String, Object> resp = new LinkedHashMap<>(status.toMap());
                resp.put("ok", true);
                sendJson(ex, 200, resp);
                return;
            }
            if ("POST".equals(method) && "/api/apartment/comfort".equals(path)) {
                Map<String, Object> body = readJsonBody(ex);
                Boolean on = Json.asBoolean(body.get("on"));
                if (on == null) {
                    sendError(ex, 400, "Missing boolean field 'on'");
                    return;
                }
                controller.setComfortMode(on);
                sendJson(ex, 200, Map.of("ok", true, "on", on));
                return;
            }
            if ("POST".equals(method) && "/api/apartment/all-mode".equals(path)) {
                Map<String, Object> body = readJsonBody(ex);
                Boolean home = Json.asBoolean(body.get("home"));
                if (home == null) {
                    sendError(ex, 400, "Missing boolean field 'home'");
                    return;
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
                resp.put("ok", true);
                resp.put("home", home);
                resp.put("written", written);
                sendJson(ex, 200, resp);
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
            if ("POST".equals(method) && "/api/vallox/target-temp".equals(path)) {
                Map<String, Object> body = readJsonBody(ex);
                Double val = body.containsKey("value")
                        ? Json.asDouble(body.get("value"))
                        : Json.asDouble(body.get("targetTemp"));
                if (val == null) {
                    sendError(ex, 400, "Missing numeric field 'value'");
                    return;
                }
                var updated = controller.setValloxHomeAwayTargetTemp(val);
                Map<String, Object> resp = new LinkedHashMap<>();
                resp.put("ok", true);
                resp.put("value", updated.homeTargetTempC());
                resp.put("homeTargetTempC", updated.homeTargetTempC());
                resp.put("awayTargetTempC", updated.awayTargetTempC());
                sendJson(ex, 200, resp);
                return;
            }
            if ("POST".equals(method) && "/api/vallox/mode-settings".equals(path)) {
                Map<String, Object> body = readJsonBody(ex);
                String mode = Json.asString(body.get("mode"));
                Integer fanSpeedPct = body.containsKey("fanSpeedPct") ? Json.asInt(body.get("fanSpeedPct")) : null;
                Integer extractFanPct = body.containsKey("extractFanPct") ? Json.asInt(body.get("extractFanPct")) : null;
                Integer supplyFanPct = body.containsKey("supplyFanPct") ? Json.asInt(body.get("supplyFanPct")) : null;
                Double targetTempC = body.containsKey("targetTempC") ? Json.asDouble(body.get("targetTempC")) : null;
                var updated = controller.updateValloxModeSettings(
                        mode, fanSpeedPct, extractFanPct, supplyFanPct, targetTempC);
                Map<String, Object> resp = new LinkedHashMap<>();
                resp.put("ok", true);
                resp.put("mode", mode);
                resp.put("homeSpeedPct", updated.homeSpeedPct());
                resp.put("homeTargetTempC", updated.homeTargetTempC());
                resp.put("awaySpeedPct", updated.awaySpeedPct());
                resp.put("awayTargetTempC", updated.awayTargetTempC());
                resp.put("extraExtractFanPct", updated.extraExtractFanPct());
                resp.put("extraSupplyFanPct", updated.extraSupplyFanPct());
                resp.put("extraTargetTempC", updated.extraTargetTempC());
                resp.put("fireplaceExtractFanPct", updated.fireplaceExtractFanPct());
                resp.put("fireplaceSupplyFanPct", updated.fireplaceSupplyFanPct());
                sendJson(ex, 200, resp);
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
            if ("POST".equals(method) && "/api/ga/read".equals(path)) {
                Map<String, Object> body = readJsonBody(ex);
                String ga = Json.asString(body.get("ga"));
                if (ga == null || ga.isBlank()) {
                    controller.refreshAll();
                    sendJson(ex, 200, Map.of("ok", true, "scope", "all"));
                } else {
                    controller.readSingleGroupAddress(ga.trim());
                    sendJson(ex, 200, Map.of("ok", true, "ga", ga.trim()));
                }
                return;
            }
            if ("POST".equals(method) && "/api/ga/write".equals(path)) {
                Map<String, Object> body = readJsonBody(ex);
                String ga = Json.asString(body.get("ga"));
                Object val = body.get("value");
                if (ga == null || ga.isBlank() || val == null) {
                    sendError(ex, 400, "Fields 'ga' and 'value' are required");
                    return;
                }
                controller.writeGroupAddress(ga.trim(), val);
                sendJson(ex, 200, Map.of("ok", true, "ga", ga.trim(), "value", val));
                return;
            }
            sendError(ex, 404, "Endpoint not found: " + method + " " + path);
        } catch (IllegalArgumentException iae) {
            sendErrorQuietly(ex, 400, iae.getMessage());
        } catch (Exception e) {
            LOG.log(Level.WARNING, "API error on " + method + " " + path + ": " + e.getMessage());
            sendErrorQuietly(ex, 502, e.getMessage() != null ? e.getMessage() : "Gateway communication error");
        }
    }

    private void handleRoomAction(HttpExchange ex, String path) throws IOException {
        String rest = path.substring("/api/rooms/".length());
        String[] parts = rest.split("/");
        if (parts.length != 2) {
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

    private record TimerRequest(
            String name,
            int dpId,
            Object value,
            List<String> days,
            int hour,
            int minute) {
    }

    private static TimerRequest parseTimerRequest(HttpExchange ex) throws IOException {
        Map<String, Object> body = readJsonBody(ex);
        String name = Json.asString(body.get("name"));
        Integer dpId = Json.asInt(body.get("dpId"));
        Object value = body.get("value");
        Integer hour = Json.asInt(body.get("hour"));
        Integer minute = Json.asInt(body.get("minute"));
        List<Object> rawDays = Json.asList(body.get("days"));
        if (name == null || dpId == null || value == null || hour == null || minute == null || rawDays == null) {
            throw new IllegalArgumentException(
                    "Fields 'name', 'dpId', 'value', 'days', 'hour', and 'minute' are required");
        }
        List<String> days = rawDays.stream().map(String::valueOf).toList();
        return new TimerRequest(name, dpId, value, days, hour, minute);
    }

    private void handleCreateTimer(HttpExchange ex) throws IOException {
        TimerRequest req = parseTimerRequest(ex);
        int id = controller.createWeeklyTimer(req.name(), req.dpId(), req.value(), req.days(), req.hour(),
                req.minute());
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("id", id);
        sendJson(ex, 201, resp);
    }

    private void handleTimerItem(HttpExchange ex, String method, String path) throws IOException {
        String rest = path.substring("/api/timers/".length());
        String[] parts = rest.split("/");
        int timerId;
        try {
            timerId = Integer.parseInt(parts[0]);
        } catch (NumberFormatException nfe) {
            sendError(ex, 400, "Invalid timer id: " + parts[0]);
            return;
        }
        if (parts.length == 1 && "PUT".equals(method)) {
            TimerRequest req = parseTimerRequest(ex);
            controller.updateWeeklyTimer(timerId, req.name(), req.dpId(), req.value(), req.days(), req.hour(),
                    req.minute());
            sendJson(ex, 200, Map.of("ok", true, "id", timerId));
            return;
        }
        if (parts.length == 1 && "DELETE".equals(method)) {
            controller.deleteTimer(timerId);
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
            controller.setTimerEnabled(timerId, enabled);
            sendJson(ex, 200, Map.of("ok", true, "id", timerId, "enabled", enabled));
            return;
        }
        sendError(ex, 404, "Endpoint not found: " + method + " " + path);
    }

    private record CoolingTimerRequest(
            String name,
            int durationMinutes,
            List<String> days,
            int hour,
            int minute) {
    }

    private static CoolingTimerRequest parseCoolingTimerRequest(HttpExchange ex) throws IOException {
        Map<String, Object> body = readJsonBody(ex);
        String name = Json.asString(body.get("name"));
        Integer duration = Json.asInt(body.get("durationMinutes"));
        Integer hour = Json.asInt(body.get("hour"));
        Integer minute = Json.asInt(body.get("minute"));
        List<Object> rawDays = Json.asList(body.get("days"));
        if (name == null || duration == null || hour == null || minute == null || rawDays == null) {
            throw new IllegalArgumentException(
                    "Fields 'name', 'durationMinutes', 'days', 'hour', and 'minute' are required");
        }
        List<String> days = rawDays.stream().map(String::valueOf).toList();
        return new CoolingTimerRequest(name, duration, days, hour, minute);
    }

    private void handleCreateCoolingTimer(HttpExchange ex) throws IOException {
        CoolingTimerRequest req = parseCoolingTimerRequest(ex);
        int id = controller.createCoolingTimer(req.name(), req.durationMinutes(), req.days(), req.hour(), req.minute());
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("id", id);
        sendJson(ex, 201, resp);
    }

    private void handleCoolingTimerItem(HttpExchange ex, String method, String path) throws IOException {
        String rest = path.substring("/api/cooling-timers/".length());
        String[] parts = rest.split("/");
        int timerId;
        try {
            timerId = Integer.parseInt(parts[0]);
        } catch (NumberFormatException nfe) {
            sendError(ex, 400, "Invalid cooling timer id: " + parts[0]);
            return;
        }
        if (parts.length == 1 && "PUT".equals(method)) {
            CoolingTimerRequest req = parseCoolingTimerRequest(ex);
            controller.updateCoolingTimer(timerId, req.name(), req.durationMinutes(), req.days(), req.hour(), req.minute());
            sendJson(ex, 200, Map.of("ok", true, "id", timerId));
            return;
        }
        if (parts.length == 1 && "DELETE".equals(method)) {
            controller.deleteCoolingTimer(timerId);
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
            controller.setCoolingTimerEnabled(timerId, enabled);
            sendJson(ex, 200, Map.of("ok", true, "id", timerId, "enabled", enabled));
            return;
        }
        sendError(ex, 404, "Endpoint not found: " + method + " " + path);
    }

    private record ValloxTempTimerRequest(
            String name,
            double targetTemp,
            List<String> days,
            int hour,
            int minute) {
    }

    private static ValloxTempTimerRequest parseValloxTempTimerRequest(HttpExchange ex) throws IOException {
        Map<String, Object> body = readJsonBody(ex);
        String name = Json.asString(body.get("name"));
        Double targetTemp = body.containsKey("targetTemp")
                ? Json.asDouble(body.get("targetTemp"))
                : Json.asDouble(body.get("value"));
        Integer hour = Json.asInt(body.get("hour"));
        Integer minute = Json.asInt(body.get("minute"));
        List<Object> rawDays = Json.asList(body.get("days"));
        if (name == null || targetTemp == null || hour == null || minute == null || rawDays == null) {
            throw new IllegalArgumentException(
                    "Fields 'name', 'targetTemp', 'days', 'hour', and 'minute' are required");
        }
        List<String> days = rawDays.stream().map(String::valueOf).toList();
        return new ValloxTempTimerRequest(name, targetTemp, days, hour, minute);
    }

    private void handleCreateValloxTempTimer(HttpExchange ex) throws IOException {
        ValloxTempTimerRequest req = parseValloxTempTimerRequest(ex);
        int id = controller.createValloxTempTimer(req.name(), req.targetTemp(), req.days(), req.hour(), req.minute());
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("id", id);
        sendJson(ex, 201, resp);
    }

    private void handleValloxTempTimerItem(HttpExchange ex, String method, String path) throws IOException {
        String rest = path.substring("/api/vallox-temp-timers/".length());
        String[] parts = rest.split("/");
        int timerId;
        try {
            timerId = Integer.parseInt(parts[0]);
        } catch (NumberFormatException nfe) {
            sendError(ex, 400, "Invalid Vallox temp timer id: " + parts[0]);
            return;
        }
        if (parts.length == 1 && "PUT".equals(method)) {
            ValloxTempTimerRequest req = parseValloxTempTimerRequest(ex);
            controller.updateValloxTempTimer(timerId, req.name(), req.targetTemp(), req.days(), req.hour(), req.minute());
            sendJson(ex, 200, Map.of("ok", true, "id", timerId));
            return;
        }
        if (parts.length == 1 && "DELETE".equals(method)) {
            controller.deleteValloxTempTimer(timerId);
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
            controller.setValloxTempTimerEnabled(timerId, enabled);
            sendJson(ex, 200, Map.of("ok", true, "id", timerId, "enabled", enabled));
            return;
        }
        sendError(ex, 404, "Endpoint not found: " + method + " " + path);
    }

    private void handleSse(HttpExchange ex) throws IOException {
        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", "text/event-stream; charset=utf-8");
        h.set("Cache-Control", "no-cache, no-transform");
        h.set("Connection", "keep-alive");
        h.set("X-Accel-Buffering", "no");
        ex.sendResponseHeaders(200, 0);

        OutputStream out = ex.getResponseBody();
        SseHub.Client client = sseHub.register(out);
        try {
            sseHub.sendEvent(client, "state", Json.stringify(controller.snapshot()));
            client.awaitClose();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } finally {
            sseHub.unregister(client);
            ex.close();
        }
    }

    private void handleStatic(HttpExchange ex) throws IOException {
        if (!"GET".equals(ex.getRequestMethod()) && !"HEAD".equals(ex.getRequestMethod())) {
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
        String resourcePath = "/static" + reqPath;
        try (InputStream is = WebServer.class.getResourceAsStream(resourcePath)) {
            if (is == null) {
                sendError(ex, 404, "Not found");
                return;
            }
            byte[] bytes = is.readAllBytes();
            Headers h = ex.getResponseHeaders();
            h.set("Content-Type", contentTypeFor(reqPath));
            h.set("Cache-Control", "no-cache");
            if ("HEAD".equals(ex.getRequestMethod())) {
                ex.sendResponseHeaders(200, -1);
            } else {
                ex.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(bytes);
                }
            }
        } finally {
            ex.close();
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

    private static void sendJson(HttpExchange ex, int status, Object obj) throws IOException {
        byte[] bytes = Json.stringify(obj).getBytes(StandardCharsets.UTF_8);
        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", "application/json; charset=utf-8");
        h.set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        } finally {
            ex.close();
        }
    }

    private static void sendError(HttpExchange ex, int status, String message) throws IOException {
        sendJson(ex, status, Map.of("ok", false, "error", message != null ? message : "Error"));
    }

    private static void sendErrorQuietly(HttpExchange ex, int status, String message) {
        try {
            sendError(ex, status, message);
        } catch (IOException ignored) {
            ex.close();
        }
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
