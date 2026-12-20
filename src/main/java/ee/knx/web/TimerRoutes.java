package ee.knx.web;

import com.sun.net.httpserver.HttpExchange;
import ee.knx.json.Json;
import ee.knx.service.timer.CoolingTimerService;
import ee.knx.service.timer.TimerService;
import ee.knx.service.timer.ValloxTempTimerService;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * REST route handlers for BAOS weekly timers, Cooling timers, and Vallox target-temp timers.
 * Talks directly to the timer domain services.
 */
final class TimerRoutes {

    private record TimerCommonFields(String name, List<String> days, int hour, int minute) {}
    private record BaosTimerFields(TimerCommonFields common, int dpId, Object value) {}
    private record CoolingTimerFields(TimerCommonFields common, int durationMinutes) {}
    private record ValloxTempTimerFields(TimerCommonFields common, double targetTemp) {}

    private interface TimerItemOps {
        void update(int id, Map<String, @Nullable Object> body) throws IOException;
        void setEnabled(int id, boolean enabled) throws IOException;
        void delete(int id) throws IOException;
    }

    private final TimerService timerService;
    private final CoolingTimerService coolingTimerService;
    private final ValloxTempTimerService valloxTempTimerService;

    TimerRoutes(
            TimerService timerService,
            CoolingTimerService coolingTimerService,
            ValloxTempTimerService valloxTempTimerService
    ) {
        this.timerService = timerService;
        this.coolingTimerService = coolingTimerService;
        this.valloxTempTimerService = valloxTempTimerService;
    }

    boolean handle(HttpExchange ex, String method, String path) throws IOException {
        if ("/api/timers".equals(path) && "POST".equals(method)) {
            handleCreateTimer(ex);
            return true;
        }
        if (path.startsWith("/api/timers/")) {
            handleTimerItem(ex, method, path);
            return true;
        }
        if ("/api/cooling-timers".equals(path) && "POST".equals(method)) {
            handleCreateCoolingTimer(ex);
            return true;
        }
        if (path.startsWith("/api/cooling-timers/")) {
            handleCoolingTimerItem(ex, method, path);
            return true;
        }
        if ("/api/vallox-temp-timers".equals(path) && "POST".equals(method)) {
            handleCreateValloxTempTimer(ex);
            return true;
        }
        if (path.startsWith("/api/vallox-temp-timers/")) {
            handleValloxTempTimerItem(ex, method, path);
            return true;
        }
        return false;
    }

    private void handleCreateTimer(HttpExchange ex) throws IOException {
        BaosTimerFields f = parseBaosTimerBody(HttpIO.readJsonBody(ex));
        int id = timerService.createWeeklyTimer(
                f.common().name(), f.dpId(), f.value(), f.common().days(), f.common().hour(), f.common().minute());
        HttpIO.sendJson(ex, 201, Map.of("ok", true, "id", id));
    }

    private void handleTimerItem(HttpExchange ex, String method, String path) throws IOException {
        handleTimerCrudItem(ex, method, path, "/api/timers/", "timer id", new TimerItemOps() {
            @Override
            public void update(int id, Map<String, @Nullable Object> body) throws IOException {
                BaosTimerFields f = parseBaosTimerBody(body);
                timerService.updateWeeklyTimer(
                        id, f.common().name(), f.dpId(), f.value(), f.common().days(), f.common().hour(), f.common().minute());
            }

            @Override
            public void setEnabled(int id, boolean enabled) throws IOException {
                timerService.setTimerEnabled(id, enabled);
            }

            @Override
            public void delete(int id) throws IOException {
                timerService.deleteTimer(id);
            }
        });
    }

    private void handleCreateCoolingTimer(HttpExchange ex) throws IOException {
        CoolingTimerFields f = parseCoolingTimerBody(HttpIO.readJsonBody(ex));
        int id = coolingTimerService.createTimer(
                f.common().name(), f.durationMinutes(), f.common().days(), f.common().hour(), f.common().minute());
        HttpIO.sendJson(ex, 201, Map.of("ok", true, "id", id));
    }

    private void handleCoolingTimerItem(HttpExchange ex, String method, String path) throws IOException {
        handleTimerCrudItem(ex, method, path, "/api/cooling-timers/", "cooling timer id", new TimerItemOps() {
            @Override
            public void update(int id, Map<String, @Nullable Object> body) {
                CoolingTimerFields f = parseCoolingTimerBody(body);
                coolingTimerService.updateTimer(
                        id, f.common().name(), f.durationMinutes(), f.common().days(), f.common().hour(), f.common().minute());
            }

            @Override
            public void setEnabled(int id, boolean enabled) {
                coolingTimerService.setTimerEnabled(id, enabled);
            }

            @Override
            public void delete(int id) {
                coolingTimerService.deleteTimer(id);
            }
        });
    }

