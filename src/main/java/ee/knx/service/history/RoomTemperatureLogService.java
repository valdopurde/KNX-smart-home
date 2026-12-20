package ee.knx.service.history;

import ee.knx.co2.DemoCo2SensorClient;
import ee.knx.json.Json;
import ee.knx.json.JsonObject;
import ee.knx.json.JsonProperty;
import ee.knx.knx.GaValueState;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.util.AtomicJsonFile;
import ee.knx.util.FlushableStore;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Logs room temperatures, Vallox heat-recovery cell state (Bypass/Cooling vs Heat Recovery),
 * Vallox post-heater state, effective fan %, and CO2 ppm into an in-memory 7-day rolling buffer
 * (10-minute accuracy) backed by append-only daily NDJSON files ({@code knx-temp-log-YYYY-MM-DD.jsonl}).
 *
 * <ul>
 *   <li>Loads cached entries from daily files once on startup; all runtime reads come strictly
 *       from memory.</li>
 *   <li>Quantizes timestamps into 10-minute UTC buckets (600s) and retains the previous 7 days.</li>
 *   <li>For Vannituba (Bathroom), logs the higher of the air sensor (5/1/9) and floor sensor (5/1/6).</li>
 *   <li>For Vallox Cell state, logs {@code cellBypass} ({@code true} = Bypass/Cooling, {@code false} = Heat Recovery).</li>
 *   <li>For Vallox Heating, logs {@code valloxHeating} ({@code true} = post-heater active, {@code false} = off).</li>
 *   <li>During periodic 10-minute rollovers, appends strictly finalized buckets ({@code bucket < boundary})
 *       — one line per bucket — to that bucket's UTC daily file, keeping the active in-progress bucket in
 *       memory until the next boundary or shutdown.</li>
 *   <li>On UTC day rollover, deletes only expired daily files strictly matching
 *       {@code <prefix>YYYY-MM-DD.jsonl} (e.g. {@code knx-temp-log-YYYY-MM-DD.jsonl}) via
 *       {@code PeriodicDiskFlusher}.</li>
 * </ul>
 */
public final class RoomTemperatureLogService implements FlushableStore {

    private static final Logger LOG = Logger.getLogger(RoomTemperatureLogService.class.getName());

    public static final long BUCKET_SECONDS = 600L;                            // 10 minutes
    public static final long RETENTION_DAYS = 7L;                              // 7 days
    public static final long RETENTION_SECONDS = RETENTION_DAYS * 24L * 3600L; // 604,800s (1,008 buckets)
    public static final long MAX_FUTURE_SKEW_SECONDS = 3600L;                  // Reject >1h future timestamps
    public static final int MAX_STORED_BUCKETS = (int) ((RETENTION_SECONDS + MAX_FUTURE_SKEW_SECONDS) / BUCKET_SECONDS);
    private static final long SECONDS_PER_DAY = 86_400L;
    private static final String DAILY_FILE_SUFFIX = ".jsonl";

    public record RecordResult(boolean changed, boolean newBucket) {}

    public record Delta(long revision, boolean fullSnapshot, List<TempSample> samples) {}

    private record StoredSample(TempSample sample, long rev, long persistedRev) {
        boolean isUnpersisted() {
            return rev > persistedRev;
        }
    }

    private record DailyFileEntry(LocalDate date, Path path) {}

