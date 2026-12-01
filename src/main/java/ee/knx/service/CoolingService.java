package ee.knx.service;

import ee.knx.shelly.SmartPlugClient;
import ee.knx.vallox.ValloxClient;
import ee.knx.vallox.ValloxProtocol;
import ee.knx.web.SseHub;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
    public static final int DEFAULT_FIREPLACE_DURATION_MINUTES = 15;
    public static final int API_FIREPLACE_DURATION_MINUTES = 59;
    public static final int FIREPLACE_RENEW_THRESHOLD_MINUTES = 3;
    public static final double SMART_PLUG_POWER_THRESHOLD_W = 100.0;
    public static final long SMART_PLUG_POLL_INTERVAL_SECONDS = 60L;
    public static final int SMART_PLUG_MAX_CONSECUTIVE_FAILURES = 2;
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

    private final ValloxGatewayService gateway;
    private final CoolingControlService coolingControl;
    private final FireplaceMonitorService fireplaceMonitor;
    private final Map<String, GaValueState> states;
    private final Runnable onStateChanged;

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
        this.states = states;
        this.onStateChanged = onStateChanged;
        this.gateway = new ValloxGatewayService(valloxClient, states, eventLog, sseHub, onStateChanged);
        this.fireplaceMonitor = new FireplaceMonitorService(gateway, smartPlugClient, onStateChanged);
        this.coolingControl = new CoolingControlService(gateway, fireplaceMonitor, states, discoveredRoomNames, onStateChanged);
    }

    public SmartPlugClient smartPlugClient() { return fireplaceMonitor.smartPlugClient(); }
    public ValloxEventLog eventLog() { return gateway.eventLog(); }
    public ValloxClient client() { return gateway.client(); }
    public ValloxProtocol.ValloxData latestData() { return gateway.latestData(); }
    public Double lastPlugWatts() { return fireplaceMonitor.lastPlugWatts(); }
    public Instant lastPlugPollAt() { return fireplaceMonitor.lastPlugPollAt(); }
    public String lastPlugError() { return fireplaceMonitor.lastPlugError(); }
    public boolean isFireplaceActive() { return gateway.isFireplaceActive(); }
    public boolean isRunning() { return gateway.isCoolingRunning(); }
    public boolean isPlugPollingActive() { return fireplaceMonitor.isPlugPollingActive(); }

    public void pollQuietly() {
        try {
            ValloxProtocol.ValloxData prev;
            ValloxProtocol.ValloxData next;
            boolean startedMonitoringExternally;
            gateway.lock().lock();
            try {
                prev = gateway.latestData();
                next = gateway.readTablesLocked();
                gateway.updatePreviousProfileIfIdleLocked(next);
                startedMonitoringExternally = fireplaceMonitor.syncAfterPollLocked(prev, next);
            } finally {
                gateway.lock().unlock();
            }
            gateway.recordReadEvent(next);
            if (startedMonitoringExternally) {
                LOG.info("Detected active Vallox Fireplace mode externally; starting 1-minute Shelly plug polling");
                gateway.recordEvent("RX", "PLUG_POLL", "Fireplace active -> 1m plug poll",
                        "url=" + fireplaceMonitor.smartPlugClient().baseUrl());
            }
            if (next.extraTimerMinutes() > 0 && anyRoomHeating(states)) {
                coolingControl.stopCoolingAndRestorePreviousProfile("room entered heating mode");
                return;
            }
            if (startedMonitoringExternally || CoolingEvaluator.hasMeaningfulChange(prev, next)) {
                onStateChanged.run();
            }
        } catch (Exception ex) {
            LOG.log(Level.WARNING, "Vallox poll failed: " + ex.getMessage());
            gateway.recordEvent("ERR", "READ_TABLES", "Poll failed", ex.getMessage());
            onStateChanged.run();
        }
    }

    public CoolingStatus startCooling() throws IOException {
        return coolingControl.startCooling(COOLING_DURATION_MINUTES, "UI");
    }

    public CoolingStatus startCooling(int durationMinutes, String sourceLabel) throws IOException {
        return coolingControl.startCooling(durationMinutes, sourceLabel);
    }

    public TimerTriggerOutcome startCoolingFromTimer(String timerName, int durationMinutes) throws IOException {
        return coolingControl.startCoolingFromTimer(timerName, durationMinutes, true);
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
        return gateway.updateModeSettings(mode, fanSpeedPct, extractFanPct, supplyFanPct, targetTempC);
    }

    public ValloxProtocol.ValloxData setHomeAwayTargetTemp(double rawTempC, String sourceLabel) throws IOException {
        return gateway.setHomeAwayTargetTemp(rawTempC, sourceLabel, true);
    }

    ValloxProtocol.ValloxData setHomeAwayTargetTemp(
            double rawTempC, String sourceLabel, boolean notifyOnChange
    ) throws IOException {
        return gateway.setHomeAwayTargetTemp(rawTempC, sourceLabel, notifyOnChange);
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

    public void onVentilationProfileSelected(boolean home) throws IOException {
        gateway.lock().lock();
        try {
            gateway.setPreviousProfileHomeLocked(home);
            fireplaceMonitor.stopPlugPollingAndResetFailuresLocked();
            ValloxProtocol.ValloxData data = gateway.latestData();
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
                gateway.writeAndRefreshLocked(writes, "Stop " + stoppedLabel + " -> " + profileName);
            }
        } finally {
            gateway.lock().unlock();
        }
    }

    public void enforceSafetyStopIfHeating() {
        coolingControl.enforceSafetyStopIfHeating();
    }

    static Map<Integer, Integer> buildStartCoolingWrites(ValloxProtocol.ValloxData data) {
        return CoolingEvaluator.buildStartCoolingWrites(data, COOLING_DURATION_MINUTES);
    }

    static Map<Integer, Integer> buildStartCoolingWrites(ValloxProtocol.ValloxData data, int durationMinutes) {
        return CoolingEvaluator.buildStartCoolingWrites(data, durationMinutes);
    }

    public CoolingStatus evaluate() {
        return coolingControl.evaluate();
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
        return fireplaceMonitor.evaluate();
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
        fireplaceMonitor.close();
        gateway.close();
    }
}
