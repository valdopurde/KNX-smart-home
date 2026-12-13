package ee.knx.web;

import com.sun.net.httpserver.HttpExchange;
import ee.knx.json.Json;
import ee.knx.service.ApartmentController;
import ee.knx.service.co2.Co2AutoControlService;
import ee.knx.service.vallox.ValloxService;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * REST route handlers for Vallox ventilation modes/settings, Fireplace API, and Auto-CO₂ control.
 */
final class ValloxRoutes {

    private final ApartmentController controller;
    private final ValloxService valloxService;
    private final Co2AutoControlService co2AutoControlService;

    ValloxRoutes(
            ApartmentController controller,
            ValloxService valloxService,
            Co2AutoControlService co2AutoControlService
    ) {
        this.controller = controller;
        this.valloxService = valloxService;
        this.co2AutoControlService = co2AutoControlService;
    }

    boolean handle(HttpExchange ex, String method, String path) throws IOException {
        if ((path.equals("/api/fireplace") || path.startsWith("/api/fireplace/"))
                && handleFireplaceRoute(ex, method, path)) {
            return true;
        }
        if (path.startsWith("/api/vallox/") && handleValloxSettingsRoute(ex, method, path)) {
            return true;
        }
        if ("POST".equals(method) && path.startsWith("/api/apartment/")) {
            return handleApartmentVentilationRoute(ex, path);
        }
        return false;
    }

    private boolean handleApartmentVentilationRoute(HttpExchange ex, String path) throws IOException {
        switch (path) {
            case "/api/apartment/cooling" -> {
                ValloxService.CoolingStatus status = controller.startVentilationCooling();
                HttpIO.sendOk(ex, 200, status);
                return true;
            }
            case "/api/apartment/cooling/extend" -> {
                ValloxService.CoolingStatus status = controller.extendVentilationCooling();
                HttpIO.sendOk(ex, 200, status);
                return true;
            }
            case "/api/apartment/boost" -> {
                ValloxService.BoostStatus status = controller.startVentilationBoost();
                HttpIO.sendOk(ex, 200, status);
                return true;
            }
            case "/api/apartment/boost/extend" -> {
                ValloxService.BoostStatus status = controller.extendVentilationBoost();
                HttpIO.sendOk(ex, 200, status);
                return true;
            }
            case "/api/apartment/fireplace" -> {
                ValloxService.FireplaceStatus status = controller.startVentilationFireplace();
                HttpIO.sendOk(ex, 200, status);
                return true;
            }
            case "/api/apartment/co2-auto" -> {
                Map<String, Object> body = HttpIO.readJsonBody(ex);
                Boolean enabled = Json.asBoolean(body.get("enabled"));
                if (enabled == null) {
                    HttpIO.sendError(ex, 400, "Missing boolean field 'enabled'");
                    return true;
                }
                Co2AutoControlService.AutoStatus status = co2AutoControlService.setEnabled(enabled);
                HttpIO.sendOk(ex, 200, status);
                return true;
            }
            case "/api/apartment/fireplace-auto" -> {
                Map<String, Object> body = HttpIO.readJsonBody(ex);
                Boolean enabled = Json.asBoolean(body.get("enabled"));
                if (enabled == null) {
                    HttpIO.sendError(ex, 400, "Missing boolean field 'enabled'");
                    return true;
                }
                boolean nextEnabled = controller.setFireplaceAutoEnabled(enabled);
                HttpIO.sendJson(ex, 200, Map.of("ok", true, "enabled", nextEnabled));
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
            HttpIO.sendOk(ex, 200, resp);
            return true;
        }
        if ("/api/fireplace/off".equals(path) && ("GET".equals(method) || "POST".equals(method))) {
            ApartmentController.FireplaceApiOutcome outcome = controller.handleFireplaceApiCommand(false);
            Map<String, Object> resp = Json.toMap(outcome.status());
            resp.put("accepted", outcome.accepted());
            resp.put("ignored", !outcome.accepted());
            HttpIO.sendOk(ex, 200, resp);
            return true;
        }
        if ("/api/fireplace".equals(path) && "GET".equals(method)) {
            Map<String, Object> resp = Json.toMap(valloxService.evaluateFireplace());
            resp.put("automaticEnabled", controller.isFireplaceAutoEnabled());
            HttpIO.sendOk(ex, 200, resp);
            return true;
        }
        if ("/api/fireplace".equals(path) && "POST".equals(method)) {
            Map<String, Object> body = HttpIO.readJsonBody(ex);
            Boolean enabled = body.containsKey("enabled")
                    ? Json.asBoolean(body.get("enabled"))
                    : Json.asBoolean(body.get("on"));
            if (enabled == null) {
                HttpIO.sendError(ex, 400,
                        "Missing boolean field 'enabled' (or use /api/fireplace/on and /api/fireplace/off)");
                return true;
            }
            ApartmentController.FireplaceApiOutcome outcome = controller.handleFireplaceApiCommand(enabled);
            Map<String, Object> resp = Json.toMap(outcome.status());
            if (enabled && outcome.accepted()) {
                resp.put("durationMinutes", ValloxService.API_FIREPLACE_DURATION_MINUTES);
            }
            resp.put("accepted", outcome.accepted());
            resp.put("ignored", !outcome.accepted());
            HttpIO.sendOk(ex, 200, resp);
            return true;
        }
        return false;
    }

    private boolean handleValloxSettingsRoute(HttpExchange ex, String method, String path) throws IOException {
        if (!"POST".equals(method)) {
            return false;
        }
        if ("/api/vallox/target-temp".equals(path)) {
            Map<String, Object> body = HttpIO.readJsonBody(ex);
            Double val = body.containsKey("value")
                    ? Json.asDouble(body.get("value"))
                    : Json.asDouble(body.get("targetTemp"));
            if (val == null) {
                HttpIO.sendError(ex, 400, "Missing numeric field 'value'");
                return true;
            }
            var updated = controller.setValloxHomeAwayTargetTemp(val);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("value", updated.homeTargetTempC());
            resp.put("homeTargetTempC", updated.homeTargetTempC());
            resp.put("awayTargetTempC", updated.awayTargetTempC());
            HttpIO.sendOk(ex, 200, resp);
            return true;
        }
        if ("/api/vallox/mode-settings".equals(path)) {
            Map<String, Object> body = HttpIO.readJsonBody(ex);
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
            HttpIO.sendOk(ex, 200, resp);
            return true;
        }
        return false;
    }
}
