package ee.knx.service.finetune;

import ee.knx.json.Json;
import ee.knx.json.JsonMap;
import ee.knx.service.finetune.HeatingFinetuneModels.ActiveDayState;
import ee.knx.service.finetune.HeatingFinetuneModels.ControlDayState;
import ee.knx.service.finetune.HeatingFinetuneModels.DailyRecord;
import ee.knx.service.finetune.HeatingFinetuneModels.DayPlan;
import ee.knx.service.finetune.HeatingFinetuneModels.EveningSnapshot;
import ee.knx.service.finetune.HeatingFinetuneModels.ForecastSnapshot;
import ee.knx.service.finetune.HeatingFinetuneModels.MorningReadings;
import ee.knx.service.finetune.HeatingFinetuneModels.PredictionState;
import ee.knx.service.finetune.HeatingFinetuneModels.ValloxOutdoorAccumulator;
import ee.knx.util.AtomicJsonFile;
import ee.knx.util.FlushableStore;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Crash-safe persistence store for the Heating Finetuning Engine:
 * <ul>
 *   <li>{@code knx-finetune-history.jsonl}: append-only daily training records (~350 bytes/day).</li>
 *   <li>{@code knx-finetune-state.json}: fixed-size (~1.5 KB) atomic snapshot of intraday state,
 *       rolling Vallox↔Open-Meteo offset, exclude-today flag, and latest prediction.</li>
 * </ul>
 *
 * <p>All disk writes are performed centrally by {@link ee.knx.service.PeriodicDiskFlusher};
 * intraday Vallox temperature averaging stays strictly in memory without marking the store dirty
 * until milestone transitions (05:30 daily cycle, 23:00 evening snapshot, or explicit user
 * actions).
 */
public final class HeatingFinetuneStore implements FlushableStore {

    private record PendingHistoryAppend(long revision, DailyRecord record) {}

    private final Path stateFile;
    private final Path historyFile;
    private final boolean enabled;
    private final Object lock = new Object();

    private final List<DailyRecord> history = new ArrayList<>();
    private final List<PendingHistoryAppend> pendingHistoryAppends = new ArrayList<>();
    private double valloxOffsetC = 0.0;
    private int valloxOffsetSamples = 0;
    private boolean excludeCurrentDay = false;
    private @Nullable String lastCycleDate = null;
    private @Nullable String lastEveningDate = null;
    private @Nullable ActiveDayState activeDay = null;
    private @Nullable PredictionState prediction = null;

    private boolean stateDirty = false;
    private boolean historyNeedsLeadingNewline = false;
    private boolean pendingHistoryNewlineHealed = false;
    private boolean disabledBeforeHydration = false;
    private boolean cycleCommittedBeforeHydration = false;
    private boolean excludeCurrentDayTouched = false;
    private long revision = 0L;
    private volatile boolean hydrated = false;
    private volatile Runnable onHistoryHydrated = () -> {};

    public HeatingFinetuneStore(Path stateFile, Path historyFile, boolean enabled) {
        this.stateFile = stateFile;
        this.historyFile = historyFile;
        this.enabled = enabled;
    }

    void setOnHistoryHydrated(Runnable onHistoryHydrated) {
        this.onHistoryHydrated = onHistoryHydrated;
    }