    @JsonObject(omitNulls = true)
    public record TempSample(
            @JsonProperty("ts") long bucketEpochSec,
            @Nullable Double vannituba,
            @Nullable Double elutuba,
            @Nullable Double magamistuba,
            @Nullable Boolean cellBypass,
            @Nullable Boolean valloxHeating,
            @Nullable Integer fanPct,
            @Nullable Integer co2Ppm
    ) {
        public TempSample(
                long bucketEpochSec, @Nullable Double vannituba, @Nullable Double elutuba, @Nullable Double magamistuba) {
            this(bucketEpochSec, vannituba, elutuba, magamistuba, null, null, null, null);
        }

        public TempSample(
                long bucketEpochSec,
                @Nullable Double vannituba,
                @Nullable Double elutuba,
                @Nullable Double magamistuba,
                @Nullable Boolean cellBypass
        ) {
            this(bucketEpochSec, vannituba, elutuba, magamistuba, cellBypass, null, null, null);
        }

        public TempSample(
                long bucketEpochSec,
                @Nullable Double vannituba,
                @Nullable Double elutuba,
                @Nullable Double magamistuba,
                @Nullable Boolean cellBypass,
                @Nullable Boolean valloxHeating
        ) {
            this(bucketEpochSec, vannituba, elutuba, magamistuba, cellBypass, valloxHeating, null, null);
        }

        public TempSample(
                long bucketEpochSec,
                @Nullable Double vannituba,
                @Nullable Double elutuba,
                @Nullable Double magamistuba,
                @Nullable Boolean cellBypass,
                @Nullable Boolean valloxHeating,
                @Nullable Integer fanPct
        ) {
            this(bucketEpochSec, vannituba, elutuba, magamistuba, cellBypass, valloxHeating, fanPct, null);
        }

        public boolean hasAnyReading() {
            return vannituba != null || elutuba != null || magamistuba != null
                    || cellBypass != null || valloxHeating != null || fanPct != null || co2Ppm != null;
        }
    }

    private record DailyFileListing(boolean readable, List<DailyFileEntry> entries) {}

    private record HydrationResult(boolean directoryReadable, Set<Path> unreadableFiles) {
        boolean allReadable() {
            return directoryReadable && unreadableFiles.isEmpty();
        }
    }

    private final @Nullable Path dailyDir;
    private final @Nullable String dailyPrefix;
    private final @Nullable Pattern dailyFilePattern;
    private final boolean diskEnabled;
    private final Object dataLock = new Object();
    private final NavigableMap<Long, StoredSample> samples = new TreeMap<>();
    private final Set<Path> filesNeedingLeadingNewline = new HashSet<>();
    private boolean hasUnpersistedBuckets = false;
    private volatile boolean diskHydrated = false;
    private long revision = 0L;
    private long fullReloadRevision = 0L;
    private long flushTokenSeq = 0L;
    private long pendingFlushToken = 0L;
    private Map<Long, Long> pendingFlushedRevs = Map.of();
    private List<Path> pendingNewlineHealedFiles = List.of();
    private long latestObservedRetentionDay = Long.MIN_VALUE;
    private long lastCleanupRetentionDay = Long.MIN_VALUE;
    private long pendingCleanupDay = Long.MIN_VALUE;
    private @Nullable List<TempSample> cachedRecentSamples = null;

    public RoomTemperatureLogService(@Nullable Path baseFile, boolean diskEnabled) {
        this.diskEnabled = diskEnabled && baseFile != null;
        if (baseFile != null) {
            Path abs = baseFile.toAbsolutePath().normalize();
            this.dailyDir = abs.getParent();
            String prefix = dailyFilePrefix(baseFile);
            this.dailyPrefix = prefix;
            this.dailyFilePattern = Pattern.compile(
                    "^" + Pattern.quote(prefix) + "(\\d{4}-\\d{2}-\\d{2})\\.jsonl$");
        } else {
            this.dailyDir = null;
            this.dailyPrefix = null;
            this.dailyFilePattern = null;
        }
    }

    public static String dailyFilePrefix(@Nullable Path baseFile) {
        if (baseFile == null || baseFile.getFileName() == null) {
            return "knx-temp-log-";
        }
        String name = baseFile.getFileName().toString();
        String lower = name.toLowerCase(Locale.ROOT);
        String stem = name;
        if (lower.endsWith(DAILY_FILE_SUFFIX)) {
            stem = name.substring(0, name.length() - DAILY_FILE_SUFFIX.length());
        } else if (lower.endsWith(".json")) {
            stem = name.substring(0, name.length() - ".json".length());
        }
        if (stem.isBlank()) {
            stem = "knx-temp-log";
        }
        return stem.endsWith("-") ? stem : stem + "-";
    }

    public static Path dailyFileFor(Path baseFile, LocalDate utcDate) {
        return baseFile.toAbsolutePath().normalize()
                .resolveSibling(dailyFilePrefix(baseFile) + utcDate + DAILY_FILE_SUFFIX);
    }

