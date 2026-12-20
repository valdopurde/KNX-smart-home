package ee.knx.service.vallox;

import ee.knx.vallox.ValloxClient;
import ee.knx.vallox.ValloxProtocol;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the Vallox and Shelly sections of the /api/state and SSE JSON snapshots.
 */
final class ValloxSnapshot {

    private ValloxSnapshot() {}

    static Map<String, @Nullable Object> buildValloxConnection(
            @Nullable ValloxService valloxService,
            boolean demoMode,
            String defaultHost,
            int defaultPort,
            String currentMonth,
            @Nullable Map<String, Integer> valloxHeatingByMonth
    ) {
        Map<String, @Nullable Object> vallox = new LinkedHashMap<>();
        if (valloxService != null) {
            ValloxClient vc = valloxService.client();
            ValloxProtocol.ValloxData vd = valloxService.latestData();
            vallox.put("connected", vc.isConnected());
            vallox.put("host", demoMode ? vc.host() + " (simulated)" : vc.host());
            vallox.put("port", vc.port());
            vallox.put("error", vc.lastError());
            var plug = valloxService.smartPlugClient();
            if (plug != null) {
                vallox.put("smartPlugUrl", plug.baseUrl());
            }
            vallox.put("smartPlugWatts", valloxService.lastPlugWatts());
            vallox.put("smartPlugError", valloxService.lastPlugError());
            if (vd != null) {
                vallox.put("state", vd.state());
                vallox.put("profile", ValloxEvaluator.formatProfileLabel(vd));
                vallox.put("extraTimerMinutes", vd.extraTimerMinutes());
                vallox.put("extraIndefinite", vd.isExtraIndefinite());
                vallox.put("boostTimerMinutes", vd.boostTimerMinutes());
                vallox.put("boostIndefinite", vd.isBoostIndefinite());
                vallox.put("boostActive", vd.isBoostActive());
                vallox.put("fireplaceTimerMinutes", vd.fireplaceTimerMinutes());
                vallox.put("fireplaceIndefinite", vd.isFireplaceIndefinite());
                vallox.put("fireplaceActive", vd.isFireplaceActive());
                vallox.put("fireplaceExtractFanPct", vd.fireplaceExtractFanPct());
                vallox.put("fireplaceSupplyFanPct", vd.fireplaceSupplyFanPct());
                vallox.put("fireplaceTimeMinutes", vd.fireplaceTimeMinutes());
                vallox.put("cellState", vd.cellState());
                vallox.put("cellStateLabel", vd.cellStateLabel());
                vallox.put("ioHeater", vd.ioHeater());
                vallox.put("heaterOn", vd.isHeaterOn());
                vallox.put("estimatedHeaterWatts", vd.estimatedHeaterWatts());
                vallox.put("supplyHeatingAdjustMode", vd.supplyHeatingAdjustMode());
                vallox.put("supplyHeatingAdjustModeLabel", vd.supplyHeatingAdjustModeLabel());
                vallox.put("fanSpeedPct", vd.fanSpeedPct());
                vallox.put("extractAirTempC", vd.extractAirTempC());
                vallox.put("exhaustAirTempC", vd.exhaustAirTempC());
                vallox.put("outdoorAirTempC", vd.outdoorAirTempC());
                vallox.put("supplyCellAirTempC", vd.supplyCellAirTempC());
                vallox.put("supplyAirTempC", vd.supplyAirTempC());
                vallox.put("rhPct", vd.rhPct());
                vallox.put("targetTempC", vd.activeTargetTempC());
                vallox.put("homeSpeedPct", vd.homeSpeedPct());
                vallox.put("awaySpeedPct", vd.awaySpeedPct());
                vallox.put("boostSpeedPct", vd.boostSpeedPct());
                vallox.put("homeTargetTempC", vd.homeTargetTempC());
                vallox.put("awayTargetTempC", vd.awayTargetTempC());
                vallox.put("boostTargetTempC", vd.boostTargetTempC());
                vallox.put("extraTargetTempC", vd.extraTargetTempC());
                vallox.put("extraExtractFanPct", vd.extraExtractFanPct());
                vallox.put("extraSupplyFanPct", vd.extraSupplyFanPct());
                vallox.put("remainingFilterDays", vd.remainingFilterDays());
                vallox.put("filterChangeIntervalDays", vd.filterChangeIntervalDays());
                vallox.put("filterReminderEnabled", vd.isFilterReminderEnabled());
                vallox.put("filterChangedDate",
                        vd.filterChangedDate() != null ? vd.filterChangedDate().toString() : null);
                vallox.put("filterNextChangeDate",
                        vd.filterNextChangeDate() != null ? vd.filterNextChangeDate().toString() : null);
                vallox.put("filterChangeDue", vd.isFilterChangeDue());
                vallox.put("limpMode", vd.limpMode());
                vallox.put("totalFaultCount", vd.totalFaultCount());
                vallox.put("activeFaultCount", vd.activeFaultCount());
                vallox.put("hasActiveFault", vd.hasActiveFault());
                vallox.put("faults", buildValloxFaults(vd.faults()));
                vallox.put("updatedAt", vd.updatedAt() != null ? vd.updatedAt().toString() : null);
            }
        } else {
            vallox.put("connected", false);
            vallox.put("host", defaultHost);
            vallox.put("port", defaultPort);
        }
        Map<String, Integer> heating = valloxHeatingByMonth != null ? valloxHeatingByMonth : Map.of();
        vallox.put("heatingWattMinutesMonth", currentMonth);
        vallox.put("heatingWattMinutesCurrentMonth", heating.getOrDefault(currentMonth, 0));
        vallox.put("heatingWattMinutesByMonth", heating);
        return vallox;
    }