    public void loadFromDisk() {
        if (!enabled) {
            return;
        }
        AtomicJsonFile.ReadLinesResult histRes = AtomicJsonFile.readJsonLines(historyFile, "heating finetune history");
        AtomicJsonFile.ReadResult stateRes = AtomicJsonFile.readObject(stateFile, "heating finetune state");
        if (!histRes.isReadable() || !stateRes.isSafeToOverwrite()) {
            return;
        }

        List<DailyRecord> loadedHistory = parseHistoryLines(histRes);

        synchronized (lock) {
            history.clear();
            history.addAll(loadedHistory);
            pendingHistoryAppends.clear();
            historyNeedsLeadingNewline = histRes.missingTrailingNewline();
            pendingHistoryNewlineHealed = false;
            disabledBeforeHydration = false;
            cycleCommittedBeforeHydration = false;
            excludeCurrentDayTouched = false;
            if (stateRes instanceof AtomicJsonFile.ReadResult.Ok(JsonMap root)) {
                Double off = root.getDouble("valloxOffsetC");
                this.valloxOffsetC = (off != null && Double.isFinite(off)) ? off : 0.0;
                Integer offN = root.getInt("valloxOffsetSamples");
                this.valloxOffsetSamples = (offN != null && offN >= 0) ? offN : 0;
                this.excludeCurrentDay = Boolean.TRUE.equals(root.getBoolean("excludeCurrentDay"));
                this.lastCycleDate = cleanOptionalDate(root.getString("lastCycleDate"));
                this.lastEveningDate = cleanOptionalDate(root.getString("lastEveningDate"));
                this.activeDay = parseActiveDay(root.getObject("activeDay"));
                this.prediction = parsePrediction(root.getObject("prediction"));
            }
            stateDirty = false;
        }
        hydrated = true;
    }

    private boolean ensureHydratedForWrite() {
        if (hydrated) {
            return true;
        }
        AtomicJsonFile.ReadLinesResult histRes = AtomicJsonFile.readJsonLines(historyFile, "heating finetune history");
        AtomicJsonFile.ReadResult stateRes = AtomicJsonFile.readObject(stateFile, "heating finetune state");
        if (!histRes.isReadable() || !stateRes.isSafeToOverwrite()) {
            return false;
        }

        List<DailyRecord> loadedHistory = parseHistoryLines(histRes);

        boolean historyAdded = false;
        synchronized (lock) {
            if (histRes.missingTrailingNewline()) {
                this.historyNeedsLeadingNewline = true;
            }
            if (!loadedHistory.isEmpty()) {
                Set<String> inMemoryDates = new HashSet<>();
                for (DailyRecord rec : history) {
                    inMemoryDates.add(rec.date());
                }
                Set<String> diskDates = new HashSet<>();
                List<DailyRecord> merged = new ArrayList<>(loadedHistory.size() + history.size());
                for (DailyRecord rec : loadedHistory) {
                    diskDates.add(rec.date());
                    if (!inMemoryDates.contains(rec.date())) {
                        merged.add(rec);
                        historyAdded = true;
                    }
                }
                merged.addAll(history);
                history.clear();
                history.addAll(merged);
                pendingHistoryAppends.removeIf(item -> diskDates.contains(item.record().date()));
            }
            if (stateRes instanceof AtomicJsonFile.ReadResult.Ok(JsonMap root)) {
                mergeDiskStateBeforeHydrationLocked(root);
            }
            disabledBeforeHydration = false;
            cycleCommittedBeforeHydration = false;
            excludeCurrentDayTouched = false;
        }
        hydrated = true;
        if (historyAdded) {
            onHistoryHydrated.run();
        }
        return true;
    }

    private void mergeDiskStateBeforeHydrationLocked(JsonMap root) {
        if (this.valloxOffsetSamples == 0) {
            Double off = root.getDouble("valloxOffsetC");
            Integer offN = root.getInt("valloxOffsetSamples");
            if (off != null && Double.isFinite(off)) {
                this.valloxOffsetC = off;
            }
            if (offN != null && offN >= 0) {
                this.valloxOffsetSamples = offN;
            }
        }
        if (this.lastEveningDate == null) {
            this.lastEveningDate = cleanOptionalDate(root.getString("lastEveningDate"));
        }
        if (cycleCommittedBeforeHydration) {
            return;
        }
        if (this.lastCycleDate == null) {
            this.lastCycleDate = cleanOptionalDate(root.getString("lastCycleDate"));
        }
        boolean preservedFinishedActiveDay = false;
        if (this.activeDay == null) {
            ActiveDayState diskActive = parseActiveDay(root.getObject("activeDay"));
            if (diskActive != null && (!disabledBeforeHydration || diskActive.isFinished())) {
                this.activeDay = diskActive;
                preservedFinishedActiveDay = diskActive.isFinished();
            }
        }
        if (this.prediction == null && !disabledBeforeHydration) {
            this.prediction = parsePrediction(root.getObject("prediction"));
        }
        if (!excludeCurrentDayTouched && (!disabledBeforeHydration || preservedFinishedActiveDay)
                && !this.excludeCurrentDay && Boolean.TRUE.equals(root.getBoolean("excludeCurrentDay"))) {
            this.excludeCurrentDay = true;
        }
    }