    public static LocalDate utcDateOfBucket(long bucketEpochSec) {
        return LocalDate.ofEpochDay(Math.floorDiv(bucketEpochSec, SECONDS_PER_DAY));
    }

    public static LocalDate retentionCutoffDate(long referenceEpochSec) {
        return utcDateOfBucket(alignToBucket(referenceEpochSec)).minusDays(RETENTION_DAYS);
    }

    public static long alignToBucket(long epochSeconds) {
        return Math.floorDiv(epochSeconds, BUCKET_SECONDS) * BUCKET_SECONDS;
    }

    /**
     * Compute Bathroom's logged temperature: the higher of airTemp and floorTemp
     * (or whichever sensor is available if only one has reported).
     */
    public static @Nullable Double higherBathroomTemp(@Nullable Double airTemp, @Nullable Double floorTemp) {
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
        hydrateFromDisk(now, false);
    }

    private HydrationResult hydrateFromDisk(Instant now, boolean mergeExisting) {
        if (!diskEnabled) {
            return new HydrationResult(true, Set.of());
        }
        long cutoff = cutoffEpochSec(now);
        long maxAllowed = alignToBucket(now.getEpochSecond()) + MAX_FUTURE_SKEW_SECONDS;
        NavigableMap<Long, TempSample> loaded = new TreeMap<>();

        // Read retained daily NDJSON files in chronological order
        LocalDate minLoadDate = utcDateOfBucket(cutoff);
        LocalDate maxLoadDate = utcDateOfBucket(maxAllowed);
        Set<Path> tornFiles = new HashSet<>();
        Set<Path> unreadableFiles = new HashSet<>();
        int dailyFilesLoaded = 0;
        DailyFileListing listing = listDailyFiles();
        if (listing.readable()) {
            for (DailyFileEntry entry : listing.entries()) {
                if (entry.date().isBefore(minLoadDate) || entry.date().isAfter(maxLoadDate)) {
                    continue;
                }
                if (readDailyFile(entry.path(), cutoff, maxAllowed, loaded, tornFiles)) {
                    dailyFilesLoaded++;
                } else {
                    unreadableFiles.add(entry.path().toAbsolutePath().normalize());
                }
            }
        }

        while (loaded.size() > MAX_STORED_BUCKETS) {
            loaded.pollFirstEntry();
        }
        synchronized (dataLock) {
            filesNeedingLeadingNewline.addAll(tornFiles);
            if (!mergeExisting) {
                if (listing.readable()) {
                    revision++;
                    samples.clear();
                    for (Map.Entry<Long, TempSample> entry : loaded.entrySet()) {
                        samples.put(entry.getKey(), new StoredSample(entry.getValue(), revision, revision));
                    }
                    hasUnpersistedBuckets = false;
                    fullReloadRevision = revision;
                    cachedRecentSamples = null;
                }
            } else if (!loaded.isEmpty()) {
                long nextRev = revision + 1;
                boolean anyChanged = false;
                for (Map.Entry<Long, TempSample> entry : loaded.entrySet()) {
                    StoredSample inMem = samples.get(entry.getKey());
                    if (inMem == null) {
                        samples.put(entry.getKey(), new StoredSample(entry.getValue(), nextRev, nextRev));
                        anyChanged = true;
                    } else {
                        TempSample merged = mergeBucket(entry.getValue(), inMem.sample());
                        if (!merged.equals(inMem.sample())) {
                            long nextPersistedRev = inMem.isUnpersisted() ? inMem.persistedRev() : nextRev;
                            samples.put(entry.getKey(), new StoredSample(merged, nextRev, nextPersistedRev));
                            anyChanged = true;
                        }
                    }
                }
                if (anyChanged) {
                    revision = nextRev;
                    fullReloadRevision = revision;
                    cachedRecentSamples = null;
                }
                hasUnpersistedBuckets = hasAnyUnpersistedLocked();
            }
        }
        HydrationResult result = new HydrationResult(
                listing.readable(),
                unreadableFiles.isEmpty() ? Set.of() : Set.copyOf(unreadableFiles));
        if (result.allReadable()) {
            diskHydrated = true;
        }
        if (!loaded.isEmpty()) {
            LOG.info("Restored " + loaded.size() + " room temperature log sample(s) from "
                    + dailyFilesLoaded + " daily file(s) in " + dailyDir);
        }
        return result;
    }