    private void handleCreateValloxTempTimer(HttpExchange ex) throws IOException {
        ValloxTempTimerFields f = parseValloxTempTimerBody(HttpIO.readJsonBody(ex));
        int id = valloxTempTimerService.createTimer(
                f.common().name(), f.targetTemp(), f.common().days(), f.common().hour(), f.common().minute());
        HttpIO.sendJson(ex, 201, Map.of("ok", true, "id", id));
    }

    private void handleValloxTempTimerItem(HttpExchange ex, String method, String path) throws IOException {
        handleTimerCrudItem(ex, method, path, "/api/vallox-temp-timers/", "Vallox temp timer id", new TimerItemOps() {
            @Override
            public void update(int id, Map<String, @Nullable Object> body) {
                ValloxTempTimerFields f = parseValloxTempTimerBody(body);
                valloxTempTimerService.updateTimer(
                        id, f.common().name(), f.targetTemp(), f.common().days(), f.common().hour(), f.common().minute());
            }

            @Override
            public void setEnabled(int id, boolean enabled) {
                valloxTempTimerService.setTimerEnabled(id, enabled);
            }

            @Override
            public void delete(int id) {
                valloxTempTimerService.deleteTimer(id);
            }
        });
    }

    private static void handleTimerCrudItem(
            HttpExchange ex, String method, String path, String prefix, String idLabel, TimerItemOps ops
    ) throws IOException {
        String rest = path.substring(prefix.length());
        String[] parts = rest.split("/", -1);
        if (parts.length == 0 || parts[0].isEmpty()) {
            HttpIO.sendError(ex, 404, "Endpoint not found: " + method + " " + path);
            return;
        }
        int timerId;
        try {
            timerId = Integer.parseInt(parts[0]);
        } catch (NumberFormatException nfe) {
            HttpIO.sendError(ex, 400, "Invalid " + idLabel + ": " + parts[0]);
            return;
        }
        if (parts.length == 1 && "PUT".equals(method)) {
            ops.update(timerId, HttpIO.readJsonBody(ex));
            HttpIO.sendJson(ex, 200, Map.of("ok", true, "id", timerId));
            return;
        }
        if (parts.length == 1 && "DELETE".equals(method)) {
            ops.delete(timerId);
            HttpIO.sendJson(ex, 200, Map.of("ok", true, "deletedId", timerId));
            return;
        }
        if (parts.length == 2 && "enabled".equals(parts[1]) && "POST".equals(method)) {
            Map<String, @Nullable Object> body = HttpIO.readJsonBody(ex);
            Boolean enabled = Json.asBoolean(body.get("enabled"));
            if (enabled == null) {
                HttpIO.sendError(ex, 400, "Missing boolean field 'enabled'");
                return;
            }
            ops.setEnabled(timerId, enabled);
            HttpIO.sendJson(ex, 200, Map.of("ok", true, "id", timerId, "enabled", enabled));
            return;
        }
        HttpIO.sendError(ex, 404, "Endpoint not found: " + method + " " + path);
    }

    private static TimerCommonFields parseTimerCommon(Map<String, @Nullable Object> body, String requiredMsg) {
        String name = Json.asString(body.get("name"));
        Integer hour = Json.asInt(body.get("hour"));
        Integer minute = Json.asInt(body.get("minute"));
        List<@Nullable Object> rawDays = Json.asList(body.get("days"));
        if (name == null || hour == null || minute == null || rawDays == null) {
            throw new IllegalArgumentException(requiredMsg);
        }
        List<String> days = rawDays.stream().map(String::valueOf).toList();
        return new TimerCommonFields(name, days, hour, minute);
    }

    private static BaosTimerFields parseBaosTimerBody(Map<String, @Nullable Object> body) {
        String msg = "Fields 'name', 'dpId', 'value', 'days', 'hour', and 'minute' are required";
        TimerCommonFields c = parseTimerCommon(body, msg);
        Integer dpId = Json.asInt(body.get("dpId"));
        Object value = body.get("value");
        if (dpId == null || value == null) {
            throw new IllegalArgumentException(msg);
        }
        return new BaosTimerFields(c, dpId, value);
    }

    private static CoolingTimerFields parseCoolingTimerBody(Map<String, @Nullable Object> body) {
        String msg = "Fields 'name', 'durationMinutes', 'days', 'hour', and 'minute' are required";
        TimerCommonFields c = parseTimerCommon(body, msg);
        Integer duration = Json.asInt(body.get("durationMinutes"));
        if (duration == null) {
            throw new IllegalArgumentException(msg);
        }
        return new CoolingTimerFields(c, duration);
    }

    private static ValloxTempTimerFields parseValloxTempTimerBody(Map<String, @Nullable Object> body) {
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
}