    List<DailyRecord> historySnapshot() {
        synchronized (lock) {
            return List.copyOf(history);
        }
    }

    double valloxOffsetC() {
        synchronized (lock) {
            return valloxOffsetC;
        }
    }

    int valloxOffsetSamples() {
        synchronized (lock) {
            return valloxOffsetSamples;
        }
    }

    boolean isExcludeCurrentDay() {
        synchronized (lock) {
            return excludeCurrentDay;
        }
    }

    @Nullable String lastCycleDate() {
        synchronized (lock) {
            return lastCycleDate;
        }
    }

    @Nullable String lastEveningDate() {
        synchronized (lock) {
            return lastEveningDate;
        }
    }

    @Nullable ActiveDayState activeDay() {
        synchronized (lock) {
            return activeDay;
        }
    }

    @Nullable PredictionState prediction() {
        synchronized (lock) {
            return prediction;
        }
    }

    /**
     * Accumulates a 1-minute Vallox outdoor temperature reading in memory only (does NOT mark the
     * store dirty so the Pi SD card is not rewritten every 10 minutes).
     */
    void accumulateValloxOutdoorTemp(String expectedDate, double outdoorTempC) {
        if (!Double.isFinite(outdoorTempC) || expectedDate == null) {
            return;
        }
        synchronized (lock) {
            if (activeDay == null || !expectedDate.equals(activeDay.date())) {
                return;
            }
            activeDay = activeDay.withValloxOutdoor(activeDay.valloxOutdoor().add(outdoorTempC));
        }
    }

    void recordEveningSnapshot(
            String date,
            double tEndElutuba2300,
            int elutubaEndMin,
            double elutubaArea,
            double otherArea
    ) {
        synchronized (lock) {
            if (activeDay == null || !date.equals(activeDay.date())) {
                lastEveningDate = date;
                return;
            }
            activeDay = activeDay.withEvening(new EveningSnapshot(
                    tEndElutuba2300, elutubaEndMin, elutubaArea, otherArea));
            lastEveningDate = date;
            markDirtyLocked();
        }
    }

    void commitDailyCycle(
            @Nullable DailyRecord finalizedYesterday,
            @Nullable Double nextValloxOffsetC,
            @Nullable Integer nextValloxOffsetSamples,
            @Nullable String todayDate,
            @Nullable ActiveDayState nextActiveDay,
            @Nullable PredictionState nextPrediction
    ) {
        synchronized (lock) {
            markDirtyLocked();
            if (finalizedYesterday != null && !hasHistoryRecordLocked(finalizedYesterday.date())) {
                history.add(finalizedYesterday);
                if (enabled) {
                    pendingHistoryAppends.add(new PendingHistoryAppend(revision, finalizedYesterday));
                }
            }
            if (nextValloxOffsetC != null && Double.isFinite(nextValloxOffsetC)) {
                this.valloxOffsetC = nextValloxOffsetC;
            }
            if (nextValloxOffsetSamples != null && nextValloxOffsetSamples >= 0) {
                this.valloxOffsetSamples = nextValloxOffsetSamples;
            }
            this.excludeCurrentDay = false;
            this.lastCycleDate = todayDate;
            this.activeDay = nextActiveDay;
            this.prediction = nextPrediction;
            if (!hydrated) {
                this.cycleCommittedBeforeHydration = true;
                this.disabledBeforeHydration = false;
                this.excludeCurrentDayTouched = true;
            }
        }
    }