    private boolean readDailyFile(
            Path path,
            long cutoff,
            long maxAllowed,
            NavigableMap<Long, TempSample> loaded,
            Set<Path> tornFiles
    ) {
        AtomicJsonFile.ReadLinesResult result =
                AtomicJsonFile.readJsonLines(path, "daily room temperature log");
        if (!result.isReadable()) {
            return false;
        }
        if (result.missingTrailingNewline()) {
            tornFiles.add(path.toAbsolutePath().normalize());
        }
        for (Map<String, @Nullable Object> m : result.objects()) {
            try {
                TempSample sample = parseSampleObject(m, cutoff, maxAllowed);
                if (sample != null) {
                    loaded.merge(sample.bucketEpochSec(), sample, RoomTemperatureLogService::mergeBucket);
                }
            } catch (RuntimeException ignored) {
                // Skip individual invalid samples rather than aborting load
            }
        }
        return true;
    }

    private @Nullable TempSample parseSampleObject(
            @Nullable Map<String, @Nullable Object> m, long cutoff, long maxAllowed) {
        if (m == null) {
            return null;
        }
        Number tsNum = (m.get("ts") instanceof Number n) ? n : Json.asDouble(m.get("ts"));
        if (tsNum == null) {
            return null;
        }
        long bucket = alignToBucket(tsNum.longValue());
        if (bucket < cutoff || bucket > maxAllowed) {
            return null;
        }
        Double van = cleanTemp(Json.asDouble(m.get("vannituba")));
        Double elu = cleanTemp(Json.asDouble(m.get("elutuba")));
        Double mag = cleanTemp(Json.asDouble(m.get("magamistuba")));
        Boolean cellBypass = parseOptionalBoolean(m.get("cellBypass"));
        Boolean valloxHeating = parseOptionalBoolean(m.get("valloxHeating"));
        Integer fanPct = cleanFanPct(parseOptionalNumber(m.get("fanPct")));
        Integer co2Ppm = cleanCo2Ppm(parseOptionalNumber(m.get("co2Ppm")));
        TempSample sample = new TempSample(bucket, van, elu, mag, cellBypass, valloxHeating, fanPct, co2Ppm);
        return sample.hasAnyReading() ? sample : null;
    }

    private DailyFileListing listDailyFiles() {
        AtomicJsonFile.ListFilesResult listing =
                AtomicJsonFile.listRegularFilesChecked(dailyDir, "room temperature log");
        if (!listing.isReadable()) {
            return new DailyFileListing(false, List.of());
        }
        if (listing.files().isEmpty()) {
            return new DailyFileListing(true, List.of());
        }
        List<DailyFileEntry> entries = new ArrayList<>();
        for (Path path : listing.files()) {
            LocalDate date = matchDailyFileDate(path);
            if (date != null) {
                entries.add(new DailyFileEntry(date, path));
            }
        }
        entries.sort(Comparator.comparing(DailyFileEntry::date));
        return new DailyFileListing(true, entries);
    }

