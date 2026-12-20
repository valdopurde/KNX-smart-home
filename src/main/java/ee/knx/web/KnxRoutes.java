package ee.knx.web;

import com.sun.net.httpserver.HttpExchange;
import ee.knx.json.Json;
import ee.knx.model.RoomId;
import ee.knx.service.VacationModeService;
import ee.knx.service.finetune.HeatingFinetuneService;
import ee.knx.service.knx.KnxWriteRouter;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * REST route handlers for KNX apartment modes, per-room setpoints/modes, and direct group-address I/O.
 * Talks directly to {@link KnxWriteRouter}.
 */
final class KnxRoutes {

    private final KnxWriteRouter writeRouter;
    private final VacationModeService vacationModeService;
    private final HeatingFinetuneService heatingFinetuneService;
    private final Runnable refreshAll;

    KnxRoutes(
            KnxWriteRouter writeRouter,
            VacationModeService vacationModeService,
            HeatingFinetuneService heatingFinetuneService,
            Runnable refreshAll
    ) {
        this.writeRouter = writeRouter;
        this.vacationModeService = vacationModeService;
        this.heatingFinetuneService = heatingFinetuneService;
        this.refreshAll = refreshAll;
    }

    boolean handle(HttpExchange ex, String method, String path) throws IOException {
        if (!"POST".equals(method)) {
            return false;
        }
        if (path.startsWith("/api/apartment/")) {
            return handleApartmentKnxRoute(ex, path);
        }
        if (path.startsWith("/api/rooms/")) {
            handleRoomAction(ex, path);
            return true;
        }
        if (path.startsWith("/api/ga/")) {
            return handleGaRoute(ex, path);
        }
        return false;
    }

