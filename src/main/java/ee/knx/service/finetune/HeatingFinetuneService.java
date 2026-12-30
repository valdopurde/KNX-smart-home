package ee.knx.service.finetune;

import ee.knx.baos.BaosRestClient;
import ee.knx.json.JsonObject;
import ee.knx.knx.GaValueState;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.RoomId;
import ee.knx.service.SettingsStore;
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
    private static final double DEFAULT_INDOOR_RH_PCT = 40.0;

    @FunctionalInterface
    public interface RoomModeWriter {
        void setRoomMode(RoomId room, boolean home) throws IOException;
    }

    @JsonObject(omitNulls = true)
    public record FinetuneStatus(
            boolean enabled,
            boolean controlMode,
            double targetTempC,
            boolean waitingForCycle,
            boolean excludeCurrentDay,
            @Nullable String predictionDate,
            @Nullable Integer predictedEndMin,
            @Nullable String predictedEndTime,
            @Nullable Integer currentScheduledEndMin,
            @Nullable String currentScheduledEndTime,
            @Nullable Integer deltaMinutes,
            @Nullable Integer controlCutoffMin,
            @Nullable String controlCutoffTime,
            boolean controlCutoffTriggered,
            @Nullable String controlCutoffExecutedTime,
            @Nullable Double startTempElutubaC,
            @Nullable Double forecastOutTempC,
            @Nullable Double calibratedOutTempC,
            double valloxOffsetC,
            int valloxOffsetSamples,
            @Nullable Double forecastOutRhPct,
            @Nullable Double startInRhPct,
            @Nullable Double forecastSolarSouthKwh,
            int trainedDays,
            int excludedDays,
            @Nullable Double maeC,
            @Nullable String lastError
    ) {}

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
    private final ReentrantLock controlLock = new ReentrantLock();
    private final AtomicBoolean cycleInFlight = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicReference<@Nullable Thread> activeCycleThread = new AtomicReference<>();

    private record PendingStartReadings(
            String date,
            @Nullable Double tStartElutuba,
            @Nullable Double tStartVannituba,
            @Nullable Double tStartMagamistuba,
            @Nullable Double inRh530Pct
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
    }

    public void loadFromStore() {
        SettingsStore.HeatingFinetuneData cfg = settingsStore.loadHeatingFinetune();
        this.enabled = cfg.enabled();
        this.controlMode = cfg.controlMode();
        this.targetTempC = sanitizeTargetTemp(cfg.targetTempC());
        store.loadFromDisk();
        refitModelFromStore();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isControlMode() {
        return controlMode;
    }

    public FinetuneStatus setEnabled(boolean nextEnabled) {
        try {
            return updateSettingsInternal(nextEnabled, null, null, null, false);
        } catch (IOException ex) {
            // setEnabled only toggles master enabled (never writes KNX room modes)
            throw new IllegalStateException("Unexpected I/O error toggling Heating Finetune", ex);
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
        HeatingFinetuneStore.PredictionState pred = store.prediction();
        HeatingFinetuneStore.ActiveDayState active = store.activeDay();
        HeatingFinetuneModel.FittedModel model = this.fittedModel;
        boolean isEnabled = this.enabled;
        boolean isControl = this.controlMode;
        boolean waiting = isEnabled && pred == null;
        Integer cutoffMin = null;
        boolean cutoffTriggered = false;
        Integer cutoffExecMin = null;
        if (isEnabled && isControl && active != null && pred != null && pred.date().equals(active.date())) {
            cutoffMin = active.controlCutoffMin();
            cutoffTriggered = active.controlCutoffTriggered();
            if (cutoffTriggered) {
                cutoffExecMin = active.controlCutoffExecutedMin();
            }
        }
        Integer liveScheduledEndMin = pred != null ? resolveLiveScheduledEndMin(pred) : null;
        String liveScheduledEndTime = liveScheduledEndMin != null
                ? ScheduleAreaCalculator.formatMinuteOfDay(liveScheduledEndMin)
                : null;
        Integer liveDeltaMinutes = (pred != null && liveScheduledEndMin != null)
                ? (pred.predictedEndMin() - liveScheduledEndMin)
                : null;
        return new FinetuneStatus(
                isEnabled,
                isControl,
                round2(this.targetTempC),
                waiting,
                store.isExcludeCurrentDay(),
                pred != null ? pred.date() : null,
                pred != null ? pred.predictedEndMin() : null,
                pred != null ? pred.predictedEndTime() : null,
                liveScheduledEndMin,
                liveScheduledEndTime,
                liveDeltaMinutes,
                cutoffMin,
                cutoffMin != null ? ScheduleAreaCalculator.formatMinuteOfDay(cutoffMin) : null,
                cutoffTriggered,
                cutoffExecMin != null ? ScheduleAreaCalculator.formatMinuteOfDay(cutoffExecMin) : null,
                pred != null ? round1(pred.startTempElutubaC()) : null,
                pred != null ? round1(pred.forecastOutTempC()) : null,
                pred != null ? round1(pred.calibratedOutTempC()) : null,
                round2(store.valloxOffsetC()),
                store.valloxOffsetSamples(),
                pred != null ? round1(pred.forecastOutRhPct()) : null,
                pred != null ? round1(pred.startInRhPct()) : null,
                pred != null ? round2(pred.forecastSolarSouthKwh()) : null,
                model.trainedDays(),
                this.excludedDaysCount,
                model.maeC() != null ? round2(model.maeC()) : null,
                this.lastError
        );
    }

    public FinetuneStatus updateSettings(
            @Nullable Boolean nextEnabled,
            @Nullable Double nextTargetTempC,
            @Nullable Boolean nextExcludeCurrentDay
    ) throws IOException {
        return updateSettings(nextEnabled, null, nextTargetTempC, nextExcludeCurrentDay);
    }

    public FinetuneStatus updateSettings(
            @Nullable Boolean nextEnabled,
            @Nullable Boolean nextControlMode,
            @Nullable Double nextTargetTempC,
            @Nullable Boolean nextExcludeCurrentDay
    ) throws IOException {
        return updateSettingsInternal(nextEnabled, nextControlMode, nextTargetTempC, nextExcludeCurrentDay, true);
    }

    private FinetuneStatus updateSettingsInternal(
            @Nullable Boolean nextEnabled,
            @Nullable Boolean nextControlMode,
            @Nullable Double nextTargetTempC,
            @Nullable Boolean nextExcludeCurrentDay,
            boolean restoreHomeOnDisable
    ) throws IOException {
        boolean prevEnabled = this.enabled;
        boolean prevControlMode = this.controlMode;
        boolean resolvedEnabled = nextEnabled != null ? nextEnabled : prevEnabled;
        boolean resolvedControlMode = nextControlMode != null ? nextControlMode : prevControlMode;
        double resolvedTarget = nextTargetTempC != null
                ? validateTargetTemp(nextTargetTempC)
                : this.targetTempC;

        // Perform explicit Control <-> Observe (or manual UI disable after cutoff) KNX room mode
        // actions before persisting config so a KNX write failure leaves persisted state clean.
        if (resolvedEnabled && prevEnabled && prevControlMode != resolvedControlMode) {
            if (resolvedControlMode) {
                armControlModeForTodayIfReady();
            } else {
                disarmControlModeAndRestoreHome();
            }
        } else if (restoreHomeOnDisable && prevEnabled && !resolvedEnabled && prevControlMode) {
            restoreElutubaHomeOnManualDisable();
        }

        boolean cfgChanged = (resolvedEnabled != prevEnabled)
                || (resolvedControlMode != prevControlMode)
                || Math.abs(resolvedTarget - this.targetTempC) > 1e-6;
        if (cfgChanged) {
            settingsStore.saveHeatingFinetune(
                    new SettingsStore.HeatingFinetuneData(resolvedEnabled, resolvedControlMode, resolvedTarget));
            this.enabled = resolvedEnabled;
            this.controlMode = resolvedControlMode;
            this.targetTempC = resolvedTarget;
            if (!resolvedEnabled) {
                // Ensure any in-flight Control mode KNX write completes before returning
                controlLock.lock();
                try {
                    this.nextControlRetryAfter = null;
                } finally {
                    controlLock.unlock();
                }
                synchronized (modelLock) {
                    this.lastError = null;
                    this.nextRetryAfter = null;
                    this.pendingStartReadings = null;
                    store.onDisabled();
                }
            }
        }

        if (nextExcludeCurrentDay != null) {
            store.setExcludeCurrentDay(nextExcludeCurrentDay);
        }

        if (this.enabled && nextTargetTempC != null) {
            recomputeCurrentPredictionForTarget(resolvedTarget);
            if (this.controlMode) {
                // If lowering target temp moved the cutoff into the past, apply immediately
                checkAndRunControlActions();
            }
        }

        onStateChanged.run();
        return status();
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
        boolean changed = false;
        try {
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

            HeatingFinetuneStore.ActiveDayState active = store.activeDay();
            if (active == null || !todayStr.equals(active.date()) || active.controlCutoffMin() == null) {
                return false;
            }
            int cutoffMin = active.controlCutoffMin();
            boolean skipOrDue = cutoffMin <= ScheduleAreaCalculator.MIN_PREDICTED_END_MIN || curMin >= cutoffMin;
            if (!active.controlCutoffTriggered() && skipOrDue) {
                try {
                    writeElutubaModeIfNeeded(false);
                    int executedMin = Math.max(curMin, ScheduleAreaCalculator.MIN_PREDICTED_END_MIN);
                    store.updateControlState(todayStr, active.controlStartHomeApplied(), cutoffMin, true, executedMin);
                    this.nextControlRetryAfter = null;
                    this.lastError = null;
                    changed = true;
                    LOG.info("Heating finetune Control mode: set Elutuba Away at "
                            + ScheduleAreaCalculator.formatMinuteOfDay(curMin)
                            + " (scheduled " + ScheduleAreaCalculator.formatMinuteOfDay(cutoffMin) + ")");
                } catch (IOException ex) {
                    this.nextControlRetryAfter = nowInstant.plusSeconds(CONTROL_RETRY_BACKOFF_SECONDS);
                    this.lastError = "Control mode Away write failed: " + ex.getMessage();
                    LOG.log(Level.WARNING, "Heating finetune Control mode Away write failed; retrying in "
                            + CONTROL_RETRY_BACKOFF_SECONDS + "s: " + ex.getMessage());
                    changed = true;
                }
            } else if (!active.controlStartHomeApplied() && !active.controlCutoffTriggered() && curMin < cutoffMin) {
                try {
                    writeElutubaModeIfNeeded(true);
                    store.updateControlState(todayStr, true, cutoffMin, false, null);
                    this.nextControlRetryAfter = null;
                    this.lastError = null;
                    changed = true;
                    LOG.info("Heating finetune Control mode: set Elutuba Home for morning heating (cutoff "
                            + ScheduleAreaCalculator.formatMinuteOfDay(cutoffMin) + ")");
                } catch (IOException ex) {
                    this.nextControlRetryAfter = nowInstant.plusSeconds(CONTROL_RETRY_BACKOFF_SECONDS);
                    this.lastError = "Control mode Home write failed: " + ex.getMessage();
                    LOG.log(Level.WARNING, "Heating finetune Control mode Home write failed; retrying in "
                            + CONTROL_RETRY_BACKOFF_SECONDS + "s: " + ex.getMessage());
                    changed = true;
                }
            }
        } finally {
            controlLock.unlock();
        }
        if (changed) {
            onStateChanged.run();
        }
        return changed;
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
            if (cur != null && todayStr.equals(cur.date()) && cur.tStartElutuba() != null) {
                return;
            }
        }
        Double tEl = GaValueState.doubleVal(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP);
        Double tVan = GaValueState.doubleVal(states, GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP);
        if (tVan == null) {
            tVan = GaValueState.doubleVal(states, GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP);
        }
        Double tMag = GaValueState.doubleVal(states, GroupAddressRegistry.GA_MAGAMISTUBA_AIR_TEMP);
        ValloxProtocol.ValloxData vd = valloxDataSupplier.get();
        Double inRh = vd != null ? (double) vd.rhPct() : null;
        PendingStartReadings captured = new PendingStartReadings(todayStr, tEl, tVan, tMag, inRh);
        synchronized (modelLock) {
            PendingStartReadings cur = this.pendingStartReadings;
            if (cur == null || !todayStr.equals(cur.date()) || cur.tStartElutuba() == null) {
                this.pendingStartReadings = captured;
            }
        }
    }

    private void captureEveningSnapshot(LocalDate today) {
        String todayStr = today.toString();
        HeatingFinetuneStore.ActiveDayState active = store.activeDay();
        if (active == null || !todayStr.equals(active.date())) {
            return;
        }
        Double tEndEl = GaValueState.doubleVal(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP);
        if (tEndEl == null || !Double.isFinite(tEndEl)) {
            return;
        }
        Double tStartEl = active.tStartElutuba();
        if (tStartEl == null || !Double.isFinite(tStartEl)) {
            return;
        }
        List<BaosRestClient.BaosTimer> timers = safeTimers();
        Double elSp = GaValueState.doubleVal(states, GroupAddressRegistry.GA_ELUTUBA_SETPOINT);
        ScheduleAreaCalculator.ElutubaSchedule elSched =
                ScheduleAreaCalculator.analyzeElutubaSchedule(timers, today.getDayOfWeek(), elSp);
        int effectiveEndMin = elSched.currentEndMin();
        if (active.controlCutoffTriggered() && active.controlCutoffExecutedMin() != null) {
            effectiveEndMin = Math.min(effectiveEndMin, active.controlCutoffExecutedMin());
        }
        double elArea = elSched.scheduledAreaUpTo(tStartEl, effectiveEndMin);
        double otherArea = ScheduleAreaCalculator.computeOtherRoomsArea(
                timers, today.getDayOfWeek(), states, active.tStartVannituba(), active.tStartMagamistuba());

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
        HeatingFinetuneStore.ActiveDayState prevDay = store.activeDay();
        HeatingFinetuneStore.DailyRecord finalizedYesterday = null;
        double nextOffset = store.valloxOffsetC();
        int nextOffsetSamples = store.valloxOffsetSamples();
        boolean excluded = store.isExcludeCurrentDay();

        if (prevDay != null && !todayStr.equals(prevDay.date())
                && prevDay.tStartElutuba() != null && prevDay.tEndElutuba2300() != null
                && prevDay.elutubaEndMin() != null && prevDay.elutubaArea() != null && prevDay.otherArea() != null) {
            WeatherClient.DayWeatherSummary rawYesterday = weather.yesterday();
            WeatherClient.DayWeatherSummary yWeather =
                    (rawYesterday != null && prevDay.date().equals(rawYesterday.date().toString()))
                            ? rawYesterday
                            : null;
            Double omOutTemp = yWeather != null ? yWeather.avgTempC() : prevDay.forecastOutTempC();
            Double vxOutTemp = prevDay.valloxOutTempAvg();

            // Update rolling Vallox <-> Open-Meteo offset only when Open-Meteo yesterday matches prevDay's date
            if (!excluded && yWeather != null && vxOutTemp != null && omOutTemp != null
                    && prevDay.valloxOutTempCount() >= MIN_VALLOX_SAMPLES_FOR_OFFSET) {
                double diff = vxOutTemp - omOutTemp;
                if (nextOffsetSamples == 0) {
                    nextOffset = diff;
                } else {
                    nextOffset = (1.0 - OFFSET_EWMA_ALPHA) * nextOffset + OFFSET_EWMA_ALPHA * diff;
                }
                nextOffsetSamples++;
            }

            double usedOutTemp = vxOutTemp != null
                    ? vxOutTemp
                    : (omOutTemp != null ? omOutTemp + nextOffset : 0.0);
            double outRh = yWeather != null
                    ? yWeather.avgRelativeHumidityPct()
                    : (prevDay.forecastOutRhPct() != null ? prevDay.forecastOutRhPct() : 75.0);
            double solar = yWeather != null
                    ? yWeather.solarSouthKwhM2()
                    : (prevDay.forecastSolarSouthKwh() != null ? prevDay.forecastSolarSouthKwh() : 0.0);
            double inRh = prevDay.inRh530Pct() != null ? prevDay.inRh530Pct() : DEFAULT_INDOOR_RH_PCT;

            finalizedYesterday = new HeatingFinetuneStore.DailyRecord(
                    prevDay.date(),
                    prevDay.tStartElutuba(),
                    prevDay.tEndElutuba2300(),
                    this.targetTempC,
                    prevDay.elutubaEndMin(),
                    prevDay.elutubaArea(),
                    prevDay.otherArea(),
                    vxOutTemp,
                    omOutTemp,
                    usedOutTemp,
                    nextOffset,
                    outRh,
                    inRh,
                    solar,
                    prevDay.predictedEndMin(),
                    prevDay.predictedEndTempC(),
                    excluded
            );
        }

        // Step 2: Refit model including finalizedYesterday (if not excluded)
        HeatingFinetuneModel.FittedModel nextModel = fitModel(store.historySnapshot(), finalizedYesterday);

        // Step 3: Capture today's 05:30 readings (or reuse already-captured 05:30 readings if retrying)
        PendingStartReadings pendingStart;
        synchronized (modelLock) {
            pendingStart = this.pendingStartReadings;
        }
        Double tStartEl;
        Double tStartVan;
        Double tStartMag;
        Double inRh530;
        double existingVxSum = 0.0;
        int existingVxCnt = 0;

        if (pendingStart != null && todayStr.equals(pendingStart.date()) && pendingStart.tStartElutuba() != null) {
            tStartEl = pendingStart.tStartElutuba();
            tStartVan = pendingStart.tStartVannituba();
            tStartMag = pendingStart.tStartMagamistuba();
            inRh530 = pendingStart.inRh530Pct();
            if (prevDay != null && todayStr.equals(prevDay.date())) {
                existingVxSum = prevDay.valloxOutTempSum();
                existingVxCnt = prevDay.valloxOutTempCount();
            }
        } else if (prevDay != null && todayStr.equals(prevDay.date()) && prevDay.tStartElutuba() != null) {
            tStartEl = prevDay.tStartElutuba();
            tStartVan = prevDay.tStartVannituba();
            tStartMag = prevDay.tStartMagamistuba();
            inRh530 = prevDay.inRh530Pct();
            existingVxSum = prevDay.valloxOutTempSum();
            existingVxCnt = prevDay.valloxOutTempCount();
        } else {
            tStartEl = GaValueState.doubleVal(states, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP);
            tStartVan = GaValueState.doubleVal(states, GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP);
            if (tStartVan == null) {
                tStartVan = GaValueState.doubleVal(states, GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP);
            }
            tStartMag = GaValueState.doubleVal(states, GroupAddressRegistry.GA_MAGAMISTUBA_AIR_TEMP);
            ValloxProtocol.ValloxData vd = valloxDataSupplier.get();
            inRh530 = vd != null ? (double) vd.rhPct() : null;
        }

        if (tStartEl == null || !Double.isFinite(tStartEl)) {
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

        double resolvedInRh = inRh530 != null ? inRh530 : DEFAULT_INDOOR_RH_PCT;
        WeatherClient.DayWeatherSummary todayWeather = weather.today();
        double calibratedOutTemp = todayWeather.avgTempC() + nextOffset;

        List<BaosRestClient.BaosTimer> timers = safeTimers();
        Double elSp = GaValueState.doubleVal(states, GroupAddressRegistry.GA_ELUTUBA_SETPOINT);
        ScheduleAreaCalculator.ElutubaSchedule elSched =
                ScheduleAreaCalculator.analyzeElutubaSchedule(timers, today.getDayOfWeek(), elSp);
        double otherArea = ScheduleAreaCalculator.computeOtherRoomsArea(
                timers, today.getDayOfWeek(), states, tStartVan, tStartMag);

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

        boolean isControl = this.controlMode;
        int curMin = now.atZone(zoneId).getHour() * 60 + now.atZone(zoneId).getMinute();
        boolean controlStartHomeApplied = false;
        Integer controlCutoffMin = isControl ? predictedEndMin : null;
        boolean controlCutoffTriggered = false;
        Integer controlCutoffExecutedMin = null;
        String controlWriteError = null;

        if (isControl) {
            controlLock.lock();
            try {
                if (!this.enabled) {
                    return;
                }
                isControl = this.controlMode;
                if (!isControl) {
                    controlCutoffMin = null;
                } else if (predictedEndMin <= ScheduleAreaCalculator.MIN_PREDICTED_END_MIN
                        || curMin >= predictedEndMin) {
                    // Predicted end is 05:30 (skip heating) or already passed during retry -> ensure Away
                    try {
                        writeElutubaModeIfNeeded(false);
                        controlCutoffTriggered = true;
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
            } finally {
                controlLock.unlock();
            }
        }

        HeatingFinetuneStore.ActiveDayState nextActive = new HeatingFinetuneStore.ActiveDayState(
                todayStr,
                tStartEl,
                tStartVan,
                tStartMag,
                resolvedInRh,
                existingVxSum,
                existingVxCnt,
                todayWeather.avgTempC(),
                todayWeather.avgRelativeHumidityPct(),
                todayWeather.solarSouthKwhM2(),
                null,
                elSched.currentEndMin(),
                scheduledArea,
                otherArea,
                predictedEndMin,
                predictedEndTemp,
                elSched.currentEndMin(),
                controlStartHomeApplied,
                controlCutoffMin,
                controlCutoffTriggered,
                controlCutoffExecutedMin
        );
        HeatingFinetuneStore.PredictionState nextPred = new HeatingFinetuneStore.PredictionState(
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

        LOG.info(String.format(
                java.util.Locale.ROOT,
                "Heating finetune 05:29 cycle [%s]%s: predicted Elutuba end=%s (%+d min vs %s), "
                        + "T_start=%.1f°C, out=%.1f°C (off %+.2f°C), sun=%.2f kWh/m², trained=%dd",
                todayStr, isControl ? " [Control]" : "", nextPred.predictedEndTime(), nextPred.deltaMinutes(),
                nextPred.currentScheduledEndTime(), tStartEl, calibratedOutTemp, nextOffset,
                todayWeather.solarSouthKwhM2(), nextModel.trainedDays()));

        onStateChanged.run();
    }

    private void armControlModeForTodayIfReady() throws IOException {
        controlLock.lock();
        try {
            ZonedDateTime localNow = clock.instant().atZone(zoneId);
            String todayStr = localNow.toLocalDate().toString();
            int curMin = localNow.getHour() * 60 + localNow.getMinute();
            HeatingFinetuneStore.ActiveDayState active = store.activeDay();
            HeatingFinetuneStore.PredictionState pred = store.prediction();
            if (active == null || pred == null
                    || !todayStr.equals(active.date()) || !todayStr.equals(pred.date())) {
                return;
            }
            int cutoffMin = pred.predictedEndMin();
            if (curMin >= cutoffMin) {
                writeElutubaModeIfNeeded(false);
                store.updateControlState(todayStr, active.controlStartHomeApplied(), cutoffMin, true, curMin);
                this.nextControlRetryAfter = null;
                LOG.info("Heating finetune Control mode armed: cutoff "
                        + ScheduleAreaCalculator.formatMinuteOfDay(cutoffMin)
                        + " already reached, set Elutuba Away at "
                        + ScheduleAreaCalculator.formatMinuteOfDay(curMin));
            } else {
                writeElutubaModeIfNeeded(true);
                store.updateControlState(todayStr, true, cutoffMin, false, null);
                this.nextControlRetryAfter = null;
                LOG.info("Heating finetune Control mode armed: Elutuba Home, scheduled Away at "
                        + ScheduleAreaCalculator.formatMinuteOfDay(cutoffMin));
            }
        } finally {
            controlLock.unlock();
        }
    }

    private void disarmControlModeAndRestoreHome() throws IOException {
        controlLock.lock();
        try {
            writeElutubaModeIfNeeded(true);
            this.nextControlRetryAfter = null;
            HeatingFinetuneStore.ActiveDayState active = store.activeDay();
            if (active != null && active.controlCutoffMin() != null) {
                // Clear pending cutoff trigger while retaining executed cutoff metadata so the
                // 22:59 evening snapshot still computes the true heated area.
                store.updateControlState(
                        active.date(),
                        active.controlStartHomeApplied(),
                        null,
                        active.controlCutoffTriggered(),
                        active.controlCutoffExecutedMin());
            }
            LOG.info("Heating finetune switched to Observe mode: restored Elutuba Home");
        } finally {
            controlLock.unlock();
        }
    }

    private void restoreElutubaHomeOnManualDisable() throws IOException {
        controlLock.lock();
        try {
            HeatingFinetuneStore.ActiveDayState active = store.activeDay();
            if (active != null && active.controlCutoffTriggered()) {
                writeElutubaModeIfNeeded(true);
                LOG.info("Heating finetune disabled after Control mode cutoff: restored Elutuba Home");
            }
        } finally {
            controlLock.unlock();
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

    private void recomputeCurrentPredictionForTarget(double newTargetTempC) {
        controlLock.lock();
        try {
            if (!this.enabled) {
                return;
            }
            HeatingFinetuneStore.ActiveDayState active = store.activeDay();
            HeatingFinetuneStore.PredictionState curPred = store.prediction();
            if (active == null || curPred == null || active.tStartElutuba() == null
                    || active.forecastOutTempC() == null || active.forecastOutRhPct() == null
                    || active.forecastSolarSouthKwh() == null) {
                return;
            }
            LocalDate date = LocalDate.parse(active.date());
            List<BaosRestClient.BaosTimer> timers = safeTimers();
            Double elSp = GaValueState.doubleVal(states, GroupAddressRegistry.GA_ELUTUBA_SETPOINT);
            ScheduleAreaCalculator.ElutubaSchedule elSched =
                    ScheduleAreaCalculator.analyzeElutubaSchedule(timers, date.getDayOfWeek(), elSp);
            double otherArea = active.otherArea() != null
                    ? active.otherArea()
                    : ScheduleAreaCalculator.computeOtherRoomsArea(
                            timers, date.getDayOfWeek(), states,
                            active.tStartVannituba(), active.tStartMagamistuba());

            double offset = store.valloxOffsetC();
            double calibratedOut = active.forecastOutTempC() + offset;
            double inRh = active.inRh530Pct() != null ? active.inRh530Pct() : DEFAULT_INDOOR_RH_PCT;
            HeatingFinetuneModel.FittedModel model = this.fittedModel;
            double reqArea = model.solveRequiredElutubaArea(newTargetTempC, new HeatingFinetuneModel.Features(
                    active.tStartElutuba(), 0.0, otherArea, calibratedOut,
                    active.forecastOutRhPct(), inRh, active.forecastSolarSouthKwh()));
            int predEndMin = elSched.solveEndMinute(reqArea, active.tStartElutuba());

            HeatingFinetuneStore.PredictionState updatedPred = new HeatingFinetuneStore.PredictionState(
                    active.date(),
                    predEndMin,
                    ScheduleAreaCalculator.formatMinuteOfDay(predEndMin),
                    elSched.currentEndMin(),
                    ScheduleAreaCalculator.formatMinuteOfDay(elSched.currentEndMin()),
                    predEndMin - elSched.currentEndMin(),
                    active.tStartElutuba(),
                    active.forecastOutTempC(),
                    calibratedOut,
                    offset,
                    active.forecastOutRhPct(),
                    inRh,
                    active.forecastSolarSouthKwh(),
                    newTargetTempC,
                    clock.instant().toString()
            );
            store.updatePredictionForActiveDay(
                    active.date(),
                    predEndMin,
                    elSched.currentEndMin(),
                    otherArea,
                    this.controlMode,
                    updatedPred);
        } finally {
            controlLock.unlock();
        }
    }

    private void refitModelFromStore() {
        List<HeatingFinetuneStore.DailyRecord> hist = store.historySnapshot();
        synchronized (modelLock) {
            this.fittedModel = fitModel(hist, null);
            this.excludedDaysCount = countExcluded(hist);
        }
    }

    private static HeatingFinetuneModel.FittedModel fitModel(
            List<HeatingFinetuneStore.DailyRecord> existing,
            HeatingFinetuneStore.@Nullable DailyRecord additional
    ) {
        List<HeatingFinetuneModel.Sample> samples = new ArrayList<>();
        for (HeatingFinetuneStore.DailyRecord rec : existing) {
            if (!rec.excluded()) {
                samples.add(toSample(rec));
            }
        }
        if (additional != null && !additional.excluded()) {
            samples.add(toSample(additional));
        }
        return HeatingFinetuneModel.fit(samples);
    }

    private static HeatingFinetuneModel.Sample toSample(HeatingFinetuneStore.DailyRecord rec) {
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

    private static int countExcluded(List<HeatingFinetuneStore.DailyRecord> records) {
        int count = 0;
        for (HeatingFinetuneStore.DailyRecord rec : records) {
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

    private int resolveLiveScheduledEndMin(HeatingFinetuneStore.PredictionState pred) {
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
        double rounded = round2(raw);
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
        return Math.max(MIN_TARGET_TEMP_C, Math.min(MAX_TARGET_TEMP_C, round2(raw)));
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
