package ee.knx.service.history;

import ee.knx.co2.DemoCo2SensorClient;
import ee.knx.json.Json;
import ee.knx.json.JsonObject;
import ee.knx.json.JsonProperty;
import ee.knx.knx.GaValueState;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.util.AtomicJsonFile;
import ee.knx.util.FlushableStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Logs room temperatures, Vallox heat-recovery cell state (Bypass/Cooling vs Heat Recovery),
 * and Vallox post-heater state into an in-memory 7-day rolling buffer (10-minute accuracy)
 * backed by a crash-safe atomic JSON cache file on disk.
 *
 * <ul>
 *   <li>Loads cached entries from disk once on startup; all runtime reads come strictly from memory.</li>
 *   <li>Quantizes timestamps into 10-minute buckets (600s) and retains the previous 7 days.</li>
 *   <li>For Vannituba (Bathroom), logs the higher of the air sensor (5/1/9) and floor sensor (5/1/6).</li>
 *   <li>For Vallox Cell state, logs {@code cellBypass} ({@code true} = Bypass/Cooling, {@code false} = Heat Recovery).</li>
 *   <li>For Vallox Heating, logs {@code valloxHeating} ({@code true} = post-heater active, {@code false} = off).</li>
 *   <li>Serializes disk writes and flushes on bucket rollover or {@link #close()} to avoid SD wear
 *       and concurrent temp-file races.</li>
 * </ul>
 */
public final class RoomTemperatureLogService implements FlushableStore {

    private static final Logger LOG = Logger.getLogger(RoomTemperatureLogService.class.getName());

    public static final long BUCKET_SECONDS = 600L;                            // 10 minutes
    public static final long RETENTION_DAYS = 7L;                              // 7 days
    public static final long RETENTION_SECONDS = RETENTION_DAYS * 24L * 3600L; // 604,800s (1,008 buckets)
    public static final long MAX_FUTURE_SKEW_SECONDS = 3600L;                  // Reject >1h future timestamps
    public static final int MAX_STORED_BUCKETS = (int) ((RETENTION_SECONDS + MAX_FUTURE_SKEW_SECONDS) / BUCKET_SECONDS);

    public record RecordResult(boolean changed, boolean newBucket) {}

    public record Delta(long revision, boolean fullSnapshot, List<TempSample> samples) {}

    private record StoredSample(TempSample sample, long rev) {}

    @JsonObject(omitNulls = true)
    public record TempSample(
            @JsonProperty("ts") long bucketEpochSec,
            Double vannituba,
            Double elutuba,
            Double magamistuba,
            Boolean cellBypass,
            Boolean valloxHeating,
            Integer fanPct,
            Integer co2Ppm
    ) {
        public TempSample(long bucketEpochSec, Double vannituba, Double elutuba, Double magamistuba) {
            this(bucketEpochSec, vannituba, elutuba, magamistuba, null, null, null, null);
        }

        public TempSample(long bucketEpochSec, Double vannituba, Double elutuba, Double magamistuba, Boolean cellBypass) {
            this(bucketEpochSec, vannituba, elutuba, magamistuba, cellBypass, null, null, null);
        }

        public TempSample(
                long bucketEpochSec,
                Double vannituba,
                Double elutuba,
                Double magamistuba,
                Boolean cellBypass,
                Boolean valloxHeating
        ) {
            this(bucketEpochSec, vannituba, elutuba, magamistuba, cellBypass, valloxHeating, null, null);
        }

        public TempSample(
                long bucketEpochSec,
                Double vannituba,
                Double elutuba,
                Double magamistuba,
                Boolean cellBypass,
                Boolean valloxHeating,
                Integer fanPct
        ) {
            this(bucketEpochSec, vannituba, elutuba, magamistuba, cellBypass, valloxHeating, fanPct, null);
        }

        public boolean hasAnyReading() {
            return vannituba != null || elutuba != null || magamistuba != null
                    || cellBypass != null || valloxHeating != null || fanPct != null || co2Ppm != null;
        }
    }

    private final Path file;
    private final boolean diskEnabled;
    private final Object dataLock = new Object();
    private final ReentrantLock ioLock = new ReentrantLock();
    private final NavigableMap<Long, StoredSample> samples = new TreeMap<>();
    private boolean dirty = false;
    private boolean diskHydrated = false;
    private long revision = 0L;
    private long fullReloadRevision = 0L;
    private List<TempSample> cachedRecentSamples = null;

    public RoomTemperatureLogService(Path file, boolean diskEnabled) {
        this.file = file;
        this.diskEnabled = diskEnabled && file != null;
    }

    public static long alignToBucket(long epochSeconds) {
        return Math.floorDiv(epochSeconds, BUCKET_SECONDS) * BUCKET_SECONDS;
    }

    /**
     * Compute Bathroom's logged temperature: the higher of airTemp and floorTemp
     * (or whichever sensor is available if only one has reported).
     */
    public static Double higherBathroomTemp(Double airTemp, Double floorTemp) {
        if (airTemp != null && floorTemp != null) {
            return round1(Math.max(airTemp, floorTemp));
        }
        if (airTemp != null) return round1(airTemp);
        if (floorTemp != null) return round1(floorTemp);
        return null;
    }

    /**
     * Load the 7-day rolling buffer from disk into memory on startup, pruning stale (> 7d) entries.
     */
    public void loadFromDisk() {
        loadFromDisk(Instant.now());
    }

    public void loadFromDisk(Instant now) {
        if (!diskEnabled) {
            return;
        }
        ioLock.lock();
        try {
            hydrateFromDiskLocked(now, false);
        } finally {
            ioLock.unlock();
        }
    }

    private boolean hydrateFromDiskLocked(Instant now, boolean mergeExisting) {
        if (!diskEnabled) {
            return true;
        }
        if (!Files.exists(file)) {
            diskHydrated = true;
            return true;
        }
        String content;
        try {
            content = Files.readString(file, StandardCharsets.UTF_8).trim();
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Could not read room temperature log from " + file + ": " + ex.getMessage());
            return false;
        }
        if (content.isEmpty()) {
            diskHydrated = true;
            return true;
        }
        Map<String, Object> root;
        try {
            root = Json.parseObject(content);
        } catch (IllegalArgumentException ex) {
            LOG.log(Level.WARNING, "Room temperature log " + file + " is corrupt (" + ex.getMessage()
                    + "); backing up before rewrite");
            AtomicJsonFile.backupCorruptFileQuietly(file);
            diskHydrated = true;
            return true;
        }

        List<Object> rawList = Json.asList(root.get("samples"));
        if (rawList == null) {
            diskHydrated = true;
            return true;
        }

        long cutoff = cutoffEpochSec(now);
        long maxAllowed = alignToBucket(now.getEpochSecond()) + MAX_FUTURE_SKEW_SECONDS;
        NavigableMap<Long, TempSample> loaded = new TreeMap<>();
        for (Object item : rawList) {
            try {
                Map<String, Object> m = Json.asObject(item);
                if (m == null) continue;
                Number tsNum = (m.get("ts") instanceof Number n) ? n : Json.asDouble(m.get("ts"));
                if (tsNum == null) continue;
                long bucket = alignToBucket(tsNum.longValue());
                if (bucket < cutoff || bucket > maxAllowed) continue;

                Double van = cleanTemp(Json.asDouble(m.get("vannituba")));
                Double elu = cleanTemp(Json.asDouble(m.get("elutuba")));
                Double mag = cleanTemp(Json.asDouble(m.get("magamistuba")));
                Boolean cellBypass = parseOptionalBoolean(m.get("cellBypass"));
                Boolean valloxHeating = parseOptionalBoolean(m.get("valloxHeating"));
                Integer fanPct = cleanFanPct(parseOptionalNumber(m.get("fanPct")));
                Integer co2Ppm = cleanCo2Ppm(parseOptionalNumber(m.get("co2Ppm")));
                TempSample sample = new TempSample(bucket, van, elu, mag, cellBypass, valloxHeating, fanPct, co2Ppm);
                if (sample.hasAnyReading()) {
                    loaded.put(bucket, sample);
                }
            } catch (RuntimeException ignored) {
                // Skip individual malformed entries rather than aborting load
            }
        }
        while (loaded.size() > MAX_STORED_BUCKETS) {
            loaded.pollFirstEntry();
        }
        synchronized (dataLock) {
            revision++;
            if (!mergeExisting) {
                samples.clear();
                for (Map.Entry<Long, TempSample> entry : loaded.entrySet()) {
                    samples.put(entry.getKey(), new StoredSample(entry.getValue(), revision));
                }
                dirty = false;
            } else {
                for (Map.Entry<Long, TempSample> entry : loaded.entrySet()) {
                    samples.merge(entry.getKey(), new StoredSample(entry.getValue(), revision),
                            (inMem, fromDisk) -> new StoredSample(
                                    mergeBucket(fromDisk.sample(), inMem.sample()), revision));
                }
            }
            fullReloadRevision = revision;
            cachedRecentSamples = null;
        }
        diskHydrated = true;
        LOG.info("Restored " + loaded.size() + " room temperature log sample(s) from " + file);
        return true;
    }

    /**
     * Sample current room temperatures (and optional Vallox cell bypass / heating states) at {@code now}.
     * Returns true if a new 10-minute bucket was added or an existing bucket was updated.
     */
    public boolean recordFromStates(Map<String, GaValueState> states, Instant now) {
        return recordFromStates(states, null, null, now, true).changed();
    }

    public RecordResult recordFromStates(Map<String, GaValueState> states, Instant now, boolean flushNewBucketSync) {
        return recordFromStates(states, null, null, now, flushNewBucketSync);
    }

    public RecordResult recordFromStates(
            Map<String, GaValueState> states, Boolean cellBypass, Instant now, boolean flushNewBucketSync
    ) {
        return recordFromStates(states, cellBypass, null, now, flushNewBucketSync);
    }

    public RecordResult recordFromStates(
            Map<String, GaValueState> states,
            Boolean cellBypass,
            Boolean valloxHeating,
            Instant now,
            boolean flushNewBucketSync
    ) {
        return recordFromStates(states, cellBypass, valloxHeating, null, now, flushNewBucketSync);
    }

    public RecordResult recordFromStates(
            Map<String, GaValueState> states,
            Boolean cellBypass,
            Boolean valloxHeating,
            Integer fanPct,
            Instant now,
            boolean flushNewBucketSync
    ) {
        return recordFromStates(states, cellBypass, valloxHeating, fanPct, null, now, flushNewBucketSync);
    }

    public RecordResult recordFromStates(
            Map<String, GaValueState> states,
            Boolean cellBypass,
            Boolean valloxHeating,
            Integer fanPct,
            Integer co2Ppm,
            Instant now,
            boolean flushNewBucketSync
    ) {
        GroupAddressRegistry.RoomDescriptor bath = GroupAddressRegistry.room(ee.knx.model.RoomId.VANNITUBA);
        GroupAddressRegistry.RoomDescriptor living = GroupAddressRegistry.room(ee.knx.model.RoomId.ELUTUBA);
        GroupAddressRegistry.RoomDescriptor bed = GroupAddressRegistry.room(ee.knx.model.RoomId.MAGAMISTUBA);
        Double bathAir = GaValueState.doubleVal(states, bath.airTempGa());
        Double bathFloor = GaValueState.doubleVal(states, bath.floorTempGa());
        Double vannituba = higherBathroomTemp(bathAir, bathFloor);
        Double elutuba = cleanTemp(GaValueState.doubleVal(states, living.airTempGa()));
        Double magamistuba = cleanTemp(GaValueState.doubleVal(states, bed.airTempGa()));
        return recordSampleInternal(
                now, vannituba, elutuba, magamistuba, cellBypass, valloxHeating, fanPct, co2Ppm, flushNewBucketSync);
    }

    public RecordResult recordCo2(Instant now, Integer co2Ppm, boolean flushNewBucketSync) {
        return recordSampleInternal(now, null, null, null, null, null, null, co2Ppm, flushNewBucketSync);
    }

    public boolean recordSample(Instant now, Double vannituba, Double elutuba, Double magamistuba) {
        return recordSampleInternal(now, vannituba, elutuba, magamistuba, null, null, null, null, true).changed();
    }

    public boolean recordSample(
            Instant now, Double vannituba, Double elutuba, Double magamistuba, Boolean cellBypass
    ) {
        return recordSampleInternal(now, vannituba, elutuba, magamistuba, cellBypass, null, null, null, true).changed();
    }

    public boolean recordSample(
            Instant now,
            Double vannituba,
            Double elutuba,
            Double magamistuba,
            Boolean cellBypass,
            Boolean valloxHeating
    ) {
        return recordSampleInternal(now, vannituba, elutuba, magamistuba, cellBypass, valloxHeating, null, null, true).changed();
    }

    public boolean recordSample(
            Instant now,
            Double vannituba,
            Double elutuba,
            Double magamistuba,
            Boolean cellBypass,
            Boolean valloxHeating,
            Integer fanPct
    ) {
        return recordSampleInternal(now, vannituba, elutuba, magamistuba, cellBypass, valloxHeating, fanPct, null, true).changed();
    }

    public boolean recordSample(
            Instant now,
            Double vannituba,
            Double elutuba,
            Double magamistuba,
            Boolean cellBypass,
            Boolean valloxHeating,
            Integer fanPct,
            Integer co2Ppm
    ) {
        return recordSampleInternal(now, vannituba, elutuba, magamistuba, cellBypass, valloxHeating, fanPct, co2Ppm, true).changed();
    }

    RecordResult recordSampleInternal(
            Instant now,
            Double vannituba,
            Double elutuba,
            Double magamistuba,
            Boolean cellBypass,
            Boolean valloxHeating,
            Integer fanPct,
            boolean flushNewBucketSync
    ) {
        return recordSampleInternal(now, vannituba, elutuba, magamistuba, cellBypass, valloxHeating, fanPct, null, flushNewBucketSync);
    }

    RecordResult recordSampleInternal(
            Instant now,
            Double vannituba,
            Double elutuba,
            Double magamistuba,
            Boolean cellBypass,
            Boolean valloxHeating,
            Integer fanPct,
            Integer co2Ppm,
            boolean flushNewBucketSync
    ) {
        long bucket = alignToBucket(now.getEpochSecond());
        TempSample incoming = new TempSample(
                bucket,
                cleanTemp(vannituba),
                cleanTemp(elutuba),
                cleanTemp(magamistuba),
                cellBypass,
                valloxHeating,
                cleanFanPct(fanPct),
                cleanCo2Ppm(co2Ppm)
        );

        boolean changed;
        boolean newBucket = false;
        synchronized (dataLock) {
            changed = pruneOlderThanLocked(cutoffEpochSec(now));

            if (incoming.hasAnyReading()) {
                StoredSample existingEntry = samples.get(bucket);
                TempSample existing = existingEntry != null ? existingEntry.sample() : null;
                TempSample merged = mergeBucket(existing, incoming);
                if (!Objects.equals(existing, merged)) {
                    if (existing == null) {
                        newBucket = true;
                    }
                    long nextRev = revision + 1;
                    samples.put(bucket, new StoredSample(merged, nextRev));
                    revision = nextRev;
                    changed = true;
                }
            } else if (changed) {
                revision++;
            }

            if (changed) {
                cachedRecentSamples = null;
                if (diskEnabled) {
                    dirty = true;
                }
            }
        }

        if (newBucket && diskEnabled && flushNewBucketSync) {
            flushIfDirty();
        }
        return new RecordResult(changed, newBucket);
    }

    @Override
    public boolean isDirty() {
        if (!diskEnabled) {
            return false;
        }
        synchronized (dataLock) {
            return dirty;
        }
    }

    /**
     * Flush any pending in-memory temperature log changes to disk atomically.
     * Always acquires {@code ioLock} before {@code dataLock} so concurrent flushes
     * are strictly serialized and never overwrite newer state with an older snapshot.
     */
    @Override
    public void flushIfDirty() {
        if (!diskEnabled) {
            return;
        }
        ioLock.lock();
        try {
            if (!diskHydrated && !hydrateFromDiskLocked(Instant.now(), true)) {
                LOG.warning("Skipping room temperature log save to " + file
                        + " because existing file could not be read");
                return;
            }
            List<TempSample> snapshot;
            synchronized (dataLock) {
                if (!dirty) {
                    return;
                }
                snapshot = buildOrGetRecentSamplesLocked();
                dirty = false;
            }
            try {
                writeAtomically(snapshot);
            } catch (IOException ex) {
                synchronized (dataLock) {
                    dirty = true;
                }
                LOG.log(Level.WARNING, "Could not persist room temperature log to " + file + ": " + ex.getMessage());
            }
        } finally {
            ioLock.unlock();
        }
    }

    @Override
    public void close() {
        flushIfDirty();
    }

    /**
     * Populate realistic 7-day synthetic history (1,008 points at 10-min intervals) for --demo mode.
     */
    public void initDemoHistory(Instant now) {
        long curBucket = alignToBucket(now.getEpochSecond());
        int totalBuckets = (int) (RETENTION_SECONDS / BUCKET_SECONDS);
        ZoneId zone = ZoneId.systemDefault();
        LocalDate today = Instant.ofEpochSecond(curBucket).atZone(zone).toLocalDate();
        LocalDate fullBypassDate = today.minusDays(2);
        LocalDate overlapDate = today.minusDays(1);
        synchronized (dataLock) {
            samples.clear();
            long initRev = revision + 1;
            for (int i = totalBuckets - 1; i >= 0; i--) {
                long ts = curBucket - i * BUCKET_SECONDS;
                ZonedDateTime local = Instant.ofEpochSecond(ts).atZone(zone);
                LocalDate localDate = local.toLocalDate();
                int minuteOfDay = local.getHour() * 60 + local.getMinute();
                double phase = (minuteOfDay / 1440.0) * Math.PI * 2.0;
                // Vannituba higher sensor (floor ~25.0..25.6 °C), Elutuba ~21.2..22.2 °C, Magamistuba ~19.8..20.6 °C
                double van = round1(25.2 + 0.35 * Math.sin(phase - 1.1));
                double elu = round1(21.6 + 0.55 * Math.sin(phase - 1.5));
                double mag = round1(20.2 + 0.40 * Math.sin(phase - 1.3));
                // Local-time bypass windows:
                // - Full 24h bypass day (2 days ago)
                // - Overlap demo day (yesterday): 14:00..15:10 bypass overlaps 14:30..15:40 Vallox heating
                // - 08:40..09:10 overlaps scheduled Morning_Cooling (08:30..09:00)
                // - 11:10..11:40 unscheduled actual bypass
                // - 21:30..22:00 overlaps scheduled Evening_Cooling (21:30..21:55)
                boolean isOverlapDay = localDate.equals(overlapDate);
                boolean bypass = localDate.equals(fullBypassDate)
                        || (isOverlapDay && minuteOfDay >= 14 * 60 && minuteOfDay < 15 * 60 + 10)
                        || (minuteOfDay >= 8 * 60 + 40 && minuteOfDay < 9 * 60 + 10)
                        || (minuteOfDay >= 11 * 60 + 10 && minuteOfDay < 11 * 60 + 40)
                        || (minuteOfDay >= 21 * 60 + 30 && minuteOfDay < 22 * 60);
                // Local-time Vallox post-heater demo windows:
                // - Cold early morning (05:20..06:30) & late evening (23:00..23:40) when not bypassing
                // - Plus yesterday 14:30..15:40 overlapping Cell Bypass (14:30..15:10) and extending past it
                boolean valloxHeating = (!bypass
                        && ((minuteOfDay >= 5 * 60 + 20 && minuteOfDay < 6 * 60 + 30)
                        || (minuteOfDay >= 23 * 60 && minuteOfDay < 23 * 60 + 40)))
                        || (isOverlapDay && minuteOfDay >= 14 * 60 + 30 && minuteOfDay < 15 * 60 + 40);
                // Demo fan %:
                // - Home baseline 48%, weekday daytime Away 15%, morning shower RH boost 68%,
                //   evening Fireplace 78% ((60% supply - 0% extract) * 1.3), bypass cooling 52%
                int dow = local.getDayOfWeek().getValue(); // 1=Mon..7=Sun
                int fanPct;
                if (bypass) {
                    fanPct = 52;
                } else if (minuteOfDay >= 7 * 60 + 30 && minuteOfDay < 8 * 60) {
                    fanPct = 68;
                } else if (minuteOfDay >= 19 * 60 && minuteOfDay < 19 * 60 + 40) {
                    fanPct = 78;
                } else if (dow <= 5 && minuteOfDay >= 9 * 60 + 30 && minuteOfDay < 16 * 60) {
                    fanPct = 15;
                } else {
                    fanPct = 48;
                }
                int co2Ppm = (int) Math.round(DemoCo2SensorClient.simulatedCo2Ppm(dow, minuteOfDay));
                if (bypass) {
                    co2Ppm = Math.max(410, co2Ppm - 55);
                }
                samples.put(ts, new StoredSample(
                        new TempSample(ts, van, elu, mag, bypass, valloxHeating, fanPct, co2Ppm), initRev));
            }
            dirty = false;
            cachedRecentSamples = null;
            revision = initRev;
            fullReloadRevision = initRev;
        }
    }

    /**
     * Read the previous 7 days of samples strictly from memory cache (no disk I/O).
     * Memoizes the immutable sample list until samples change or entries age out.
     */
    public List<TempSample> recentSamples() {
        return recentSamples(Instant.now());
    }

    public List<TempSample> recentSamples(Instant now) {
        long cutoff = cutoffEpochSec(now);
        synchronized (dataLock) {
            if (pruneOlderThanLocked(cutoff)) {
                cachedRecentSamples = null;
            }
            return buildOrGetRecentSamplesLocked();
        }
    }

    public List<Map<String, Object>> recentMaps() {
        return recentMaps(Instant.now());
    }

    public List<Map<String, Object>> recentMaps(Instant now) {
        List<TempSample> list = recentSamples(now);
        List<Map<String, Object>> out = new ArrayList<>(list.size());
        for (TempSample sample : list) {
            out.add(java.util.Collections.unmodifiableMap(Json.toMap(sample)));
        }
        return List.copyOf(out);
    }

    /**
     * Returns only the bucket(s) added or modified since {@code sinceRevision}, or a full snapshot
     * if the buffer was reloaded/replaced since {@code sinceRevision}. Returns {@code null} when unchanged.
     */
    public Delta deltaSince(long sinceRevision) {
        synchronized (dataLock) {
            if (revision == sinceRevision) {
                return null;
            }
            if (fullReloadRevision > 0L && sinceRevision < fullReloadRevision) {
                return new Delta(revision, true, buildOrGetRecentSamplesLocked());
            }
            List<TempSample> changed = new ArrayList<>(2);
            for (StoredSample entry : samples.values()) {
                if (entry.rev() > sinceRevision) {
                    changed.add(entry.sample());
                }
            }
            return new Delta(revision, false, List.copyOf(changed));
        }
    }

    private List<TempSample> buildOrGetRecentSamplesLocked() {
        if (cachedRecentSamples != null) {
            return cachedRecentSamples;
        }
        List<TempSample> out = new ArrayList<>(samples.size());
        for (StoredSample entry : samples.values()) {
            out.add(entry.sample());
        }
        cachedRecentSamples = List.copyOf(out);
        return cachedRecentSamples;
    }

    public long revision() {
        synchronized (dataLock) {
            return revision;
        }
    }

    public int size() {
        synchronized (dataLock) {
            return samples.size();
        }
    }

    private static TempSample mergeBucket(TempSample existing, TempSample incoming) {
        if (existing == null) {
            return incoming;
        }
        // Within the same 10-minute bucket: fill in missing rooms and keep the latest reading per room
        // (higherBathroomTemp already picks max(air, floor) at sample time).
        // For Vallox Cell bypass and post-heater states, keep true sticky within the 10-minute bucket
        // so brief bypass or heating activity is not erased if the state flips off mid-bucket.
        Double van = incoming.vannituba() != null ? incoming.vannituba() : existing.vannituba();
        Double elu = incoming.elutuba() != null ? incoming.elutuba() : existing.elutuba();
        Double mag = incoming.magamistuba() != null ? incoming.magamistuba() : existing.magamistuba();
        Boolean bypass = mergeStickyBoolean(existing.cellBypass(), incoming.cellBypass());
        Boolean heating = mergeStickyBoolean(existing.valloxHeating(), incoming.valloxHeating());
        Integer fanPct = incoming.fanPct() != null ? incoming.fanPct() : existing.fanPct();
        Integer co2Ppm = incoming.co2Ppm() != null ? incoming.co2Ppm() : existing.co2Ppm();
        return new TempSample(incoming.bucketEpochSec(), van, elu, mag, bypass, heating, fanPct, co2Ppm);
    }

    private static Boolean mergeStickyBoolean(Boolean existing, Boolean incoming) {
        if (Boolean.TRUE.equals(existing) || Boolean.TRUE.equals(incoming)) {
            return Boolean.TRUE;
        }
        return incoming != null ? incoming : existing;
    }

    private boolean pruneOlderThanLocked(long cutoffEpochSec) {
        NavigableMap<Long, StoredSample> expired = samples.headMap(cutoffEpochSec, false);
        if (expired.isEmpty()) {
            return false;
        }
        expired.clear();
        return true;
    }

    private static long cutoffEpochSec(Instant now) {
        return alignToBucket(now.getEpochSecond()) - RETENTION_SECONDS + BUCKET_SECONDS;
    }

    private void writeAtomically(List<TempSample> serialized) throws IOException {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("savedAt", Instant.now().toString());
        root.put("bucketSeconds", BUCKET_SECONDS);
        root.put("samples", serialized);
        AtomicJsonFile.write(file, Json.stringify(root, Math.max(256, serialized.size() * 120 + 128)));
    }

    private static Boolean parseOptionalBoolean(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Boolean b) {
            return b;
        }
        return null;
    }

    private static Integer parseOptionalNumber(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                return null;
            }
            return (int) Math.round(d);
        }
        return null;
    }

    private static Integer cleanFanPct(Integer pct) {
        if (pct == null || pct < 0 || pct > 100) {
            return null;
        }
        return pct;
    }

    private static Integer cleanCo2Ppm(Integer ppm) {
        if (ppm == null || ppm < 250 || ppm > 10_000) {
            return null;
        }
        return ppm;
    }

    private static Double cleanTemp(Double v) {
        if (v == null || Double.isNaN(v) || Double.isInfinite(v) || v < -40.0 || v > 70.0) {
            return null;
        }
        return round1(v);
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }
}