    private @Nullable LocalDate matchDailyFileDate(@Nullable Path path) {
        if (path == null || dailyFilePattern == null) {
            return null;
        }
        Path fileName = path.getFileName();
        if (fileName == null) {
            return null;
        }
        Matcher matcher = dailyFilePattern.matcher(fileName.toString());
        if (!matcher.matches()) {
            return null;
        }
        try {
            return LocalDate.parse(matcher.group(1));
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private Path dailyFile(LocalDate utcDate) {
        if (dailyDir == null || dailyPrefix == null) {
            throw new IllegalStateException("Daily file directory not configured");
        }
        return dailyDir.resolve(dailyPrefix + utcDate + DAILY_FILE_SUFFIX).normalize();
    }

    /**
     * Sample current room temperatures (and optional Vallox cell bypass / heating states) at {@code now}.
     * Returns true if a new 10-minute bucket was added or an existing bucket was updated.
     */
    public boolean recordFromStates(Map<String, GaValueState> states, Instant now) {
        return recordFromStates(states, null, null, null, null, now).changed();
    }

    public RecordResult recordFromStates(
            Map<String, GaValueState> states,
            @Nullable Boolean cellBypass,
            @Nullable Boolean valloxHeating,
            @Nullable Integer fanPct,
            Instant now
    ) {
        return recordFromStates(states, cellBypass, valloxHeating, fanPct, null, now);
    }

    public RecordResult recordFromStates(
            Map<String, GaValueState> states,
            @Nullable Boolean cellBypass,
            @Nullable Boolean valloxHeating,
            @Nullable Integer fanPct,
            @Nullable Integer co2Ppm,
            Instant now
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
                now, vannituba, elutuba, magamistuba, cellBypass, valloxHeating, fanPct, co2Ppm);
    }

    public RecordResult recordCo2(Instant now, @Nullable Integer co2Ppm) {
        return recordSampleInternal(now, null, null, null, null, null, null, co2Ppm);
    }

    public boolean recordSample(
            Instant now, @Nullable Double vannituba, @Nullable Double elutuba, @Nullable Double magamistuba) {
        return recordSampleInternal(now, vannituba, elutuba, magamistuba, null, null, null, null).changed();
    }

    public boolean recordSample(
            Instant now,
            @Nullable Double vannituba,
            @Nullable Double elutuba,
            @Nullable Double magamistuba,
            @Nullable Boolean cellBypass
    ) {
        return recordSampleInternal(now, vannituba, elutuba, magamistuba, cellBypass, null, null, null).changed();
    }

    public boolean recordSample(
            Instant now,
            @Nullable Double vannituba,
            @Nullable Double elutuba,
            @Nullable Double magamistuba,
            @Nullable Boolean cellBypass,
            @Nullable Boolean valloxHeating
    ) {
        return recordSampleInternal(now, vannituba, elutuba, magamistuba, cellBypass, valloxHeating, null, null).changed();
    }

    public boolean recordSample(
            Instant now,
            @Nullable Double vannituba,
            @Nullable Double elutuba,
            @Nullable Double magamistuba,
            @Nullable Boolean cellBypass,
            @Nullable Boolean valloxHeating,
            @Nullable Integer fanPct
    ) {
        return recordSampleInternal(now, vannituba, elutuba, magamistuba, cellBypass, valloxHeating, fanPct, null).changed();
    }

    public boolean recordSample(
            Instant now,
            @Nullable Double vannituba,
            @Nullable Double elutuba,
            @Nullable Double magamistuba,
            @Nullable Boolean cellBypass,
            @Nullable Boolean valloxHeating,
            @Nullable Integer fanPct,
            @Nullable Integer co2Ppm
    ) {
        return recordSampleInternal(now, vannituba, elutuba, magamistuba, cellBypass, valloxHeating, fanPct, co2Ppm).changed();
    }

    RecordResult recordSampleInternal(
            Instant now,
            @Nullable Double vannituba,
            @Nullable Double elutuba,
            @Nullable Double magamistuba,
            @Nullable Boolean cellBypass,
            @Nullable Boolean valloxHeating,
            @Nullable Integer fanPct,
            @Nullable Integer co2Ppm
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
        long observedRetentionDay = retentionCutoffDate(now.getEpochSecond()).toEpochDay();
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
                    long prevPersisted = existingEntry != null ? existingEntry.persistedRev() : 0L;
                    samples.put(bucket, new StoredSample(merged, nextRev, prevPersisted));
                    revision = nextRev;
                    changed = true;
                    if (diskEnabled) {
                        hasUnpersistedBuckets = true;
                    }
                }
            } else if (changed) {
                revision++;
            }

            if (diskEnabled && observedRetentionDay > latestObservedRetentionDay) {
                latestObservedRetentionDay = observedRetentionDay;
            }