    /**
     * Atomically patches prediction fields onto the live {@code activeDay} for {@code expectedDate}
     * without clobbering concurrent Vallox outdoor-temperature accumulation, evening snapshot
     * fields, or Control Mode cutoff execution state.
     */
    boolean updatePredictionForActiveDay(
            String expectedDate,
            int predictedEndMin,
            int currentScheduledEndMin,
            double otherArea,
            boolean updateControlCutoff,
            PredictionState updatedPrediction
    ) {
        synchronized (lock) {
            if (activeDay == null || !expectedDate.equals(activeDay.date())) {
                return false;
            }
            ControlDayState curControl = activeDay.control();
            Integer nextCutoffMin = curControl.cutoffMin();
            if (updateControlCutoff && !curControl.cutoffTriggered()) {
                nextCutoffMin = predictedEndMin;
            }
            DayPlan curPlan = activeDay.plan();
            DayPlan nextPlan = new DayPlan(
                    predictedEndMin,
                    curPlan.predictedEndTempC(),
                    currentScheduledEndMin,
                    curPlan.scheduledElutubaArea(),
                    otherArea
            );
            ControlDayState nextControl = new ControlDayState(
                    curControl.startHomeApplied(),
                    nextCutoffMin,
                    curControl.cutoffExecutedMin()
            );
            this.activeDay = activeDay.withPlanAndControl(nextPlan, nextControl);
            this.prediction = updatedPrediction;
            markDirtyLocked();
            return true;
        }
    }

    void updateControlState(String date, ControlDayState nextControl) {
        synchronized (lock) {
            if (activeDay == null || !date.equals(activeDay.date())) {
                return;
            }
            activeDay = activeDay.withControl(nextControl);
            markDirtyLocked();
        }
    }

    void setExcludeCurrentDay(boolean excluded) {
        synchronized (lock) {
            if (this.excludeCurrentDay == excluded && hydrated) {
                return;
            }
            this.excludeCurrentDay = excluded;
            if (!hydrated) {
                this.excludeCurrentDayTouched = true;
            }
            markDirtyLocked();
        }
    }

    /**
     * Atomically marks {@code expectedDate} excluded only while it is the active, unfinished
     * thermal day ({@code !activeDay.isFinished()}). Prevents overnight events (22:59–05:29) from
     * retroactively excluding an already-completed previous day.
     */
    boolean markActiveDayExcluded(String expectedDate) {
        synchronized (lock) {
            if (excludeCurrentDay
                    || activeDay == null
                    || activeDay.isFinished()
                    || !expectedDate.equals(activeDay.date())) {
                return false;
            }
            this.excludeCurrentDay = true;
            if (!hydrated) {
                this.excludeCurrentDayTouched = true;
            }
            markDirtyLocked();
            return true;
        }
    }

    /**
     * Clears any stale prediction readout (so re-enabling shows "Waiting for 05:30 cycle") and
     * discards an unfinished intraday {@code activeDay} so mid-day disables (e.g. Vacation Mode)
     * cannot later record a partial AWAY day at 23:00. A completed 23:00 snapshot is preserved so
     * a full normal day finished right before disabling is not lost.
     */
    void onDisabled() {
        synchronized (lock) {
            boolean changed = false;
            if (this.prediction != null) {
                this.prediction = null;
                changed = true;
            }
            if (this.activeDay != null && !this.activeDay.isFinished()) {
                this.activeDay = null;
                changed = true;
                if (this.excludeCurrentDay) {
                    this.excludeCurrentDay = false;
                }
            }
            if (enabled && !hydrated) {
                this.disabledBeforeHydration = true;
                changed = true;
            }
            if (changed) {
                markDirtyLocked();
            }
        }
    }

    private void markDirtyLocked() {
        revision++;
        if (enabled) {
            stateDirty = true;
        }
    }

