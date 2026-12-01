package ee.knx.service;

import ee.knx.json.Json;
import ee.knx.model.GroupAddressRegistry;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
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
 * Logs room temperatures into an in-memory 7-day rolling buffer (10-minute accuracy)
 * backed by a crash-safe atomic JSON cache file on disk.
 *
 * <ul>
 *   <li>Loads cached entries from disk once on startup; all runtime reads come strictly from memory.</li>
 *   <li>Quantizes timestamps into 10-minute buckets (600s) and retains the previous 7 days.</li>
 *   <li>For Vannituba (Bathroom), logs the higher of the air sensor (5/1/9) and floor sensor (5/1/6).</li>
 *   <li>Serializes disk writes and flushes on bucket rollover or {@link #close()} to avoid SD wear
 *       and concurrent temp-file races.</li>
 * </ul>
 */
public final class RoomTemperatureLogService implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(RoomTemperatureLogService.class.getName());

    public static final long BUCKET_SECONDS = 600L;                            // 10 minutes
    public static final long RETENTION_DAYS = 7L;                              // 7 days
    public static final long RETENTION_SECONDS = RETENTION_DAYS * 24L * 3600L; // 604,800s (1,008 buckets)
    public static final long MAX_FUTURE_SKEW_SECONDS = 3600L;                  // Reject >1h future timestamps
    public static final int MAX_STORED_BUCKETS = (int) ((RETENTION_SECONDS + MAX_FUTURE_SKEW_SECONDS) / BUCKET_SECONDS);

    public record RecordResult(boolean changed, boolean newBucket) {}

    public record TempSample(
            long bucketEpochSec,
            Double vannituba,
            Double elutuba,
            Double magamistuba
    ) {
        public boolean hasAnyReading() {
            return vannituba != null || elutuba != null || magamistuba != null;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ts", bucketEpochSec);
            if (vannituba != null) m.put("vannituba", vannituba);
            if (elutuba != null) m.put("elutuba", elutuba);
            if (magamistuba != null) m.put("magamistuba", magamistuba);
            return m;
        }
    }

    private final Path file;
    private final boolean diskEnabled;
    private final Object dataLock = new Object();
    private final ReentrantLock ioLock = new ReentrantLock();
    private final NavigableMap<Long, TempSample> samples = new TreeMap<>();
    private boolean dirty = false;
    private boolean diskHydrated = false;
    private List<Map<String, Object>> cachedRecentMaps = null;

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
                TempSample sample = new TempSample(bucket, van, elu, mag);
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
            if (!mergeExisting) {
                samples.clear();
                samples.putAll(loaded);
                dirty = false;
            } else {
                for (Map.Entry<Long, TempSample> entry : loaded.entrySet()) {
                    samples.merge(entry.getKey(), entry.getValue(),
                            (inMem, fromDisk) -> mergeBucket(fromDisk, inMem));
                }
            }
            cachedRecentMaps = null;
        }
        diskHydrated = true;
        LOG.info("Restored " + loaded.size() + " room temperature log sample(s) from " + file);
        return true;
    }

    /**
     * Sample current room temperatures from KNX/BAOS state at {@code now}.
     * Returns true if a new 10-minute bucket was added or an existing bucket was updated.
     */
    public boolean recordFromStates(Map<String, GaValueState> states, Instant now) {
        return recordFromStates(states, now, true).changed();
    }

    public RecordResult recordFromStates(Map<String, GaValueState> states, Instant now, boolean flushNewBucketSync) {
        GroupAddressRegistry.RoomDescriptor bath = GroupAddressRegistry.room(ee.knx.model.RoomId.VANNITUBA);
        GroupAddressRegistry.RoomDescriptor living = GroupAddressRegistry.room(ee.knx.model.RoomId.ELUTUBA);
        GroupAddressRegistry.RoomDescriptor bed = GroupAddressRegistry.room(ee.knx.model.RoomId.MAGAMISTUBA);
        Double bathAir = doubleVal(states, bath.airTempGa());
        Double bathFloor = doubleVal(states, bath.floorTempGa());
        Double vannituba = higherBathroomTemp(bathAir, bathFloor);
        Double elutuba = cleanTemp(doubleVal(states, living.airTempGa()));
        Double magamistuba = cleanTemp(doubleVal(states, bed.airTempGa()));
        return recordSampleInternal(now, vannituba, elutuba, magamistuba, flushNewBucketSync);
    }

    public boolean recordSample(Instant now, Double vannituba, Double elutuba, Double magamistuba) {
        return recordSampleInternal(now, vannituba, elutuba, magamistuba, true).changed();
    }

    private RecordResult recordSampleInternal(
            Instant now, Double vannituba, Double elutuba, Double magamistuba, boolean flushNewBucketSync
    ) {
        long bucket = alignToBucket(now.getEpochSecond());
        TempSample incoming = new TempSample(
                bucket,
                cleanTemp(vannituba),
                cleanTemp(elutuba),
                cleanTemp(magamistuba)
        );

        boolean changed;
        boolean newBucket = false;
        synchronized (dataLock) {
            changed = pruneOlderThanLocked(cutoffEpochSec(now));

            if (incoming.hasAnyReading()) {
                TempSample existing = samples.get(bucket);
                TempSample merged = mergeBucket(existing, incoming);
                if (!Objects.equals(existing, merged)) {
                    if (existing == null) {
                        newBucket = true;
                    }
                    samples.put(bucket, merged);
                    changed = true;
                }
            }

            if (changed) {
                cachedRecentMaps = null;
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

    /**
     * Flush any pending in-memory temperature log changes to disk atomically.
     * Always acquires {@code ioLock} before {@code dataLock} so concurrent flushes
     * are strictly serialized and never overwrite newer state with an older snapshot.
     */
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
            List<Map<String, Object>> serialized;
            synchronized (dataLock) {
                if (!dirty) {
                    return;
                }
                serialized = buildOrGetRecentMapsLocked();
                dirty = false;
            }
            try {
                writeAtomically(serialized);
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
        synchronized (dataLock) {
            samples.clear();
            for (int i = totalBuckets - 1; i >= 0; i--) {
                long ts = curBucket - i * BUCKET_SECONDS;
                double phase = (ts % 86_400L) / 86_400.0 * Math.PI * 2.0;
                // Vannituba higher sensor (floor ~25.0..25.6 °C), Elutuba ~21.2..22.2 °C, Magamistuba ~19.8..20.6 °C
                double van = round1(25.2 + 0.35 * Math.sin(phase - 1.1));
                double elu = round1(21.6 + 0.55 * Math.sin(phase - 1.5));
                double mag = round1(20.2 + 0.40 * Math.sin(phase - 1.3));
                samples.put(ts, new TempSample(ts, van, elu, mag));
            }
            dirty = false;
            cachedRecentMaps = null;
        }
    }

    /**
     * Read the previous 7 days of samples strictly from memory cache (no disk I/O).
     * Memoizes the serialized map list until samples change or entries age out.
     */
    public List<Map<String, Object>> recentMaps() {
        return recentMaps(Instant.now());
    }

    public List<Map<String, Object>> recentMaps(Instant now) {
        long cutoff = cutoffEpochSec(now);
        synchronized (dataLock) {
            if (pruneOlderThanLocked(cutoff)) {
                cachedRecentMaps = null;
            }
            return buildOrGetRecentMapsLocked();
        }
    }

    private List<Map<String, Object>> buildOrGetRecentMapsLocked() {
        if (cachedRecentMaps != null) {
            return cachedRecentMaps;
        }
        List<Map<String, Object>> out = new ArrayList<>(samples.size());
        for (TempSample s : samples.values()) {
            out.add(java.util.Collections.unmodifiableMap(s.toMap()));
        }
        cachedRecentMaps = List.copyOf(out);
        return cachedRecentMaps;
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
        // Within the same 10-minute bucket: fill in missing rooms and keep the higher Bathroom reading.
        Double van;
        if (existing.vannituba() != null && incoming.vannituba() != null) {
            van = Math.max(existing.vannituba(), incoming.vannituba());
        } else {
            van = incoming.vannituba() != null ? incoming.vannituba() : existing.vannituba();
        }
        Double elu = incoming.elutuba() != null ? incoming.elutuba() : existing.elutuba();
        Double mag = incoming.magamistuba() != null ? incoming.magamistuba() : existing.magamistuba();
        return new TempSample(incoming.bucketEpochSec(), van, elu, mag);
    }

    private boolean pruneOlderThanLocked(long cutoffEpochSec) {
        NavigableMap<Long, TempSample> expired = samples.headMap(cutoffEpochSec, false);
        if (expired.isEmpty()) {
            return false;
        }
        expired.clear();
        return true;
    }

    private static long cutoffEpochSec(Instant now) {
        return alignToBucket(now.getEpochSecond()) - RETENTION_SECONDS + BUCKET_SECONDS;
    }

    private void writeAtomically(List<Map<String, Object>> serialized) throws IOException {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("savedAt", Instant.now().toString());
        root.put("bucketSeconds", BUCKET_SECONDS);
        root.put("samples", serialized);
        AtomicJsonFile.write(file, Json.stringify(root, Math.max(256, serialized.size() * 72 + 128)));
    }

    private static Double doubleVal(Map<String, GaValueState> states, String ga) {
        GaValueState st = states.get(ga);
        return (st != null && st.value() instanceof Number n) ? n.doubleValue() : null;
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
