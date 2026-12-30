package ee.knx.service.vallox;

import ee.knx.knx.GaValueState;
import ee.knx.logging.ValloxEventLog;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.vallox.ValloxClient;
import ee.knx.vallox.ValloxProtocol;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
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

    private record ObservedData(
            ValloxProtocol.ValloxData data,
            Instant observedAt,
            @Nullable Instant heatingLogSuppressedUntil
    ) {}

    private enum BaseProfile {
        UNKNOWN,
        HOME,
        AWAY;

        static BaseProfile fromHome(boolean home) {
            return home ? HOME : AWAY;
        }
    }

    private final ValloxClient valloxClient;
    private final Map<String, GaValueState> states;
    private final ValloxEventLog eventLog;
    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();

    private volatile @Nullable ObservedData observed;
    private volatile BaseProfile previousProfile = BaseProfile.UNKNOWN;

    ValloxGatewayService(
            ValloxClient valloxClient,
            Map<String, GaValueState> states,
            ValloxEventLog eventLog
    ) {
        this(valloxClient, states, eventLog, Clock.systemUTC());
    }

    ValloxGatewayService(
            ValloxClient valloxClient,
            Map<String, GaValueState> states,
            ValloxEventLog eventLog,
            Clock clock
    ) {
        this.valloxClient = valloxClient;
        this.states = states;
        this.eventLog = eventLog;
        this.clock = clock;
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

    ValloxProtocol.@Nullable ValloxData latestData() {
        ObservedData obs = this.observed;
        return obs != null ? obs.data() : null;
    }

    boolean isFireplaceActive() {
        if (!valloxClient.isConnected()) {
            return false;
        }
        ValloxProtocol.ValloxData data = latestData();
        return data != null && data.isFireplaceActive();
    }

    boolean isBoostActive() {
        if (!valloxClient.isConnected()) {
            return false;
        }
        ValloxProtocol.ValloxData data = latestData();
        return data != null && data.isBoostActive();
    }

    boolean isCoolingRunning() {
        if (!valloxClient.isConnected()) {
            return false;
        }
        ValloxProtocol.ValloxData data = latestData();
        return data != null && data.extraTimerMinutes() > 0;
    }

    /**
     * Atomically captures Vallox cell bypass, post-heater state (with post-cooling suppression),
     * and effective fan percentage from a single {@link ObservedData} snapshot for 10-minute logging.
     */
    ValloxModels.@Nullable ValloxLogTelemetry currentLogTelemetry() {
        if (!valloxClient.isConnected()) {
            return null;
        }
        ObservedData obs = this.observed;
        if (obs == null) {
            return null;
        }
        ValloxProtocol.ValloxData data = obs.data();
        ValloxModels.HeatingLogState heating = !data.isHeaterOn()
                ? ValloxModels.HeatingLogState.OFF
                : (isHeatingSuppressed(obs)
                        ? ValloxModels.HeatingLogState.SUPPRESSED
                        : ValloxModels.HeatingLogState.ON);
        return new ValloxModels.ValloxLogTelemetry(data.isBypass(), heating, data.averageFanPct());
    }

    /**
     * Returns the Vallox post-heater state suitable for recording into the 10-minute log.
     * For {@link ValloxService#COOLING_EXIT_HEATING_LOG_SUPPRESS_SECONDS} after exiting Cooling mode,
     * heating events (including cached readings captured during that window) return
     * {@link ValloxModels.HeatingLogState#SUPPRESSED} so brief mode-switch heater spikes are not recorded.
     */
    ValloxModels.HeatingLogState valloxHeatingForLog() {
        ValloxModels.ValloxLogTelemetry telemetry = currentLogTelemetry();
        return telemetry != null ? telemetry.heating() : ValloxModels.HeatingLogState.UNAVAILABLE;
    }

    /**
     * Returns estimated Vallox post-heater power in Watts (0..900 W) suitable for
     * recording monthly heating watt-minutes. Returns 0 when disconnected, heater is off,
     * or inside the post-cooling heating suppression window.
     */
    int valloxHeaterWattsForLog() {
        if (!valloxClient.isConnected()) {
            return 0;
        }
        ObservedData obs = this.observed;
        if (obs == null || obs.data() == null || !obs.data().isHeaterOn()) {
            return 0;
        }
        if (isHeatingSuppressed(obs)) {
            return 0;
        }
        return obs.data().estimatedHeaterWatts();
    }

    private boolean isHeatingSuppressed(ObservedData obs) {
        Instant suppressedUntil = obs.heatingLogSuppressedUntil();
        if (suppressedUntil == null) {
            return false;
        }
        Instant now = clock.instant();
        return obs.observedAt().isBefore(suppressedUntil) || now.isBefore(suppressedUntil);
    }

    ValloxProtocol.ValloxData readTablesLocked() throws IOException {
        ObservedData prevObs = this.observed;
        ValloxProtocol.ValloxData prev = prevObs != null ? prevObs.data() : null;
        ValloxProtocol.ValloxData next = valloxClient.readTables();
        Instant now = clock.instant();
        Instant suppressedUntil = prevObs != null ? prevObs.heatingLogSuppressedUntil() : null;
        if (next != null && next.extraTimerMinutes() > 0) {
            suppressedUntil = null;
        } else if (prev != null && prev.extraTimerMinutes() > 0
                && next != null && next.extraTimerMinutes() == 0) {
            suppressedUntil = now.plusSeconds(ValloxService.COOLING_EXIT_HEATING_LOG_SUPPRESS_SECONDS);
        }
        this.observed = new ObservedData(next, now, suppressedUntil);
        return next;
    }

    ValloxProtocol.ValloxData ensureDataLocked() throws IOException {
        ValloxProtocol.ValloxData data = latestData();
        if (data == null || !valloxClient.isConnected()) {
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
            recordEvent("TX", "WRITE_DATA", writeSummary, txDetails);
            ValloxProtocol.ValloxData updated = readTablesLocked();
            recordReadEvent(updated);
            return updated;
        } catch (IOException ex) {
            recordEvent("ERR", "WRITE_DATA", writeSummary, ex.getMessage());
            throw ex;
        }
    }

    ValloxProtocol.ValloxData writeAndRefreshUnloggedLocked(
            Map<Integer, Integer> writes
    ) throws IOException {
        String writeSummary = formatWriteSummary(writes);
        try {
            valloxClient.writeRegisters(writes);
            return readTablesLocked();
        } catch (IOException ex) {
            recordEvent("ERR", "WRITE_DATA", writeSummary, ex.getMessage());
            throw ex;
        }
    }

    record SettingsUpdateResult(ValloxProtocol.ValloxData data, boolean changed) {}

    SettingsUpdateResult updateModeSettings(
            @Nullable String mode,
            @Nullable Integer fanSpeedPct,
            @Nullable Integer extractFanPct,
            @Nullable Integer supplyFanPct,
            @Nullable Double targetTempC
    ) throws IOException {
        if (mode == null || mode.isBlank()) {
            throw new IllegalArgumentException("Field 'mode' is required (home, away, boost, cooling, fireplace)");
        }
        String normalizedMode = mode.trim().toLowerCase(Locale.ROOT);
        return inLock(() -> {
            ValloxProtocol.ValloxData data = ensureDataLocked();
            Map<Integer, Integer> writes = ValloxEvaluator.buildModeSettingsWrites(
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
        this.previousProfile = BaseProfile.fromHome(home);
    }

    void updatePreviousProfileIfIdleLocked(ValloxProtocol.@Nullable ValloxData data) {
        if (data != null && data.extraTimerMinutes() == 0 && !data.isBoostActive() && !data.isFireplaceActive()) {
            this.previousProfile = BaseProfile.fromHome(data.state() == ValloxProtocol.STATE_HOME);
        }
    }

    void capturePreviousProfileIfIdleLocked(ValloxProtocol.@Nullable ValloxData data) {
        if (data != null && data.extraTimerMinutes() == 0 && !data.isBoostActive() && !data.isFireplaceActive()) {
            this.previousProfile = BaseProfile.fromHome(data.state() == ValloxProtocol.STATE_HOME);
            return;
        }
        if (this.previousProfile == BaseProfile.UNKNOWN) {
            Boolean knxVentHome = GaValueState.boolVal(states, GroupAddressRegistry.GA_VENTILATION);
            if (knxVentHome != null) {
                this.previousProfile = BaseProfile.fromHome(knxVentHome);
            } else if (data != null) {
                this.previousProfile = BaseProfile.fromHome(data.state() == ValloxProtocol.STATE_HOME);
            } else {
                this.previousProfile = BaseProfile.HOME;
            }
        }
    }

    boolean resolvePreviousProfileHome(ValloxProtocol.ValloxData data) {
        BaseProfile prev = this.previousProfile;
        if (prev != BaseProfile.UNKNOWN) {
            return prev == BaseProfile.HOME;
        }
        Boolean knxVent = GaValueState.boolVal(states, GroupAddressRegistry.GA_VENTILATION);
        if (knxVent != null) {
            return knxVent;
        }
        return data.state() == ValloxProtocol.STATE_HOME;
    }

    void recordReadEvent(ValloxProtocol.ValloxData d) {
        String summary = ValloxEvaluator.formatProfileLabel(d)
                + " · " + d.cellStateLabel()
                + " · Extra=" + (d.isExtraIndefinite() ? "∞" : d.extraTimerMinutes() + "m")
                + (d.isBoostActive()
                        ? (" · Boost=" + (d.isBoostIndefinite() ? "∞" : d.boostTimerMinutes() + "m"))
                        : "")
                + (d.isFireplaceActive()
                        ? (" · Fp=" + (d.isFireplaceIndefinite() ? "∞" : d.fireplaceTimerMinutes() + "m"))
                        : "");
        String heaterStr = d.isHeaterOn() ? ("ON(" + d.estimatedHeaterWatts() + "W)") : "off";
        StringBuilder details = new StringBuilder(String.format(Locale.ROOT,
                "fan=%d%% heater=%s out=%.1f°C cell=%.1f°C sup=%.1f°C ext=%.1f°C rh=%d%%",
                d.fanSpeedPct(), heaterStr,
                d.outdoorAirTempC(), d.supplyCellAirTempC(), d.supplyAirTempC(), d.extractAirTempC(), d.rhPct()));
        if (d.isFilterChangeDue()) {
            details.append(" filter=DUE");
        }
        if (d.hasActiveFault()) {
            details.append(" faults=").append(d.activeFaultCount());
            if (d.limpMode()) {
                details.append("(LIMP)");
            }
        }
        recordEvent("RX", "READ_TABLES", summary, details.toString());
    }

    void recordEvent(String kind, String command, @Nullable String summary, @Nullable String details) {
        eventLog.record(kind, command, summary, details);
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