    private boolean handleApartmentKnxRoute(HttpExchange ex, String path) throws IOException {
        switch (path) {
            case "/api/apartment/ventilation" -> {
                Map<String, @Nullable Object> body = HttpIO.readJsonBody(ex);
                Boolean home = Json.asBoolean(body.get("home"));
                if (home == null) {
                    HttpIO.sendError(ex, 400, "Missing boolean field 'home'");
                    return true;
                }
                writeRouter.setVentilation(home);
                HttpIO.sendJson(ex, 200, Map.of("ok", true, "home", home));
                return true;
            }
            case "/api/apartment/comfort" -> {
                Map<String, @Nullable Object> body = HttpIO.readJsonBody(ex);
                Boolean on = Json.asBoolean(body.get("on"));
                if (on == null) {
                    HttpIO.sendError(ex, 400, "Missing boolean field 'on'");
                    return true;
                }
                writeRouter.setComfortMode(on);
                HttpIO.sendJson(ex, 200, Map.of("ok", true, "on", on));
                return true;
            }
            case "/api/apartment/all-mode" -> {
                Map<String, @Nullable Object> body = HttpIO.readJsonBody(ex);
                Boolean home = Json.asBoolean(body.get("home"));
                if (home == null) {
                    HttpIO.sendError(ex, 400, "Missing boolean field 'home'");
                    return true;
                }
                Boolean incVent = body.containsKey("includeVentilation")
                        ? Json.asBoolean(body.get("includeVentilation"))
                        : Boolean.TRUE;
                Boolean incComfort = body.containsKey("includeComfort")
                        ? Json.asBoolean(body.get("includeComfort"))
                        : Boolean.FALSE;
                List<String> written = writeRouter.setAllMode(
                        home,
                        Boolean.TRUE.equals(incVent),
                        Boolean.TRUE.equals(incComfort));
                Map<String, Object> resp = new LinkedHashMap<>();
                resp.put("home", home);
                resp.put("written", written);
                HttpIO.sendOk(ex, 200, resp);
                return true;
            }
            case "/api/apartment/vacation-mode" -> {
                Map<String, @Nullable Object> body = HttpIO.readJsonBody(ex);
                Boolean enabled = Json.asBoolean(body.get("enabled"));
                if (enabled == null) {
                    HttpIO.sendError(ex, 400, "Missing boolean field 'enabled'");
                    return true;
                }
                String startAt = Json.asString(body.get("startAt"));
                String endAt = Json.asString(body.get("endAt"));
                HttpIO.sendOk(ex, 200, vacationModeService.update(enabled, startAt, endAt));
                return true;
            }
            case "/api/apartment/heating-finetune" -> {
                Map<String, @Nullable Object> body = HttpIO.readJsonBody(ex);
                Boolean enabled = body.containsKey("enabled") ? Json.asBoolean(body.get("enabled")) : null;
                Double targetTempC = body.containsKey("targetTempC") ? Json.asDouble(body.get("targetTempC")) : null;
                Boolean excludeCurrentDay = body.containsKey("excludeCurrentDay")
                        ? Json.asBoolean(body.get("excludeCurrentDay"))
                        : null;
                if (enabled == null && targetTempC == null && excludeCurrentDay == null) {
                    HttpIO.sendError(ex, 400,
                            "At least one of 'enabled', 'targetTempC', or 'excludeCurrentDay' is required");
                    return true;
                }
                HttpIO.sendOk(ex, 200,
                        heatingFinetuneService.updateSettings(enabled, targetTempC, excludeCurrentDay));
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    private void handleRoomAction(HttpExchange ex, String path) throws IOException {
        String rest = path.substring("/api/rooms/".length());
        String[] parts = rest.split("/", -1);
        if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
            HttpIO.sendError(ex, 404, "Invalid room endpoint: " + path);
            return;
        }
        RoomId room = RoomId.fromId(parts[0]);
        if (room == null || room == RoomId.APARTMENT) {
            HttpIO.sendError(ex, 404, "Unknown room: " + parts[0]);
            return;
        }
        String action = parts[1];
        Map<String, @Nullable Object> body = HttpIO.readJsonBody(ex);
        switch (action) {
            case "setpoint" -> {
                Double val = Json.asDouble(body.get("value"));
                if (val == null) {
                    HttpIO.sendError(ex, 400, "Missing numeric field 'value'");
                    return;
                }
                writeRouter.setRoomSetpoint(room, val);
                HttpIO.sendJson(ex, 200, Map.of("ok", true, "room", room.id(), "setpoint", val));
            }
            case "mode" -> {
                Boolean home = Json.asBoolean(body.get("home"));
                if (home == null) {
                    HttpIO.sendError(ex, 400, "Missing boolean field 'home'");
                    return;
                }
                writeRouter.setRoomMode(room, home);
                HttpIO.sendJson(ex, 200, Map.of("ok", true, "room", room.id(), "home", home));
            }
            default -> HttpIO.sendError(ex, 404, "Unknown room action: " + action);
        }
    }

    private boolean handleGaRoute(HttpExchange ex, String path) throws IOException {
        if ("/api/ga/read".equals(path)) {
            Map<String, @Nullable Object> body = HttpIO.readJsonBody(ex);
            String ga = Json.asString(body.get("ga"));
            if (ga == null || ga.isBlank()) {
                refreshAll.run();
                HttpIO.sendJson(ex, 200, Map.of("ok", true, "scope", "all"));
            } else {
                writeRouter.readSingleGroupAddress(ga.trim());
                HttpIO.sendJson(ex, 200, Map.of("ok", true, "ga", ga.trim()));
            }
            return true;
        }
        if ("/api/ga/write".equals(path)) {
            Map<String, @Nullable Object> body = HttpIO.readJsonBody(ex);
            String ga = Json.asString(body.get("ga"));
            Object val = body.get("value");
            if (ga == null || ga.isBlank() || val == null) {
                HttpIO.sendError(ex, 400, "Fields 'ga' and 'value' are required");
                return true;
            }
            writeRouter.writeGroupAddress(ga.trim(), val);
            HttpIO.sendJson(ex, 200, Map.of("ok", true, "ga", ga.trim(), "value", val));
            return true;
        }
        return false;
    }
}
