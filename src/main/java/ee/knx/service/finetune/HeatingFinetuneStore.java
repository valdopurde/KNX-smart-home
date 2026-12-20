package ee.knx.service.finetune;

import ee.knx.json.Json;
import ee.knx.json.JsonObject;
import ee.knx.util.AtomicJsonFile;
import ee.knx.util.FlushableStore;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
            @Nullable Integer currentScheduledEndMin
    ) {
        public @Nullable Double valloxOutTempAvg() {
            return valloxOutTempCount > 0 ? valloxOutTempSum / valloxOutTempCount : null;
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

    private final @Nullable Path stateFile;
    private final @Nullable Path historyFile;
    private final boolean enabled;
    private final Object lock = new Object();

    private final List<DailyRecord> history = new ArrayList<>();
    private final List<DailyRecord> pendingHistoryAppends = new ArrayList<>();
    private double valloxOffsetC = 0.0;
    private int valloxOffsetSamples = 0;
    private boolean excludeCurrentDay = false;
    private @Nullable String lastCycleDate = null;
    private @Nullable String lastEveningDate = null;
    private @Nullable ActiveDayState activeDay = null;
    private @Nullable PredictionState prediction = null;

    private boolean stateDirty = false;
    private long revision = 0L;
    private long persistedHistoryRev = 0L;
    private volatile boolean hydrated = false;

    public HeatingFinetuneStore(@Nullable Path stateFile, @Nullable Path historyFile, boolean enabled) {
        this.stateFile = stateFile;
        this.historyFile = historyFile;
        this.enabled = enabled && stateFile != null && historyFile != null;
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
            for (Map<String, @Nullable Object> obj : histRes.objects()) {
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
            Map<String, @Nullable Object> root = stateRes.root();
            if (stateRes.status() == AtomicJsonFile.ReadStatus.OK && root != null) {
                Double off = Json.asDouble(root.get("valloxOffsetC"));
                this.valloxOffsetC = (off != null && Double.isFinite(off)) ? off : 0.0;
                Integer offN = Json.asInt(root.get("valloxOffsetSamples"));
                this.valloxOffsetSamples = (offN != null && offN >= 0) ? offN : 0;
                this.excludeCurrentDay = Boolean.TRUE.equals(Json.asBoolean(root.get("excludeCurrentDay")));
                this.lastCycleDate = cleanOptionalDate(Json.asString(root.get("lastCycleDate")));
                this.lastEveningDate = cleanOptionalDate(Json.asString(root.get("lastEveningDate")));
                this.activeDay = parseActiveDay(Json.asObject(root.get("activeDay")));
                this.prediction = parsePrediction(Json.asObject(root.get("prediction")));
            }
            stateDirty = false;
            persistedHistoryRev = revision;
        }
        hydrated = true;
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
                    activeDay.currentScheduledEndMin()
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
                    activeDay.currentScheduledEndMin()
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
            if (finalizedYesterday != null) {
                history.add(finalizedYesterday);
                pendingHistoryAppends.add(finalizedYesterday);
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
            markDirtyLocked();
        }
    }

    void updatePredictionOnly(@Nullable ActiveDayState updatedActiveDay, @Nullable PredictionState updatedPrediction) {
        synchronized (lock) {
            if (updatedActiveDay != null) {
                this.activeDay = updatedActiveDay;
            }
            this.prediction = updatedPrediction;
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
        if (!enabled || stateFile == null || historyFile == null) {
            return null;
        }
        if (!hydrated) {
            // Ensure we never clobber an unreadable state file
            AtomicJsonFile.ReadResult check = AtomicJsonFile.readObject(stateFile, "heating finetune state");
            if (!check.isSafeToOverwrite()) {
                return null;
            }
            hydrated = true;
        }

        List<DailyRecord> appendsSnap;
        Map<String, Object> stateRoot;
        long revSnap;
        synchronized (lock) {
            if (!stateDirty && pendingHistoryAppends.isEmpty()) {
                return null;
            }
            appendsSnap = pendingHistoryAppends.isEmpty() ? List.of() : List.copyOf(pendingHistoryAppends);
            revSnap = revision;
            stateRoot = new LinkedHashMap<>();
            stateRoot.put("savedAt", Instant.now().toString());
            stateRoot.put("valloxOffsetC", valloxOffsetC);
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
                stateRoot.put("activeDay", activeDay);
            }
            if (prediction != null) {
                stateRoot.put("prediction", prediction);
            }
        }

        List<FileOperation> ops = new ArrayList<>(2);
        if (!appendsSnap.isEmpty()) {
            StringBuilder sb = new StringBuilder(appendsSnap.size() * 320);
            for (DailyRecord rec : appendsSnap) {
                sb.append(Json.stringify(rec)).append('\n');
            }
            ops.add(new FileOperation(historyFile, sb.toString(), WriteMode.APPEND));
        }
        ops.add(new FileOperation(stateFile, Json.stringify(stateRoot), WriteMode.ATOMIC_REPLACE));
        return new PreparedWrite(ops, List.of(), revSnap);
    }

    @Override
    public void markFlushed(long token) {
        synchronized (lock) {
            if (token >= persistedHistoryRev) {
                pendingHistoryAppends.clear();
                persistedHistoryRev = token;
            }
            if (revision == token) {
                stateDirty = false;
            }
        }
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

    private static @Nullable DailyRecord parseDailyRecord(@Nullable Map<String, @Nullable Object> obj) {
        if (obj == null) {
            return null;
        }
        String date = cleanOptionalDate(Json.asString(obj.get("date")));
        Double tStart = Json.asDouble(obj.get("tStartElutuba"));
        Double tEnd = Json.asDouble(obj.get("tEndElutuba"));
        Double target = Json.asDouble(obj.get("targetTempC"));
        Integer endMin = Json.asInt(obj.get("elutubaEndMin"));
        Double elArea = Json.asDouble(obj.get("elutubaArea"));
        Double otherArea = Json.asDouble(obj.get("otherArea"));
        Double usedOut = Json.asDouble(obj.get("usedOutTempC"));
        Double outRh = Json.asDouble(obj.get("outRhPct"));
        Double inRh = Json.asDouble(obj.get("inRh530Pct"));
        Double solar = Json.asDouble(obj.get("solarSouthKwh"));
        if (date == null || tStart == null || tEnd == null || target == null || endMin == null
                || elArea == null || otherArea == null || usedOut == null || outRh == null
                || inRh == null || solar == null) {
            return null;
        }
        Double vxOut = Json.asDouble(obj.get("valloxOutTempC"));
        Double omOut = Json.asDouble(obj.get("openMeteoOutTempC"));
        Double off = Json.asDouble(obj.get("valloxOffsetC"));
        Integer predMin = Json.asInt(obj.get("predictedEndMin"));
        Double predTemp = Json.asDouble(obj.get("predictedEndTempC"));
        boolean excluded = Boolean.TRUE.equals(Json.asBoolean(obj.get("excluded")));
        return new DailyRecord(
                date, tStart, tEnd, target, endMin, elArea, otherArea,
                vxOut, omOut, usedOut, off != null ? off : 0.0,
                outRh, inRh, solar, predMin, predTemp, excluded);
    }

    private static @Nullable ActiveDayState parseActiveDay(@Nullable Map<String, @Nullable Object> obj) {
        if (obj == null || obj.isEmpty()) {
            return null;
        }
        String date = cleanOptionalDate(Json.asString(obj.get("date")));
        if (date == null) {
            return null;
        }
        Double sum = Json.asDouble(obj.get("valloxOutTempSum"));
        Integer cnt = Json.asInt(obj.get("valloxOutTempCount"));
        return new ActiveDayState(
                date,
                Json.asDouble(obj.get("tStartElutuba")),
                Json.asDouble(obj.get("tStartVannituba")),
                Json.asDouble(obj.get("tStartMagamistuba")),
                Json.asDouble(obj.get("inRh530Pct")),
                sum != null && Double.isFinite(sum) ? sum : 0.0,
                cnt != null && cnt > 0 ? cnt : 0,
                Json.asDouble(obj.get("forecastOutTempC")),
                Json.asDouble(obj.get("forecastOutRhPct")),
                Json.asDouble(obj.get("forecastSolarSouthKwh")),
                Json.asDouble(obj.get("tEndElutuba2300")),
                Json.asInt(obj.get("elutubaEndMin")),
                Json.asDouble(obj.get("elutubaArea")),
                Json.asDouble(obj.get("otherArea")),
                Json.asInt(obj.get("predictedEndMin")),
                Json.asDouble(obj.get("predictedEndTempC")),
                Json.asInt(obj.get("currentScheduledEndMin"))
        );
    }

    private static @Nullable PredictionState parsePrediction(@Nullable Map<String, @Nullable Object> obj) {
        if (obj == null || obj.isEmpty()) {
            return null;
        }
        String date = cleanOptionalDate(Json.asString(obj.get("date")));
        Integer predMin = Json.asInt(obj.get("predictedEndMin"));
        Integer curMin = Json.asInt(obj.get("currentScheduledEndMin"));
        Double startTemp = Json.asDouble(obj.get("startTempElutubaC"));
        Double fOut = Json.asDouble(obj.get("forecastOutTempC"));
        Double calOut = Json.asDouble(obj.get("calibratedOutTempC"));
        Double off = Json.asDouble(obj.get("valloxOffsetC"));
        Double fRh = Json.asDouble(obj.get("forecastOutRhPct"));
        Double inRh = Json.asDouble(obj.get("startInRhPct"));
        Double solar = Json.asDouble(obj.get("forecastSolarSouthKwh"));
        Double target = Json.asDouble(obj.get("targetTempC"));
        if (date == null || predMin == null || curMin == null || startTemp == null || fOut == null
                || calOut == null || fRh == null || inRh == null || solar == null || target == null) {
            return null;
        }
        String predTime = Json.asString(obj.get("predictedEndTime"));
        String curTime = Json.asString(obj.get("currentScheduledEndTime"));
        Integer delta = Json.asInt(obj.get("deltaMinutes"));
        String computedAt = Json.asString(obj.get("computedAt"));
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
