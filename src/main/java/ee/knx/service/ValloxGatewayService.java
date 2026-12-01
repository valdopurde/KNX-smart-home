package ee.knx.service;

import ee.knx.json.Json;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.vallox.ValloxClient;
import ee.knx.vallox.ValloxProtocol;
import ee.knx.web.SseHub;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Owns Vallox WebSocket client access, serialized register writes, cached telemetry,
 * previous Home/Away profile tracking, and Vallox event logging/SSE emission.
 */
final class ValloxGatewayService {

    @FunctionalInterface
    interface LockedCall<T> {
        T run() throws IOException;
    }

    @FunctionalInterface
    interface LockedVoid {
        void run() throws IOException;
    }

    private final ValloxClient valloxClient;
    private final Map<String, GaValueState> states;
    private final ValloxEventLog eventLog;
    private final SseHub sseHub;
    private final ReentrantLock lock = new ReentrantLock();

    private volatile ValloxProtocol.ValloxData latestData;
    private volatile Boolean previousProfileHome = null;

    ValloxGatewayService(
            ValloxClient valloxClient,
            Map<String, GaValueState> states,
            ValloxEventLog eventLog,
            SseHub sseHub
    ) {
        this.valloxClient = valloxClient;
        this.states = states;
        this.eventLog = eventLog;
        this.sseHub = sseHub;
    }

    <T> T inLock(LockedCall<T> action) throws IOException {
        lock.lock();
        try {
            return action.run();
        } finally {
            lock.unlock();
        }
    }

    void inLockVoid(LockedVoid action) throws IOException {
        lock.lock();
        try {
            action.run();
        } finally {
            lock.unlock();
        }
    }