    @Override
    public boolean isDirty() {
        if (!enabled) {
            return false;
        }
        synchronized (lock) {
            return stateDirty || !pendingHistoryAppends.isEmpty();
        }
    }

    @Override
    public @Nullable PreparedWrite prepareWrite() {
        if (!enabled) {
            return null;
        }
        synchronized (lock) {
            if (!stateDirty && pendingHistoryAppends.isEmpty()) {
                return null;
            }
        }
        if (!ensureHydratedForWrite()) {
            return null;
        }

        List<DailyRecord> appendsSnap;
        JsonMap stateRoot;
        long revSnap;
        boolean prependNewline;
        synchronized (lock) {
            if (!stateDirty && pendingHistoryAppends.isEmpty()) {
                return null;
            }
            revSnap = revision;
            if (pendingHistoryAppends.isEmpty()) {
                appendsSnap = List.of();
                prependNewline = false;
                pendingHistoryNewlineHealed = false;
            } else {
                List<DailyRecord> copy = new ArrayList<>(pendingHistoryAppends.size());
                for (PendingHistoryAppend item : pendingHistoryAppends) {
                    if (item.revision() <= revSnap) {
                        copy.add(item.record());
                    }
                }
                appendsSnap = copy;
                prependNewline = historyNeedsLeadingNewline && !copy.isEmpty();
                pendingHistoryNewlineHealed = prependNewline;
            }
            stateRoot = new JsonMap();
            stateRoot.put("savedAt", Instant.now().toString());
            stateRoot.put("valloxOffsetC", round4(valloxOffsetC));
            stateRoot.put("valloxOffsetSamples", valloxOffsetSamples);
            if (excludeCurrentDay) {
                stateRoot.put("excludeCurrentDay", true);
            }
            if (lastCycleDate != null) {
                stateRoot.put("lastCycleDate", lastCycleDate);
            }
            if (lastEveningDate != null) {
                stateRoot.put("lastEveningDate", lastEveningDate);
            }
            if (activeDay != null) {
                stateRoot.put("activeDay", serializeActiveDay(activeDay));
            }
            if (prediction != null) {
                stateRoot.put("prediction", roundForDisk(prediction));
            }
        }

        List<FileOperation> ops = new ArrayList<>(2);
        if (!appendsSnap.isEmpty()) {
            StringBuilder sb = new StringBuilder(appendsSnap.size() * 320);
            if (prependNewline) {
                sb.append('\n');
            }
            for (DailyRecord rec : appendsSnap) {
                sb.append(Json.stringify(roundForDisk(rec))).append('\n');
            }
            ops.add(new FileOperation(historyFile, sb.toString(), WriteMode.APPEND));
        }
        ops.add(new FileOperation(stateFile, Json.stringify(stateRoot), WriteMode.ATOMIC_REPLACE));
        return new PreparedWrite(ops, List.of(), revSnap);
    }

    @Override
    public void markAppendSucceeded(Path file, long token) {
        if (historyFile.equals(file)) {
            synchronized (lock) {
                pendingHistoryAppends.removeIf(item -> item.revision() <= token);
                if (pendingHistoryNewlineHealed) {
                    historyNeedsLeadingNewline = false;
                    pendingHistoryNewlineHealed = false;
                }
            }
        }
    }

    @Override
    public void markAppendFailed(Path file) {
        if (historyFile.equals(file)) {
            synchronized (lock) {
                historyNeedsLeadingNewline = true;
            }
        }
    }

    @Override
    public void markFlushed(long token) {
        synchronized (lock) {
            pendingHistoryAppends.removeIf(item -> item.revision() <= token);
            if (pendingHistoryNewlineHealed) {
                historyNeedsLeadingNewline = false;
                pendingHistoryNewlineHealed = false;
            }
            if (revision == token) {
                stateDirty = false;
            }
        }
    }

    private boolean hasHistoryRecordLocked(String date) {
        for (DailyRecord rec : history) {
            if (date.equals(rec.date())) {
                return true;
            }
        }
        return false;
    }