            if (changed) {
                cachedRecentSamples = null;
            }
        }
        return new RecordResult(changed, newBucket);
    }

    @Override
    public boolean isDirty() {
        if (!diskEnabled) {
            return false;
        }
        synchronized (dataLock) {
            return hasUnpersistedBuckets || latestObservedRetentionDay > lastCleanupRetentionDay;
        }
    }

    @Override
    public @Nullable PreparedWrite prepareWrite() {
        return prepareWrite(Long.MIN_VALUE, false);
    }

    @Override
    public @Nullable PreparedWrite prepareWrite(long boundaryEpochSec, boolean periodicBoundary) {
        if (!diskEnabled) {
            return null;
        }
        long referenceEpochSec;
        if (periodicBoundary) {
            referenceEpochSec = boundaryEpochSec;
        } else {
            synchronized (dataLock) {
                referenceEpochSec = samples.isEmpty() ? Instant.now().getEpochSecond() : samples.lastKey();
            }
        }
        HydrationResult hydration = null;
        if (!diskHydrated) {
            hydration = hydrateFromDisk(Instant.ofEpochSecond(referenceEpochSec), true);
            if (!hydration.directoryReadable()) {
                return null;
            }
        }
        Set<Path> unreadableFiles = hydration != null ? hydration.unreadableFiles() : Set.of();

        LocalDate cutoffDate = retentionCutoffDate(referenceEpochSec);
        long cutoffEpochDay = cutoffDate.toEpochDay();

        NavigableMap<LocalDate, List<TempSample>> byDate = new TreeMap<>();
        Map<Long, Long> flushedRevs = new LinkedHashMap<>();
        Set<Path> newlineNeededSnap;
        boolean runCleanup;
        long token;
        synchronized (dataLock) {
            for (Map.Entry<Long, StoredSample> entry : samples.entrySet()) {
                long bucket = entry.getKey();
                StoredSample stored = entry.getValue();
                if (!stored.isUnpersisted()) {
                    continue;
                }
                if (periodicBoundary && bucket >= boundaryEpochSec) {
                    // Option B: keep the active in-progress 10-minute bucket in memory until
                    // the next 10-minute boundary rollover (or shutdown) so each bucket is
                    // written strictly once.
                    continue;
                }
                LocalDate bucketDate = utcDateOfBucket(bucket);
                if (!unreadableFiles.isEmpty() && unreadableFiles.contains(dailyFile(bucketDate))) {
                    continue;
                }
                byDate.computeIfAbsent(bucketDate, ignored -> new ArrayList<>())
                        .add(stored.sample());
                flushedRevs.put(bucket, stored.rev());
            }
            runCleanup = cutoffEpochDay > lastCleanupRetentionDay;
            if (byDate.isEmpty() && !runCleanup) {
                return null;
            }
            newlineNeededSnap = filesNeedingLeadingNewline.isEmpty()
                    ? Set.of()
                    : new HashSet<>(filesNeedingLeadingNewline);
            token = ++flushTokenSeq;
            pendingFlushToken = token;
            pendingFlushedRevs = flushedRevs;
            pendingCleanupDay = runCleanup ? cutoffEpochDay : Long.MIN_VALUE;
            pendingNewlineHealedFiles = List.of();
        }

        List<FileOperation> ops = new ArrayList<>(byDate.size());
        List<Path> healedFiles = new ArrayList<>();
        Set<Path> writtenFiles = new HashSet<>();
        for (Map.Entry<LocalDate, List<TempSample>> entry : byDate.entrySet()) {
            Path target = dailyFile(entry.getKey());
            writtenFiles.add(target);
            List<TempSample> daySamples = entry.getValue();
            StringBuilder sb = new StringBuilder(daySamples.size() * 128);
            if (newlineNeededSnap.contains(target)) {
                sb.append('\n');
                healedFiles.add(target);
            }
            for (TempSample sample : daySamples) {
                sb.append(Json.stringify(sample, 128)).append('\n');
            }
            ops.add(new FileOperation(target, sb.toString(), WriteMode.APPEND));
        }

        List<Path> filesToDelete = List.of();
        boolean cleanupListingReadable = true;
        if (runCleanup) {
            DailyFileListing cleanupListing = listDailyFiles();
            cleanupListingReadable = cleanupListing.readable();
            if (cleanupListingReadable) {
                List<Path> expired = new ArrayList<>();
                for (DailyFileEntry entry : cleanupListing.entries()) {
                    if (entry.date().isBefore(cutoffDate) && !writtenFiles.contains(entry.path())) {
                        expired.add(entry.path());
                    }
                }
                filesToDelete = expired;
            }
        }

        synchronized (dataLock) {
            if (!healedFiles.isEmpty()) {
                pendingNewlineHealedFiles = healedFiles;
            }
            if (!cleanupListingReadable) {
                pendingCleanupDay = Long.MIN_VALUE;
            }
            if (ops.isEmpty() && filesToDelete.isEmpty()) {
                if (pendingCleanupDay != Long.MIN_VALUE) {
                    lastCleanupRetentionDay = Math.max(lastCleanupRetentionDay, pendingCleanupDay);
                    pendingCleanupDay = Long.MIN_VALUE;
                }
                pendingFlushedRevs = Map.of();
                return null;
            }
        }
        return new PreparedWrite(ops, filesToDelete, token);
    }

    @Override
    public void markFlushed(long token) {
        synchronized (dataLock) {
            if (token != pendingFlushToken) {
                return;
            }
            for (Map.Entry<Long, Long> entry : pendingFlushedRevs.entrySet()) {
                StoredSample cur = samples.get(entry.getKey());
                if (cur != null && cur.persistedRev() < entry.getValue()) {
                    samples.put(entry.getKey(),
                            new StoredSample(cur.sample(), cur.rev(), entry.getValue()));
                }
            }
            pendingFlushedRevs = Map.of();
            if (pendingCleanupDay != Long.MIN_VALUE) {
                lastCleanupRetentionDay = Math.max(lastCleanupRetentionDay, pendingCleanupDay);
                pendingCleanupDay = Long.MIN_VALUE;
            }
            if (!pendingNewlineHealedFiles.isEmpty()) {
                filesNeedingLeadingNewline.removeAll(pendingNewlineHealedFiles);
                pendingNewlineHealedFiles = List.of();
            }
            hasUnpersistedBuckets = hasAnyUnpersistedLocked();
        }
    }

    private boolean hasAnyUnpersistedLocked() {
        for (StoredSample entry : samples.values()) {
            if (entry.isUnpersisted()) {
                return true;
            }
        }
        return false;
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
                        new TempSample(ts, van, elu, mag, bypass, valloxHeating, fanPct, co2Ppm), initRev, initRev));
            }
            hasUnpersistedBuckets = false;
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

    public List<Map<String, @Nullable Object>> recentMaps() {
        return recentMaps(Instant.now());
    }

    public List<Map<String, @Nullable Object>> recentMaps(Instant now) {
        List<TempSample> list = recentSamples(now);
        List<Map<String, @Nullable Object>> out = new ArrayList<>(list.size());
        for (TempSample sample : list) {
            out.add(java.util.Collections.unmodifiableMap(Json.toMap(sample)));
        }
        return List.copyOf(out);
    }

    /**
     * Returns only the bucket(s) added or modified since {@code sinceRevision}, or a full snapshot
     * if the buffer was reloaded/replaced since {@code sinceRevision}. Returns {@code null} when unchanged.
     */
    public @Nullable Delta deltaSince(long sinceRevision) {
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

    private static TempSample mergeBucket(@Nullable TempSample existing, TempSample incoming) {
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

    private static @Nullable Boolean mergeStickyBoolean(@Nullable Boolean existing, @Nullable Boolean incoming) {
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

    private static @Nullable Boolean parseOptionalBoolean(@Nullable Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Boolean b) {
            return b;
        }
        return null;
    }

    private static @Nullable Integer parseOptionalNumber(@Nullable Object raw) {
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

    private static @Nullable Integer cleanFanPct(@Nullable Integer pct) {
        if (pct == null || pct < 0 || pct > 100) {
            return null;
        }
        return pct;
    }

    private static @Nullable Integer cleanCo2Ppm(@Nullable Integer ppm) {
        if (ppm == null || ppm < 250 || ppm > 10_000) {
            return null;
        }
        return ppm;
    }

    private static @Nullable Double cleanTemp(@Nullable Double v) {
        if (v == null || Double.isNaN(v) || Double.isInfinite(v) || v < -40.0 || v > 70.0) {
            return null;
        }
        return round1(v);
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }
}