    <T> T inLockUnchecked(java.util.function.Supplier<T> action) {
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    void inLockUncheckedVoid(Runnable action) {
        lock.lock();
        try {
            action.run();
        } finally {
            lock.unlock();
        }
    }

    ValloxClient client() {
        return valloxClient;
    }

    ValloxEventLog eventLog() {
        return eventLog;
    }

    ValloxProtocol.ValloxData latestData() {
        return latestData;
    }

    boolean isFireplaceActive() {
        ValloxProtocol.ValloxData data = this.latestData;
        return data != null && data.isFireplaceActive();
    }

    boolean isCoolingRunning() {
        ValloxProtocol.ValloxData data = this.latestData;
        return data != null && data.extraTimerMinutes() > 0;
    }

    ValloxProtocol.ValloxData readTablesLocked() throws IOException {
        ValloxProtocol.ValloxData next = valloxClient.readTables();
        this.latestData = next;
        return next;
    }

    ValloxProtocol.ValloxData ensureDataLocked() throws IOException {
        ValloxProtocol.ValloxData data = this.latestData;
        if (data == null) {
            data = readTablesLocked();
            recordReadEvent(data);
        }
        return data;
    }

    ValloxProtocol.ValloxData writeAndRefreshLocked(
            Map<Integer, Integer> writes, String txDetails
    ) throws IOException {
        String writeSummary = formatWriteSummary(writes);
        try {
            valloxClient.writeRegisters(writes);
            if (txDetails != null) {
                recordEvent("TX", "WRITE_DATA", writeSummary, txDetails);
            }
            ValloxProtocol.ValloxData updated = readTablesLocked();
            if (txDetails != null) {
                recordReadEvent(updated);
            }
            return updated;
        } catch (IOException ex) {
            recordEvent("ERR", "WRITE_DATA", writeSummary, ex.getMessage());
            throw ex;
        }
    }

    record SettingsUpdateResult(ValloxProtocol.ValloxData data, boolean changed) {}

    SettingsUpdateResult updateModeSettings(
            String mode,
            Integer fanSpeedPct,
            Integer extractFanPct,
            Integer supplyFanPct,
            Double targetTempC
    ) throws IOException {
        if (mode == null || mode.isBlank()) {
            throw new IllegalArgumentException("Field 'mode' is required (home, away, cooling, fireplace)");
        }
        String normalizedMode = mode.trim().toLowerCase(Locale.ROOT);
        return inLock(() -> {
            ValloxProtocol.ValloxData data = ensureDataLocked();
            Map<Integer, Integer> writes = CoolingEvaluator.buildModeSettingsWrites(
                    data, normalizedMode, fanSpeedPct, extractFanPct, supplyFanPct, targetTempC);
            if (writes.isEmpty()) {
                recordEvent("RX", "NO_OP", "Mode=" + normalizedMode,
                        "Settings UI: " + normalizedMode + " settings unchanged");
                return new SettingsUpdateResult(data, false);
            }
            ValloxProtocol.ValloxData updated = writeAndRefreshLocked(
                    writes, "Settings UI: Updated Vallox " + normalizedMode + " profile");
            return new SettingsUpdateResult(updated, true);
        });
    }

    SettingsUpdateResult setHomeAwayTargetTemp(double rawTempC, String sourceLabel) throws IOException {
        double targetC = ValloxProtocol.validateAndRoundTargetTempC(rawTempC);
        int rawCk = ValloxProtocol.celsiusToCentiKelvin(targetC);
        return inLock(() -> {
            ValloxProtocol.ValloxData data = ensureDataLocked();
            Map<Integer, Integer> writes = new LinkedHashMap<>();
            if (Math.abs(data.homeTargetTempC() - targetC) > 0.05) {
                writes.put(ValloxProtocol.A_CYC_HOME_AIR_TEMP_TARGET, rawCk);
            }
            if (Math.abs(data.awayTargetTempC() - targetC) > 0.05) {
                writes.put(ValloxProtocol.A_CYC_AWAY_AIR_TEMP_TARGET, rawCk);
            }
            if (writes.isEmpty()) {
                recordEvent("RX", "NO_OP",
                        String.format(Locale.ROOT, "Target already %.1f °C", targetC),
                        sourceLabel + ": Home/Away target unchanged");
                return new SettingsUpdateResult(data, false);
            }
            ValloxProtocol.ValloxData updated = writeAndRefreshLocked(writes,
                    String.format(Locale.ROOT, "%s: Set Home/Away target temp -> %.1f °C", sourceLabel, targetC));
            return new SettingsUpdateResult(updated, true);
        });
    }

    void setPreviousProfileHomeLocked(boolean home) {
        this.previousProfileHome = home;
    }

    void updatePreviousProfileIfIdleLocked(ValloxProtocol.ValloxData data) {
        if (data != null && data.extraTimerMinutes() == 0 && !data.isFireplaceActive()) {
            this.previousProfileHome = data.state() == ValloxProtocol.STATE_HOME;
        }
    }

    void capturePreviousProfileIfIdleLocked(ValloxProtocol.ValloxData data) {
        if (data != null && data.extraTimerMinutes() == 0 && !data.isFireplaceActive()) {
            this.previousProfileHome = data.state() == ValloxProtocol.STATE_HOME;
            return;
        }
        if (this.previousProfileHome == null) {
            Boolean knxVentHome = GaValueState.boolVal(states, GroupAddressRegistry.GA_VENTILATION);
            if (knxVentHome != null) {
                this.previousProfileHome = knxVentHome;
            } else if (data != null) {
                this.previousProfileHome = data.state() == ValloxProtocol.STATE_HOME;
            } else {
                this.previousProfileHome = Boolean.TRUE;
            }
        }
    }

    boolean resolvePreviousProfileHome(ValloxProtocol.ValloxData data) {
        if (this.previousProfileHome != null) {
            return this.previousProfileHome;
        }
        Boolean knxVent = GaValueState.boolVal(states, GroupAddressRegistry.GA_VENTILATION);
        if (knxVent != null) {
            return knxVent;
        }
        return data.state() == ValloxProtocol.STATE_HOME;
    }

    void recordReadEvent(ValloxProtocol.ValloxData d) {
        String summary = CoolingEvaluator.formatProfileLabel(d)
                + " · " + d.cellStateLabel()
                + " · Extra=" + (d.isExtraIndefinite() ? "∞" : d.extraTimerMinutes() + "m")
                + (d.isFireplaceActive()
                        ? (" · Fp=" + (d.isFireplaceIndefinite() ? "∞" : d.fireplaceTimerMinutes() + "m"))
                        : "");
        String details = String.format(Locale.ROOT,
                "fan=%d%% heater=%s out=%.1f°C sup=%.1f°C ext=%.1f°C rh=%d%%",
                d.fanSpeedPct(), d.isHeaterOn() ? "ON" : "off",
                d.outdoorAirTempC(), d.supplyAirTempC(), d.extractAirTempC(), d.rhPct());
        recordEvent("RX", "READ_TABLES", summary, details);
    }

    void recordEvent(String kind, String command, String summary, String details) {
        ValloxEventLog.ValloxEventRecord rec = eventLog.record(kind, command, summary, details);
        if (sseHub != null && sseHub.hasClients()) {
            sseHub.broadcast("valloxEvent", Json.stringify(rec.toMap()));
        }
    }

    static String formatWriteSummary(Map<Integer, Integer> writes) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<Integer, Integer> e : writes.entrySet()) {
            if (!sb.isEmpty()) sb.append(", ");
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    void close() {
        valloxClient.close();
    }
}