    private static List<DailyRecord> parseHistoryLines(AtomicJsonFile.ReadLinesResult histRes) {
        if (histRes.status() != AtomicJsonFile.ReadStatus.OK) {
            return List.of();
        }
        Map<String, DailyRecord> byDate = new LinkedHashMap<>();
        for (JsonMap obj : histRes.objects()) {
            DailyRecord rec = parseDailyRecord(obj);
            if (rec != null) {
                byDate.put(rec.date(), rec);
            }
        }
        return List.copyOf(byDate.values());
    }

    private static double round4(double v) {
        return Double.isFinite(v) ? Math.round(v * 10_000.0) / 10_000.0 : v;
    }

    private static @Nullable Double round4(@Nullable Double v) {
        if (v == null || !Double.isFinite(v)) {
            return v;
        }
        return Double.valueOf(Math.round(v * 10_000.0) / 10_000.0);
    }

    private static DailyRecord roundForDisk(DailyRecord r) {
        return new DailyRecord(
                r.date(),
                round4(r.tStartElutuba()),
                round4(r.tEndElutuba()),
                round4(r.targetTempC()),
                r.elutubaEndMin(),
                round4(r.elutubaArea()),
                round4(r.otherArea()),
                round4(r.valloxOutTempC()),
                round4(r.openMeteoOutTempC()),
                round4(r.usedOutTempC()),
                round4(r.valloxOffsetC()),
                round4(r.outRhPct()),
                round4(r.inRh530Pct()),
                round4(r.solarSouthKwh()),
                r.predictedEndMin(),
                round4(r.predictedEndTempC()),
                r.excluded()
        );
    }

    private static JsonMap serializeActiveDay(ActiveDayState a) {
        JsonMap m = new JsonMap();
        m.put("date", a.date());
        MorningReadings morning = a.morning();
        m.put("tStartElutuba", round4(morning.tStartElutuba()));
        if (morning.tStartVannituba() != null) {
            m.put("tStartVannituba", round4(morning.tStartVannituba()));
        }
        if (morning.tStartMagamistuba() != null) {
            m.put("tStartMagamistuba", round4(morning.tStartMagamistuba()));
        }
        m.put("inRh530Pct", round4(morning.inRh530Pct()));
        m.put("valloxOutTempSum", round4(a.valloxOutdoor().sum()));
        m.put("valloxOutTempCount", a.valloxOutdoor().count());
        ForecastSnapshot forecast = a.forecast();
        m.put("forecastOutTempC", round4(forecast.outTempC()));
        m.put("forecastOutRhPct", round4(forecast.outRhPct()));
        m.put("forecastSolarSouthKwh", round4(forecast.solarSouthKwh()));
        DayPlan plan = a.plan();
        EveningSnapshot evening = a.evening();
        if (evening != null) {
            m.put("tEndElutuba2300", round4(evening.tEndElutuba2300()));
            m.put("elutubaEndMin", evening.elutubaEndMin());
            m.put("elutubaArea", round4(evening.elutubaArea()));
            m.put("otherArea", round4(evening.otherArea()));
        } else {
            m.put("elutubaEndMin", plan.currentScheduledEndMin());
            m.put("elutubaArea", round4(plan.scheduledElutubaArea()));
            m.put("otherArea", round4(plan.otherArea()));
        }
        m.put("predictedEndMin", plan.predictedEndMin());
        m.put("predictedEndTempC", round4(plan.predictedEndTempC()));
        m.put("currentScheduledEndMin", plan.currentScheduledEndMin());
        ControlDayState control = a.control();
        m.put("controlStartHomeApplied", control.startHomeApplied());
        if (control.cutoffMin() != null) {
            m.put("controlCutoffMin", control.cutoffMin());
        }
        m.put("controlCutoffTriggered", control.cutoffTriggered());
        if (control.cutoffExecutedMin() != null) {
            m.put("controlCutoffExecutedMin", control.cutoffExecutedMin());
        }
        return m;
    }

