package ee.knx.service.finetune;

import ee.knx.baos.BaosRestClient;
import ee.knx.knx.GaValueState;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.RoomId;
import ee.knx.service.SettingsStore;
import ee.knx.service.finetune.HeatingFinetuneModels.ActiveDayState;
import ee.knx.service.finetune.HeatingFinetuneModels.ControlDayState;
import ee.knx.service.finetune.HeatingFinetuneModels.DailyRecord;
import ee.knx.service.finetune.HeatingFinetuneModels.DayPlan;
import ee.knx.service.finetune.HeatingFinetuneModels.EveningSnapshot;
import ee.knx.service.finetune.HeatingFinetuneModels.FinetuneStatus;
import ee.knx.service.finetune.HeatingFinetuneModels.ForecastSnapshot;
import ee.knx.service.finetune.HeatingFinetuneModels.MorningReadings;
import ee.knx.service.finetune.HeatingFinetuneModels.PredictionState;
import ee.knx.service.finetune.HeatingFinetuneModels.ValloxOutdoorAccumulator;
import ee.knx.vallox.ValloxProtocol;
import ee.knx.weather.WeatherClient;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Observe-mode Heating Finetuning Engine for Elutuba's floor heating schedule.
 *
 * <p>Runs a single daily training + prediction cycle at 05:30 local time:
 * <ol>
 *   <li>Finalizes yesterday's 05:30–23:00 thermal record (unless excluded by the user), updates the
 *       rolling Vallox↔Open-Meteo outdoor temperature offset, and refits the Bayesian Ridge model.</li>
 *   <li>Captures today's 05:30 starting room temperatures and indoor RH, fetches today's Open-Meteo
 *       forecast (temperature, outdoor RH, and vertical south-facing solar irradiance for Tallinn),
 *       and solves Elutuba's live BAOS ramp for the predicted heating cutoff time.</li>
 * </ol>
 */
