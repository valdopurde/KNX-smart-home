package ee.knx.service;

import ee.knx.json.JsonObject;
import ee.knx.json.JsonProperty;
import ee.knx.shelly.SmartPlugClient;
import ee.knx.vallox.ValloxClient;
import ee.knx.vallox.ValloxProtocol;

import java.io.IOException;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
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

    record AutoCo2Outcome(boolean changed, String logMessage) {
        static final AutoCo2Outcome NO_CHANGE = new AutoCo2Outcome(false, null);
    }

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
        this(valloxClient, null, states, discoveredRoomNames, new ValloxEventLog(), onStateChanged);
    }

    public CoolingService(
            ValloxClient valloxClient,
            SmartPlugClient smartPlugClient,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames,
            Runnable onStateChanged
    ) {
        this(valloxClient, smartPlugClient, states, discoveredRoomNames, new ValloxEventLog(), onStateChanged);
    }

    public CoolingService(
            ValloxClient valloxClient,
            SmartPlugClient smartPlugClient,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames,
            ValloxEventLog eventLog,
            Runnable onStateChanged
    ) {
        this(valloxClient, smartPlugClient, states, discoveredRoomNames, eventLog, onStateChanged, Clock.systemUTC());
    }

    CoolingService(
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
            fireplaceMonitor.stopPlugPollingAndResetFailures();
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
            int targetState = home ? ValloxProtocol.STATE_HOME : ValloxProtocol.STATE_AWAY;
            boolean stopExtra = data != null && data.extraTimerMinutes() > 0;
            boolean stopBoost = data != null && data.isBoostActive();
            boolean stopFireplace = data != null && data.isFireplaceActive();
            boolean stateMismatch = data != null && data.state() != targetState;
            if (stopExtra || stopBoost || stopFireplace || stateMismatch) {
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
                String details = stopped.isEmpty()
                        ? ("Sync Vallox profile -> " + profileName)
                        : ("Stop " + String.join(" & ", stopped) + " -> " + profileName);
                gateway.writeAndRefreshLocked(writes, details);
                fireplaceMonitor.stopPlugPollingAndResetFailures();
                return true;
            }
            fireplaceMonitor.stopPlugPollingAndResetFailures();
            return false;
        });
    }

    AutoCo2Outcome applyAutoCo2Decision(double co2Ppm, BooleanSupplier shouldProceed) throws IOException {
        AutoCo2Outcome outcome = gateway.inLock(() -> {
            if (shouldProceed != null && !shouldProceed.getAsBoolean()) {
                return AutoCo2Outcome.NO_CHANGE;
            }
            if (!gateway.client().isConnected()) {
                return AutoCo2Outcome.NO_CHANGE;
            }
            ValloxProtocol.ValloxData data = gateway.latestData();
            if (data == null) {
                return AutoCo2Outcome.NO_CHANGE;
            }
            if (data.isFireplaceActive() || data.extraTimerMinutes() > 0) {
                return AutoCo2Outcome.NO_CHANGE;
            }

            if (data.isBoostActive()) {
                if (co2Ppm < Co2AutoControlService.EXIT_CO2_PPM) {
                    Map<Integer, Integer> writes = new LinkedHashMap<>();
                    writes.put(ValloxProtocol.A_CYC_BOOST_TIMER, 0);
                    writes.put(ValloxProtocol.A_CYC_STATE, ValloxProtocol.STATE_HOME);
                    gateway.setPreviousProfileHomeLocked(true);
                    gateway.writeAndRefreshLocked(writes, String.format(Locale.ROOT,
                            "Auto CO2: Boost -> Home (CO2 %.0f ppm < %.0f)",
                            co2Ppm, Co2AutoControlService.EXIT_CO2_PPM));
                    return new AutoCo2Outcome(true, String.format(Locale.ROOT,
                            "Auto CO2: Switched Boost -> Home (CO2 %.1f ppm < %.0f ppm)",
                            co2Ppm, Co2AutoControlService.EXIT_CO2_PPM));
                }
                if (!data.isBoostIndefinite()
                        && data.boostTimerMinutes() < Co2AutoControlService.EXTEND_THRESHOLD_MINUTES) {
                    int prevMin = data.boostTimerMinutes();
                    int targetMin = Math.min(BOOST_MAX_MINUTES, prevMin + Co2AutoControlService.EXTEND_ADD_MINUTES);
                    Map<Integer, Integer> writes = new LinkedHashMap<>();
                    if (data.state() != ValloxProtocol.STATE_HOME) {
                        writes.put(ValloxProtocol.A_CYC_STATE, ValloxProtocol.STATE_HOME);
                    }
                    writes.put(ValloxProtocol.A_CYC_BOOST_TIMER, targetMin);
                    gateway.setPreviousProfileHomeLocked(true);
                    gateway.writeAndRefreshLocked(writes, String.format(Locale.ROOT,
                            "Auto CO2: Extend Boost +%dmin (%dmin -> %dmin, CO2 %.0f ppm >= %.0f)",
                            Co2AutoControlService.EXTEND_ADD_MINUTES, prevMin, targetMin,
                            co2Ppm, Co2AutoControlService.EXIT_CO2_PPM));
                    return new AutoCo2Outcome(true, String.format(Locale.ROOT,
                            "Auto CO2: Extended Boost +%d min (%d -> %d min, CO2 %.1f ppm >= %.0f ppm)",
                            Co2AutoControlService.EXTEND_ADD_MINUTES, prevMin, targetMin,
                            co2Ppm, Co2AutoControlService.EXIT_CO2_PPM));
                }
                return AutoCo2Outcome.NO_CHANGE;
            }

            if (co2Ppm > Co2AutoControlService.ENTRY_CO2_PPM) {
                String fromProfile = data.state() == ValloxProtocol.STATE_AWAY ? "Away" : "Home";
                Map<Integer, Integer> writes = new LinkedHashMap<>();
                if (data.state() != ValloxProtocol.STATE_HOME) {
                    writes.put(ValloxProtocol.A_CYC_STATE, ValloxProtocol.STATE_HOME);
                }
                writes.put(ValloxProtocol.A_CYC_BOOST_TIMER, Co2AutoControlService.INITIAL_BOOST_MINUTES);
                gateway.setPreviousProfileHomeLocked(true);
                gateway.writeAndRefreshLocked(writes, String.format(Locale.ROOT,
                        "Auto CO2: %s -> Boost %dmin (CO2 %.0f ppm > %.0f)",
                        fromProfile, Co2AutoControlService.INITIAL_BOOST_MINUTES,
                        co2Ppm, Co2AutoControlService.ENTRY_CO2_PPM));
                return new AutoCo2Outcome(true, String.format(Locale.ROOT,
                        "Auto CO2: Switched %s -> Boost (%d min, CO2 %.1f ppm > %.0f ppm)",
                        fromProfile, Co2AutoControlService.INITIAL_BOOST_MINUTES,
                        co2Ppm, Co2AutoControlService.ENTRY_CO2_PPM));
            }
            return AutoCo2Outcome.NO_CHANGE;
        });
        if (outcome.changed()) {
            onStateChanged.run();
        }
        return outcome;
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
