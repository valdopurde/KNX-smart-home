package ee.knx.service.finetune;

import ee.knx.json.Json;
import ee.knx.json.JsonMap;
import ee.knx.json.JsonObject;
import ee.knx.util.AtomicJsonFile;
import ee.knx.util.FlushableStore;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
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

    @JsonObject(omitNulls = true)
    public record DailyRecord(
            String date,
            double tStartElutuba,
            double tEndElutuba,
            double targetTempC,
            int elutubaEndMin,
            double elutubaArea,
            double otherArea,
            @Nullable Double valloxOutTempC,
            @Nullable Double openMeteoOutTempC,
            double usedOutTempC,
            double valloxOffsetC,
            double outRhPct,
            double inRh530Pct,
            double solarSouthKwh,
            @Nullable Integer predictedEndMin,
            @Nullable Double predictedEndTempC,
            boolean excluded
    ) {}

    @JsonObject(omitNulls = true)
    public record ActiveDayState(
            String date,
            @Nullable Double tStartElutuba,
            @Nullable Double tStartVannituba,
            @Nullable Double tStartMagamistuba,
            @Nullable Double inRh530Pct,
            double valloxOutTempSum,
            int valloxOutTempCount,
            @Nullable Double forecastOutTempC,
            @Nullable Double forecastOutRhPct,
            @Nullable Double forecastSolarSouthKwh,
            @Nullable Double tEndElutuba2300,
            @Nullable Integer elutubaEndMin,
            @Nullable Double elutubaArea,
            @Nullable Double otherArea,
            @Nullable Integer predictedEndMin,
            @Nullable Double predictedEndTempC,
            @Nullable Integer currentScheduledEndMin,
            boolean controlStartHomeApplied,
            @Nullable Integer controlCutoffMin,
            boolean controlCutoffTriggered,
            @Nullable Integer controlCutoffExecutedMin
    ) {
        public ActiveDayState(
                String date,
                @Nullable Double tStartElutuba,
                @Nullable Double tStartVannituba,
                @Nullable Double tStartMagamistuba,
                @Nullable Double inRh530Pct,
                double valloxOutTempSum,
                int valloxOutTempCount,
                @Nullable Double forecastOutTempC,
                @Nullable Double forecastOutRhPct,
                @Nullable Double forecastSolarSouthKwh,
                @Nullable Double tEndElutuba2300,
                @Nullable Integer elutubaEndMin,
                @Nullable Double elutubaArea,
                @Nullable Double otherArea,
                @Nullable Integer predictedEndMin,
                @Nullable Double predictedEndTempC,
                @Nullable Integer currentScheduledEndMin
        ) {
            this(date, tStartElutuba, tStartVannituba, tStartMagamistuba, inRh530Pct,
                    valloxOutTempSum, valloxOutTempCount, forecastOutTempC, forecastOutRhPct,
                    forecastSolarSouthKwh, tEndElutuba2300, elutubaEndMin, elutubaArea, otherArea,
                    predictedEndMin, predictedEndTempC, currentScheduledEndMin,
                    false, null, false, null);
        }

        public @Nullable Double valloxOutTempAvg() {
            return valloxOutTempCount > 0 ? valloxOutTempSum / valloxOutTempCount : null;
        }

        ActiveDayState withControlState(
                boolean nextStartHomeApplied,
                @Nullable Integer nextCutoffMin,
                boolean nextCutoffTriggered,
                @Nullable Integer nextCutoffExecutedMin
        ) {
            return new ActiveDayState(
                    date, tStartElutuba, tStartVannituba, tStartMagamistuba, inRh530Pct,
                    valloxOutTempSum, valloxOutTempCount, forecastOutTempC, forecastOutRhPct,
                    forecastSolarSouthKwh, tEndElutuba2300, elutubaEndMin, elutubaArea, otherArea,
                    predictedEndMin, predictedEndTempC, currentScheduledEndMin,
                    nextStartHomeApplied, nextCutoffMin, nextCutoffTriggered, nextCutoffExecutedMin);
        }
    }

    @JsonObject(omitNulls = true)
    public record PredictionState(
            String date,
            int predictedEndMin,
            String predictedEndTime,
            int currentScheduledEndMin,
            String currentScheduledEndTime,
            int deltaMinutes,
            double startTempElutubaC,
            double forecastOutTempC,
            double calibratedOutTempC,
            double valloxOffsetC,
            double forecastOutRhPct,
            double startInRhPct,
            double forecastSolarSouthKwh,
            double targetTempC,
            @Nullable String computedAt
    ) {}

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
    private long revision = 0L;
    private volatile boolean hydrated = false;

    public HeatingFinetuneStore(Path stateFile, Path historyFile, boolean enabled) {
        this.stateFile = stateFile;
        this.historyFile = historyFile;
        this.enabled = enabled;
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

        List<DailyRecord> loadedHistory = new ArrayList<>();
        if (histRes.status() == AtomicJsonFile.ReadStatus.OK) {
            for (JsonMap obj : histRes.objects()) {
                DailyRecord rec = parseDailyRecord(obj);
                if (rec != null) {
                    loadedHistory.add(rec);
                }
            }
        }

        synchronized (lock) {
            history.clear();
            history.addAll(loadedHistory);
            pendingHistoryAppends.clear();
            JsonMap root = stateRes.root();
            if (stateRes.status() == AtomicJsonFile.ReadStatus.OK && root != null) {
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

        List<DailyRecord> loadedHistory = new ArrayList<>();
        if (histRes.status() == AtomicJsonFile.ReadStatus.OK) {
            for (JsonMap obj : histRes.objects()) {
                DailyRecord rec = parseDailyRecord(obj);
                if (rec != null) {
                    loadedHistory.add(rec);
                }
            }
        }

        synchronized (lock) {
            if (!loadedHistory.isEmpty()) {
                Set<String> inMemoryDates = new HashSet<>();
                for (DailyRecord rec : history) {
                    inMemoryDates.add(rec.date());
                }
                List<DailyRecord> merged = new ArrayList<>(loadedHistory.size() + history.size());
                for (DailyRecord rec : loadedHistory) {
                    if (!inMemoryDates.contains(rec.date())) {
                        merged.add(rec);
                    }
                }
                merged.addAll(history);
                history.clear();
                history.addAll(merged);
            }
            JsonMap root = stateRes.root();
            if (stateRes.status() == AtomicJsonFile.ReadStatus.OK && root != null) {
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
                if (this.lastCycleDate == null) {
                    this.lastCycleDate = cleanOptionalDate(root.getString("lastCycleDate"));
                }
                if (this.lastEveningDate == null) {
                    this.lastEveningDate = cleanOptionalDate(root.getString("lastEveningDate"));
                }
                if (this.activeDay == null) {
                    this.activeDay = parseActiveDay(root.getObject("activeDay"));
                }
                if (this.prediction == null) {
                    this.prediction = parsePrediction(root.getObject("prediction"));
                }
                if (!this.excludeCurrentDay && Boolean.TRUE.equals(root.getBoolean("excludeCurrentDay"))) {
                    this.excludeCurrentDay = true;
                }
            }
        }
        hydrated = true;
        return true;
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
            activeDay = new ActiveDayState(
                    activeDay.date(),
                    activeDay.tStartElutuba(),
                    activeDay.tStartVannituba(),
                    activeDay.tStartMagamistuba(),
                    activeDay.inRh530Pct(),
                    activeDay.valloxOutTempSum() + outdoorTempC,
                    activeDay.valloxOutTempCount() + 1,
                    activeDay.forecastOutTempC(),
                    activeDay.forecastOutRhPct(),
                    activeDay.forecastSolarSouthKwh(),
                    activeDay.tEndElutuba2300(),
                    activeDay.elutubaEndMin(),
                    activeDay.elutubaArea(),
                    activeDay.otherArea(),
                    activeDay.predictedEndMin(),
                    activeDay.predictedEndTempC(),
                    activeDay.currentScheduledEndMin(),
                    activeDay.controlStartHomeApplied(),
                    activeDay.controlCutoffMin(),
                    activeDay.controlCutoffTriggered(),
                    activeDay.controlCutoffExecutedMin()
            );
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
            activeDay = new ActiveDayState(
                    activeDay.date(),
                    activeDay.tStartElutuba(),
                    activeDay.tStartVannituba(),
                    activeDay.tStartMagamistuba(),
                    activeDay.inRh530Pct(),
                    activeDay.valloxOutTempSum(),
                    activeDay.valloxOutTempCount(),
                    activeDay.forecastOutTempC(),
                    activeDay.forecastOutRhPct(),
                    activeDay.forecastSolarSouthKwh(),
                    tEndElutuba2300,
                    elutubaEndMin,
                    elutubaArea,
                    otherArea,
                    activeDay.predictedEndMin(),
                    activeDay.predictedEndTempC(),
                    activeDay.currentScheduledEndMin(),
                    activeDay.controlStartHomeApplied(),
                    activeDay.controlCutoffMin(),
                    activeDay.controlCutoffTriggered(),
                    activeDay.controlCutoffExecutedMin()
            );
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
            if (finalizedYesterday != null) {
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
            Integer nextCutoffMin = activeDay.controlCutoffMin();
            if (updateControlCutoff && !activeDay.controlCutoffTriggered()) {
                nextCutoffMin = predictedEndMin;
            }
            this.activeDay = new ActiveDayState(
                    activeDay.date(),
                    activeDay.tStartElutuba(),
                    activeDay.tStartVannituba(),
                    activeDay.tStartMagamistuba(),
                    activeDay.inRh530Pct(),
                    activeDay.valloxOutTempSum(),
                    activeDay.valloxOutTempCount(),
                    activeDay.forecastOutTempC(),
                    activeDay.forecastOutRhPct(),
                    activeDay.forecastSolarSouthKwh(),
                    activeDay.tEndElutuba2300(),
                    activeDay.elutubaEndMin(),
                    activeDay.elutubaArea(),
                    otherArea,
                    predictedEndMin,
                    activeDay.predictedEndTempC(),
                    currentScheduledEndMin,
                    activeDay.controlStartHomeApplied(),
                    nextCutoffMin,
                    activeDay.controlCutoffTriggered(),
                    activeDay.controlCutoffExecutedMin()
            );
            this.prediction = updatedPrediction;
            markDirtyLocked();
            return true;
        }
    }

    void updateControlState(
            String date,
            boolean startHomeApplied,
            @Nullable Integer cutoffMin,
            boolean cutoffTriggered,
            @Nullable Integer cutoffExecutedMin
    ) {
        synchronized (lock) {
            if (activeDay == null || !date.equals(activeDay.date())) {
                return;
            }
            activeDay = activeDay.withControlState(
                    startHomeApplied, cutoffMin, cutoffTriggered, cutoffExecutedMin);
            markDirtyLocked();
        }
    }

    void setExcludeCurrentDay(boolean excluded) {
        synchronized (lock) {
            if (this.excludeCurrentDay == excluded) {
                return;
            }
            this.excludeCurrentDay = excluded;
            markDirtyLocked();
        }
    }

    /**
     * Atomically marks {@code expectedDate} excluded only while it is the active, unfinished
     * thermal day ({@code tEndElutuba2300 == null}). Prevents overnight events (22:59–05:29) from
     * retroactively excluding an already-completed previous day.
     */
    boolean markActiveDayExcluded(String expectedDate) {
        synchronized (lock) {
            if (excludeCurrentDay
                    || activeDay == null
                    || activeDay.tEndElutuba2300() != null
                    || !expectedDate.equals(activeDay.date())) {
                return false;
            }
            this.excludeCurrentDay = true;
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
            if (this.activeDay != null && this.activeDay.tEndElutuba2300() == null) {
                this.activeDay = null;
                changed = true;
                if (this.excludeCurrentDay) {
                    this.excludeCurrentDay = false;
                }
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
                stateRoot.put("activeDay", roundForDisk(activeDay));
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

    private static ActiveDayState roundForDisk(ActiveDayState a) {
        return new ActiveDayState(
                a.date(),
                round4(a.tStartElutuba()),
                round4(a.tStartVannituba()),
                round4(a.tStartMagamistuba()),
                round4(a.inRh530Pct()),
                round4(a.valloxOutTempSum()),
                a.valloxOutTempCount(),
                round4(a.forecastOutTempC()),
                round4(a.forecastOutRhPct()),
                round4(a.forecastSolarSouthKwh()),
                round4(a.tEndElutuba2300()),
                a.elutubaEndMin(),
                round4(a.elutubaArea()),
                round4(a.otherArea()),
                a.predictedEndMin(),
                round4(a.predictedEndTempC()),
                a.currentScheduledEndMin(),
                a.controlStartHomeApplied(),
                a.controlCutoffMin(),
                a.controlCutoffTriggered(),
                a.controlCutoffExecutedMin()
        );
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
        if (date == null) {
            return null;
        }
        Double sum = obj.getDouble("valloxOutTempSum");
        Integer cnt = obj.getInt("valloxOutTempCount");
        return new ActiveDayState(
                date,
                obj.getDouble("tStartElutuba"),
                obj.getDouble("tStartVannituba"),
                obj.getDouble("tStartMagamistuba"),
                obj.getDouble("inRh530Pct"),
                sum != null && Double.isFinite(sum) ? sum : 0.0,
                cnt != null && cnt > 0 ? cnt : 0,
                obj.getDouble("forecastOutTempC"),
                obj.getDouble("forecastOutRhPct"),
                obj.getDouble("forecastSolarSouthKwh"),
                obj.getDouble("tEndElutuba2300"),
                obj.getInt("elutubaEndMin"),
                obj.getDouble("elutubaArea"),
                obj.getDouble("otherArea"),
                obj.getInt("predictedEndMin"),
                obj.getDouble("predictedEndTempC"),
                obj.getInt("currentScheduledEndMin"),
                Boolean.TRUE.equals(obj.getBoolean("controlStartHomeApplied")),
                obj.getInt("controlCutoffMin"),
                Boolean.TRUE.equals(obj.getBoolean("controlCutoffTriggered")),
                obj.getInt("controlCutoffExecutedMin")
        );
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
