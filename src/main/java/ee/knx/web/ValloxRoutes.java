package ee.knx.web;

import com.sun.net.httpserver.HttpExchange;
import ee.knx.json.Json;
import ee.knx.json.JsonMap;
import ee.knx.service.co2.Co2AutoControlService;
import ee.knx.service.vallox.ValloxModels;
import ee.knx.service.vallox.ValloxService;

import java.io.IOException;
import java.util.Locale;
import java.util.Map;

/**
 * REST route handlers for Vallox ventilation modes/settings, Fireplace API, and Auto-CO₂ control.
 * Talks directly to {@link ValloxService} and {@link Co2AutoControlService}.
 */
final class ValloxRoutes {

    private final ValloxService valloxService;
    private final Co2AutoControlService co2AutoControlService;

    ValloxRoutes(ValloxService valloxService, Co2AutoControlService co2AutoControlService) {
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
                HttpIO.sendOk(ex, 200, valloxService.startCooling());
                return true;
            }
            case "/api/apartment/cooling/extend" -> {
                HttpIO.sendOk(ex, 200, valloxService.extendCooling());
                return true;
            }
            case "/api/apartment/boost" -> {
                HttpIO.sendOk(ex, 200, valloxService.startBoost());
                return true;
            }
            case "/api/apartment/boost/extend" -> {
                HttpIO.sendOk(ex, 200, valloxService.extendBoost());
                return true;
            }
            case "/api/apartment/fireplace" -> {
                HttpIO.sendOk(ex, 200, valloxService.startFireplace());
                return true;
            }
            case "/api/apartment/co2-auto" -> {
                JsonMap body = HttpIO.readJsonBody(ex);
                Boolean enabled = body.getBoolean("enabled");
                if (enabled == null) {
                    HttpIO.sendError(ex, 400, "Missing boolean field 'enabled'");
                    return true;
                }
                HttpIO.sendOk(ex, 200, co2AutoControlService.setEnabled(enabled));
                return true;
            }
            case "/api/apartment/fireplace-auto" -> {
                JsonMap body = HttpIO.readJsonBody(ex);
                Boolean enabled = body.getBoolean("enabled");
                if (enabled == null) {
                    HttpIO.sendError(ex, 400, "Missing boolean field 'enabled'");
                    return true;
                }
                boolean nextEnabled = valloxService.setFireplaceAutoEnabled(enabled);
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
            ValloxModels.FireplaceApiOutcome outcome = valloxService.handleFireplaceApiCommand(true);
            sendFireplaceApiOutcome(ex, outcome, true);
            return true;
        }
        if ("/api/fireplace/off".equals(path) && ("GET".equals(method) || "POST".equals(method))) {
            ValloxModels.FireplaceApiOutcome outcome = valloxService.handleFireplaceApiCommand(false);
            sendFireplaceApiOutcome(ex, outcome, false);
            return true;
        }
        if ("/api/fireplace".equals(path) && "GET".equals(method)) {
            JsonMap resp = Json.toMap(valloxService.evaluateFireplace());
            resp.put("automaticEnabled", valloxService.isFireplaceAutoEnabled());
            HttpIO.sendOk(ex, 200, resp);
            return true;
        }
        if ("/api/fireplace".equals(path) && "POST".equals(method)) {
            JsonMap body = HttpIO.readJsonBody(ex);
            Boolean enabled = body.containsKey("enabled")
                    ? body.getBoolean("enabled")
                    : body.getBoolean("on");
            if (enabled == null) {
                HttpIO.sendError(ex, 400,
                        "Missing boolean field 'enabled' (or use /api/fireplace/on and /api/fireplace/off)");
                return true;
            }
            ValloxModels.FireplaceApiOutcome outcome = valloxService.handleFireplaceApiCommand(enabled);
            sendFireplaceApiOutcome(ex, outcome, enabled);
            return true;
        }
        return false;
    }

    private static void sendFireplaceApiOutcome(
            HttpExchange ex, ValloxModels.FireplaceApiOutcome outcome, boolean isOnCommand
    ) throws IOException {
        JsonMap resp = Json.toMap(outcome.status());
        switch (outcome) {
            case ValloxModels.FireplaceApiOutcome.Accepted ignored -> {
                if (isOnCommand) {
                    resp.put("durationMinutes", ValloxService.API_FIREPLACE_DURATION_MINUTES);
                }
                resp.put("accepted", true);
                resp.put("ignored", false);
            }
            case ValloxModels.FireplaceApiOutcome.Ignored ig -> {
                resp.put("accepted", false);
                resp.put("ignored", true);
                resp.put("reason", ig.reason());
            }
        }
        HttpIO.sendOk(ex, 200, resp);
    }

    private boolean handleValloxSettingsRoute(HttpExchange ex, String method, String path) throws IOException {
        if (!"POST".equals(method)) {
            return false;
        }
        if ("/api/vallox/target-temp".equals(path)) {
            JsonMap body = HttpIO.readJsonBody(ex);
            Double val = body.containsKey("value")
                    ? body.getDouble("value")
                    : body.getDouble("targetTemp");
            if (val == null) {
                HttpIO.sendError(ex, 400, "Missing numeric field 'value'");
                return true;
            }
            var updated = valloxService.setHomeAwayTargetTemp(val);
            JsonMap resp = new JsonMap();
            resp.put("value", updated.homeTargetTempC());
            resp.put("homeTargetTempC", updated.homeTargetTempC());
            resp.put("awayTargetTempC", updated.awayTargetTempC());
            HttpIO.sendOk(ex, 200, resp);
            return true;
        }
        if ("/api/vallox/mode-settings".equals(path)) {
            JsonMap body = HttpIO.readJsonBody(ex);
            ValloxModels.ModeSettingsUpdate update = parseModeSettingsUpdate(body);
            var updated = valloxService.updateModeSettings(update);
            JsonMap resp = new JsonMap();
            resp.put("mode", update.modeName());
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

    static ValloxModels.ModeSettingsUpdate parseModeSettingsUpdate(JsonMap body) {
        String rawMode = body.getString("mode");
        if (rawMode == null || rawMode.isBlank()) {
            throw new IllegalArgumentException("Field 'mode' is required (home, away, boost, cooling, fireplace)");
        }
        String mode = rawMode.trim().toLowerCase(Locale.ROOT);
        Integer fanSpeedPct = body.containsKey("fanSpeedPct") ? body.getInt("fanSpeedPct") : null;
        Integer extractFanPct = body.containsKey("extractFanPct") ? body.getInt("extractFanPct") : null;
        Integer supplyFanPct = body.containsKey("supplyFanPct") ? body.getInt("supplyFanPct") : null;
        Double targetTempC = body.containsKey("targetTempC") ? body.getDouble("targetTempC") : null;
        return switch (mode) {
            case "home" -> new ValloxModels.ModeSettingsUpdate.Home(fanSpeedPct, targetTempC);
            case "away" -> new ValloxModels.ModeSettingsUpdate.Away(fanSpeedPct, targetTempC);
            case "boost" -> new ValloxModels.ModeSettingsUpdate.Boost(fanSpeedPct, targetTempC);
            case "cooling" -> fanSpeedPct != null
                    ? ValloxModels.ModeSettingsUpdate.Cooling.uniformFan(fanSpeedPct, targetTempC)
                    : new ValloxModels.ModeSettingsUpdate.Cooling(extractFanPct, supplyFanPct, targetTempC);
            case "fireplace" -> new ValloxModels.ModeSettingsUpdate.Fireplace(extractFanPct, supplyFanPct);
            default -> throw new IllegalArgumentException(
                    "Unknown Vallox mode: " + mode + " (expected home, away, boost, cooling, or fireplace)");
        };
    }
}
