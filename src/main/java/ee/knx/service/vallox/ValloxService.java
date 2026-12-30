package ee.knx.service.vallox;

import ee.knx.json.JsonMap;
import ee.knx.json.JsonObject;
import ee.knx.json.JsonProperty;
import ee.knx.knx.GaValueState;
import ee.knx.logging.ValloxEventLog;
import ee.knx.service.SettingsStore;
import ee.knx.shelly.SmartPlugClient;
import ee.knx.vallox.ValloxClient;
import ee.knx.vallox.ValloxProtocol;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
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

    public static final int COOLING_MIN_MINUTES = 1;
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
    public static final double FIREPLACE_API_MIN_OUTDOOR_TEMP_C = 0.0;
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
            @Nullable String disabledReason,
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
            @Nullable String disabledReason,
            @Nullable Double lastPlugWatts,
            @Nullable String lastPlugPollAt,
            @Nullable String lastPlugError
    ) {
        @JsonProperty("fireplaceActive")
        public boolean isActive() {
            return STATE_RUNNING.equals(state);
        }
    }

    public record FireplaceApiOutcome(FireplaceStatus status, boolean accepted, @Nullable String reason) {
        public FireplaceApiOutcome(FireplaceStatus status, boolean accepted) {
            this(status, accepted, null);
        }
    }

    public record AutoCo2Outcome(boolean changed, boolean boostStarted, @Nullable String logMessage) {
        public static final AutoCo2Outcome NO_CHANGE = new AutoCo2Outcome(false, false, null);

        public AutoCo2Outcome(boolean changed, @Nullable String logMessage) {
            this(changed, false, logMessage);
        }
    }

    public record VentilationProfileResult(boolean valloxUpdated, boolean hookTriggered) {}

    public record ValloxLogTelemetry(boolean cellBypass, @Nullable Boolean heating, int fanPct) {}

    private final ValloxGatewayService gateway;
    private final CoolingControlService coolingControl;
    private final BoostControlService boostControl;
    private final FireplaceMonitorService fireplaceMonitor;
    private final Map<String, GaValueState> states;
    private final SettingsStore settingsStore;
    private final Runnable onStateChanged;
    private final ReentrantLock fireplaceAutoLock = new ReentrantLock();
    private volatile Consumer<String> onManualBoostOverride = reason -> {};
    private volatile Runnable onImmediateBroadcast = () -> {};
    private volatile boolean fireplaceAutoEnabled = true;
    private volatile @Nullable String lastPollError = null;

    public ValloxService(
            ValloxClient valloxClient,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames,
            Runnable onStateChanged
    ) {
        this(valloxClient, null, states, discoveredRoomNames, new ValloxEventLog(),
                SettingsStore.disabled(), onStateChanged);
    }

    public ValloxService(
            ValloxClient valloxClient,
            @Nullable SmartPlugClient smartPlugClient,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames,
            Runnable onStateChanged
    ) {
        this(valloxClient, smartPlugClient, states, discoveredRoomNames, new ValloxEventLog(),
                SettingsStore.disabled(), onStateChanged);
    }

    public ValloxService(
            ValloxClient valloxClient,
            @Nullable SmartPlugClient smartPlugClient,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames,
            ValloxEventLog eventLog,
            Runnable onStateChanged
    ) {
        this(valloxClient, smartPlugClient, states, discoveredRoomNames, eventLog,
                SettingsStore.disabled(), onStateChanged, Clock.systemUTC());
    }

    public ValloxService(
            ValloxClient valloxClient,
            @Nullable SmartPlugClient smartPlugClient,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames,
            ValloxEventLog eventLog,
            SettingsStore settingsStore,
            Runnable onStateChanged
    ) {
        this(valloxClient, smartPlugClient, states, discoveredRoomNames, eventLog,
                settingsStore, onStateChanged, Clock.systemUTC());
    }

    ValloxService(
            ValloxClient valloxClient,
            @Nullable SmartPlugClient smartPlugClient,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames,
            ValloxEventLog eventLog,
            Runnable onStateChanged,
            Clock clock
    ) {
        this(valloxClient, smartPlugClient, states, discoveredRoomNames, eventLog,
                SettingsStore.disabled(), onStateChanged, clock);
    }

    ValloxService(
            ValloxClient valloxClient,
            @Nullable SmartPlugClient smartPlugClient,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames,
            ValloxEventLog eventLog,
            SettingsStore settingsStore,
            Runnable onStateChanged,
            Clock clock
    ) {
        this.states = states;
        this.settingsStore = settingsStore;
        this.onStateChanged = onStateChanged;
        this.gateway = new ValloxGatewayService(valloxClient, states, eventLog, clock);
        this.fireplaceMonitor = new FireplaceMonitorService(gateway, smartPlugClient, onStateChanged);
        this.coolingControl = new CoolingControlService(gateway, fireplaceMonitor, states, discoveredRoomNames, onStateChanged);
        this.boostControl = new BoostControlService(gateway, fireplaceMonitor, onStateChanged);
    }

    public @Nullable SmartPlugClient smartPlugClient() { return fireplaceMonitor.smartPlugClient(); }
    public ValloxEventLog eventLog() { return gateway.eventLog(); }
    public ValloxClient client() { return gateway.client(); }
    public ValloxProtocol.@Nullable ValloxData latestData() { return gateway.latestData(); }
    public @Nullable ValloxLogTelemetry currentLogTelemetry() { return gateway.currentLogTelemetry(); }
    public @Nullable Boolean valloxHeatingForLog() { return gateway.valloxHeatingForLog(); }
    public int valloxHeaterWattsForLog() { return gateway.valloxHeaterWattsForLog(); }
    FireplaceMonitorService.PlugSnapshot plugSnapshot() { return fireplaceMonitor.plugSnapshot(); }
    public boolean isPlugConnected() { return fireplaceMonitor.isPlugConnected(); }
    public @Nullable Double lastPlugWatts() { return fireplaceMonitor.lastPlugWatts(); }
    public @Nullable String lastPlugError() { return fireplaceMonitor.lastPlugError(); }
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
                    ValloxProtocol.@Nullable ValloxData prev,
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
            SmartPlugClient plug = fireplaceMonitor.smartPlugClient();
            if (snap.startedMonitoringExternally() && plug != null) {
                LOG.info("Detected active Vallox Fireplace mode externally; starting 1-minute Shelly plug polling");
                gateway.recordEvent("RX", "PLUG_POLL", "Fireplace active -> 1m plug poll",
                        "url=" + plug.baseUrl());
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

    public void configureAutomationHooks(
            Consumer<String> onManualBoostOverride,
            Runnable onImmediateBroadcast
    ) {
        this.onManualBoostOverride = onManualBoostOverride;
        this.onImmediateBroadcast = onImmediateBroadcast;
    }

    public void loadFireplaceAutoSetting() {
        boolean restored;
        fireplaceAutoLock.lock();
        try {
            restored = settingsStore.loadFireplaceAutoEnabled();
            this.fireplaceAutoEnabled = restored;
        } finally {
            fireplaceAutoLock.unlock();
        }
        if (!restored) {
            LOG.info("Restored Automatic Fireplace mode state: disabled");
        }
    }

    public boolean isFireplaceAutoEnabled() {
        return fireplaceAutoEnabled;
    }

    public boolean setFireplaceAutoEnabled(boolean nextEnabled) {
        boolean changed;
        fireplaceAutoLock.lock();
        try {
            settingsStore.saveFireplaceAutoEnabled(nextEnabled);
            changed = this.fireplaceAutoEnabled != nextEnabled;
            this.fireplaceAutoEnabled = nextEnabled;
        } finally {
            fireplaceAutoLock.unlock();
        }
        if (changed) {
            LOG.info("Automatic Fireplace mode " + (nextEnabled ? "enabled" : "disabled"));
            notifyImmediate();
        }
        return nextEnabled;
    }

    public FireplaceApiOutcome handleFireplaceApiCommand(boolean enable) throws IOException {
        if (!isFireplaceAutoEnabled()) {
            String cmd = enable ? "ON" : "OFF";
            String reason = "Automatic Fireplace mode is disabled";
            LOG.info("Ignored API Fireplace " + cmd + " command because " + reason);
            gateway.eventLog().record("RX", "API_IGNORED", "Fireplace " + cmd, reason);
            return new FireplaceApiOutcome(evaluateFireplace(), false, reason);
        }
        if (enable) {
            FireplaceApiOutcome outcome = fireplaceMonitor.startFireplaceFromApiWithOutdoorGuard();
            if (outcome.accepted()) {
                notifyImmediate();
            }
            return outcome;
        }
        FireplaceStatus st = stopFireplaceFromApi();
        notifyImmediate();
        return new FireplaceApiOutcome(st, true, null);
    }

    public CoolingStatus startCooling() throws IOException {
        CoolingStatus st = coolingControl.startCooling(COOLING_DURATION_MINUTES, "UI");
        notifyImmediate();
        return st;
    }

    public CoolingStatus extendCooling() throws IOException {
        CoolingStatus st = coolingControl.extendCooling("UI");
        notifyImmediate();
        return st;
    }

    CoolingStatus startCooling(int durationMinutes, String sourceLabel) throws IOException {
        return coolingControl.startCooling(durationMinutes, sourceLabel);
    }

    public BoostStatus startBoost() throws IOException {
        BoostStatus st = boostControl.startBoost(this.onManualBoostOverride);
        notifyImmediate();
        return st;
    }

    public BoostStatus extendBoost() throws IOException {
        BoostStatus st = boostControl.extendBoost(this.onManualBoostOverride);
        notifyImmediate();
        return st;
    }

    public AutoCo2Outcome applyAutoCo2Decision(double co2Ppm, BooleanSupplier shouldProceed) throws IOException {
        return boostControl.applyAutoCo2Decision(co2Ppm, shouldProceed);
    }

    public ValloxProtocol.ValloxData updateModeSettings(
            @Nullable String mode,
            @Nullable Integer fanSpeedPct,
            @Nullable Integer extractFanPct,
            @Nullable Integer supplyFanPct,
            @Nullable Double targetTempC
    ) throws IOException {
        ValloxGatewayService.SettingsUpdateResult res = gateway.updateModeSettings(
                mode, fanSpeedPct, extractFanPct, supplyFanPct, targetTempC);
        if (res.changed()) {
            onStateChanged.run();
        }
        notifyImmediate();
        return res.data();
    }

    public ValloxProtocol.ValloxData setHomeAwayTargetTemp(double targetTempC) throws IOException {
        ValloxProtocol.ValloxData data = setHomeAwayTargetTemp(targetTempC, "Settings UI", true);
        notifyImmediate();
        return data;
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
        FireplaceStatus st = fireplaceMonitor.startFireplace();
        notifyImmediate();
        return st;
    }

    private void notifyImmediate() {
        this.onImmediateBroadcast.run();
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
        return onVentilationProfileSelected(home, null).valloxUpdated();
    }

    public VentilationProfileResult onVentilationProfileSelected(
            boolean home,
            @Nullable Predicate<Boolean> afterSyncInLock
    ) throws IOException {
        if (!gateway.client().isConnected()) {
            gateway.setPreviousProfileHomeLocked(home);
            fireplaceMonitor.stopPlugPollingAndResetFailures();
            boolean hookTriggered = afterSyncInLock != null && afterSyncInLock.test(false);
            return new VentilationProfileResult(false, hookTriggered);
        }
        return gateway.inLock(() -> {
            gateway.setPreviousProfileHomeLocked(home);
            if (!gateway.client().isConnected()) {
                fireplaceMonitor.stopPlugPollingAndResetFailures();
                boolean hookTriggered = afterSyncInLock != null && afterSyncInLock.test(false);
                return new VentilationProfileResult(false, hookTriggered);
            }
            ValloxProtocol.ValloxData data = gateway.latestData();
            int targetState = home ? ValloxProtocol.STATE_HOME : ValloxProtocol.STATE_AWAY;
            boolean stopExtra = data != null && data.extraTimerMinutes() > 0;
            boolean stopBoost = data != null && data.isBoostActive();
            boolean stopFireplace = data != null && data.isFireplaceActive();
            boolean stateMismatch = data != null && data.state() != targetState;
            boolean valloxUpdated = false;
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
                    valloxUpdated = true;
                } catch (IOException ex) {
                    if (!gateway.client().isConnected()) {
                        fireplaceMonitor.stopPlugPollingAndResetFailures();
                    }
                    throw ex;
                }
            }
            fireplaceMonitor.stopPlugPollingAndResetFailures();
            boolean hookTriggered = afterSyncInLock != null && afterSyncInLock.test(valloxUpdated);
            return new VentilationProfileResult(valloxUpdated, hookTriggered);
        });
    }

    public boolean enforceSafetyStopIfHeating() {
        return coolingControl.enforceSafetyStopIfHeating();
    }

    static Map<Integer, Integer> buildStartCoolingWrites(ValloxProtocol.@Nullable ValloxData data) {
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

    public static JsonMap toConnectionSnapshot(
            @Nullable ValloxService valloxService,
            boolean demoMode,
            String defaultHost,
            int defaultPort,
            String currentMonth,
            @Nullable Map<String, Integer> valloxHeatingByMonth
    ) {
        return ValloxSnapshot.buildValloxConnection(
                valloxService, demoMode, defaultHost, defaultPort, currentMonth, valloxHeatingByMonth);
    }

    public static JsonMap toShellySnapshot(
            @Nullable ValloxService valloxService, String defaultShellyUrl) {
        return ValloxSnapshot.buildShellyConnection(valloxService, defaultShellyUrl);
    }

    @Override
    public void close() {
        fireplaceMonitor.close();
        gateway.close();
    }
}
