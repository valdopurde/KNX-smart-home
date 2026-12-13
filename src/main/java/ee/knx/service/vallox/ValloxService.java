package ee.knx.service.vallox;

import ee.knx.json.JsonObject;
import ee.knx.json.JsonProperty;
import ee.knx.knx.GaValueState;
import ee.knx.logging.ValloxEventLog;
import ee.knx.shelly.SmartPlugClient;
import ee.knx.vallox.ValloxClient;
import ee.knx.vallox.ValloxProtocol;

import java.io.IOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Facade coordinating Vallox 096 MV L gateway operations ({@link ValloxGatewayService}),
 * Cooling control ({@link CoolingControlService}), Boost &amp; Auto-CO₂ control
 * ({@link BoostControlService}), and Fireplace + Shelly Plug monitoring
 * ({@link FireplaceMonitorService}).
 */
public final class ValloxService implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(ValloxService.class.getName());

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

    @JsonObject
    public record CoolingStatus(
            String state,
            int remainingMinutes,
            boolean indefinite,
            String buttonLabel,
            List<String> disabledReasons,
            boolean canExtend,
            int extendMinutes
    ) {}

    @JsonObject
    public record BoostStatus(
            String state,
            int remainingMinutes,
            boolean indefinite,
            String buttonLabel,
            String disabledReason,
            boolean canExtend,
            int extendMinutes
    ) {}

    @JsonObject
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
        @JsonProperty("fireplaceActive")
        public boolean isActive() {
            return STATE_RUNNING.equals(state);
        }
    }

    public record TimerTriggerOutcome(boolean started, String message) {}

    public record AutoCo2Outcome(boolean changed, String logMessage) {
        public static final AutoCo2Outcome NO_CHANGE = new AutoCo2Outcome(false, null);
    }

    private final ValloxGatewayService gateway;
    private final CoolingControlService coolingControl;
    private final BoostControlService boostControl;
    private final FireplaceMonitorService fireplaceMonitor;
    private final Map<String, GaValueState> states;
    private final Runnable onStateChanged;
    private volatile String lastPollError = null;

    public ValloxService(
            ValloxClient valloxClient,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames,
            Runnable onStateChanged
    ) {
        this(valloxClient, null, states, discoveredRoomNames, new ValloxEventLog(), onStateChanged);
    }

    public ValloxService(
            ValloxClient valloxClient,
            SmartPlugClient smartPlugClient,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames,
            Runnable onStateChanged
    ) {
        this(valloxClient, smartPlugClient, states, discoveredRoomNames, new ValloxEventLog(), onStateChanged);
    }

    public ValloxService(
            ValloxClient valloxClient,
            SmartPlugClient smartPlugClient,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames,
            ValloxEventLog eventLog,
            Runnable onStateChanged
    ) {
        this(valloxClient, smartPlugClient, states, discoveredRoomNames, eventLog, onStateChanged, Clock.systemUTC());
    }

    ValloxService(
            ValloxClient valloxClient,
            SmartPlugClient smartPlugClient,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames,
            ValloxEventLog eventLog,
            Runnable onStateChanged,
            Clock clock
    ) {
        this.states = states;
        this.onStateChanged = onStateChanged;
        this.gateway = new ValloxGatewayService(valloxClient, states, eventLog, clock);
        this.fireplaceMonitor = new FireplaceMonitorService(gateway, smartPlugClient, onStateChanged);
        this.coolingControl = new CoolingControlService(gateway, fireplaceMonitor, states, discoveredRoomNames, onStateChanged);
        this.boostControl = new BoostControlService(gateway, fireplaceMonitor, onStateChanged);
    }

    public SmartPlugClient smartPlugClient() { return fireplaceMonitor.smartPlugClient(); }
    public ValloxEventLog eventLog() { return gateway.eventLog(); }
    public ValloxClient client() { return gateway.client(); }
    public ValloxProtocol.ValloxData latestData() { return gateway.latestData(); }
    public Boolean valloxHeatingForLog() { return gateway.valloxHeatingForLog(); }
    public int valloxHeaterWattsForLog() { return gateway.valloxHeaterWattsForLog(); }
    public boolean isPlugConnected() { return fireplaceMonitor.isPlugConnected(); }
    public Double lastPlugWatts() { return fireplaceMonitor.lastPlugWatts(); }
    public String lastPlugError() { return fireplaceMonitor.lastPlugError(); }
    public boolean isFireplaceActive() { return gateway.isFireplaceActive(); }
    public boolean isBoostActive() { return gateway.isBoostActive(); }
    public boolean isCoolingActive() { return gateway.isCoolingRunning(); }
    public boolean isPlugPollingActive() { return fireplaceMonitor.isPlugPollingActive(); }

    public void startSmartPlugPingSchedule(long initialDelay, long period, TimeUnit unit) {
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
                ValloxProtocol.ValloxData next;
                try {
                    next = gateway.readTablesLocked();
                } catch (IOException ex) {
                    fireplaceMonitor.stopPlugPollingAndResetFailures();
                    throw ex;
                }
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
                    || ValloxEvaluator.hasMeaningfulChange(snap.prev(), snap.next())) {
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

    CoolingStatus startCooling(int durationMinutes, String sourceLabel) throws IOException {
        return coolingControl.startCooling(durationMinutes, sourceLabel);
    }

    public TimerTriggerOutcome startCoolingFromTimer(
            String timerName, int durationMinutes, boolean notifyOnChange
    ) throws IOException {
        return coolingControl.startCoolingFromTimer(timerName, durationMinutes, notifyOnChange);
    }

    public BoostStatus startBoost() throws IOException {
        return boostControl.startBoost();
    }

    public BoostStatus extendBoost() throws IOException {
        return boostControl.extendBoost();
    }

    public AutoCo2Outcome applyAutoCo2Decision(double co2Ppm, BooleanSupplier shouldProceed) throws IOException {
        return boostControl.applyAutoCo2Decision(co2Ppm, shouldProceed);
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

    public ValloxProtocol.ValloxData setHomeAwayTargetTemp(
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
        if (!gateway.client().isConnected()) {
            gateway.setPreviousProfileHomeLocked(home);
            fireplaceMonitor.stopPlugPollingAndResetFailures();
            return false;
        }
        return gateway.inLock(() -> {
            gateway.setPreviousProfileHomeLocked(home);
            if (!gateway.client().isConnected()) {
                fireplaceMonitor.stopPlugPollingAndResetFailures();
                return false;
            }
            ValloxProtocol.ValloxData data = gateway.latestData();
            int targetState = home ? ValloxProtocol.STATE_HOME : ValloxProtocol.STATE_AWAY;
            boolean stopExtra = data != null && data.extraTimerMinutes() > 0;
            boolean stopBoost = data != null && data.isBoostActive();
            boolean stopFireplace = data != null && data.isFireplaceActive();
            boolean stateMismatch = data != null && data.state() != targetState;
            if (stopExtra || stopBoost || stopFireplace || stateMismatch) {
                String profileName = home ? "Home" : "Away";
                Map<Integer, Integer> writes = new LinkedHashMap<>();
                List<String> stopped = new ArrayList<>(3);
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
                String details = stopped.isEmpty()
                        ? ("Sync Vallox profile -> " + profileName)
                        : ("Stop " + String.join(" & ", stopped) + " -> " + profileName);
                try {
                    gateway.writeAndRefreshLocked(writes, details);
                } catch (IOException ex) {
                    if (!gateway.client().isConnected()) {
                        fireplaceMonitor.stopPlugPollingAndResetFailures();
                    }
                    throw ex;
                }
                fireplaceMonitor.stopPlugPollingAndResetFailures();
                return true;
            }
            fireplaceMonitor.stopPlugPollingAndResetFailures();
            return false;
        });
    }

    public boolean enforceSafetyStopIfHeating() {
        return coolingControl.enforceSafetyStopIfHeating();
    }

    static Map<Integer, Integer> buildStartCoolingWrites(ValloxProtocol.ValloxData data) {
        return ValloxEvaluator.buildStartCoolingWrites(data, COOLING_DURATION_MINUTES);
    }

    public CoolingStatus evaluateCooling() {
        return coolingControl.evaluate();
    }

    public BoostStatus evaluateBoost() {
        return boostControl.evaluate();
    }

    public FireplaceStatus evaluateFireplace() {
        return fireplaceMonitor.evaluate();
    }

    public static boolean anyRoomHeating(Map<String, GaValueState> states) {
        return ValloxEvaluator.anyRoomHeating(states);
    }

    public static String formatProfileLabel(ValloxProtocol.ValloxData data) {
        return ValloxEvaluator.formatProfileLabel(data);
    }

    public static Map<String, Object> toConnectionSnapshot(
            ValloxService valloxService,
            boolean demoMode,
            String defaultHost,
            int defaultPort,
            String currentMonth,
            Map<String, Integer> valloxHeatingByMonth
    ) {
        return ValloxSnapshot.buildValloxConnection(
                valloxService, demoMode, defaultHost, defaultPort, currentMonth, valloxHeatingByMonth);
    }

    public static Map<String, Object> toShellySnapshot(ValloxService valloxService, String defaultShellyUrl) {
        return ValloxSnapshot.buildShellyConnection(valloxService, defaultShellyUrl);
    }

    @Override
    public void close() {
        fireplaceMonitor.close();
        gateway.close();
    }
}