public final class HeatingFinetuneService implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(HeatingFinetuneService.class.getName());

    public static final double DEFAULT_TARGET_TEMP_C = 20.8;
    public static final double MIN_TARGET_TEMP_C = 16.0;
    public static final double MAX_TARGET_TEMP_C = 25.0;
    static final LocalTime CYCLE_TIME = LocalTime.of(5, 29);
    static final LocalTime CYCLE_START_WINDOW_END = LocalTime.of(5, 44);
    static final LocalTime CYCLE_RETRY_DEADLINE = LocalTime.of(11, 0);
    static final LocalTime EVENING_CAPTURE_TIME = LocalTime.of(22, 59);
    static final long RETRY_BACKOFF_SECONDS = 15L * 60L;
    static final long CONTROL_RETRY_BACKOFF_SECONDS = 60L;
    static final double OFFSET_EWMA_ALPHA = 0.15;
    static final int MIN_VALLOX_SAMPLES_FOR_OFFSET = 60;
    static final double DEFAULT_INDOOR_RH_PCT = 40.0;

    @FunctionalInterface
    public interface RoomModeWriter {
        void setRoomMode(RoomId room, boolean home) throws IOException;
    }

    private final SettingsStore settingsStore;
    private final HeatingFinetuneStore store;
    private final WeatherClient weatherClient;
    private final Map<String, GaValueState> states;
    private final Supplier<ValloxProtocol.@Nullable ValloxData> valloxDataSupplier;
    private final Supplier<List<BaosRestClient.BaosTimer>> timersSupplier;
    private final RoomModeWriter roomModeWriter;
    private final Runnable onStateChanged;
    private final Clock clock;
    private final ZoneId zoneId;

    private final Object modelLock = new Object();
    private final ReentrantLock settingsLock = new ReentrantLock();
    private final ReentrantLock controlLock = new ReentrantLock();
    private final AtomicBoolean cycleInFlight = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicReference<@Nullable Thread> activeCycleThread = new AtomicReference<>();

    private record PendingStartReadings(
            String date,
            @Nullable MorningReadings readings
    ) {}

    private record ComputedTargetUpdate(
            String date,
            int predictedEndMin,
            int currentScheduledEndMin,
            double otherArea,
            PredictionState prediction
    ) {}

    private record PendingControlUpdate(
            @Nullable String storeDate,
            @Nullable ControlDayState storeControl,
            String logMessage
    ) {}

    private volatile boolean enabled = false;
    private volatile boolean controlMode = false;
    private volatile double targetTempC = DEFAULT_TARGET_TEMP_C;
    private volatile HeatingFinetuneModel.FittedModel fittedModel = HeatingFinetuneModel.FittedModel.priorOnly();
    private volatile int excludedDaysCount = 0;
    private volatile @Nullable String lastError = null;
    // Guarded by modelLock
    private @Nullable Instant nextRetryAfter = null;
    private @Nullable PendingStartReadings pendingStartReadings = null;
    // Guarded by controlLock
    private @Nullable Instant nextControlRetryAfter = null;

    public HeatingFinetuneService(
            SettingsStore settingsStore,
            HeatingFinetuneStore store,
            WeatherClient weatherClient,
            Map<String, GaValueState> states,
            Supplier<ValloxProtocol.@Nullable ValloxData> valloxDataSupplier,
            Supplier<List<BaosRestClient.BaosTimer>> timersSupplier,
            Runnable onStateChanged,
            Clock clock,
            ZoneId zoneId
    ) {
        this(settingsStore, store, weatherClient, states, valloxDataSupplier, timersSupplier,
                (room, home) -> {}, onStateChanged, clock, zoneId);
    }

    public HeatingFinetuneService(
            SettingsStore settingsStore,
            HeatingFinetuneStore store,
            WeatherClient weatherClient,
            Map<String, GaValueState> states,
            Supplier<ValloxProtocol.@Nullable ValloxData> valloxDataSupplier,
            Supplier<List<BaosRestClient.BaosTimer>> timersSupplier,
            RoomModeWriter roomModeWriter,
            Runnable onStateChanged,
            Clock clock,
            ZoneId zoneId
    ) {
        this.settingsStore = settingsStore;
        this.store = store;
        this.weatherClient = weatherClient;
        this.states = states;
        this.valloxDataSupplier = valloxDataSupplier;
        this.timersSupplier = timersSupplier;
        this.roomModeWriter = roomModeWriter;
        this.onStateChanged = onStateChanged;
        this.clock = clock;
        this.zoneId = zoneId;
        this.store.setOnHistoryHydrated(this::refitModelFromStore);
    }

    public void loadFromStore() {
        settingsLock.lock();
        try {
            SettingsStore.HeatingFinetuneData cfg = settingsStore.loadHeatingFinetune();
            this.enabled = cfg.enabled();
            this.controlMode = cfg.controlMode();
            this.targetTempC = sanitizeTargetTemp(cfg.targetTempC());
            store.loadFromDisk();
            refitModelFromStore();
        } finally {
            settingsLock.unlock();
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isControlMode() {
        return controlMode;
    }

    public record SettingsPatch(
            @Nullable Boolean enabled,
            @Nullable Boolean controlMode,
            @Nullable Double targetTempC,
            @Nullable Boolean excludeCurrentDay
    ) {
        public boolean isEmpty() {
            return enabled == null && controlMode == null && targetTempC == null && excludeCurrentDay == null;
        }

        public static SettingsPatch enabled(boolean enabled) {
            return new SettingsPatch(enabled, null, null, null);
        }

        public static SettingsPatch controlMode(boolean controlMode) {
            return new SettingsPatch(null, controlMode, null, null);
        }

        public static SettingsPatch targetTempC(double targetTempC) {
            return new SettingsPatch(null, null, targetTempC, null);
        }

        public static SettingsPatch excludeCurrentDay(boolean excludeCurrentDay) {
            return new SettingsPatch(null, null, null, excludeCurrentDay);
        }

        public static SettingsPatch enableWithControlMode(boolean controlMode) {
            return new SettingsPatch(true, controlMode, null, null);
        }
    }

    /**
     * Toggles Heating Finetune programmatically (e.g. Vacation Mode start/end) without restoring
     * Elutuba Home on disable.
     */
    public FinetuneStatus setEnabled(boolean nextEnabled) {
        settingsLock.lock();
        try {
            if (this.enabled != nextEnabled) {
                settingsStore.saveHeatingFinetune(
                        new SettingsStore.HeatingFinetuneData(nextEnabled, this.controlMode, this.targetTempC));
                this.enabled = nextEnabled;
                if (!nextEnabled) {
                    controlLock.lock();
                    try {
                        clearDisabledStateLocked();
                    } finally {
                        controlLock.unlock();
                    }
                }
            }
        } finally {
            settingsLock.unlock();
        }
        onStateChanged.run();
        return status();
    }

    /**
     * Atomically validates and applies a partial UI settings update (one KNX action if needed,
     * one settings disk write, and one state broadcast).
     */
    public FinetuneStatus applySettings(SettingsPatch patch) throws IOException {
        settingsLock.lock();
        try {
            boolean prevEnabled = this.enabled;
            boolean prevControlMode = this.controlMode;
            double prevTarget = this.targetTempC;
            boolean resolvedEnabled = patch.enabled() != null ? patch.enabled() : prevEnabled;
            boolean resolvedControlMode = patch.controlMode() != null ? patch.controlMode() : prevControlMode;
            double resolvedTarget = patch.targetTempC() != null
                    ? validateTargetTemp(patch.targetTempC())
                    : prevTarget;

            boolean cfgChanged = (resolvedEnabled != prevEnabled)
                    || (resolvedControlMode != prevControlMode)
                    || Math.abs(resolvedTarget - prevTarget) > 1e-6;

            controlLock.lock();
            try {
                // Compute any target prediction update before arming Control mode so combined
                // { controlMode: true, targetTempC } patches arm against the new target.
                ComputedTargetUpdate targetUpdate = (resolvedEnabled && patch.targetTempC() != null)
                        ? computePredictionForTarget(resolvedTarget)
                        : null;

                // Perform explicit Control <-> Observe (or manual UI disable after cutoff) KNX room
                // mode actions before persisting config so a KNX write failure leaves persisted
                // settings and store state clean.
                PendingControlUpdate pendingControl = null;
                if (resolvedEnabled && prevEnabled && prevControlMode != resolvedControlMode) {
                    pendingControl = resolvedControlMode
                            ? executeArmControlModeWriteLocked(targetUpdate)
                            : executeDisarmControlModeWriteLocked();
                } else if (prevEnabled && !resolvedEnabled && prevControlMode) {
                    restoreElutubaHomeOnManualDisableLocked();
                }

                if (cfgChanged) {
                    settingsStore.saveHeatingFinetune(
                            new SettingsStore.HeatingFinetuneData(resolvedEnabled, resolvedControlMode, resolvedTarget));
                    this.enabled = resolvedEnabled;
                    this.controlMode = resolvedControlMode;
                    this.targetTempC = resolvedTarget;
                }

                if (!resolvedEnabled) {
                    if (cfgChanged) {
                        clearDisabledStateLocked();
                    }
                } else {
                    applyPostPersistUpdatesLocked(patch, targetUpdate, pendingControl, prevControlMode, resolvedControlMode);
                }

                if (patch.excludeCurrentDay() != null) {
                    store.setExcludeCurrentDay(patch.excludeCurrentDay());
                }
            } finally {
                controlLock.unlock();
            }
        } finally {
            settingsLock.unlock();
        }

        onStateChanged.run();
        return status();
    }

    private void applyPostPersistUpdatesLocked(
            SettingsPatch patch,
            @Nullable ComputedTargetUpdate targetUpdate,
            @Nullable PendingControlUpdate pendingControl,
            boolean prevControlMode,
            boolean resolvedControlMode
    ) {
        if (targetUpdate != null) {
            store.updatePredictionForActiveDay(
                    targetUpdate.date(),
                    targetUpdate.predictedEndMin(),
                    targetUpdate.currentScheduledEndMin(),
                    targetUpdate.otherArea(),
                    resolvedControlMode,
                    targetUpdate.prediction());
        }
        if (pendingControl != null) {
            this.nextControlRetryAfter = null;
            if (pendingControl.storeDate() != null && pendingControl.storeControl() != null) {
                store.updateControlState(pendingControl.storeDate(), pendingControl.storeControl());
            }
            LOG.info(pendingControl.logMessage());
        }
        if (patch.targetTempC() != null && resolvedControlMode && prevControlMode) {
            // If lowering target temp moved the cutoff into the past while already in
            // Control mode, apply immediately without emitting a duplicate broadcast.
            runControlActionsLocked();
        }
    }

    private void clearDisabledStateLocked() {
        this.nextControlRetryAfter = null;
        synchronized (modelLock) {
            this.lastError = null;
            this.nextRetryAfter = null;
            this.pendingStartReadings = null;
            store.onDisabled();
        }
    }

    public double targetTempC() {
        return targetTempC;
    }

    /**
     * Marks today as excluded from Heating Finetune training when an automatic event indicates
     * non-typical thermal conditions (for example, Auto CO₂ switching Vallox into Boost mode due
     * to guests). No-op if Heating Finetune is disabled, outside an active unfinished 05:29–22:59
     * thermal window for today, or today is already excluded.
     */
    public boolean excludeCurrentDayForReason(String reason) {
        if (!enabled) {
            return false;
        }
        String todayStr = clock.instant().atZone(zoneId).toLocalDate().toString();
        if (!store.markActiveDayExcluded(todayStr)) {
            return false;
        }
        LOG.info("Heating finetune: excluded current day from training (" + reason + ")");
        onStateChanged.run();
        return true;
    }

    public FinetuneStatus status() {
        PredictionState pred = store.prediction();
        ActiveDayState active = store.activeDay();
        HeatingFinetuneModel.FittedModel model = this.fittedModel;
        boolean isEnabled = this.enabled;
        boolean isControl = this.controlMode;
        if (pred == null) {
            return FinetuneStatus.withoutPrediction(
                    isEnabled, isControl, this.targetTempC, store.isExcludeCurrentDay(),
                    store.valloxOffsetC(), store.valloxOffsetSamples(),
                    model.trainedDays(), this.excludedDaysCount, model.maeC(), this.lastError);
        }
        ControlDayState activeControl = (isEnabled && isControl && active != null && pred.date().equals(active.date()))
                ? active.control()
                : null;
        return FinetuneStatus.withPrediction(
                isEnabled, isControl, this.targetTempC, store.isExcludeCurrentDay(),
                pred, resolveLiveScheduledEndMin(pred), activeControl,
                store.valloxOffsetC(), store.valloxOffsetSamples(),
                model.trainedDays(), this.excludedDaysCount, model.maeC(), this.lastError);
    }

    /**
     * Periodically invoked (~15s) to execute due Control Mode Elutuba Away cutoffs and retry any
     * deferred 05:30 Home writes after transient KNX tunnel drops.
     */
    public boolean checkAndRunControlActions() {
        if (!enabled || !controlMode) {
            return false;
        }
        if (!controlLock.tryLock()) {
            return false;
        }
        boolean changed;
        try {
            changed = runControlActionsLocked();
        } finally {
            controlLock.unlock();
        }
        if (changed) {
            onStateChanged.run();
        }
        return changed;
    }

    private boolean runControlActionsLocked() {
        if (!enabled || !controlMode) {
            return false;
        }
        Instant nowInstant = clock.instant();
        Instant retryAfter = this.nextControlRetryAfter;
        if (retryAfter != null && nowInstant.isBefore(retryAfter)) {
            return false;
        }
        ZonedDateTime localNow = nowInstant.atZone(zoneId);
        String todayStr = localNow.toLocalDate().toString();
        int curMin = localNow.getHour() * 60 + localNow.getMinute();

        ActiveDayState active = store.activeDay();
        if (active == null || !todayStr.equals(active.date())) {
            return false;
        }
        ControlDayState ctrl = active.control();
        Integer rawCutoffMin = ctrl.cutoffMin();
        if (rawCutoffMin == null) {
            return false;
        }
        int cutoffMin = rawCutoffMin;
        boolean skipOrDue = cutoffMin <= ScheduleAreaCalculator.MIN_PREDICTED_END_MIN || curMin >= cutoffMin;
        if (!ctrl.cutoffTriggered() && skipOrDue) {
            try {
                writeElutubaModeIfNeeded(false);
                int executedMin = Math.max(curMin, ScheduleAreaCalculator.MIN_PREDICTED_END_MIN);
                store.updateControlState(todayStr,
                        new ControlDayState(ctrl.startHomeApplied(), cutoffMin, executedMin));
                this.nextControlRetryAfter = null;
                this.lastError = null;
                LOG.info("Heating finetune Control mode: set Elutuba Away at "
                        + ScheduleAreaCalculator.formatMinuteOfDay(curMin)
                        + " (scheduled " + ScheduleAreaCalculator.formatMinuteOfDay(cutoffMin) + ")");
                return true;
            } catch (IOException ex) {
                this.nextControlRetryAfter = nowInstant.plusSeconds(CONTROL_RETRY_BACKOFF_SECONDS);
                this.lastError = "Control mode Away write failed: " + ex.getMessage();
                LOG.log(Level.WARNING, "Heating finetune Control mode Away write failed; retrying in "
                        + CONTROL_RETRY_BACKOFF_SECONDS + "s: " + ex.getMessage());
                return true;
            }
        }
        if (!ctrl.startHomeApplied() && !ctrl.cutoffTriggered() && curMin < cutoffMin) {
            try {
                writeElutubaModeIfNeeded(true);
                store.updateControlState(todayStr, new ControlDayState(true, cutoffMin, null));
                this.nextControlRetryAfter = null;
                this.lastError = null;
                LOG.info("Heating finetune Control mode: set Elutuba Home for morning heating (cutoff "
                        + ScheduleAreaCalculator.formatMinuteOfDay(cutoffMin) + ")");
                return true;
            } catch (IOException ex) {
                this.nextControlRetryAfter = nowInstant.plusSeconds(CONTROL_RETRY_BACKOFF_SECONDS);
                this.lastError = "Control mode Home write failed: " + ex.getMessage();
                LOG.log(Level.WARNING, "Heating finetune Control mode Home write failed; retrying in "
                        + CONTROL_RETRY_BACKOFF_SECONDS + "s: " + ex.getMessage());
                return true;
            }
        }
        return false;
    }

    /**
     * Called once per minute by {@code MinuteSampler}. Accumulates Vallox outdoor temperature in
     * RAM during 05:30–23:00, captures the 23:00 evening snapshot once per day, and triggers the
     * 05:30 daily train+predict cycle asynchronously (or synchronously in unit tests).
     */
    public void onMinuteSample(Instant now, boolean asyncWeatherFetch) {
        if (!enabled || closed.get()) {
            return;
        }
        ZonedDateTime localNow = now.atZone(zoneId);
        LocalDate today = localNow.toLocalDate();
        LocalTime time = localNow.toLocalTime();
        String todayStr = today.toString();

        // 1. Accumulate Vallox daytime outdoor temp in memory only (05:30–23:00)
        if (!time.isBefore(CYCLE_TIME) && time.isBefore(EVENING_CAPTURE_TIME)) {
            ValloxProtocol.ValloxData vd = valloxDataSupplier.get();
            if (vd != null && Double.isFinite(vd.outdoorAirTempC())) {
                store.accumulateValloxOutdoorTemp(todayStr, vd.outdoorAirTempC());
            }
        }

        // 2. Evening 23:00 snapshot (once per day for today's active day)
        if (!time.isBefore(EVENING_CAPTURE_TIME) && !todayStr.equals(store.lastEveningDate())) {
            captureEveningSnapshot(today);
        }

        // 3. Morning 05:30 cycle: start fresh only within 05:30–05:45, or retry until 11:00 if 05:30 already started
        boolean inFreshStartWindow = !time.isBefore(CYCLE_TIME) && time.isBefore(CYCLE_START_WINDOW_END);
        PendingStartReadings pendingStart;
        Instant retryAfter;
        synchronized (modelLock) {
            pendingStart = this.pendingStartReadings;
            retryAfter = this.nextRetryAfter;
        }
        boolean hasPendingRetry = pendingStart != null && todayStr.equals(pendingStart.date());
        boolean inRetryWindow = hasPendingRetry && !time.isBefore(CYCLE_TIME) && time.isBefore(CYCLE_RETRY_DEADLINE);
        if ((inFreshStartWindow || inRetryWindow) && !todayStr.equals(store.lastCycleDate())) {
            if (retryAfter != null && now.isBefore(retryAfter)) {
                return;
            }
            // Capture exact 05:30 starting readings before any network call so a retry keeps 05:30 state
            capturePendingStartReadingsIfNeeded(todayStr);

            if (!cycleInFlight.compareAndSet(false, true)) {
                return;
            }
            if (asyncWeatherFetch) {
                Thread cycleThread = Thread.ofVirtual().name("knx-finetune-cycle").unstarted(() -> {
                    try {
                        if (!closed.get()) {
                            runDailyCycle(today, now);
                        }
                    } finally {
                        activeCycleThread.set(null);
                        cycleInFlight.set(false);
                    }
                });
                activeCycleThread.set(cycleThread);
                if (closed.get()) {
                    activeCycleThread.compareAndSet(cycleThread, null);
                    cycleInFlight.set(false);
                    return;
                }
                cycleThread.start();
            } else {
                try {
                    runDailyCycle(today, now);
                } finally {
                    cycleInFlight.set(false);
                }
            }
        }
    }

    @Override
    public void close() {
        closed.set(true);
        Thread t = activeCycleThread.get();
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
            try {
                t.join(2000);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void capturePendingStartReadingsIfNeeded(String todayStr) {
        synchronized (modelLock) {
            PendingStartReadings cur = this.pendingStartReadings;
            if (cur != null && todayStr.equals(cur.date()) && cur.readings() != null) {
                return;
            }
        }
        MorningReadings readings = readCurrentMorningReadings();
        PendingStartReadings captured = new PendingStartReadings(todayStr, readings);
        synchronized (modelLock) {
            PendingStartReadings cur = this.pendingStartReadings;
            if (cur == null || !todayStr.equals(cur.date()) || cur.readings() == null) {
                this.pendingStartReadings = captured;
            }
        }
    }

    private @Nullable MorningReadings readCurrentMorningReadings() {
        Double tEl = GaValueState.doubleVal(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP);
        if (tEl == null || !Double.isFinite(tEl)) {
            return null;
        }
        Double tVan = GaValueState.doubleVal(states, GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP);
        if (tVan == null) {
            tVan = GaValueState.doubleVal(states, GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP);
        }
        Double tMag = GaValueState.doubleVal(states, GroupAddressRegistry.GA_MAGAMISTUBA_AIR_TEMP);
        ValloxProtocol.ValloxData vd = valloxDataSupplier.get();
        double inRh = vd != null ? (double) vd.rhPct() : DEFAULT_INDOOR_RH_PCT;
        return new MorningReadings(tEl, tVan, tMag, inRh);
    }

    private void captureEveningSnapshot(LocalDate today) {
        String todayStr = today.toString();
        ActiveDayState active = store.activeDay();
        if (active == null || !todayStr.equals(active.date())) {
            return;
        }
        Double tEndEl = GaValueState.doubleVal(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP);
        if (tEndEl == null || !Double.isFinite(tEndEl)) {
            return;
        }
        MorningReadings morning = active.morning();
        if (!Double.isFinite(morning.tStartElutuba())) {
            return;
        }
        List<BaosRestClient.BaosTimer> timers = safeTimers();
        Double elSp = GaValueState.doubleVal(states, GroupAddressRegistry.GA_ELUTUBA_SETPOINT);
        ScheduleAreaCalculator.ElutubaSchedule elSched =
                ScheduleAreaCalculator.analyzeElutubaSchedule(timers, today.getDayOfWeek(), elSp);
        int effectiveEndMin = elSched.currentEndMin();
        Integer executedCutoffMin = active.control().cutoffExecutedMin();
        if (executedCutoffMin != null) {
            effectiveEndMin = Math.min(effectiveEndMin, executedCutoffMin);
        }
        double elArea = elSched.scheduledAreaUpTo(morning.tStartElutuba(), effectiveEndMin);
        double otherArea = ScheduleAreaCalculator.computeOtherRoomsArea(
                timers, today.getDayOfWeek(), states, morning.tStartVannituba(), morning.tStartMagamistuba());

        store.recordEveningSnapshot(todayStr, tEndEl, effectiveEndMin, elArea, otherArea);
        LOG.info(String.format(
                java.util.Locale.ROOT,
                "Heating finetune 22:59 snapshot [%s]: T_end=%.2f°C, Elutuba end=%s (area=%.2f°C·h), other=%.2f°C·h",
                todayStr, tEndEl, ScheduleAreaCalculator.formatMinuteOfDay(effectiveEndMin),
                elArea, otherArea));
    }

    private void runDailyCycle(LocalDate today, Instant now) {
        if (!this.enabled) {
            return;
        }
        String todayStr = today.toString();
        WeatherClient.WeatherBundle weather;
        try {
            weather = weatherClient.fetchDaytimeWeather(today, zoneId);
        } catch (IOException ex) {
            if (!this.enabled) {
                return;
            }
            // In Control mode, ensure Elutuba starts heating at 05:30 even if Open-Meteo is offline
            ensureElutubaHomeOnMorningFallback();
            synchronized (modelLock) {
                if (!this.enabled) {
                    return;
                }
                this.lastError = "Open-Meteo fetch failed: " + ex.getMessage();
                this.nextRetryAfter = now.plusSeconds(RETRY_BACKOFF_SECONDS);
            }
            LOG.log(Level.WARNING, "Heating finetune weather fetch failed, retrying in 15m: " + ex.getMessage());
            onStateChanged.run();
            return;
        }

        if (!this.enabled) {
            return;
        }

        if (weather == null || weather.today() == null
                || !Double.isFinite(weather.today().avgTempC())
                || !Double.isFinite(weather.today().avgRelativeHumidityPct())
                || !Double.isFinite(weather.today().solarSouthKwhM2())) {
            ensureElutubaHomeOnMorningFallback();
            synchronized (modelLock) {
                if (!this.enabled) {
                    return;
                }
                this.lastError = "Open-Meteo returned no forecast for " + todayStr;
                this.nextRetryAfter = now.plusSeconds(RETRY_BACKOFF_SECONDS);
            }
            onStateChanged.run();
            return;
        }

        // Step 1: Finalize yesterday if we have an active day from a previous date with a 23:00 temp
        // and no history record for that date yet (guards against crash between history append and state replace).
        List<DailyRecord> existingHistory = store.historySnapshot();
        ActiveDayState prevDay = store.activeDay();
        DailyRecord finalizedYesterday = null;
        double nextOffset = store.valloxOffsetC();
        int nextOffsetSamples = store.valloxOffsetSamples();
        boolean excluded = store.isExcludeCurrentDay();

        boolean alreadyFinalized = prevDay != null && hasRecordForDate(existingHistory, prevDay.date());
        if (prevDay != null && !todayStr.equals(prevDay.date()) && prevDay.evening() != null && !alreadyFinalized) {
            EveningSnapshot prevEvening = prevDay.evening();
            WeatherClient.DayWeatherSummary rawYesterday = weather.yesterday();
            WeatherClient.DayWeatherSummary yWeather =
                    (rawYesterday != null && prevDay.date().equals(rawYesterday.date().toString()))
                            ? rawYesterday
                            : null;
            ForecastSnapshot prevForecast = prevDay.forecast();
            double omOutTemp = yWeather != null ? yWeather.avgTempC() : prevForecast.outTempC();
            Double vxOutTemp = prevDay.valloxOutdoor().average();

            // Update rolling Vallox <-> Open-Meteo offset only when Open-Meteo yesterday matches prevDay's date
            if (!excluded && yWeather != null && vxOutTemp != null
                    && prevDay.valloxOutdoor().count() >= MIN_VALLOX_SAMPLES_FOR_OFFSET) {
                double diff = vxOutTemp - omOutTemp;
                if (nextOffsetSamples == 0) {
                    nextOffset = diff;
                } else {
                    nextOffset = (1.0 - OFFSET_EWMA_ALPHA) * nextOffset + OFFSET_EWMA_ALPHA * diff;
                }
                nextOffsetSamples++;
            }

            double usedOutTemp = vxOutTemp != null ? vxOutTemp : omOutTemp + nextOffset;
            double outRh = yWeather != null ? yWeather.avgRelativeHumidityPct() : prevForecast.outRhPct();
            double solar = yWeather != null ? yWeather.solarSouthKwhM2() : prevForecast.solarSouthKwh();
            MorningReadings prevMorning = prevDay.morning();
            DayPlan prevPlan = prevDay.plan();

            finalizedYesterday = new DailyRecord(
                    prevDay.date(),
                    prevMorning.tStartElutuba(),
                    prevEvening.tEndElutuba2300(),
                    this.targetTempC,
                    prevEvening.elutubaEndMin(),
                    prevEvening.elutubaArea(),
                    prevEvening.otherArea(),
                    vxOutTemp,
                    omOutTemp,
                    usedOutTemp,
                    nextOffset,
                    outRh,
                    prevMorning.inRh530Pct(),
                    solar,
                    prevPlan.predictedEndMin(),
                    prevPlan.predictedEndTempC(),
                    excluded
            );
        }

        // Step 2: Refit model including finalizedYesterday (if not excluded)
        HeatingFinetuneModel.FittedModel nextModel = fitModel(existingHistory, finalizedYesterday);

        // Step 3: Capture today's 05:30 readings (or reuse already-captured 05:30 readings if retrying)
        PendingStartReadings pendingStart;
        synchronized (modelLock) {
            pendingStart = this.pendingStartReadings;
        }
        MorningReadings morning;
        ValloxOutdoorAccumulator existingVx = ValloxOutdoorAccumulator.EMPTY;

        if (pendingStart != null && todayStr.equals(pendingStart.date()) && pendingStart.readings() != null) {
            morning = pendingStart.readings();
            if (prevDay != null && todayStr.equals(prevDay.date())) {
                existingVx = prevDay.valloxOutdoor();
            }
        } else if (prevDay != null && todayStr.equals(prevDay.date())) {
            morning = prevDay.morning();
            existingVx = prevDay.valloxOutdoor();
        } else {
            morning = readCurrentMorningReadings();
        }

        if (morning == null) {
            synchronized (modelLock) {
                if (!this.enabled) {
                    return;
                }
                this.lastError = "Elutuba temperature unavailable at 05:30";
                this.nextRetryAfter = now.plusSeconds(RETRY_BACKOFF_SECONDS);
            }
            onStateChanged.run();
            return;
        }

        double tStartEl = morning.tStartElutuba();
        double resolvedInRh = morning.inRh530Pct();
        WeatherClient.DayWeatherSummary todayWeather = weather.today();
        double calibratedOutTemp = todayWeather.avgTempC() + nextOffset;

        List<BaosRestClient.BaosTimer> timers = safeTimers();
        Double elSp = GaValueState.doubleVal(states, GroupAddressRegistry.GA_ELUTUBA_SETPOINT);
        ScheduleAreaCalculator.ElutubaSchedule elSched =
                ScheduleAreaCalculator.analyzeElutubaSchedule(timers, today.getDayOfWeek(), elSp);
        double otherArea = ScheduleAreaCalculator.computeOtherRoomsArea(
                timers, today.getDayOfWeek(), states, morning.tStartVannituba(), morning.tStartMagamistuba());

        HeatingFinetuneModel.Features featuresForSolve = new HeatingFinetuneModel.Features(
                tStartEl,
                0.0,
                otherArea,
                calibratedOutTemp,
                todayWeather.avgRelativeHumidityPct(),
                resolvedInRh,
                todayWeather.solarSouthKwhM2()
        );
        double requiredArea = nextModel.solveRequiredElutubaArea(this.targetTempC, featuresForSolve);
        int predictedEndMin = elSched.solveEndMinute(requiredArea, tStartEl);
        double scheduledArea = elSched.scheduledArea(tStartEl);
        double predictedEndTemp = nextModel.predictEndTemp(new HeatingFinetuneModel.Features(
                tStartEl,
                scheduledArea,
                otherArea,
                calibratedOutTemp,
                todayWeather.avgRelativeHumidityPct(),
                resolvedInRh,
                todayWeather.solarSouthKwhM2()
        ));

        int curMin = now.atZone(zoneId).getHour() * 60 + now.atZone(zoneId).getMinute();
        boolean isControl;
        PredictionState nextPred;

        // Hold controlLock across the Control-mode KNX write and the modelLock commit so a
        // concurrent Control <-> Observe switch cannot interleave between them and leave a
        // mismatched ControlDayState on the newly committed active day.
        controlLock.lock();
        try {
            if (!this.enabled) {
                return;
            }
            isControl = this.controlMode;
            boolean controlStartHomeApplied = false;
            Integer controlCutoffMin = isControl ? predictedEndMin : null;
            Integer controlCutoffExecutedMin = null;
            String controlWriteError = null;

            if (isControl) {
                if (predictedEndMin <= ScheduleAreaCalculator.MIN_PREDICTED_END_MIN
                        || curMin >= predictedEndMin) {
                    // Predicted end is 05:30 (skip heating) or already passed during retry -> ensure Away
                    try {
                        writeElutubaModeIfNeeded(false);
                        controlCutoffExecutedMin = Math.max(curMin, ScheduleAreaCalculator.MIN_PREDICTED_END_MIN);
                        this.nextControlRetryAfter = null;
                        LOG.info("Heating finetune Control mode [" + todayStr
                                + "]: skipped Elutuba heating (predicted end "
                                + ScheduleAreaCalculator.formatMinuteOfDay(predictedEndMin) + ")");
                    } catch (IOException ex) {
                        controlWriteError = "Control mode Away write failed: " + ex.getMessage();
                        this.nextControlRetryAfter = now.plusSeconds(CONTROL_RETRY_BACKOFF_SECONDS);
                        LOG.log(Level.WARNING, controlWriteError);
                    }
                } else {
                    // Normal morning start: set Elutuba Home at 05:29 and arm cutoff at predictedEndMin
                    try {
                        writeElutubaModeIfNeeded(true);
                        controlStartHomeApplied = true;
                        this.nextControlRetryAfter = null;
                    } catch (IOException ex) {
                        controlWriteError = "Control mode Home write failed: " + ex.getMessage();
                        this.nextControlRetryAfter = now.plusSeconds(CONTROL_RETRY_BACKOFF_SECONDS);
                        LOG.log(Level.WARNING, controlWriteError);
                    }
                }
            }

            ActiveDayState nextActive = new ActiveDayState(
                    todayStr,
                    morning,
                    existingVx,
                    new ForecastSnapshot(
                            todayWeather.avgTempC(),
                            todayWeather.avgRelativeHumidityPct(),
                            todayWeather.solarSouthKwhM2()
                    ),
                    new DayPlan(
                            predictedEndMin,
                            predictedEndTemp,
                            elSched.currentEndMin(),
                            scheduledArea,
                            otherArea
                    ),
                    null,
                    new ControlDayState(controlStartHomeApplied, controlCutoffMin, controlCutoffExecutedMin)
            );
            nextPred = new PredictionState(
                    todayStr,
                    predictedEndMin,
                    ScheduleAreaCalculator.formatMinuteOfDay(predictedEndMin),
                    elSched.currentEndMin(),
                    ScheduleAreaCalculator.formatMinuteOfDay(elSched.currentEndMin()),
                    predictedEndMin - elSched.currentEndMin(),
                    tStartEl,
                    todayWeather.avgTempC(),
                    calibratedOutTemp,
                    nextOffset,
                    todayWeather.avgRelativeHumidityPct(),
                    resolvedInRh,
                    todayWeather.solarSouthKwhM2(),
                    this.targetTempC,
                    now.toString()
            );

            synchronized (modelLock) {
                if (!this.enabled) {
                    return;
                }
                store.commitDailyCycle(
                        finalizedYesterday, nextOffset, nextOffsetSamples, todayStr, nextActive, nextPred);
                this.fittedModel = nextModel;
                this.excludedDaysCount = countExcluded(store.historySnapshot());
                this.lastError = controlWriteError;
                this.nextRetryAfter = null;
                this.pendingStartReadings = null;
            }
        } finally {
            controlLock.unlock();
        }

        LOG.info(String.format(
                java.util.Locale.ROOT,
                "Heating finetune 05:29 cycle [%s]%s: predicted Elutuba end=%s (%+d min vs %s), "
                        + "T_start=%.1f°C, out=%.1f°C (off %+.2f°C), sun=%.2f kWh/m², trained=%dd",
                todayStr, isControl ? " [Control]" : "", nextPred.predictedEndTime(), nextPred.deltaMinutes(),
                nextPred.currentScheduledEndTime(), tStartEl, calibratedOutTemp, nextOffset,
                todayWeather.solarSouthKwhM2(), nextModel.trainedDays()));

        onStateChanged.run();
    }

    private @Nullable PendingControlUpdate executeArmControlModeWriteLocked(
            @Nullable ComputedTargetUpdate targetUpdate
    ) throws IOException {
        ZonedDateTime localNow = clock.instant().atZone(zoneId);
        String todayStr = localNow.toLocalDate().toString();
        int curMin = localNow.getHour() * 60 + localNow.getMinute();
        ActiveDayState active = store.activeDay();
        PredictionState pred = store.prediction();
        if (active == null || pred == null
                || !todayStr.equals(active.date()) || !todayStr.equals(pred.date())) {
            return null;
        }
        int cutoffMin = (targetUpdate != null && todayStr.equals(targetUpdate.date()))
                ? targetUpdate.predictedEndMin()
                : pred.predictedEndMin();
        if (curMin >= cutoffMin) {
            writeElutubaModeIfNeeded(false);
            return new PendingControlUpdate(
                    todayStr,
                    new ControlDayState(active.control().startHomeApplied(), cutoffMin, curMin),
                    "Heating finetune Control mode armed: cutoff "
                            + ScheduleAreaCalculator.formatMinuteOfDay(cutoffMin)
                            + " already reached, set Elutuba Away at "
                            + ScheduleAreaCalculator.formatMinuteOfDay(curMin));
        }
        writeElutubaModeIfNeeded(true);
        return new PendingControlUpdate(
                todayStr,
                new ControlDayState(true, cutoffMin, null),
                "Heating finetune Control mode armed: Elutuba Home, scheduled Away at "
                        + ScheduleAreaCalculator.formatMinuteOfDay(cutoffMin));
    }

    private PendingControlUpdate executeDisarmControlModeWriteLocked() throws IOException {
        writeElutubaModeIfNeeded(true);
        ActiveDayState active = store.activeDay();
        String storeDate = null;
        ControlDayState storeControl = null;
        if (active != null && active.control().cutoffMin() != null) {
            // Clear pending cutoff trigger while retaining executed cutoff metadata so the
            // 22:59 evening snapshot still computes the true heated area.
            ControlDayState ctrl = active.control();
            storeDate = active.date();
            storeControl = new ControlDayState(ctrl.startHomeApplied(), null, ctrl.cutoffExecutedMin());
        }
        return new PendingControlUpdate(
                storeDate,
                storeControl,
                "Heating finetune switched to Observe mode: restored Elutuba Home");
    }

    private void restoreElutubaHomeOnManualDisableLocked() throws IOException {
        ActiveDayState active = store.activeDay();
        if (active != null && active.control().cutoffTriggered()) {
            writeElutubaModeIfNeeded(true);
            LOG.info("Heating finetune disabled after Control mode cutoff: restored Elutuba Home");
        }
    }

    private void ensureElutubaHomeOnMorningFallback() {
        if (!enabled || !controlMode) {
            return;
        }
        controlLock.lock();
        try {
            if (!enabled || !controlMode) {
                return;
            }
            writeElutubaModeIfNeeded(true);
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Heating finetune Control mode fallback Home write failed: " + ex.getMessage());
        } finally {
            controlLock.unlock();
        }
    }

    private void writeElutubaModeIfNeeded(boolean targetHome) throws IOException {
        Boolean current = GaValueState.boolVal(states, GroupAddressRegistry.GA_ELUTUBA_HOME);
        if (Boolean.valueOf(targetHome).equals(current)) {
            return;
        }
        roomModeWriter.setRoomMode(RoomId.ELUTUBA, targetHome);
    }

    private @Nullable ComputedTargetUpdate computePredictionForTarget(double newTargetTempC) {
        ActiveDayState active = store.activeDay();
        PredictionState curPred = store.prediction();
        if (active == null || curPred == null) {
            return null;
        }
        LocalDate date = LocalDate.parse(active.date());
        List<BaosRestClient.BaosTimer> timers = safeTimers();
        Double elSp = GaValueState.doubleVal(states, GroupAddressRegistry.GA_ELUTUBA_SETPOINT);
        ScheduleAreaCalculator.ElutubaSchedule elSched =
                ScheduleAreaCalculator.analyzeElutubaSchedule(timers, date.getDayOfWeek(), elSp);
        double otherArea = active.plan().otherArea();

        MorningReadings morning = active.morning();
        ForecastSnapshot forecast = active.forecast();
        double offset = store.valloxOffsetC();
        double calibratedOut = forecast.outTempC() + offset;
        HeatingFinetuneModel.FittedModel model = this.fittedModel;
        double reqArea = model.solveRequiredElutubaArea(newTargetTempC, new HeatingFinetuneModel.Features(
                morning.tStartElutuba(), 0.0, otherArea, calibratedOut,
                forecast.outRhPct(), morning.inRh530Pct(), forecast.solarSouthKwh()));
        int predEndMin = elSched.solveEndMinute(reqArea, morning.tStartElutuba());

        PredictionState updatedPred = new PredictionState(
                active.date(),
                predEndMin,
                ScheduleAreaCalculator.formatMinuteOfDay(predEndMin),
                elSched.currentEndMin(),
                ScheduleAreaCalculator.formatMinuteOfDay(elSched.currentEndMin()),
                predEndMin - elSched.currentEndMin(),
                morning.tStartElutuba(),
                forecast.outTempC(),
                calibratedOut,
                offset,
                forecast.outRhPct(),
                morning.inRh530Pct(),
                forecast.solarSouthKwh(),
                newTargetTempC,
                clock.instant().toString()
        );
        return new ComputedTargetUpdate(
                active.date(),
                predEndMin,
                elSched.currentEndMin(),
                otherArea,
                updatedPred);
    }

    private void refitModelFromStore() {
        List<DailyRecord> hist = store.historySnapshot();
        synchronized (modelLock) {
            this.fittedModel = fitModel(hist, null);
            this.excludedDaysCount = countExcluded(hist);
        }
    }

    private static HeatingFinetuneModel.FittedModel fitModel(
            List<DailyRecord> existing,
            @Nullable DailyRecord additional
    ) {
        List<HeatingFinetuneModel.Sample> samples = new ArrayList<>();
        for (DailyRecord rec : existing) {
            if (!rec.excluded()) {
                samples.add(toSample(rec));
            }
        }
        if (additional != null && !additional.excluded()) {
            samples.add(toSample(additional));
        }
        return HeatingFinetuneModel.fit(samples);
    }

    private static HeatingFinetuneModel.Sample toSample(DailyRecord rec) {
        return new HeatingFinetuneModel.Sample(
                new HeatingFinetuneModel.Features(
                        rec.tStartElutuba(),
                        rec.elutubaArea(),
                        rec.otherArea(),
                        rec.usedOutTempC(),
                        rec.outRhPct(),
                        rec.inRh530Pct(),
                        rec.solarSouthKwh()
                ),
                rec.tEndElutuba()
        );
    }

    private static boolean hasRecordForDate(List<DailyRecord> records, String date) {
        for (DailyRecord rec : records) {
            if (date.equals(rec.date())) {
                return true;
            }
        }
        return false;
    }

    private static int countExcluded(List<DailyRecord> records) {
        int count = 0;
        for (DailyRecord rec : records) {
            if (rec.excluded()) {
                count++;
            }
        }
        return count;
    }

    private List<BaosRestClient.BaosTimer> safeTimers() {
        List<BaosRestClient.BaosTimer> list = timersSupplier.get();
        return list != null ? list : List.of();
    }

    private int resolveLiveScheduledEndMin(PredictionState pred) {
        List<BaosRestClient.BaosTimer> timers = safeTimers();
        if (timers.isEmpty()) {
            return pred.currentScheduledEndMin();
        }
        LocalDate date;
        try {
            date = LocalDate.parse(pred.date());
        } catch (RuntimeException ignored) {
            return pred.currentScheduledEndMin();
        }
        Double elSp = GaValueState.doubleVal(states, GroupAddressRegistry.GA_ELUTUBA_SETPOINT);
        ScheduleAreaCalculator.ElutubaSchedule liveSched =
                ScheduleAreaCalculator.analyzeElutubaSchedule(timers, date.getDayOfWeek(), elSp);
        return liveSched.hasCutoffTimer() ? liveSched.currentEndMin() : pred.currentScheduledEndMin();
    }

    private static double validateTargetTemp(double raw) {
        if (!Double.isFinite(raw)) {
            throw new IllegalArgumentException("targetTempC must be a finite number");
        }
        double rounded = HeatingFinetuneModels.round2(raw);
        if (rounded < MIN_TARGET_TEMP_C || rounded > MAX_TARGET_TEMP_C) {
            throw new IllegalArgumentException(
                    "targetTempC must be between " + MIN_TARGET_TEMP_C + " and " + MAX_TARGET_TEMP_C + " °C");
        }
        return rounded;
    }

    private static double sanitizeTargetTemp(double raw) {
        if (!Double.isFinite(raw)) {
            return DEFAULT_TARGET_TEMP_C;
        }
        return Math.max(MIN_TARGET_TEMP_C, Math.min(MAX_TARGET_TEMP_C, HeatingFinetuneModels.round2(raw)));
    }
}
