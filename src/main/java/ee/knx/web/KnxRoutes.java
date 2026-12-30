package ee.knx.web;

import com.sun.net.httpserver.HttpExchange;
import ee.knx.json.JsonMap;
import ee.knx.model.RoomId;
import ee.knx.service.VacationModeService;
import ee.knx.service.finetune.HeatingFinetuneService;
import ee.knx.service.knx.KnxWriteRouter;

import java.io.IOException;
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
                JsonMap body = HttpIO.readJsonBody(ex);
                Boolean home = body.getBoolean("home");
                if (home == null) {
                    HttpIO.sendError(ex, 400, "Missing boolean field 'home'");
                    return true;
                }
                writeRouter.setVentilation(home);
                HttpIO.sendJson(ex, 200, Map.of("ok", true, "home", home));
                return true;
            }
            case "/api/apartment/comfort" -> {
                JsonMap body = HttpIO.readJsonBody(ex);
                Boolean on = body.getBoolean("on");
                if (on == null) {
                    HttpIO.sendError(ex, 400, "Missing boolean field 'on'");
                    return true;
                }
                writeRouter.setComfortMode(on);
                HttpIO.sendJson(ex, 200, Map.of("ok", true, "on", on));
                return true;
            }
            case "/api/apartment/all-mode" -> {
                JsonMap body = HttpIO.readJsonBody(ex);
                Boolean home = body.getBoolean("home");
                if (home == null) {
                    HttpIO.sendError(ex, 400, "Missing boolean field 'home'");
                    return true;
                }
                Boolean incVent = body.containsKey("includeVentilation")
                        ? body.getBoolean("includeVentilation")
                        : Boolean.TRUE;
                Boolean incComfort = body.containsKey("includeComfort")
                        ? body.getBoolean("includeComfort")
                        : Boolean.FALSE;
                List<String> written = writeRouter.setAllMode(
                        home,
                        Boolean.TRUE.equals(incVent),
                        Boolean.TRUE.equals(incComfort));
                JsonMap resp = new JsonMap();
                resp.put("home", home);
                resp.put("written", written);
                HttpIO.sendOk(ex, 200, resp);
                return true;
            }
            case "/api/apartment/vacation-mode" -> {
                JsonMap body = HttpIO.readJsonBody(ex);
                Boolean enabled = body.getBoolean("enabled");
                if (enabled == null) {
                    HttpIO.sendError(ex, 400, "Missing boolean field 'enabled'");
                    return true;
                }
                if (!enabled) {
                    HttpIO.sendOk(ex, 200, vacationModeService.disable());
                    return true;
                }
                String startAt = body.getString("startAt");
                String endAt = body.getString("endAt");
                if (endAt == null || endAt.isBlank()) {
                    HttpIO.sendError(ex, 400, "End date/time is required");
                    return true;
                }
                VacationModeService.VacationStatus status = (startAt == null || startAt.isBlank())
                        ? vacationModeService.extendActiveEnd(endAt)
                        : vacationModeService.schedule(startAt, endAt);
                HttpIO.sendOk(ex, 200, status);
                return true;
            }
            case "/api/apartment/heating-finetune" -> {
                JsonMap body = HttpIO.readJsonBody(ex);
                HeatingFinetuneService.SettingsPatch patch = new HeatingFinetuneService.SettingsPatch(
                        body.containsKey("enabled") ? body.getBoolean("enabled") : null,
                        body.containsKey("controlMode") ? body.getBoolean("controlMode") : null,
                        body.containsKey("targetTempC") ? body.getDouble("targetTempC") : null,
                        body.containsKey("excludeCurrentDay") ? body.getBoolean("excludeCurrentDay") : null
                );
                if (patch.isEmpty()) {
                    HttpIO.sendError(ex, 400,
                            "At least one of 'enabled', 'controlMode', 'targetTempC', or 'excludeCurrentDay' is required");
                    return true;
                }
                HttpIO.sendOk(ex, 200, heatingFinetuneService.applySettings(patch));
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
        JsonMap body = HttpIO.readJsonBody(ex);
        switch (action) {
            case "setpoint" -> {
                Double val = body.getDouble("value");
                if (val == null) {
                    HttpIO.sendError(ex, 400, "Missing numeric field 'value'");
                    return;
                }
                writeRouter.setRoomSetpoint(room, val);
                HttpIO.sendJson(ex, 200, Map.of("ok", true, "room", room.id(), "setpoint", val));
            }
            case "mode" -> {
                Boolean home = body.getBoolean("home");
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
            JsonMap body = HttpIO.readJsonBody(ex);
            String ga = body.getString("ga");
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
            JsonMap body = HttpIO.readJsonBody(ex);
            String ga = body.getString("ga");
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
