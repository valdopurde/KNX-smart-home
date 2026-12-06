package ee.knx.service;

import ee.knx.shelly.SmartPlugClient;
import ee.knx.vallox.ValloxClient;
import ee.knx.vallox.ValloxProtocol;
import ee.knx.web.SseHub;

import java.io.IOException;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Facade coordinating Vallox 096 MV L gateway operations ({@link ValloxGatewayService}),
 * Cooling control ({@link CoolingControlService}), and Fireplace + Shelly Plug monitoring
 * ({@link FireplaceMonitorService}).
 */
public final class CoolingService implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(CoolingService.class.getName());

    public static final int COOLING_DURATION_MINUTES = 25;
    public static final int COOLING_EXTEND_INCREMENT_MINUTES = 15;
    public static final int COOLING_MAX_MINUTES = 59;
    public static final int BOOST_DURATION_MINUTES = 25;
    public static final int BOOST_EXTEND_INCREMENT_MINUTES = 15;
    public static final int BOOST_MAX_MINUTES = 59;
    public static final int DEFAULT_FIREPLACE_DURATION_MINUTES = 15;
    public static final int API_FIREPLACE_DURATION_MINUTES = 59;
    public static final int FIREPLACE_RENEW_THRESHOLD_MINUTES = 3;
    public static final double SMART_PLUG_POWER_THRESHOLD_W = 100.0;
    public static final long SMART_PLUG_POLL_INTERVAL_SECONDS = 60L;
    public static final long SMART_PLUG_PING_INTERVAL_HOURS = 4L;
    public static final int SMART_PLUG_MAX_CONSECUTIVE_FAILURES = 2;
    public static final double MIN_TEMP_ABOVE_SETPOINT_C = 1.0;
    public static final double MIN_OUTDOOR_TEMP_C = 1.5;
    public static final long COOLING_EXIT_HEATING_LOG_SUPPRESS_SECONDS = 45L;

    public static final String STATE_DISABLED = "DISABLED";
    public static final String STATE_ENABLED = "ENABLED";
    public static final String STATE_RUNNING = "RUNNING";

    public record CoolingStatus(
            String state,
            int remainingMinutes,
            boolean indefinite,
            String buttonLabel,
            List<String> disabledReasons,
            boolean canExtend,
            int extendMinutes
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("state", state);
            m.put("remainingMinutes", remainingMinutes);
            m.put("indefinite", indefinite);
            m.put("buttonLabel", buttonLabel);
            m.put("disabledReasons", disabledReasons);
            m.put("canExtend", canExtend);
            m.put("extendMinutes", extendMinutes);
            return m;
        }
    }

    public record BoostStatus(
            String state,
            int remainingMinutes,
            boolean indefinite,
            String buttonLabel,
            String disabledReason,
            boolean canExtend,
            int extendMinutes
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("state", state);
            m.put("remainingMinutes", remainingMinutes);
            m.put("indefinite", indefinite);
            m.put("buttonLabel", buttonLabel);
            m.put("disabledReason", disabledReason);
            m.put("canExtend", canExtend);
            m.put("extendMinutes", extendMinutes);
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

    private final ValloxGatewayService gateway;
    private final CoolingControlService coolingControl;
    private final FireplaceMonitorService fireplaceMonitor;
    private final Map<String, GaValueState> states;
    private final Runnable onStateChanged;
    private volatile String lastPollError = null;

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
            SmartPlugClient smartPlugClient,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames,
            ValloxEventLog eventLog,
            SseHub sseHub,
            Runnable onStateChanged
    ) {
        this(valloxClient, smartPlugClient, states, discoveredRoomNames, eventLog, sseHub, onStateChanged, Clock.systemUTC());
    }

    CoolingService(
            ValloxClient valloxClient,
            SmartPlugClient smartPlugClient,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames,
            ValloxEventLog eventLog,
            SseHub sseHub,
            Runnable onStateChanged,
            Clock clock
    ) {
        this.states = states;
        this.onStateChanged = onStateChanged;
        this.gateway = new ValloxGatewayService(valloxClient, states, eventLog, sseHub, clock);
        this.fireplaceMonitor = new FireplaceMonitorService(gateway, smartPlugClient, onStateChanged);
        this.coolingControl = new CoolingControlService(gateway, fireplaceMonitor, states, discoveredRoomNames, onStateChanged);
    }

    public SmartPlugClient smartPlugClient() { return fireplaceMonitor.smartPlugClient(); }
    public ValloxEventLog eventLog() { return gateway.eventLog(); }
    public ValloxClient client() { return gateway.client(); }
    public ValloxProtocol.ValloxData latestData() { return gateway.latestData(); }
    public Boolean valloxHeatingForLog() { return gateway.valloxHeatingForLog(); }
    public boolean isPlugConnected() { return fireplaceMonitor.isPlugConnected(); }
    public Double lastPlugWatts() { return fireplaceMonitor.lastPlugWatts(); }
    public String lastPlugError() { return fireplaceMonitor.lastPlugError(); }
    public boolean isFireplaceActive() { return gateway.isFireplaceActive(); }
    public boolean isBoostActive() { return gateway.isBoostActive(); }
    public boolean isRunning() { return gateway.isCoolingRunning(); }
    public boolean isPlugPollingActive() { return fireplaceMonitor.isPlugPollingActive(); }

    public void startSmartPlugPingSchedule(long initialDelay, long period, java.util.concurrent.TimeUnit unit) {
        fireplaceMonitor.startPeriodicPing(initialDelay, period, unit);
    }

    public void pingSmartPlug() {
        fireplaceMonitor.pingSmartPlug();
    }

    public void pingSmartPlugQuietly() {
        fireplaceMonitor.pingSmartPlugQuietly();
    }

    public void pollQuietly() {
        try {
            record PollSnapshot(
                    ValloxProtocol.ValloxData prev,
                    ValloxProtocol.ValloxData next,
                    boolean startedMonitoringExternally,
                    boolean hadPollError,
                    boolean heatingLogChanged
            ) {}
            PollSnapshot snap = gateway.inLock(() -> {
                ValloxProtocol.ValloxData prev = gateway.latestData();
                Boolean prevHeatingForLog = gateway.valloxHeatingForLog();
                ValloxProtocol.ValloxData next = gateway.readTablesLocked();
                Boolean nextHeatingForLog = gateway.valloxHeatingForLog();
                gateway.updatePreviousProfileIfIdleLocked(next);
                boolean startedMonitoring = fireplaceMonitor.syncAfterPollLocked(prev, next);
                boolean hadErr = this.lastPollError != null;
                this.lastPollError = null;
                boolean heatingChanged = !Objects.equals(prevHeatingForLog, nextHeatingForLog);
                return new PollSnapshot(prev, next, startedMonitoring, hadErr, heatingChanged);
            });
            gateway.recordReadEvent(snap.next());
            if (snap.startedMonitoringExternally()) {
                LOG.info("Detected active Vallox Fireplace mode externally; starting 1-minute Shelly plug polling");
                gateway.recordEvent("RX", "PLUG_POLL", "Fireplace active -> 1m plug poll",
                        "url=" + fireplaceMonitor.smartPlugClient().baseUrl());
            }
            if (snap.next().extraTimerMinutes() > 0 && anyRoomHeating(states)) {
                if (coolingControl.stopCoolingAndRestorePreviousProfile("room entered heating mode")) {
                    return;
                }
            }
            if (snap.hadPollError() || snap.startedMonitoringExternally() || snap.heatingLogChanged()
                    || CoolingEvaluator.hasMeaningfulChange(snap.prev(), snap.next())) {
                onStateChanged.run();
            }
        } catch (Exception ex) {
            String err = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            LOG.log(Level.WARNING, "Vallox poll failed: " + err);
            gateway.recordEvent("ERR", "READ_TABLES", "Poll failed", err);
            boolean errChanged = !Objects.equals(err, this.lastPollError);
            this.lastPollError = err;
            if (errChanged) {
                onStateChanged.run();
            }
        }
    }

    public CoolingStatus startCooling() throws IOException {
        return coolingControl.startCooling(COOLING_DURATION_MINUTES, "UI");
    }

    public CoolingStatus extendCooling() throws IOException {
        return coolingControl.extendCooling("UI");
    }

    public BoostStatus startBoost() throws IOException {
        boolean started = gateway.inLock(() -> {
            BoostStatus current = evaluateBoost();
            if (STATE_RUNNING.equals(current.state())) {
                return false;
            }
            if (!STATE_ENABLED.equals(current.state())) {
                throw new IllegalArgumentException(current.disabledReason() != null
                        ? current.disabledReason()
                        : "Vallox ventilation data is missing");
            }
            ValloxProtocol.ValloxData data = gateway.latestData();
            gateway.capturePreviousProfileIfIdleLocked(data);
            Map<Integer, Integer> writes = CoolingEvaluator.buildStartBoostWrites(data, BOOST_DURATION_MINUTES);
            ValloxProtocol.ValloxData updated = gateway.writeAndRefreshLocked(writes, null);
            fireplaceMonitor.stopPlugPollingAndResetFailuresLocked();
            gateway.recordEvent("TX", "WRITE_DATA", ValloxGatewayService.formatWriteSummary(writes),
                    String.format(java.util.Locale.ROOT,
                            "UI: Start Boost %dmin (fan=%d%%, target=%.1f°C)",
                            BOOST_DURATION_MINUTES,
                            updated.boostSpeedPct(),
                            updated.boostTargetTempC()));
            gateway.recordReadEvent(updated);
            return true;
        });
        if (started) {
            onStateChanged.run();
        }
        return evaluateBoost();
    }

    public BoostStatus extendBoost() throws IOException {
        boolean extended = gateway.inLock(() -> {
            BoostStatus current = evaluateBoost();
            if (!STATE_RUNNING.equals(current.state())) {
                throw new IllegalArgumentException("Boost is not currently running");
            }
            if (!current.canExtend() || current.extendMinutes() <= 0) {
                throw new IllegalArgumentException(
                        "Boost timer is already at maximum (" + BOOST_MAX_MINUTES + " min)");
            }
            int prevMinutes = current.remainingMinutes();
            int addedMinutes = current.extendMinutes();
            int targetMinutes = Math.min(BOOST_MAX_MINUTES, prevMinutes + addedMinutes);
            ValloxProtocol.ValloxData data = gateway.latestData();
            Map<Integer, Integer> writes = CoolingEvaluator.buildStartBoostWrites(data, targetMinutes);
            ValloxProtocol.ValloxData updated = gateway.writeAndRefreshLocked(writes, null);
            gateway.recordEvent("TX", "WRITE_DATA", ValloxGatewayService.formatWriteSummary(writes),
                    String.format(java.util.Locale.ROOT,
                            "UI: Extend Boost +%dmin (%dmin -> %dmin)",
                            addedMinutes, prevMinutes, targetMinutes));
            gateway.recordReadEvent(updated);
            return true;
        });
        if (extended) {
            onStateChanged.run();
        }
        return evaluateBoost();
    }

    CoolingStatus startCooling(int durationMinutes, String sourceLabel) throws IOException {
        return coolingControl.startCooling(durationMinutes, sourceLabel);
    }

    TimerTriggerOutcome startCoolingFromTimer(
            String timerName, int durationMinutes, boolean notifyOnChange
    ) throws IOException {
        return coolingControl.startCoolingFromTimer(timerName, durationMinutes, notifyOnChange);
    }

    public ValloxProtocol.ValloxData updateModeSettings(
            String mode,
            Integer fanSpeedPct,
            Integer extractFanPct,
            Integer supplyFanPct,
            Double targetTempC
    ) throws IOException {
        ValloxGatewayService.SettingsUpdateResult res = gateway.updateModeSettings(
                mode, fanSpeedPct, extractFanPct, supplyFanPct, targetTempC);
        if (res.changed()) {
            onStateChanged.run();
        }
        return res.data();
    }

    ValloxProtocol.ValloxData setHomeAwayTargetTemp(
            double rawTempC, String sourceLabel, boolean notifyOnChange
    ) throws IOException {
        ValloxGatewayService.SettingsUpdateResult res = gateway.setHomeAwayTargetTemp(rawTempC, sourceLabel);
        if (notifyOnChange && res.changed()) {
            onStateChanged.run();
        }
        return res.data();
    }

    public FireplaceStatus startFireplace() throws IOException {
        return fireplaceMonitor.startFireplace();
    }

    public FireplaceStatus startFireplaceFromApi() throws IOException {
        return fireplaceMonitor.startFireplaceFromApi();
    }

    public FireplaceStatus stopFireplaceFromApi() throws IOException {
        return fireplaceMonitor.stopFireplaceFromApi();
    }

    public void pollSmartPlugForFireplace() {
        fireplaceMonitor.pollSmartPlugForFireplace();
    }

    public boolean onVentilationProfileSelected(boolean home) throws IOException {
        return gateway.inLock(() -> {
            gateway.setPreviousProfileHomeLocked(home);
            ValloxProtocol.ValloxData data = gateway.latestData();
            boolean stopExtra = data != null && data.extraTimerMinutes() > 0;
            boolean stopBoost = data != null && data.isBoostActive();
            boolean stopFireplace = data != null && data.isFireplaceActive();
            if (stopExtra || stopBoost || stopFireplace) {
                int targetState = home ? ValloxProtocol.STATE_HOME : ValloxProtocol.STATE_AWAY;
                String profileName = home ? "Home" : "Away";
                Map<Integer, Integer> writes = new LinkedHashMap<>();
                java.util.List<String> stopped = new java.util.ArrayList<>(3);
                if (stopExtra) {
                    writes.put(ValloxProtocol.A_CYC_EXTRA_TIMER, 0);
                    stopped.add("Cooling");
                }
                if (stopBoost) {
                    writes.put(ValloxProtocol.A_CYC_BOOST_TIMER, 0);
                    stopped.add("Boost");
                }
                if (stopFireplace) {
                    writes.put(ValloxProtocol.A_CYC_FIREPLACE_TIMER, 0);
                    stopped.add("Fireplace");
                }
                writes.put(ValloxProtocol.A_CYC_STATE, targetState);
                gateway.writeAndRefreshLocked(writes, "Stop " + String.join(" & ", stopped) + " -> " + profileName);
                fireplaceMonitor.stopPlugPollingAndResetFailuresLocked();
                return true;
            }
            fireplaceMonitor.stopPlugPollingAndResetFailuresLocked();
            return false;
        });
    }

    public boolean enforceSafetyStopIfHeating() {
        return coolingControl.enforceSafetyStopIfHeating();
    }

    static Map<Integer, Integer> buildStartCoolingWrites(ValloxProtocol.ValloxData data) {
        return CoolingEvaluator.buildStartCoolingWrites(data, COOLING_DURATION_MINUTES);
    }

    public CoolingStatus evaluate() {
        return coolingControl.evaluate();
    }

    public BoostStatus evaluateBoost() {
        return CoolingEvaluator.evaluateBoost(gateway.latestData(), gateway.client().isConnected());
    }

    public FireplaceStatus evaluateFireplace() {
        return fireplaceMonitor.evaluate();
    }

    public static boolean anyRoomHeating(Map<String, GaValueState> states) {
        return CoolingEvaluator.anyRoomHeating(states);
    }

    @Override
    public void close() {
        fireplaceMonitor.close();
        gateway.close();
    }
}