    private static PredictionState roundForDisk(PredictionState p) {
        return new PredictionState(
                p.date(),
                p.predictedEndMin(),
                p.predictedEndTime(),
                p.currentScheduledEndMin(),
                p.currentScheduledEndTime(),
                p.deltaMinutes(),
                round4(p.startTempElutubaC()),
                round4(p.forecastOutTempC()),
                round4(p.calibratedOutTempC()),
                round4(p.valloxOffsetC()),
                round4(p.forecastOutRhPct()),
                round4(p.startInRhPct()),
                round4(p.forecastSolarSouthKwh()),
                round4(p.targetTempC()),
                p.computedAt()
        );
    }

    private static @Nullable String cleanOptionalDate(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim()).toString();
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static @Nullable DailyRecord parseDailyRecord(@Nullable JsonMap obj) {
        if (obj == null) {
            return null;
        }
        String date = cleanOptionalDate(obj.getString("date"));
        Double tStart = obj.getDouble("tStartElutuba");
        Double tEnd = obj.getDouble("tEndElutuba");
        Double target = obj.getDouble("targetTempC");
        Integer endMin = obj.getInt("elutubaEndMin");
        Double elArea = obj.getDouble("elutubaArea");
        Double otherArea = obj.getDouble("otherArea");
        Double usedOut = obj.getDouble("usedOutTempC");
        Double outRh = obj.getDouble("outRhPct");
        Double inRh = obj.getDouble("inRh530Pct");
        Double solar = obj.getDouble("solarSouthKwh");
        if (date == null || tStart == null || tEnd == null || target == null || endMin == null
                || elArea == null || otherArea == null || usedOut == null || outRh == null
                || inRh == null || solar == null) {
            return null;
        }
        if (!Double.isFinite(tStart) || !Double.isFinite(tEnd) || !Double.isFinite(target)
                || !Double.isFinite(elArea) || !Double.isFinite(otherArea)
                || !Double.isFinite(usedOut) || !Double.isFinite(outRh)
                || !Double.isFinite(inRh) || !Double.isFinite(solar)) {
            return null;
        }
        Double vxOut = finiteOrNull(obj.getDouble("valloxOutTempC"));
        Double omOut = finiteOrNull(obj.getDouble("openMeteoOutTempC"));
        Double off = finiteOrNull(obj.getDouble("valloxOffsetC"));
        Integer predMin = obj.getInt("predictedEndMin");
        Double predTemp = finiteOrNull(obj.getDouble("predictedEndTempC"));
        boolean excluded = Boolean.TRUE.equals(obj.getBoolean("excluded"));
        return new DailyRecord(
                date, tStart, tEnd, target, endMin, elArea, otherArea,
                vxOut, omOut, usedOut, off != null ? off : 0.0,
                outRh, inRh, solar, predMin, predTemp, excluded);
    }

    private static @Nullable Double finiteOrNull(@Nullable Double v) {
        return (v != null && Double.isFinite(v)) ? v : null;
    }

