package ee.knx.service;

import ee.knx.json.Json;
import ee.knx.model.CoolingTimer;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.RoomId;
import ee.knx.shelly.SmartPlugClient;
import ee.knx.vallox.ValloxClient;
import ee.knx.vallox.ValloxProtocol;
import ee.knx.web.SseHub;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Manages the Vallox 096 MV L "Cooling 25min" (A_CYC_EXTRA_TIMER) feature, 1-minute countdown
 * polling, eligibility validation, and safety auto-stop rules.
 */
public final class CoolingService implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(CoolingService.class.getName());

    public static final int COOLING_DURATION_MINUTES = 25;
    public static final int DEFAULT_FIREPLACE_DURATION_MINUTES = 15;
    public static final int API_FIREPLACE_DURATION_MINUTES = 59;
    public static final double SMART_PLUG_POWER_THRESHOLD_W = 100.0;
    public static final long SMART_PLUG_POLL_INTERVAL_SECONDS = 60L;
    public static final int SMART_PLUG_MAX_CONSECUTIVE_FAILURES = 2;
    public static final double COOLING_TARGET_TEMP_C = 5.0;
    public static final int COOLING_EXTRACT_FAN_PCT = 54;
    public static final int COOLING_SUPPLY_FAN_PCT = 46;
    public static final double MIN_TEMP_ABOVE_SETPOINT_C = 1.0;
    public static final double MIN_OUTDOOR_TEMP_C = 1.5;
    private static final double EPSILON = 1e-6;

    public static final String STATE_DISABLED = "DISABLED";
    public static final String STATE_ENABLED = "ENABLED";
    public static final String STATE_RUNNING = "RUNNING";

    public record CoolingStatus(
            String state,
            int remainingMinutes,
            String buttonLabel,
            List<String> disabledReasons
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("state", state);
            m.put("remainingMinutes", remainingMinutes);
            m.put("buttonLabel", buttonLabel);
            m.put("disabledReasons", disabledReasons);
            return m;
        }
    }

    public record FireplaceStatus(
            String state,
            int remainingMinutes,
            boolean indefinite,
            int configuredMinutes,
            String buttonLabel,
            String disabledReason,
            Double lastPlugWatts,
            String lastPlugPollAt,
            String lastPlugError
    ) {
        public boolean isActive() {
            return STATE_RUNNING.equals(state);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("state", state);
            m.put("fireplaceActive", isActive());
            m.put("remainingMinutes", remainingMinutes);
            m.put("indefinite", indefinite);
            m.put("configuredMinutes", configuredMinutes);
            m.put("buttonLabel", buttonLabel);
            m.put("disabledReason", disabledReason);
            m.put("lastPlugWatts", lastPlugWatts);
            m.put("lastPlugPollAt", lastPlugPollAt);
            m.put("lastPlugError", lastPlugError);
            return m;
        }
    }

    private final ValloxClient valloxClient;
    private final SmartPlugClient smartPlugClient;
    private final Map<String, GaValueState> states;
    private final Map<String, String> discoveredRoomNames;
    private final ValloxEventLog eventLog;
    private final SseHub sseHub;
    private final Runnable onStateChanged;
    private final ReentrantLock lock = new ReentrantLock();
    private final ScheduledExecutorService plugScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "shelly-plug-poller");
        t.setDaemon(true);
        return t;
    });

    private volatile ValloxProtocol.ValloxData latestData;
    private volatile Boolean previousProfileHome = null;
    private volatile Double lastPlugWatts = null;
    private volatile Instant lastPlugPollAt = null;
    private volatile String lastPlugError = null;
    private volatile int consecutivePlugFailures = 0;
    private ScheduledFuture<?> plugPollFuture = null;

    public CoolingService(
            ValloxClient valloxClient,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames,
            Runnable onStateChanged
    ) {
        this(valloxClient, null, states, discoveredRoomNames, new ValloxEventLog(), null, onStateChanged);
    }

    public CoolingService(
            ValloxClient valloxClient,
            SmartPlugClient smartPlugClient,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames,
            Runnable onStateChanged
    ) {
        this(valloxClient, smartPlugClient, states, discoveredRoomNames, new ValloxEventLog(), null, onStateChanged);
    }

    public CoolingService(
            ValloxClient valloxClient,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames,
            ValloxEventLog eventLog,
            SseHub sseHub,
            Runnable onStateChanged
    ) {
        this(valloxClient, null, states, discoveredRoomNames, eventLog, sseHub, onStateChanged);
    }

    public CoolingService(
            ValloxClient valloxClient,
            SmartPlugClient smartPlugClient,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames,
            ValloxEventLog eventLog,
            SseHub sseHub,
            Runnable onStateChanged
    ) {
        this.valloxClient = valloxClient;
        this.smartPlugClient = smartPlugClient;
        this.states = states;
        this.discoveredRoomNames = discoveredRoomNames;
        this.eventLog = eventLog;
        this.sseHub = sseHub;
        this.onStateChanged = onStateChanged;
    }

    public SmartPlugClient smartPlugClient() {
        return smartPlugClient;
    }

    public boolean isFireplaceActive() {
        ValloxProtocol.ValloxData data = this.latestData;
        return data != null && data.isFireplaceActive();
    }

    public boolean isPlugPollingActive() {
        lock.lock();
        try {
            return plugPollFuture != null && !plugPollFuture.isCancelled() && !plugPollFuture.isDone();
        } finally {
            lock.unlock();
        }
    }

    public Double lastPlugWatts() {
        return lastPlugWatts;
    }

    public Instant lastPlugPollAt() {
        return lastPlugPollAt;
    }

    public String lastPlugError() {
        return lastPlugError;
    }

    public ValloxEventLog eventLog() {
        return eventLog;
    }

    public ValloxClient client() {
        return valloxClient;
    }

    public ValloxProtocol.ValloxData latestData() {
        return latestData;
    }

    public boolean isRunning() {
        ValloxProtocol.ValloxData data = this.latestData;
        return data != null && data.extraTimerMinutes() > 0;
    }

    /**
     * Poll Vallox via READ_TABLES (called every 1 minute and after mutations).
     * Serialized with mutations via {@code lock} so an in-flight poll can never overwrite
     * newer post-write state with stale pre-write register values.
     */
    public void pollQuietly() {
        try {
            ValloxProtocol.ValloxData prev;
            ValloxProtocol.ValloxData next;
            boolean startedMonitoringExternally = false;
            lock.lock();
            try {
                prev = this.latestData;
                next = valloxClient.readTables();
                this.latestData = next;
                if (next.extraTimerMinutes() == 0 && !next.isFireplaceActive()) {
                    this.previousProfileHome = next.state() == ValloxProtocol.STATE_HOME;
                }
                if (next.isFireplaceActive() && smartPlugClient != null && plugPollFuture == null) {
                    capturePreviousProfileIfIdleLocked(prev != null ? prev : next);
                    this.lastPlugError = null;
                    this.consecutivePlugFailures = 0;
                    startPlugPollingLocked();
                    startedMonitoringExternally = true;
                } else if (!next.isFireplaceActive() && plugPollFuture != null) {
                    stopPlugPollingLocked();
                    this.consecutivePlugFailures = 0;
                }
            } finally {
                lock.unlock();
            }
            recordReadEvent(next);
            if (startedMonitoringExternally) {
                LOG.info("Detected active Vallox Fireplace mode externally; starting 1-minute Shelly plug polling");
                recordEvent("RX", "PLUG_POLL", "Fireplace active -> 1m plug poll", "url=" + smartPlugClient.baseUrl());
            }
            // Enforce safety stop if cooling is running on Vallox while any room is heating
            if (next.extraTimerMinutes() > 0 && anyRoomHeating(states)) {
                stopCoolingAndRestorePreviousProfile("room entered heating mode");
                return;
            }
            if (startedMonitoringExternally || hasMeaningfulChange(prev, next)) {
                onStateChanged.run();
            }
        } catch (Exception ex) {
            LOG.log(Level.WARNING, "Vallox poll failed: " + ex.getMessage());
            recordEvent("ERR", "READ_TABLES", "Poll failed", ex.getMessage());
            onStateChanged.run();
        }
    }

    public record TimerTriggerOutcome(boolean started, String message) {}

    /**
     * Start the default 25-minute cooling cycle on Vallox via A_CYC_EXTRA_TIMER (4614).
     * If already RUNNING, this is a no-op as required.
     */
    public CoolingStatus startCooling() throws IOException {
        return startCooling(COOLING_DURATION_MINUTES, "UI");
    }

    /**
     * Start a cooling cycle of custom duration (1..59 min) on Vallox via A_CYC_EXTRA_TIMER (4614).
     */
    public CoolingStatus startCooling(int durationMinutes, String sourceLabel) throws IOException {
        if (durationMinutes < CoolingTimer.MIN_DURATION_MINUTES
                || durationMinutes > CoolingTimer.MAX_DURATION_MINUTES) {
            throw new IllegalArgumentException("Cooling duration must be between 1 and 59 minutes");
        }
        lock.lock();
        try {
            CoolingStatus current = evaluate();
            if (STATE_RUNNING.equals(current.state())) {
                return current;
            }
            if (!STATE_ENABLED.equals(current.state())) {
                throw new IllegalArgumentException(String.join(" · ", current.disabledReasons()));
            }
            executeStartCoolingLocked(durationMinutes, sourceLabel);
        } finally {
            lock.unlock();
        }
        onStateChanged.run();
        return evaluate();
    }

    /**
     * Triggered by an app-managed Cooling timer. Applies the same safety & eligibility checks
     * as manual Cooling and logs skips clearly into ValloxEventLog.
     */
    public TimerTriggerOutcome startCoolingFromTimer(String timerName, int durationMinutes) throws IOException {
        return startCoolingFromTimer(timerName, durationMinutes, true);
    }

    TimerTriggerOutcome startCoolingFromTimer(String timerName, int durationMinutes, boolean notifyOnChange) throws IOException {
        if (durationMinutes < CoolingTimer.MIN_DURATION_MINUTES
                || durationMinutes > CoolingTimer.MAX_DURATION_MINUTES) {
            throw new IllegalArgumentException("Cooling duration must be between 1 and 59 minutes");
        }
        lock.lock();
        try {
            CoolingStatus current = evaluate();
            if (STATE_RUNNING.equals(current.state())) {
                String msg = "Already running (" + current.remainingMinutes() + " min left)";
                recordEvent("RX", "TIMER_SKIP", "Timer '" + timerName + "'", msg);
                return new TimerTriggerOutcome(false, msg);
            }
            if (!STATE_ENABLED.equals(current.state())) {
                String msg = String.join(" · ", current.disabledReasons());
                recordEvent("RX", "TIMER_SKIP", "Timer '" + timerName + "'", msg);
                return new TimerTriggerOutcome(false, msg);
            }
            executeStartCoolingLocked(durationMinutes, "Timer '" + timerName + "'");
        } finally {
            lock.unlock();
        }
        if (notifyOnChange) {
            onStateChanged.run();
        }
        return new TimerTriggerOutcome(true, "Started " + durationMinutes + " min");
    }

    private void executeStartCoolingLocked(int durationMinutes, String sourceLabel) throws IOException {
        this.consecutivePlugFailures = 0;
        stopPlugPollingLocked();
        Boolean knxVentHome = boolVal(states, GroupAddressRegistry.GA_VENTILATION);
        ValloxProtocol.ValloxData data = this.latestData;
        if (data != null) {
            this.previousProfileHome = data.state() == ValloxProtocol.STATE_HOME;
        } else if (knxVentHome != null) {
            this.previousProfileHome = knxVentHome;
        } else {
            this.previousProfileHome = Boolean.TRUE;
        }

        Map<Integer, Integer> writes = buildStartCoolingWrites(data, durationMinutes);
        String writeSummary = formatWriteSummary(writes);
        try {
            valloxClient.writeRegisters(writes);
            ValloxProtocol.ValloxData updated = valloxClient.readTables();
            this.latestData = updated;
            recordEvent("TX", "WRITE_DATA",
                    writeSummary,
                    String.format(Locale.ROOT,
                            "%s: Start Cooling %dmin (target=%.1f°C, sup=%d%%, ext=%d%%)",
                            sourceLabel, durationMinutes,
                            updated.extraTargetTempC(),
                            updated.extraSupplyFanPct(),
                            updated.extraExtractFanPct()));
            recordReadEvent(updated);
        } catch (IOException ex) {
            recordEvent("ERR", "WRITE_DATA",
                    writeSummary,
                    ex.getMessage());
            throw ex;
        }
    }

    static Map<Integer, Integer> buildStartCoolingWrites(ValloxProtocol.ValloxData data) {
        return buildStartCoolingWrites(data, COOLING_DURATION_MINUTES);
    }

    static Map<Integer, Integer> buildStartCoolingWrites(ValloxProtocol.ValloxData data, int durationMinutes) {
        Map<Integer, Integer> writes = new LinkedHashMap<>();
        if (data == null || !data.extraTimerEnabled()) {
            writes.put(ValloxProtocol.A_CYC_EXTRA_TIMER_ENABLED, 1);
        }
        if (data != null && data.isFireplaceActive()) {
            writes.put(ValloxProtocol.A_CYC_FIREPLACE_TIMER, 0);
        }
        writes.put(ValloxProtocol.A_CYC_EXTRA_TIMER, durationMinutes);
        return writes;
    }

    /**
     * Update persistent Vallox mode settings (Home, Away, Cooling/EXTRA, or Fireplace).
     * Writes only registers whose value actually changed to minimize EEPROM/flash wear.
     */
    public ValloxProtocol.ValloxData updateModeSettings(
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
        ValloxProtocol.ValloxData result;
        lock.lock();
        try {
            ValloxProtocol.ValloxData data = this.latestData;
            if (data == null) {
                data = valloxClient.readTables();
                this.latestData = data;
                recordReadEvent(data);
            }
            Map<Integer, Integer> writes = new LinkedHashMap<>();
            switch (normalizedMode) {
                case "home" -> {
                    if (fanSpeedPct != null) {
                        int pct = validateFanPct("Home fan speed", fanSpeedPct, 10, 100);
                        if (data.homeSpeedPct() != pct) {
                            writes.put(ValloxProtocol.A_CYC_HOME_SPEED_SETTING, pct);
                        }
                    }
                    if (targetTempC != null) {
                        double t = ValloxTempTimerService.validateAndRoundTemp(targetTempC);
                        if (Math.abs(data.homeTargetTempC() - t) > 0.05) {
                            writes.put(ValloxProtocol.A_CYC_HOME_AIR_TEMP_TARGET, ValloxProtocol.celsiusToCentiKelvin(t));
                        }
                    }
                }
                case "away" -> {
                    if (fanSpeedPct != null) {
                        int pct = validateFanPct("Away fan speed", fanSpeedPct, 10, 100);
                        if (data.awaySpeedPct() != pct) {
                            writes.put(ValloxProtocol.A_CYC_AWAY_SPEED_SETTING, pct);
                        }
                    }
                    if (targetTempC != null) {
                        double t = ValloxTempTimerService.validateAndRoundTemp(targetTempC);
                        if (Math.abs(data.awayTargetTempC() - t) > 0.05) {
                            writes.put(ValloxProtocol.A_CYC_AWAY_AIR_TEMP_TARGET, ValloxProtocol.celsiusToCentiKelvin(t));
                        }
                    }
                }
                case "cooling" -> {
                    if (fanSpeedPct != null) {
                        int pct = validateFanPct("Cooling fan speed", fanSpeedPct, 10, 100);
                        if (data.extraExtractFanPct() != pct) {
                            writes.put(ValloxProtocol.A_CYC_EXTRA_EXTR_FAN, pct);
                        }
                        if (data.extraSupplyFanPct() != pct) {
                            writes.put(ValloxProtocol.A_CYC_EXTRA_SUPP_FAN, pct);
                        }
                    } else {
                        if (extractFanPct != null) {
                            int pct = validateFanPct("Cooling extract fan", extractFanPct, 10, 100);
                            if (data.extraExtractFanPct() != pct) {
                                writes.put(ValloxProtocol.A_CYC_EXTRA_EXTR_FAN, pct);
                            }
                        }
                        if (supplyFanPct != null) {
                            int pct = validateFanPct("Cooling supply fan", supplyFanPct, 10, 100);
                            if (data.extraSupplyFanPct() != pct) {
                                writes.put(ValloxProtocol.A_CYC_EXTRA_SUPP_FAN, pct);
                            }
                        }
                    }
                    if (targetTempC != null) {
                        double t = ValloxTempTimerService.validateAndRoundTemp(targetTempC);
                        if (Math.abs(data.extraTargetTempC() - t) > 0.05) {
                            writes.put(ValloxProtocol.A_CYC_EXTRA_AIR_TEMP_TARGET, ValloxProtocol.celsiusToCentiKelvin(t));
                        }
                    }
                }
                case "fireplace" -> {
                    if (extractFanPct != null) {
                        int pct = validateFanPct("Fireplace extract fan", extractFanPct, 0, 100);
                        if (data.fireplaceExtractFanPct() != pct) {
                            writes.put(ValloxProtocol.A_CYC_FIREPLACE_EXTR_FAN, pct);
                        }
                    }
                    if (supplyFanPct != null) {
                        int pct = validateFanPct("Fireplace supply fan", supplyFanPct, 0, 100);
                        if (data.fireplaceSupplyFanPct() != pct) {
                            writes.put(ValloxProtocol.A_CYC_FIREPLACE_SUPP_FAN, pct);
                        }
                    }
                }
                default -> throw new IllegalArgumentException(
                        "Unknown Vallox mode: " + mode + " (expected home, away, cooling, or fireplace)");
            }

            if (writes.isEmpty()) {
                recordEvent("RX", "NO_OP", "Mode=" + normalizedMode,
                        "Settings UI: " + normalizedMode + " settings unchanged");
                return data;
            }
            String writeSummary = formatWriteSummary(writes);
            try {
                valloxClient.writeRegisters(writes);
                recordEvent("TX", "WRITE_DATA", writeSummary,
                        "Settings UI: Updated Vallox " + normalizedMode + " profile");
                ValloxProtocol.ValloxData updated = valloxClient.readTables();
                this.latestData = updated;
                recordReadEvent(updated);
                result = updated;
            } catch (IOException ex) {
                recordEvent("ERR", "WRITE_DATA", writeSummary, ex.getMessage());
                throw ex;
            }
        } finally {
            lock.unlock();
        }
        onStateChanged.run();
        return result;
    }

    private static int validateFanPct(String label, int pct, int min, int max) {
        if (pct < min || pct > max) {
            throw new IllegalArgumentException(label + " must be between " + min + "% and " + max + "%");
        }
        return pct;
    }

    /**
     * Set Vallox Home (20508) and Away (20502) supply air target temperatures together (5.0..18.0 °C).
     * Writes only registers whose current value differs from the requested target to minimize flash wear.
     */
    public ValloxProtocol.ValloxData setHomeAwayTargetTemp(double rawTempC, String sourceLabel) throws IOException {
        return setHomeAwayTargetTemp(rawTempC, sourceLabel, true);
    }

    ValloxProtocol.ValloxData setHomeAwayTargetTemp(
            double rawTempC, String sourceLabel, boolean notifyOnChange
    ) throws IOException {
        double targetC = ValloxTempTimerService.validateAndRoundTemp(rawTempC);
        int rawCk = ValloxProtocol.celsiusToCentiKelvin(targetC);
        ValloxProtocol.ValloxData result;
        lock.lock();
        try {
            ValloxProtocol.ValloxData data = this.latestData;
            if (data == null) {
                data = valloxClient.readTables();
                this.latestData = data;
                recordReadEvent(data);
            }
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
                return data;
            }
            String writeSummary = formatWriteSummary(writes);
            try {
                valloxClient.writeRegisters(writes);
                recordEvent("TX", "WRITE_DATA",
                        writeSummary,
                        String.format(Locale.ROOT, "%s: Set Home/Away target temp -> %.1f °C", sourceLabel, targetC));
                ValloxProtocol.ValloxData updated = valloxClient.readTables();
                this.latestData = updated;
                recordReadEvent(updated);
                result = updated;
            } catch (IOException ex) {
                recordEvent("ERR", "WRITE_DATA", writeSummary, ex.getMessage());
                throw ex;
            }
        } finally {
            lock.unlock();
        }
        if (notifyOnChange) {
            onStateChanged.run();
        }
        return result;
    }

    /**
     * Activate Vallox Fireplace mode via A_CYC_FIREPLACE_TIMER (4613), using the unit's configured
     * A_CYC_FIREPLACE_TIME (defaulting to 15 min). If Cooling (EXTRA) is running, cancels it cleanly.
     * Clicking while Fireplace is already running is a no-op.
     */
    public FireplaceStatus startFireplace() throws IOException {
        lock.lock();
        try {
            FireplaceStatus current = evaluateFireplace();
            if (STATE_RUNNING.equals(current.state())) {
                return current;
            }
            if (!STATE_ENABLED.equals(current.state())) {
                throw new IllegalArgumentException(current.disabledReason() != null
                        ? current.disabledReason()
                        : "Vallox ventilation data is missing");
            }
            ValloxProtocol.ValloxData data = this.latestData;
            capturePreviousProfileIfIdleLocked(data);
            int duration = resolveFireplaceDuration(data);
            Map<Integer, Integer> writes = new LinkedHashMap<>();
            if (data != null && data.extraTimerMinutes() > 0) {
                writes.put(ValloxProtocol.A_CYC_EXTRA_TIMER, 0);
            }
            writes.put(ValloxProtocol.A_CYC_FIREPLACE_TIMER, duration);
            String writeSummary = formatWriteSummary(writes);
            try {
                valloxClient.writeRegisters(writes);
                recordEvent("TX", "WRITE_DATA",
                        writeSummary,
                        String.format(Locale.ROOT,
                                "UI: Start Fireplace %dmin (sup=%d%%, ext=%d%%)",
                                duration,
                                data != null ? data.fireplaceSupplyFanPct() : 0,
                                data != null ? data.fireplaceExtractFanPct() : 0));
                ValloxProtocol.ValloxData updated = valloxClient.readTables();
                this.latestData = updated;
                recordReadEvent(updated);
            } catch (IOException ex) {
                recordEvent("ERR", "WRITE_DATA", writeSummary, ex.getMessage());
                throw ex;
            }
            if (smartPlugClient != null) {
                this.lastPlugError = null;
                this.consecutivePlugFailures = 0;
                startPlugPollingLocked();
            }
        } finally {
            lock.unlock();
        }
        onStateChanged.run();
        return evaluateFireplace();
    }

    /**
     * Activate Vallox Fireplace mode via external API (e.g. Shelly Plug S Gen3) for 59 minutes
     * and enter 1-minute smart-plug polling mode to verify load stays > 100W and renew if needed.
     */
    public FireplaceStatus startFireplaceFromApi() throws IOException {
        lock.lock();
        try {
            ValloxProtocol.ValloxData data = this.latestData;
            if (data == null) {
                data = valloxClient.readTables();
                this.latestData = data;
                recordReadEvent(data);
            }
            capturePreviousProfileIfIdleLocked(data);
            Map<Integer, Integer> writes = new LinkedHashMap<>();
            if (data.extraTimerMinutes() > 0) {
                writes.put(ValloxProtocol.A_CYC_EXTRA_TIMER, 0);
            }
            writes.put(ValloxProtocol.A_CYC_FIREPLACE_TIMER, API_FIREPLACE_DURATION_MINUTES);
            String writeSummary = formatWriteSummary(writes);
            try {
                valloxClient.writeRegisters(writes);
                recordEvent("TX", "WRITE_DATA",
                        writeSummary,
                        String.format(Locale.ROOT,
                                "API: Start Fireplace %dmin (sup=%d%%, ext=%d%%, 1m plug poll)",
                                API_FIREPLACE_DURATION_MINUTES,
                                data.fireplaceSupplyFanPct(),
                                data.fireplaceExtractFanPct()));
                ValloxProtocol.ValloxData updated = valloxClient.readTables();
                this.latestData = updated;
                recordReadEvent(updated);
            } catch (IOException ex) {
                recordEvent("ERR", "WRITE_DATA", writeSummary, ex.getMessage());
                throw ex;
            }
            this.lastPlugError = null;
            this.consecutivePlugFailures = 0;
            startPlugPollingLocked();
        } finally {
            lock.unlock();
        }
        onStateChanged.run();
        return evaluateFireplace();
    }

    /**
     * Disable Vallox Fireplace mode via external API (e.g. Shelly Plug S Gen3), exiting 1-minute
     * smart-plug polling mode and returning Vallox to its previous profile (Home or Away).
     */
    public FireplaceStatus stopFireplaceFromApi() throws IOException {
        return exitFireplaceAndRestorePreviousProfile("API OFF");
    }

    private FireplaceStatus exitFireplaceAndRestorePreviousProfile(String reason) throws IOException {
        lock.lock();
        try {
            this.consecutivePlugFailures = 0;
            stopPlugPollingLocked();
            ValloxProtocol.ValloxData data = this.latestData;
            if (data == null) {
                try {
                    data = valloxClient.readTables();
                    this.latestData = data;
                } catch (IOException ignored) {
                    // Proceed below if unavailable
                }
            }
            if (data != null && data.isFireplaceActive()) {
                boolean restoreHome = resolvePreviousProfileHome(data);
                int targetState = restoreHome ? ValloxProtocol.STATE_HOME : ValloxProtocol.STATE_AWAY;
                String profileName = restoreHome ? "Home" : "Away";
                Map<Integer, Integer> writes = new LinkedHashMap<>();
                writes.put(ValloxProtocol.A_CYC_FIREPLACE_TIMER, 0);
                writes.put(ValloxProtocol.A_CYC_STATE, targetState);
                String writeSummary = formatWriteSummary(writes);
                try {
                    LOG.info("Stopping Vallox Fireplace (" + reason + "), restoring profile=" + profileName);
                    valloxClient.writeRegisters(writes);
                    recordEvent("TX", "WRITE_DATA",
                            writeSummary,
                            "Stop Fireplace (" + reason + ") -> " + profileName);
                    ValloxProtocol.ValloxData updated = valloxClient.readTables();
                    this.latestData = updated;
                    recordReadEvent(updated);
                } catch (IOException ex) {
                    recordEvent("ERR", "WRITE_DATA", writeSummary, ex.getMessage());
                    throw ex;
                }
            }
        } finally {
            lock.unlock();
        }
        onStateChanged.run();
        return evaluateFireplace();
    }

    /**
     * Executed every 1 minute while Fireplace mode is active (triggered via API, App UI, or externally
     * via Vallox controller / Web UI).
     * - Polls Shelly Plug S Gen3 for live wattage (apower).
     * - If wattage <= 100W (or unreachable for 2 consecutive polls), exits Fireplace mode and restores
     *   Vallox to its previous profile.
     * - If wattage > 100W and Vallox Fireplace timer is down to 1 minute (or 0), renews for 59 minutes.
     */
    public void pollSmartPlugForFireplace() {
        if (!isFireplaceActive() || smartPlugClient == null) {
            lock.lock();
            try {
                stopPlugPollingLocked();
                this.consecutivePlugFailures = 0;
            } finally {
                lock.unlock();
            }
            return;
        }
        SmartPlugClient.PlugStatus plug;
        try {
            plug = smartPlugClient.readStatus();
        } catch (Exception ex) {
            int failures;
            lock.lock();
            try {
                if (!isFireplaceActive()) {
                    stopPlugPollingLocked();
                    this.consecutivePlugFailures = 0;
                    return;
                }
                this.lastPlugError = ex.getMessage();
                failures = ++this.consecutivePlugFailures;
            } finally {
                lock.unlock();
            }
            LOG.log(Level.WARNING, "Shelly smart plug poll failed (" + failures + "/"
                    + SMART_PLUG_MAX_CONSECUTIVE_FAILURES + "): " + ex.getMessage());
            recordEvent("ERR", "PLUG_POLL",
                    "Shelly poll failed (" + failures + "/" + SMART_PLUG_MAX_CONSECUTIVE_FAILURES + ")",
                    ex.getMessage());
            if (failures >= SMART_PLUG_MAX_CONSECUTIVE_FAILURES) {
                try {
                    exitFireplaceAndRestorePreviousProfile(
                            "Shelly unreachable (" + failures + " consecutive failures)");
                } catch (IOException stopEx) {
                    LOG.log(Level.WARNING, "Failed stopping Vallox Fireplace after Shelly failures: " + stopEx.getMessage());
                }
                return;
            }
            onStateChanged.run();
            return;
        }

        lock.lock();
        try {
            this.lastPlugWatts = plug.activePowerWatts();
            this.lastPlugPollAt = Instant.now();
            this.lastPlugError = null;
            this.consecutivePlugFailures = 0;
            if (!isFireplaceActive()) {
                stopPlugPollingLocked();
                return;
            }
        } finally {
            lock.unlock();
        }

        boolean overThreshold = plug.activePowerWatts() > SMART_PLUG_POWER_THRESHOLD_W;
        recordEvent("RX", "PLUG_POLL",
                String.format(Locale.ROOT, "Shelly %.1f W (%s)",
                        plug.activePowerWatts(), overThreshold ? "> 100W" : "<= 100W"),
                "url=" + smartPlugClient.baseUrl() + " output=" + plug.output());

        if (!overThreshold) {
            try {
                exitFireplaceAndRestorePreviousProfile(
                        String.format(Locale.ROOT, "Shelly %.1f W <= 100W", plug.activePowerWatts()));
            } catch (IOException ex) {
                LOG.log(Level.WARNING, "Failed stopping Vallox Fireplace on low smart-plug wattage: " + ex.getMessage());
            }
            return;
        }

        lock.lock();
        try {
            if (!isFireplaceActive()) {
                stopPlugPollingLocked();
                return;
            }
            try {
                ValloxProtocol.ValloxData current = valloxClient.readTables();
                this.latestData = current;
                recordReadEvent(current);
                if (!current.isFireplaceIndefinite() && current.fireplaceTimerMinutes() <= 1) {
                    Map<Integer, Integer> writes = new LinkedHashMap<>();
                    if (current.extraTimerMinutes() > 0) {
                        writes.put(ValloxProtocol.A_CYC_EXTRA_TIMER, 0);
                    }
                    writes.put(ValloxProtocol.A_CYC_FIREPLACE_TIMER, API_FIREPLACE_DURATION_MINUTES);
                    String writeSummary = formatWriteSummary(writes);
                    LOG.info(String.format(Locale.ROOT,
                            "Vallox Fireplace timer at %dmin while Shelly reads %.1f W (> 100W); renewing for %dmin",
                            current.fireplaceTimerMinutes(), plug.activePowerWatts(), API_FIREPLACE_DURATION_MINUTES));
                    valloxClient.writeRegisters(writes);
                    recordEvent("TX", "WRITE_DATA",
                            writeSummary,
                            String.format(Locale.ROOT,
                                    "Renew Fireplace %dmin (Shelly %.1f W > 100W)",
                                    API_FIREPLACE_DURATION_MINUTES, plug.activePowerWatts()));
                    ValloxProtocol.ValloxData renewed = valloxClient.readTables();
                    this.latestData = renewed;
                    recordReadEvent(renewed);
                }
            } catch (IOException ex) {
                LOG.log(Level.WARNING, "Vallox check/renew during smart plug poll failed: " + ex.getMessage());
                recordEvent("ERR", "WRITE_DATA", "4613=" + API_FIREPLACE_DURATION_MINUTES, ex.getMessage());
            }
        } finally {
            lock.unlock();
        }
        onStateChanged.run();
    }

    private void pollSmartPlugForFireplaceQuietly() {
        try {
            pollSmartPlugForFireplace();
        } catch (Exception ex) {
            LOG.log(Level.WARNING, "Unexpected error in smart plug poller: " + ex.getMessage());
        }
    }

    private void startPlugPollingLocked() {
        stopPlugPollingLocked();
        if (smartPlugClient == null || plugScheduler.isShutdown()) {
            return;
        }
        plugPollFuture = plugScheduler.scheduleWithFixedDelay(
                this::pollSmartPlugForFireplaceQuietly,
                SMART_PLUG_POLL_INTERVAL_SECONDS,
                SMART_PLUG_POLL_INTERVAL_SECONDS,
                TimeUnit.SECONDS);
    }

    private void stopPlugPollingLocked() {
        if (plugPollFuture != null) {
            plugPollFuture.cancel(false);
            plugPollFuture = null;
        }
    }

    private void capturePreviousProfileIfIdleLocked(ValloxProtocol.ValloxData data) {
        if (data != null && data.extraTimerMinutes() == 0 && !data.isFireplaceActive()) {
            this.previousProfileHome = data.state() == ValloxProtocol.STATE_HOME;
            return;
        }
        if (this.previousProfileHome == null) {
            Boolean knxVentHome = boolVal(states, GroupAddressRegistry.GA_VENTILATION);
            if (knxVentHome != null) {
                this.previousProfileHome = knxVentHome;
            } else if (data != null) {
                this.previousProfileHome = data.state() == ValloxProtocol.STATE_HOME;
            } else {
                this.previousProfileHome = Boolean.TRUE;
            }
        }
    }

    public FireplaceStatus evaluateFireplace() {
        return evaluateFireplace(
                this.latestData,
                valloxClient.isConnected(),
                this.lastPlugWatts,
                this.lastPlugPollAt != null ? this.lastPlugPollAt.toString() : null,
                this.lastPlugError);
    }

    public static FireplaceStatus evaluateFireplace(ValloxProtocol.ValloxData vallox, boolean valloxConnected) {
        return evaluateFireplace(vallox, valloxConnected, null, null, null);
    }

    public static FireplaceStatus evaluateFireplace(
            ValloxProtocol.ValloxData vallox,
            boolean valloxConnected,
            Double lastPlugWatts,
            String lastPlugPollAt,
            String lastPlugError
    ) {
        int configured = resolveFireplaceDuration(vallox);
        if (vallox != null && vallox.isFireplaceActive()) {
            boolean indefinite = vallox.isFireplaceIndefinite();
            int mins = vallox.fireplaceTimerMinutes();
            String label = indefinite ? "Fireplace" : ("Fireplace " + mins + "min");
            return new FireplaceStatus(STATE_RUNNING, mins, indefinite, configured, label, null,
                    lastPlugWatts, lastPlugPollAt, lastPlugError);
        }
        if (!valloxConnected || vallox == null) {
            return new FireplaceStatus(STATE_DISABLED, 0, false, configured, "Fireplace",
                    "Vallox ventilation data is missing",
                    lastPlugWatts, lastPlugPollAt, lastPlugError);
        }
        return new FireplaceStatus(STATE_ENABLED, 0, false, configured, "Fireplace", null,
                lastPlugWatts, lastPlugPollAt, lastPlugError);
    }

    private static int resolveFireplaceDuration(ValloxProtocol.ValloxData data) {
        if (data != null && data.fireplaceTimeMinutes() > 0 && data.fireplaceTimeMinutes() <= 480) {
            return data.fireplaceTimeMinutes();
        }
        return DEFAULT_FIREPLACE_DURATION_MINUTES;
    }

    private static String formatWriteSummary(Map<Integer, Integer> writes) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<Integer, Integer> e : writes.entrySet()) {
            if (!sb.isEmpty()) sb.append(", ");
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    /**
     * Called when user explicitly switches Ventilatsioon to Home or Away.
     * Cancels active EXTRA cooling and/or Fireplace timer and sets Vallox profile accordingly.
     */
    public void onVentilationProfileSelected(boolean home) throws IOException {
        lock.lock();
        try {
            this.previousProfileHome = home;
            this.consecutivePlugFailures = 0;
            stopPlugPollingLocked();
            ValloxProtocol.ValloxData data = this.latestData;
            boolean stopExtra = data != null && data.extraTimerMinutes() > 0;
            boolean stopFireplace = data != null && data.isFireplaceActive();
            if (stopExtra || stopFireplace) {
                int targetState = home ? ValloxProtocol.STATE_HOME : ValloxProtocol.STATE_AWAY;
                String profileName = home ? "Home" : "Away";
                Map<Integer, Integer> writes = new LinkedHashMap<>();
                if (stopExtra) {
                    writes.put(ValloxProtocol.A_CYC_EXTRA_TIMER, 0);
                }
                if (stopFireplace) {
                    writes.put(ValloxProtocol.A_CYC_FIREPLACE_TIMER, 0);
                }
                writes.put(ValloxProtocol.A_CYC_STATE, targetState);
                String writeSummary = formatWriteSummary(writes);
                String stoppedLabel = (stopExtra && stopFireplace)
                        ? "Cooling & Fireplace"
                        : (stopExtra ? "Cooling" : "Fireplace");
                try {
                    valloxClient.writeRegisters(writes);
                    recordEvent("TX", "WRITE_DATA",
                            writeSummary,
                            "Stop " + stoppedLabel + " -> " + profileName);
                    ValloxProtocol.ValloxData updated = valloxClient.readTables();
                    this.latestData = updated;
                    recordReadEvent(updated);
                } catch (IOException ex) {
                    recordEvent("ERR", "WRITE_DATA",
                            writeSummary,
                            ex.getMessage());
                    throw ex;
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Called whenever KNX room heating states change. If any room enters heating mode while
     * Cooling is RUNNING, immediately stops EXTRA timer and restores the previous Vallox profile.
     */
    public void enforceSafetyStopIfHeating() {
        if (!isRunning() || !anyRoomHeating(states)) {
            return;
        }
        stopCoolingAndRestorePreviousProfile("a room entered heating mode");
    }

    private void stopCoolingAndRestorePreviousProfile(String reason) {
        boolean stopped = false;
        lock.lock();
        try {
            ValloxProtocol.ValloxData data = this.latestData;
            if (data == null || data.extraTimerMinutes() <= 0 || !anyRoomHeating(states)) {
                return;
            }
            boolean restoreHome = resolvePreviousProfileHome(data);
            int targetState = restoreHome ? ValloxProtocol.STATE_HOME : ValloxProtocol.STATE_AWAY;
            String profileName = restoreHome ? "Home" : "Away";
            Map<Integer, Integer> writes = new LinkedHashMap<>();
            writes.put(ValloxProtocol.A_CYC_EXTRA_TIMER, 0);
            writes.put(ValloxProtocol.A_CYC_STATE, targetState);
            try {
                LOG.info("Stopping Vallox Cooling 25min (" + reason + "), restoring profile=" + profileName);
                valloxClient.writeRegisters(writes);
                recordEvent("TX", "WRITE_DATA",
                        "4614=0, 4609=" + targetState,
                        "Safety stop (" + reason + ") -> " + profileName);
                ValloxProtocol.ValloxData updated = valloxClient.readTables();
                this.latestData = updated;
                recordReadEvent(updated);
                stopped = true;
            } catch (IOException ex) {
                LOG.log(Level.WARNING, "Failed stopping Vallox extra timer: " + ex.getMessage());
                recordEvent("ERR", "WRITE_DATA",
                        "4614=0, 4609=" + targetState,
                        "Safety stop failed: " + ex.getMessage());
            }
        } finally {
            lock.unlock();
        }
        if (stopped) {
            onStateChanged.run();
        }
    }

    private void recordReadEvent(ValloxProtocol.ValloxData d) {
        String profile;
        if (d.extraTimerMinutes() > 0) {
            profile = "Cooling(" + d.extraTimerMinutes() + "m)";
        } else if (d.isFireplaceIndefinite()) {
            profile = "Fireplace";
        } else if (d.isFireplaceActive()) {
            profile = "Fireplace(" + d.fireplaceTimerMinutes() + "m)";
        } else {
            profile = d.state() == ValloxProtocol.STATE_HOME ? "Home" : "Away";
        }
        String summary = profile + " · " + d.cellStateLabel()
                + " · Extra=" + d.extraTimerMinutes() + "m"
                + (d.isFireplaceActive()
                        ? (" · Fp=" + (d.isFireplaceIndefinite() ? "∞" : d.fireplaceTimerMinutes() + "m"))
                        : "");
        String details = String.format(Locale.ROOT,
                "fan=%d%% heater=%s out=%.1f°C sup=%.1f°C ext=%.1f°C rh=%d%%",
                d.fanSpeedPct(), d.isHeaterOn() ? "ON" : "off",
                d.outdoorAirTempC(), d.supplyAirTempC(), d.extractAirTempC(), d.rhPct());
        recordEvent("RX", "READ_TABLES", summary, details);
    }

    private void recordEvent(String kind, String command, String summary, String details) {
        ValloxEventLog.ValloxEventRecord rec = eventLog.record(kind, command, summary, details);
        if (sseHub != null && sseHub.hasClients()) {
            sseHub.broadcast("valloxEvent", Json.stringify(rec.toMap()));
        }
    }

    private boolean resolvePreviousProfileHome(ValloxProtocol.ValloxData data) {
        if (this.previousProfileHome != null) {
            return this.previousProfileHome;
        }
        Boolean knxVent = boolVal(states, GroupAddressRegistry.GA_VENTILATION);
        if (knxVent != null) {
            return knxVent;
        }
        return data.state() == ValloxProtocol.STATE_HOME;
    }

    public CoolingStatus evaluate() {
        return evaluate(this.latestData, valloxClient.isConnected(), states, discoveredRoomNames);
    }

    public static CoolingStatus evaluate(
            ValloxProtocol.ValloxData vallox,
            boolean valloxConnected,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames
    ) {
        if (vallox != null && vallox.extraTimerMinutes() > 0) {
            int mins = vallox.extraTimerMinutes();
            String label = vallox.isExtraIndefinite() ? "Cooling" : ("Cooling " + mins + "min");
            return new CoolingStatus(
                    STATE_RUNNING,
                    mins,
                    label,
                    List.of()
            );
        }

        List<String> reasons = new ArrayList<>();

        // Condition (d), (c), & frost guard: Vallox availability, bypass, and minimum outdoor temp
        if (!valloxConnected || vallox == null) {
            reasons.add("Vallox ventilation data is missing");
        } else {
            if (vallox.isBypass()) {
                reasons.add("Vallox is already in bypass (cooling) mode");
            }
            if (vallox.outdoorAirTempC() + EPSILON < MIN_OUTDOOR_TEMP_C) {
                reasons.add(String.format(Locale.ROOT,
                        "Outdoor temp (%.1f °C) must be ≥ %.1f °C",
                        vallox.outdoorAirTempC(), MIN_OUTDOOR_TEMP_C));
            }
        }

        // Room checks for (a) heating, (b) temp >= setpoint + 1.0 °C, and (d) missing data
        checkRoom(RoomId.VANNITUBA, true,
                GroupAddressRegistry.GA_VANNITUBA_HEATING,
                GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP,
                GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP,
                GroupAddressRegistry.GA_VANNITUBA_SETPOINT,
                states, discoveredRoomNames, reasons);

        checkRoom(RoomId.ELUTUBA, false,
                GroupAddressRegistry.GA_ELUTUBA_HEATING,
                GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP,
                null,
                GroupAddressRegistry.GA_ELUTUBA_SETPOINT,
                states, discoveredRoomNames, reasons);

        checkRoom(RoomId.MAGAMISTUBA, false,
                GroupAddressRegistry.GA_MAGAMISTUBA_HEATING,
                GroupAddressRegistry.GA_MAGAMISTUBA_AIR_TEMP,
                null,
                GroupAddressRegistry.GA_MAGAMISTUBA_SETPOINT,
                states, discoveredRoomNames, reasons);

        if (reasons.isEmpty()) {
            return new CoolingStatus(STATE_ENABLED, 0, "Cooling " + COOLING_DURATION_MINUTES + "min", List.of());
        }
        return new CoolingStatus(STATE_DISABLED, 0, "Cooling " + COOLING_DURATION_MINUTES + "min", List.copyOf(reasons));
    }

    private static void checkRoom(
            RoomId room,
            boolean hasFloor,
            String heatingGa,
            String airGa,
            String floorGa,
            String setpointGa,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames,
            List<String> reasons
    ) {
        String name = discoveredRoomNames.getOrDefault(room.id(), room.displayName());

        Boolean heating = boolVal(states, heatingGa);
        if (heating == null) {
            reasons.add(name + " heating status is missing");
        } else if (heating) {
            reasons.add(name + " is in heating mode");
        }

        Double air = doubleVal(states, airGa);
        Double floor = hasFloor ? doubleVal(states, floorGa) : null;
        Double sp = doubleVal(states, setpointGa);

        boolean missingTempOrSetpoint = false;
        if (air == null) {
            reasons.add(name + " air temperature is missing");
            missingTempOrSetpoint = true;
        }
        if (hasFloor && floor == null) {
            reasons.add(name + " floor temperature is missing");
            missingTempOrSetpoint = true;
        }
        if (sp == null) {
            reasons.add(name + " setpoint is missing");
            missingTempOrSetpoint = true;
        }
        if (missingTempOrSetpoint) {
            return;
        }

        double checkTemp = hasFloor ? Math.min(air, floor) : air;
        double minRequired = sp + MIN_TEMP_ABOVE_SETPOINT_C;
        if (checkTemp + EPSILON < minRequired) {
            String sensorLabel = hasFloor ? "lower temp" : "temp";
            reasons.add(String.format(Locale.ROOT,
                    "%s %s (%.1f °C) must be ≥ %.1f °C (setpoint %.1f °C + 1.0°)",
                    name, sensorLabel, checkTemp, minRequired, sp));
        }
    }

    public static boolean anyRoomHeating(Map<String, GaValueState> states) {
        return Boolean.TRUE.equals(boolVal(states, GroupAddressRegistry.GA_VANNITUBA_HEATING))
                || Boolean.TRUE.equals(boolVal(states, GroupAddressRegistry.GA_ELUTUBA_HEATING))
                || Boolean.TRUE.equals(boolVal(states, GroupAddressRegistry.GA_MAGAMISTUBA_HEATING));
    }

    private static boolean hasMeaningfulChange(ValloxProtocol.ValloxData a, ValloxProtocol.ValloxData b) {
        if (a == null || b == null) return true;
        return a.state() != b.state()
                || a.extraTimerMinutes() != b.extraTimerMinutes()
                || a.extraTimerEnabled() != b.extraTimerEnabled()
                || a.fireplaceTimerMinutes() != b.fireplaceTimerMinutes()
                || a.fireplaceTimeMinutes() != b.fireplaceTimeMinutes()
                || a.fireplaceExtractFanPct() != b.fireplaceExtractFanPct()
                || a.fireplaceSupplyFanPct() != b.fireplaceSupplyFanPct()
                || a.homeSpeedPct() != b.homeSpeedPct()
                || a.awaySpeedPct() != b.awaySpeedPct()
                || a.extraExtractFanPct() != b.extraExtractFanPct()
                || a.extraSupplyFanPct() != b.extraSupplyFanPct()
                || a.cellState() != b.cellState()
                || a.fanSpeedPct() != b.fanSpeedPct()
                || a.ioHeater() != b.ioHeater()
                || Double.compare(a.outdoorAirTempC(), b.outdoorAirTempC()) != 0
                || Double.compare(a.supplyAirTempC(), b.supplyAirTempC()) != 0
                || Double.compare(a.supplyCellAirTempC(), b.supplyCellAirTempC()) != 0
                || Double.compare(a.extractAirTempC(), b.extractAirTempC()) != 0
                || Double.compare(a.exhaustAirTempC(), b.exhaustAirTempC()) != 0
                || Double.compare(a.homeTargetTempC(), b.homeTargetTempC()) != 0
                || Double.compare(a.awayTargetTempC(), b.awayTargetTempC()) != 0
                || Double.compare(a.extraTargetTempC(), b.extraTargetTempC()) != 0
                || a.rhPct() != b.rhPct();
    }

    private static Boolean boolVal(Map<String, GaValueState> states, String ga) {
        GaValueState st = states.get(ga);
        return (st != null && st.value() instanceof Boolean b) ? b : null;
    }

    private static Double doubleVal(Map<String, GaValueState> states, String ga) {
        GaValueState st = states.get(ga);
        return (st != null && st.value() instanceof Number n) ? n.doubleValue() : null;
    }

    @Override
    public void close() {
        lock.lock();
        try {
            this.consecutivePlugFailures = 0;
            stopPlugPollingLocked();
        } finally {
            lock.unlock();
        }
        plugScheduler.shutdownNow();
        valloxClient.close();
        if (smartPlugClient != null) {
            smartPlugClient.close();
        }
    }
}