    static Map<String, @Nullable Object> buildShellyConnection(
            @Nullable ValloxService valloxService, String defaultShellyUrl) {
        Map<String, @Nullable Object> shelly = new LinkedHashMap<>();
        var plug = valloxService != null ? valloxService.smartPlugClient() : null;
        if (valloxService != null && plug != null) {
            ValloxService.FireplaceStatus fp = valloxService.evaluateFireplace();
            shelly.put("connected", valloxService.isPlugConnected());
            shelly.put("url", plug.baseUrl());
            shelly.put("polling", valloxService.isPlugPollingActive());
            shelly.put("watts", valloxService.lastPlugWatts());
            shelly.put("thresholdWatts", ValloxService.SMART_PLUG_POWER_THRESHOLD_W);
            shelly.put("lastPollAt", fp.lastPlugPollAt());
            shelly.put("error", valloxService.lastPlugError());
        } else {
            shelly.put("connected", false);
            shelly.put("url", defaultShellyUrl);
            shelly.put("polling", false);
            shelly.put("watts", null);
            shelly.put("thresholdWatts", ValloxService.SMART_PLUG_POWER_THRESHOLD_W);
            shelly.put("lastPollAt", null);
            shelly.put("error", null);
        }
        return shelly;
    }

    private static List<Map<String, @Nullable Object>> buildValloxFaults(
            @Nullable List<ValloxProtocol.ValloxFault> faults) {
        if (faults == null || faults.isEmpty()) {
            return List.of();
        }
        List<Map<String, @Nullable Object>> list = new ArrayList<>(faults.size());
        for (ValloxProtocol.ValloxFault f : faults) {
            Map<String, @Nullable Object> m = new LinkedHashMap<>();
            m.put("slot", f.slot());
            m.put("code", f.code());
            m.put("message", f.message());
            m.put("severity", f.severity());
            m.put("severityLabel", f.severityLabel());
            m.put("severe", f.isSevere());
            m.put("status", f.status());
            m.put("statusLabel", f.statusLabel());
            m.put("active", f.isActive());
            m.put("solved", f.isSolved());
            m.put("count", f.count());
            m.put("firstDate", f.firstDate() != null ? f.firstDate().toString() : null);
            m.put("lastDate", f.lastDate() != null ? f.lastDate().toString() : null);
            list.add(m);
        }
        return list;
    }
}
