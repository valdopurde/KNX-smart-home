package ee.knx.service;

import ee.knx.json.Json;
import ee.knx.model.CoolingTimer;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.shelly.SmartPlugClient;
import ee.knx.vallox.ValloxClient;
import ee.knx.vallox.ValloxProtocol;
import ee.knx.web.SseHub;

import java.io.IOException;
import java.time.Instant;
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
 * Coordinates Vallox 096 MV L polling, Cooling (EXTRA timer) control & safety auto-stop,
 * Fireplace mode + Shelly Plug S Gen3 load monitoring, and Vallox profile settings.
 */
public final class CoolingService implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(CoolingService.class.getName());

    public static final int COOLING_DURATION_MINUTES = 25;
    public static final int DEFAULT_FIREPLACE_DURATION_MINUTES = 15;
    public static final int API_FIREPLACE_DURATION_MINUTES = 59;
    public static final int FIREPLACE_RENEW_THRESHOLD_MINUTES = 3;
    public static final double SMART_PLUG_POWER_THRESHOLD_W = 100.0;
    public static final long SMART_PLUG_POLL_INTERVAL_SECONDS = 60L;
    public static final int SMART_PLUG_MAX_CONSECUTIVE_FAILURES = 2;
    public static final double COOLING_TARGET_TEMP_C = 5.0;
    public static final int COOLING_EXTRACT_FAN_PCT = 48;
    public static final int COOLING_SUPPLY_FAN_PCT = 48;
    public static final double MIN_TEMP_ABOVE_SETPOINT_C = 1.0;
    public static final double MIN_OUTDOOR_TEMP_C = 1.5;

    public static final String STATE_DISABLED = "DISABLED";
    public static final String STATE_ENABLED = "ENABLED";
    public static final String STATE_RUNNING = "RUNNING";

    public record CoolingStatus(
            String state,
            int remainingMinutes,
            boolean indefinite,
            String buttonLabel,
            List<String> disabledReasons
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("state", state);
            m.put("remainingMinutes", remainingMinutes);
            m.put("indefinite", indefinite);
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

    public record TimerTriggerOutcome(boolean started, String message) {}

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
    private long fireplaceMonitorGeneration = 0L;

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

    public SmartPlugClient smartPlugClient() { return smartPlugClient; }
    public ValloxEventLog eventLog() { return eventLog; }
    public ValloxClient client() { return valloxClient; }
    public ValloxProtocol.ValloxData latestData() { return latestData; }
    public Double lastPlugWatts() { return lastPlugWatts; }
    public Instant lastPlugPollAt() { return lastPlugPollAt; }
    public String lastPlugError() { return lastPlugError; }

    public boolean isFireplaceActive() {
        ValloxProtocol.ValloxData data = this.latestData;
        return data != null && data.isFireplaceActive();
    }

    public boolean isRunning() {
        ValloxProtocol.ValloxData data = this.latestData;
        return data != null && data.extraTimerMinutes() > 0;
    }

    public boolean isPlugPollingActive() {
        lock.lock();
        try {
            return plugPollFuture != null && !plugPollFuture.isCancelled() && !plugPollFuture.isDone();
        } finally {
            lock.unlock();
        }
    }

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
            if (next.extraTimerMinutes() > 0 && anyRoomHeating(states)) {
                stopCoolingAndRestorePreviousProfile("room entered heating mode");
                return;
            }
            if (startedMonitoringExternally || CoolingEvaluator.hasMeaningfulChange(prev, next)) {
                onStateChanged.run();
            }
        } catch (Exception ex) {
            LOG.log(Level.WARNING, "Vallox poll failed: " + ex.getMessage());
            recordEvent("ERR", "READ_TABLES", "Poll failed", ex.getMessage());
            onStateChanged.run();
        }
    }

    public CoolingStatus startCooling() throws IOException {
        return startCooling(COOLING_DURATION_MINUTES, "UI");
    }

    public CoolingStatus startCooling(int durationMinutes, String sourceLabel) throws IOException {
        validateDuration(durationMinutes);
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

    public TimerTriggerOutcome startCoolingFromTimer(String timerName, int durationMinutes) throws IOException {
        return startCoolingFromTimer(timerName, durationMinutes, true);
    }

    TimerTriggerOutcome startCoolingFromTimer(String timerName, int durationMinutes, boolean notifyOnChange) throws IOException {
        validateDuration(durationMinutes);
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
        ValloxProtocol.ValloxData data = this.latestData;
        Boolean knxVentHome = CoolingEvaluator.boolVal(states, GroupAddressRegistry.GA_VENTILATION);
        if (data != null) {
            this.previousProfileHome = data.state() == ValloxProtocol.STATE_HOME;
        } else if (knxVentHome != null) {
            this.previousProfileHome = knxVentHome;
        } else {
            this.previousProfileHome = Boolean.TRUE;
        }

        Map<Integer, Integer> writes = buildStartCoolingWrites(data, durationMinutes);
        ValloxProtocol.ValloxData updated = writeAndRefreshLocked(writes, null);
        recordEvent("TX", "WRITE_DATA", formatWriteSummary(writes),
                String.format(Locale.ROOT,
                        "%s: Start Cooling %dmin (target=%.1f°C, sup=%d%%, ext=%d%%)",
                        sourceLabel, durationMinutes,
                        updated.extraTargetTempC(),
                        updated.extraSupplyFanPct(),
                        updated.extraExtractFanPct()));
        recordReadEvent(updated);
    }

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
            ValloxProtocol.ValloxData data = ensureDataLocked();
            Map<Integer, Integer> writes = CoolingEvaluator.buildModeSettingsWrites(
                    data, normalizedMode, fanSpeedPct, extractFanPct, supplyFanPct, targetTempC);
            if (writes.isEmpty()) {
                recordEvent("RX", "NO_OP", "Mode=" + normalizedMode,
                        "Settings UI: " + normalizedMode + " settings unchanged");
                return data;
            }
            result = writeAndRefreshLocked(writes, "Settings UI: Updated Vallox " + normalizedMode + " profile");
        } finally {
            lock.unlock();
        }
        onStateChanged.run();
        return result;
    }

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
                return data;
            }
            result = writeAndRefreshLocked(writes,
                    String.format(Locale.ROOT, "%s: Set Home/Away target temp -> %.1f °C", sourceLabel, targetC));
        } finally {
            lock.unlock();
        }
        if (notifyOnChange) {
            onStateChanged.run();
        }
        return result;
    }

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
            int duration = CoolingEvaluator.resolveFireplaceDuration(data);
            Map<Integer, Integer> writes = new LinkedHashMap<>();
            if (data != null && data.extraTimerMinutes() > 0) {
                writes.put(ValloxProtocol.A_CYC_EXTRA_TIMER, 0);
            }
            writes.put(ValloxProtocol.A_CYC_FIREPLACE_TIMER, duration);
            writeAndRefreshLocked(writes, String.format(Locale.ROOT,
                    "UI: Start Fireplace %dmin (sup=%d%%, ext=%d%%)",
                    duration,
                    data != null ? data.fireplaceSupplyFanPct() : 0,
                    data != null ? data.fireplaceExtractFanPct() : 0));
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

    public FireplaceStatus startFireplaceFromApi() throws IOException {
        lock.lock();
        try {
            ValloxProtocol.ValloxData data = ensureDataLocked();
            capturePreviousProfileIfIdleLocked(data);
            Map<Integer, Integer> writes = new LinkedHashMap<>();
            if (data.extraTimerMinutes() > 0) {
                writes.put(ValloxProtocol.A_CYC_EXTRA_TIMER, 0);
            }
            writes.put(ValloxProtocol.A_CYC_FIREPLACE_TIMER, API_FIREPLACE_DURATION_MINUTES);
            writeAndRefreshLocked(writes, String.format(Locale.ROOT,
                    "API: Start Fireplace %dmin (sup=%d%%, ext=%d%%, 1m plug poll)",
                    API_FIREPLACE_DURATION_MINUTES,
                    data.fireplaceSupplyFanPct(),
                    data.fireplaceExtractFanPct()));
            this.lastPlugError = null;
            this.consecutivePlugFailures = 0;
            startPlugPollingLocked();
        } finally {
            lock.unlock();
        }
        onStateChanged.run();
        return evaluateFireplace();
    }

    public FireplaceStatus stopFireplaceFromApi() throws IOException {
        return exitFireplaceAndRestorePreviousProfile("API OFF", null);
    }

    private FireplaceStatus exitFireplaceAndRestorePreviousProfile(String reason, Long expectedMonitorGen) throws IOException {
        boolean exited = false;
        lock.lock();
        try {
            if (expectedMonitorGen != null
                    && (this.fireplaceMonitorGeneration != expectedMonitorGen || !isFireplaceActive())) {
                return evaluateFireplace();
            }
            exited = true;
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
                LOG.info("Stopping Vallox Fireplace (" + reason + "), restoring profile=" + profileName);
                writeAndRefreshLocked(writes, "Stop Fireplace (" + reason + ") -> " + profileName);
            }
        } finally {
            lock.unlock();
        }
        if (exited) {
            onStateChanged.run();
        }
        return evaluateFireplace();
    }

    public void pollSmartPlugForFireplace() {
        long monitorGen;
        lock.lock();
        try {
            if (!isFireplaceActive() || smartPlugClient == null) {
                stopPlugPollingLocked();
                this.consecutivePlugFailures = 0;
                return;
            }
            monitorGen = this.fireplaceMonitorGeneration;
        } finally {
            lock.unlock();
        }
        SmartPlugClient.PlugStatus plug;
        try {
            plug = smartPlugClient.readStatus();
        } catch (Exception ex) {
            int failures;
            lock.lock();
            try {
                if (this.fireplaceMonitorGeneration != monitorGen) {
                    return;
                }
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
                            "Shelly unreachable (" + failures + " consecutive failures)", monitorGen);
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
            if (this.fireplaceMonitorGeneration != monitorGen) {
                return;
            }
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
                        String.format(Locale.ROOT, "Shelly %.1f W <= 100W", plug.activePowerWatts()), monitorGen);
            } catch (IOException ex) {
                LOG.log(Level.WARNING, "Failed stopping Vallox Fireplace on low smart-plug wattage: " + ex.getMessage());
            }
            return;
        }

        lock.lock();
        try {
            if (this.fireplaceMonitorGeneration != monitorGen) {
                return;
            }
            if (!isFireplaceActive()) {
                stopPlugPollingLocked();
                return;
            }
            try {
                ValloxProtocol.ValloxData current = valloxClient.readTables();
                this.latestData = current;
                recordReadEvent(current);
                if (!current.isFireplaceIndefinite()
                        && current.fireplaceTimerMinutes() <= FIREPLACE_RENEW_THRESHOLD_MINUTES) {
                    Map<Integer, Integer> writes = new LinkedHashMap<>();
                    if (current.extraTimerMinutes() > 0) {
                        writes.put(ValloxProtocol.A_CYC_EXTRA_TIMER, 0);
                    }
                    writes.put(ValloxProtocol.A_CYC_FIREPLACE_TIMER, API_FIREPLACE_DURATION_MINUTES);
                    LOG.info(String.format(Locale.ROOT,
                            "Vallox Fireplace timer at %dmin while Shelly reads %.1f W (> 100W); renewing for %dmin",
                            current.fireplaceTimerMinutes(), plug.activePowerWatts(), API_FIREPLACE_DURATION_MINUTES));
                    writeAndRefreshLocked(writes, String.format(Locale.ROOT,
                            "Renew Fireplace %dmin (Shelly %.1f W > 100W)",
                            API_FIREPLACE_DURATION_MINUTES, plug.activePowerWatts()));
                }
            } catch (IOException ex) {
                LOG.log(Level.WARNING, "Vallox check/renew during smart plug poll failed: " + ex.getMessage());
            }
        } finally {
            lock.unlock();
        }
        onStateChanged.run();
    }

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
                String stoppedLabel = (stopExtra && stopFireplace)
                        ? "Cooling & Fireplace"
                        : (stopExtra ? "Cooling" : "Fireplace");
                writeAndRefreshLocked(writes, "Stop " + stoppedLabel + " -> " + profileName);
            }
        } finally {
            lock.unlock();
        }
    }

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
                writeAndRefreshLocked(writes, "Safety stop (" + reason + ") -> " + profileName);
                stopped = true;
            } catch (IOException ex) {
                LOG.log(Level.WARNING, "Failed stopping Vallox extra timer: " + ex.getMessage());
            }
        } finally {
            lock.unlock();
        }
        if (stopped) {
            onStateChanged.run();
        }
    }

    private ValloxProtocol.ValloxData ensureDataLocked() throws IOException {
        ValloxProtocol.ValloxData data = this.latestData;
        if (data == null) {
            data = valloxClient.readTables();
            this.latestData = data;
            recordReadEvent(data);
        }
        return data;
    }

    private ValloxProtocol.ValloxData writeAndRefreshLocked(
            Map<Integer, Integer> writes, String txDetails
    ) throws IOException {
        String writeSummary = formatWriteSummary(writes);
        try {
            valloxClient.writeRegisters(writes);
            if (txDetails != null) {
                recordEvent("TX", "WRITE_DATA", writeSummary, txDetails);
            }
            ValloxProtocol.ValloxData updated = valloxClient.readTables();
            this.latestData = updated;
            if (txDetails != null) {
                recordReadEvent(updated);
            }
            return updated;
        } catch (IOException ex) {
            recordEvent("ERR", "WRITE_DATA", writeSummary, ex.getMessage());
            throw ex;
        }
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
        this.fireplaceMonitorGeneration++;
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
            Boolean knxVentHome = CoolingEvaluator.boolVal(states, GroupAddressRegistry.GA_VENTILATION);
            if (knxVentHome != null) {
                this.previousProfileHome = knxVentHome;
            } else if (data != null) {
                this.previousProfileHome = data.state() == ValloxProtocol.STATE_HOME;
            } else {
                this.previousProfileHome = Boolean.TRUE;
            }
        }
    }

    private boolean resolvePreviousProfileHome(ValloxProtocol.ValloxData data) {
        if (this.previousProfileHome != null) {
            return this.previousProfileHome;
        }
        Boolean knxVent = CoolingEvaluator.boolVal(states, GroupAddressRegistry.GA_VENTILATION);
        if (knxVent != null) {
            return knxVent;
        }
        return data.state() == ValloxProtocol.STATE_HOME;
    }

    private void recordReadEvent(ValloxProtocol.ValloxData d) {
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

    private void recordEvent(String kind, String command, String summary, String details) {
        ValloxEventLog.ValloxEventRecord rec = eventLog.record(kind, command, summary, details);
        if (sseHub != null && sseHub.hasClients()) {
            sseHub.broadcast("valloxEvent", Json.stringify(rec.toMap()));
        }
    }

    private static void validateDuration(int durationMinutes) {
        if (durationMinutes < CoolingTimer.MIN_DURATION_MINUTES
                || durationMinutes > CoolingTimer.MAX_DURATION_MINUTES) {
            throw new IllegalArgumentException("Cooling duration must be between 1 and 59 minutes");
        }
    }

    private static String formatWriteSummary(Map<Integer, Integer> writes) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<Integer, Integer> e : writes.entrySet()) {
            if (!sb.isEmpty()) sb.append(", ");
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    static Map<Integer, Integer> buildStartCoolingWrites(ValloxProtocol.ValloxData data) {
        return CoolingEvaluator.buildStartCoolingWrites(data, COOLING_DURATION_MINUTES);
    }

    static Map<Integer, Integer> buildStartCoolingWrites(ValloxProtocol.ValloxData data, int durationMinutes) {
        return CoolingEvaluator.buildStartCoolingWrites(data, durationMinutes);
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
        return CoolingEvaluator.evaluateCooling(vallox, valloxConnected, states, discoveredRoomNames);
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
        return CoolingEvaluator.evaluateFireplace(vallox, valloxConnected, lastPlugWatts, lastPlugPollAt, lastPlugError);
    }

    public static boolean anyRoomHeating(Map<String, GaValueState> states) {
        return CoolingEvaluator.anyRoomHeating(states);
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