    private static @Nullable ActiveDayState parseActiveDay(@Nullable JsonMap obj) {
        if (obj == null || obj.isEmpty()) {
            return null;
        }
        String date = cleanOptionalDate(obj.getString("date"));
        Double tStartEl = finiteOrNull(obj.getDouble("tStartElutuba"));
        Double fOut = finiteOrNull(obj.getDouble("forecastOutTempC"));
        Double fRh = finiteOrNull(obj.getDouble("forecastOutRhPct"));
        Double fSolar = finiteOrNull(obj.getDouble("forecastSolarSouthKwh"));
        Integer predMin = obj.getInt("predictedEndMin");
        Double predTemp = finiteOrNull(obj.getDouble("predictedEndTempC"));
        Integer curSchedMin = obj.getInt("currentScheduledEndMin");
        if (date == null || tStartEl == null || fOut == null || fRh == null || fSolar == null
                || predMin == null || predTemp == null || curSchedMin == null) {
            return null;
        }
        Double inRh = finiteOrNull(obj.getDouble("inRh530Pct"));
        MorningReadings morning = new MorningReadings(
                tStartEl,
                finiteOrNull(obj.getDouble("tStartVannituba")),
                finiteOrNull(obj.getDouble("tStartMagamistuba")),
                inRh != null ? inRh : HeatingFinetuneService.DEFAULT_INDOOR_RH_PCT
        );
        Double sum = finiteOrNull(obj.getDouble("valloxOutTempSum"));
        Integer cnt = obj.getInt("valloxOutTempCount");
        ValloxOutdoorAccumulator valloxOutdoor = (sum != null && cnt != null && cnt > 0)
                ? new ValloxOutdoorAccumulator(sum, cnt)
                : ValloxOutdoorAccumulator.EMPTY;
        ForecastSnapshot forecast = new ForecastSnapshot(fOut, fRh, fSolar);
        Double elArea = finiteOrNull(obj.getDouble("elutubaArea"));
        Double otherArea = finiteOrNull(obj.getDouble("otherArea"));
        DayPlan plan = new DayPlan(
                predMin,
                predTemp,
                curSchedMin,
                elArea != null ? elArea : 0.0,
                otherArea != null ? otherArea : 0.0
        );
        Double tEnd = finiteOrNull(obj.getDouble("tEndElutuba2300"));
        Integer endMin = obj.getInt("elutubaEndMin");
        EveningSnapshot evening = (tEnd != null && endMin != null && elArea != null && otherArea != null)
                ? new EveningSnapshot(tEnd, endMin, elArea, otherArea)
                : null;
        Integer cutoffMin = obj.getInt("controlCutoffMin");
        Integer cutoffExecMin = obj.getInt("controlCutoffExecutedMin");
        if (cutoffExecMin == null && Boolean.TRUE.equals(obj.getBoolean("controlCutoffTriggered"))) {
            cutoffExecMin = cutoffMin;
        }
        ControlDayState control = new ControlDayState(
                Boolean.TRUE.equals(obj.getBoolean("controlStartHomeApplied")),
                cutoffMin,
                cutoffExecMin
        );
        return new ActiveDayState(date, morning, valloxOutdoor, forecast, plan, evening, control);
    }

    private static @Nullable PredictionState parsePrediction(@Nullable JsonMap obj) {
        if (obj == null || obj.isEmpty()) {
            return null;
        }
        String date = cleanOptionalDate(obj.getString("date"));
        Integer predMin = obj.getInt("predictedEndMin");
        Integer curMin = obj.getInt("currentScheduledEndMin");
        Double startTemp = obj.getDouble("startTempElutubaC");
        Double fOut = obj.getDouble("forecastOutTempC");
        Double calOut = obj.getDouble("calibratedOutTempC");
        Double off = obj.getDouble("valloxOffsetC");
        Double fRh = obj.getDouble("forecastOutRhPct");
        Double inRh = obj.getDouble("startInRhPct");
        Double solar = obj.getDouble("forecastSolarSouthKwh");
        Double target = obj.getDouble("targetTempC");
        if (date == null || predMin == null || curMin == null || startTemp == null || fOut == null
                || calOut == null || fRh == null || inRh == null || solar == null || target == null) {
            return null;
        }
        String predTime = obj.getString("predictedEndTime");
        String curTime = obj.getString("currentScheduledEndTime");
        Integer delta = obj.getInt("deltaMinutes");
        String computedAt = obj.getString("computedAt");
        return new PredictionState(
                date,
                predMin,
                predTime != null ? predTime : ScheduleAreaCalculator.formatMinuteOfDay(predMin),
                curMin,
                curTime != null ? curTime : ScheduleAreaCalculator.formatMinuteOfDay(curMin),
                delta != null ? delta : (predMin - curMin),
                startTemp,
                fOut,
                calOut,
                off != null ? off : 0.0,
                fRh,
                inRh,
                solar,
                target,
                computedAt
        );
    }
}
