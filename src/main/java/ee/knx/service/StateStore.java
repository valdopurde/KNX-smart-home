package ee.knx.service;

import ee.knx.json.Json;
import ee.knx.knx.GaValueState;
import ee.knx.knx.KnxValueCodec;
import ee.knx.model.CoolingTimer;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.model.ValloxTempTimer;
import ee.knx.model.WeeklyTimer;
import ee.knx.service.timer.WeeklySchedule;
import ee.knx.util.AtomicJsonFile;
import ee.knx.vallox.ValloxProtocol;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Crash-safely persists and restores bus-only KNX states (e.g. per-room Away/Home) and
 * app-managed Vallox timers in knx-state.json so startup stays strictly passive
 * and local schedules survive restarts.
 */
public final class StateStore implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(StateStore.class.getName());
    public static final long DEFAULT_ASYNC_DEBOUNCE_MS = 15_000L;

    private final Path file;
    private final boolean enabled;
    private final long asyncDebounceMs;
    private final ReentrantLock fileLock = new ReentrantLock();
    private final Object asyncLock = new Object();
    private final Object heatingLock = new Object();
    private final ScheduledExecutorService asyncSaver;
    private final AtomicBoolean busOnlyDirty = new AtomicBoolean(false);
    private final AtomicBoolean heatingMinutesDirty = new AtomicBoolean(false);
    private ScheduledFuture<?> pendingAsyncFuture;
    private volatile Map<String, GaValueState> pendingStates;
    private volatile boolean closed = false;

    private Map<String, Object> cachedBusOnlyStates = new LinkedHashMap<>();
    private List<CoolingTimer> cachedCoolingTimers = List.of();
    private List<ValloxTempTimer> cachedValloxTempTimers = List.of();
    private boolean cachedCo2AutoEnabled = false;
    private boolean cachedFireplaceAutoEnabled = true;
    private final NavigableMap<String, Integer> heatingMinutesByMonth = new TreeMap<>();
    private final NavigableMap<String, Integer> valloxHeatingWattMinutesByMonth = new TreeMap<>();
    private long heatingMinutesRevision = 0L;
    private boolean initializedFromDisk = false;

    public StateStore(Path file, boolean enabled) {
        this(file, enabled, DEFAULT_ASYNC_DEBOUNCE_MS);
    }

    StateStore(Path file, boolean enabled, long asyncDebounceMs) {
        this.file = file;
        this.enabled = enabled && file != null;
        this.asyncDebounceMs = Math.max(0L, asyncDebounceMs);
        this.asyncSaver = this.enabled
                ? Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "knx-state-saver");
                    t.setDaemon(true);
                    return t;
                })
                : null;
    }

    public void loadInto(Map<String, GaValueState> states) {
        if (!enabled || !Files.exists(file)) {
            return;
        }
        fileLock.lock();
        try {
            Map<String, Object> root = readRootQuietly();
            if (root == null) return;
            this.cachedCoolingTimers = parseCoolingTimers(root.get("coolingTimers"));
            this.cachedValloxTempTimers = parseValloxTempTimers(root.get("valloxTempTimers"));
            this.cachedCo2AutoEnabled = Boolean.TRUE.equals(Json.asBoolean(root.get("co2AutoEnabled")));
            Boolean loadedFireplaceAuto = Json.asBoolean(root.get("fireplaceAutoEnabled"));
            this.cachedFireplaceAutoEnabled = loadedFireplaceAuto != null ? loadedFireplaceAuto : true;
            Map<String, Integer> loadedHeating = parseMonthlyIntMap(root.get("heatingMinutesByMonth"));
            Map<String, Integer> loadedValloxHeating = parseMonthlyIntMap(root.get("valloxHeatingWattMinutesByMonth"));
            synchronized (heatingLock) {
                heatingMinutesByMonth.clear();
                heatingMinutesByMonth.putAll(loadedHeating);
                valloxHeatingWattMinutesByMonth.clear();
                valloxHeatingWattMinutesByMonth.putAll(loadedValloxHeating);
                heatingMinutesDirty.set(false);
            }
            this.initializedFromDisk = true;

            Map<String, Object> entries = Json.asObject(root.get("busOnlyStates"));
            if (entries == null) return;
            Map<String, Object> retained = new LinkedHashMap<>();
            int restored = 0;
            for (Map.Entry<String, Object> e : entries.entrySet()) {
                GroupAddressSpec spec = GroupAddressRegistry.byGa(e.getKey());
                if (spec == null || spec.isBaosExposed()) continue;
                Map<String, Object> item = Json.asObject(e.getValue());
                if (item == null) continue;
                Object normalized = KnxValueCodec.normalizeValue(spec.dpt(), item.get("value"));
                if (normalized == null) continue;
                retained.put(spec.ga(), item);
                GaValueState st = states.get(spec.ga());
                if (st != null && st.value() == null) {
                    String ts = Json.asString(item.get("updatedAt"));
                    Instant updated;
                    try {
                        updated = ts != null ? Instant.parse(ts) : Instant.now();
                    } catch (Exception ignored) {
                        updated = Instant.now();
                    }
                    String src = Json.asString(item.get("lastSource"));
                    st.restore(normalized, updated, src != null ? src : "cache", "CACHE");
                    restored++;
                }
            }
            this.cachedBusOnlyStates = retained;
            if (restored > 0) {
                LOG.info("Restored " + restored + " cached bus-only KNX state(s) from " + file);
            }
        } catch (Exception ex) {
            LOG.log(Level.WARNING, "Could not load persisted KNX state from " + file + ": " + ex.getMessage());
        } finally {
            fileLock.unlock();
        }
    }

    public List<CoolingTimer> loadCoolingTimers() {
        return loadTimersSection("Cooling", () -> this.cachedCoolingTimers);
    }

    public List<ValloxTempTimer> loadValloxTempTimers() {
        return loadTimersSection("Vallox target temp", () -> this.cachedValloxTempTimers);
    }

    public boolean loadCo2AutoEnabled() {
        if (!enabled || !Files.exists(file)) {
            return false;
        }
        fileLock.lock();
        try {
            if (!ensureDiskSectionHydrated()) {
                return false;
            }
            return this.cachedCo2AutoEnabled;
        } catch (Exception ex) {
            LOG.log(Level.WARNING, "Could not load CO2 auto setting from " + file + ": " + ex.getMessage());
            return false;
        } finally {
            fileLock.unlock();
        }
    }

    public void saveCo2AutoEnabled(boolean co2AutoEnabled) {
        if (!enabled) return;
        fileLock.lock();
        try {
            if (!ensureDiskSectionHydrated()) {
                throw new UncheckedIOException(new IOException(
                        "Cannot persist CO2 auto setting because existing state file " + file + " could not be read"));
            }
            boolean prevEnabled = this.cachedCo2AutoEnabled;
            Map<String, Object> prevBus = this.cachedBusOnlyStates;
            boolean foldedBus = foldPendingBusStatesLocked();
            this.cachedCo2AutoEnabled = co2AutoEnabled;
            try {
                writeAtomically(true);
            } catch (RuntimeException ex) {
                this.cachedCo2AutoEnabled = prevEnabled;
                this.cachedBusOnlyStates = prevBus;
                if (foldedBus) {
                    busOnlyDirty.set(true);
                }
                throw ex;
            }
        } finally {
            fileLock.unlock();
        }
    }

    public boolean loadFireplaceAutoEnabled() {
        if (!enabled || !Files.exists(file)) {
            return true;
        }
        fileLock.lock();
        try {
            if (!ensureDiskSectionHydrated()) {
                return true;
            }
            return this.cachedFireplaceAutoEnabled;
        } catch (Exception ex) {
            LOG.log(Level.WARNING, "Could not load Automatic Fireplace mode setting from " + file + ": " + ex.getMessage());
            return true;
        } finally {
            fileLock.unlock();
        }
    }

    public void saveFireplaceAutoEnabled(boolean fireplaceAutoEnabled) {
        if (!enabled) return;
        fileLock.lock();
        try {
            if (!ensureDiskSectionHydrated()) {
                throw new UncheckedIOException(new IOException(
                        "Cannot persist Automatic Fireplace mode setting because existing state file "
                                + file + " could not be read"));
            }
            boolean prevEnabled = this.cachedFireplaceAutoEnabled;
            Map<String, Object> prevBus = this.cachedBusOnlyStates;
            boolean foldedBus = foldPendingBusStatesLocked();
            this.cachedFireplaceAutoEnabled = fireplaceAutoEnabled;
            try {
                writeAtomically(true);
            } catch (RuntimeException ex) {
                this.cachedFireplaceAutoEnabled = prevEnabled;
                this.cachedBusOnlyStates = prevBus;
                if (foldedBus) {
                    busOnlyDirty.set(true);
                }
                throw ex;
            }
        } finally {
            fileLock.unlock();
        }
    }

    private <T extends WeeklyTimer<T>> List<T> loadTimersSection(String label, Supplier<List<T>> getter) {
        if (!enabled || !Files.exists(file)) {
            return List.of();
        }
        fileLock.lock();
        try {
            boolean wasHydrated = initializedFromDisk;
            if (!ensureDiskSectionHydrated()) {
                return List.of();
            }
            List<T> timers = getter.get();
            if (!wasHydrated && !timers.isEmpty()) {
                LOG.info("Restored " + timers.size() + " " + label + " timer(s) from " + file);
            }
            return timers;
        } catch (Exception ex) {
            LOG.log(Level.WARNING, "Could not load " + label + " timers from " + file + ": " + ex.getMessage());
            return List.of();
        } finally {
            fileLock.unlock();
        }
    }

    /**
     * Schedules a coalesced, debounced persistence of bus-only states to avoid SD card write bursts.
     * Pending changes are flushed synchronously on {@link #close()}.
     */
    public void saveAsync(Map<String, GaValueState> states) {
        if (!enabled || closed || asyncSaver == null) return;
        this.pendingStates = states;
        busOnlyDirty.set(true);
        synchronized (asyncLock) {
            if (closed || pendingAsyncFuture != null) {
                return;
            }
            try {
                pendingAsyncFuture = asyncSaver.schedule(
                        this::flushPendingAsync, asyncDebounceMs, TimeUnit.MILLISECONDS);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void flushPendingAsync() {
        synchronized (asyncLock) {
            pendingAsyncFuture = null;
        }
        saveIfDirty();
    }

    private void saveIfDirty() {
        if (!enabled || !busOnlyDirty.get()) {
            return;
        }
        Map<String, GaValueState> target = this.pendingStates;
        if (target != null) {
            save(target);
        }
    }

    public void save(Map<String, GaValueState> states) {
        if (!enabled) return;
        fileLock.lock();
        try {
            if (!ensureDiskSectionHydrated()) {
                LOG.warning("Skipping KNX state save to " + file + " because existing file could not be read");
                return;
            }
            boolean wasDirty = busOnlyDirty.getAndSet(false);
            Map<String, Object> entries = buildBusOnlyEntries(states);
            if (entries.equals(this.cachedBusOnlyStates) && Files.exists(file)) {
                return;
            }
            Map<String, Object> prev = this.cachedBusOnlyStates;
            this.cachedBusOnlyStates = entries;
            boolean ok = false;
            try {
                ok = writeAtomically(false);
            } finally {
                if (!ok) {
                    this.cachedBusOnlyStates = prev;
                    if (wasDirty) {
                        busOnlyDirty.set(true);
                    }
                }
            }
        } finally {
            fileLock.unlock();
        }
    }

    public void saveCoolingTimers(List<CoolingTimer> timers) {
        saveTimersSection("Cooling timers", timers, () -> this.cachedCoolingTimers, v -> this.cachedCoolingTimers = v);
    }

    public void saveValloxTempTimers(List<ValloxTempTimer> timers) {
        saveTimersSection("Vallox temp timers", timers, () -> this.cachedValloxTempTimers, v -> this.cachedValloxTempTimers = v);
    }

    /**
     * Accumulates room-heating minutes for the given local month in memory only.
     * Flushed to disk on the 10-minute cadence via {@link #flushHeatingMinutesIfDirty()}
     * or piggybacked onto any other state save and {@link #close()}.
     */
    public void recordHeatingMinutes(YearMonth month, int minutes) {
        if (month == null || minutes <= 0) {
            return;
        }
        String key = month.toString();
        synchronized (heatingLock) {
            int cur = heatingMinutesByMonth.getOrDefault(key, 0);
            int next = (int) Math.min(Integer.MAX_VALUE, (long) cur + minutes);
            heatingMinutesByMonth.put(key, next);
            heatingMinutesRevision++;
            if (enabled) {
                heatingMinutesDirty.set(true);
            }
        }
    }

    public void initDemoHeatingMinutes(Map<String, Integer> demoMonths) {
        if (demoMonths == null) {
            return;
        }
        synchronized (heatingLock) {
            heatingMinutesByMonth.clear();
            for (Map.Entry<String, Integer> e : demoMonths.entrySet()) {
                if (e.getKey() != null && e.getValue() != null && e.getValue() >= 0) {
                    heatingMinutesByMonth.put(e.getKey(), e.getValue());
                }
            }
            heatingMinutesRevision++;
            heatingMinutesDirty.set(false);
        }
    }

    public boolean isHeatingMinutesDirty() {
        return enabled && heatingMinutesDirty.get();
    }

    public Map<String, Integer> heatingMinutesByMonth() {
        synchronized (heatingLock) {
            if (heatingMinutesByMonth.isEmpty()) {
                return Map.of();
            }
            return Collections.unmodifiableMap(new LinkedHashMap<>(heatingMinutesByMonth));
        }
    }

    /**
     * Accumulates estimated Vallox electric post-heater watt-minutes for the given local month in memory only.
     * Flushed to disk on the 10-minute cadence via {@link #flushHeatingMinutesIfDirty()}
     * or piggybacked onto any other state save and {@link #close()}.
     */
    public void recordValloxHeatingWattMinutes(YearMonth month, int wattMinutes) {
        if (month == null || wattMinutes <= 0) {
            return;
        }
        String key = month.toString();
        synchronized (heatingLock) {
            int cur = valloxHeatingWattMinutesByMonth.getOrDefault(key, 0);
            int next = (int) Math.min(Integer.MAX_VALUE, (long) cur + wattMinutes);
            valloxHeatingWattMinutesByMonth.put(key, next);
            heatingMinutesRevision++;
            if (enabled) {
                heatingMinutesDirty.set(true);
            }
        }
    }

    public void initDemoValloxHeatingWattMinutes(Map<String, Integer> demoMonths) {
        if (demoMonths == null) {
            return;
        }
        synchronized (heatingLock) {
            valloxHeatingWattMinutesByMonth.clear();
            for (Map.Entry<String, Integer> e : demoMonths.entrySet()) {
                if (e.getKey() != null && e.getValue() != null && e.getValue() >= 0) {
                    valloxHeatingWattMinutesByMonth.put(e.getKey(), e.getValue());
                }
            }
            heatingMinutesRevision++;
            heatingMinutesDirty.set(false);
        }
    }

    public Map<String, Integer> valloxHeatingWattMinutesByMonth() {
        synchronized (heatingLock) {
            if (valloxHeatingWattMinutesByMonth.isEmpty()) {
                return Map.of();
            }
            return Collections.unmodifiableMap(new LinkedHashMap<>(valloxHeatingWattMinutesByMonth));
        }
    }

    public void flushHeatingMinutesIfDirty() {
        if (!enabled || !heatingMinutesDirty.get()) {
            return;
        }
        fileLock.lock();
        try {
            if (!ensureDiskSectionHydrated()) {
                LOG.warning("Skipping heating minutes save to " + file
                        + " because existing file could not be read");
                return;
            }
            if (!heatingMinutesDirty.get()) {
                return;
            }
            Map<String, Object> prevBus = this.cachedBusOnlyStates;
            boolean foldedBus = foldPendingBusStatesLocked();
            boolean ok = writeAtomically(false);
            if (!ok) {
                this.cachedBusOnlyStates = prevBus;
                if (foldedBus) {
                    busOnlyDirty.set(true);
                }
            }
        } finally {
            fileLock.unlock();
        }
    }

    private <T extends WeeklyTimer<T>> void saveTimersSection(
            String label, List<T> timers, Supplier<List<T>> getter, Consumer<List<T>> setter
    ) {
        if (!enabled) return;
        fileLock.lock();
        try {
            if (!ensureDiskSectionHydrated()) {
                throw new UncheckedIOException(new IOException(
                        "Cannot persist " + label + " because existing state file " + file + " could not be read"));
            }
            List<T> prevTimers = getter.get();
            Map<String, Object> prevBus = this.cachedBusOnlyStates;
            boolean foldedBus = foldPendingBusStatesLocked();
            setter.accept(timers != null ? List.copyOf(timers) : List.of());
            try {
                writeAtomically(true);
            } catch (RuntimeException ex) {
                setter.accept(prevTimers);
                this.cachedBusOnlyStates = prevBus;
                if (foldedBus) {
                    busOnlyDirty.set(true);
                }
                throw ex;
            }
        } finally {
            fileLock.unlock();
        }
    }

    private boolean foldPendingBusStatesLocked() {
        if (!busOnlyDirty.getAndSet(false)) {
            return false;
        }
        Map<String, GaValueState> target = this.pendingStates;
        if (target == null) {
            return false;
        }
        this.cachedBusOnlyStates = buildBusOnlyEntries(target);
        return true;
    }

    private static Map<String, Object> buildBusOnlyEntries(Map<String, GaValueState> states) {
        Map<String, Object> entries = new LinkedHashMap<>();
        for (GroupAddressSpec spec : GroupAddressRegistry.all()) {
            if (spec.isBaosExposed()) continue;
            GaValueState st = states.get(spec.ga());
            if (st == null) continue;
            GaValueState.Snapshot snap = st.snapshot();
            if (snap.value() == null) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("value", snap.value());
            item.put("lastSource", snap.lastSource());
            item.put("updatedAt", snap.updatedAt() != null ? snap.updatedAt().toString() : null);
            entries.put(spec.ga(), item);
        }
        return entries;
    }

    @Override
    public void close() {
        closed = true;
        synchronized (asyncLock) {
            if (pendingAsyncFuture != null) {
                pendingAsyncFuture.cancel(false);
                pendingAsyncFuture = null;
            }
        }
        if (asyncSaver != null) {
            asyncSaver.shutdown();
            try {
                if (!asyncSaver.awaitTermination(3, TimeUnit.SECONDS)) {
                    asyncSaver.shutdownNow();
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                asyncSaver.shutdownNow();
            }
        }
        saveIfDirty();
        flushHeatingMinutesIfDirty();
    }

    /**
     * Hydrates previously saved sections from disk before the first write.
     * Returns {@code false} if an existing file could not be read due to an I/O error
     * (preventing callers from clobbering saved timers with empty lists).
     */
    private boolean ensureDiskSectionHydrated() {
        if (initializedFromDisk) {
            return true;
        }
        if (!Files.exists(file)) {
            initializedFromDisk = true;
            return true;
        }
        try {
            Map<String, Object> root = readRootQuietly();
            if (root != null) {
                if (cachedBusOnlyStates.isEmpty()) {
                    Map<String, Object> bus = Json.asObject(root.get("busOnlyStates"));
                    if (bus != null) {
                        cachedBusOnlyStates = new LinkedHashMap<>(bus);
                    }
                }
                if (cachedCoolingTimers.isEmpty()) {
                    cachedCoolingTimers = parseCoolingTimers(root.get("coolingTimers"));
                }
                if (cachedValloxTempTimers.isEmpty()) {
                    cachedValloxTempTimers = parseValloxTempTimers(root.get("valloxTempTimers"));
                }
                if (!cachedCo2AutoEnabled) {
                    cachedCo2AutoEnabled = Boolean.TRUE.equals(Json.asBoolean(root.get("co2AutoEnabled")));
                }
                Boolean loadedFireplaceAuto = Json.asBoolean(root.get("fireplaceAutoEnabled"));
                if (loadedFireplaceAuto != null) {
                    cachedFireplaceAutoEnabled = loadedFireplaceAuto;
                }
                Map<String, Integer> diskHeating = parseMonthlyIntMap(root.get("heatingMinutesByMonth"));
                Map<String, Integer> diskValloxHeating = parseMonthlyIntMap(root.get("valloxHeatingWattMinutesByMonth"));
                if (!diskHeating.isEmpty() || !diskValloxHeating.isEmpty()) {
                    synchronized (heatingLock) {
                        for (Map.Entry<String, Integer> e : diskHeating.entrySet()) {
                            int inMem = heatingMinutesByMonth.getOrDefault(e.getKey(), 0);
                            int merged = (int) Math.min(Integer.MAX_VALUE, (long) e.getValue() + inMem);
                            heatingMinutesByMonth.put(e.getKey(), merged);
                        }
                        for (Map.Entry<String, Integer> e : diskValloxHeating.entrySet()) {
                            int inMem = valloxHeatingWattMinutesByMonth.getOrDefault(e.getKey(), 0);
                            int merged = (int) Math.min(Integer.MAX_VALUE, (long) e.getValue() + inMem);
                            valloxHeatingWattMinutesByMonth.put(e.getKey(), merged);
                        }
                    }
                }
            }
            initializedFromDisk = true;
            return true;
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Could not hydrate existing KNX state from " + file + ": " + ex.getMessage());
            return false;
        } catch (RuntimeException ex) {
            LOG.log(Level.WARNING, "Existing KNX state file " + file + " is corrupt (" + ex.getMessage() + "); backing up before rewrite");
            AtomicJsonFile.backupCorruptFileQuietly(file);
            initializedFromDisk = true;
            return true;
        }
    }

    private Map<String, Object> readRootQuietly() throws IOException {
        String content = Files.readString(file, StandardCharsets.UTF_8).trim();
        if (content.isEmpty()) return null;
        return Json.parseObject(content);
    }

    private boolean writeAtomically(boolean throwOnError) {
        Map<String, Integer> heatingSnapshot;
        Map<String, Integer> valloxHeatingSnapshot;
        long heatingRevSnapshot;
        synchronized (heatingLock) {
            heatingSnapshot = heatingMinutesByMonth.isEmpty()
                    ? Map.of()
                    : new LinkedHashMap<>(heatingMinutesByMonth);
            valloxHeatingSnapshot = valloxHeatingWattMinutesByMonth.isEmpty()
                    ? Map.of()
                    : new LinkedHashMap<>(valloxHeatingWattMinutesByMonth);
            heatingRevSnapshot = heatingMinutesRevision;
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("savedAt", Instant.now().toString());
        root.put("busOnlyStates", cachedBusOnlyStates);
        if (!cachedCoolingTimers.isEmpty()) {
            root.put("coolingTimers", cachedCoolingTimers);
        }
        if (!cachedValloxTempTimers.isEmpty()) {
            root.put("valloxTempTimers", cachedValloxTempTimers);
        }
        if (cachedCo2AutoEnabled) {
            root.put("co2AutoEnabled", true);
        }
        if (!cachedFireplaceAutoEnabled) {
            root.put("fireplaceAutoEnabled", false);
        }
        if (!heatingSnapshot.isEmpty()) {
            root.put("heatingMinutesByMonth", heatingSnapshot);
        }
        if (!valloxHeatingSnapshot.isEmpty()) {
            root.put("valloxHeatingWattMinutesByMonth", valloxHeatingSnapshot);
        }
        try {
            AtomicJsonFile.write(file, Json.stringify(root));
            synchronized (heatingLock) {
                if (heatingMinutesRevision == heatingRevSnapshot) {
                    heatingMinutesDirty.set(false);
                }
            }
            return true;
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Could not persist KNX state to " + file + ": " + ex.getMessage());
            if (throwOnError) {
                throw new UncheckedIOException("Could not persist KNX state to " + file, ex);
            }
            return false;
        }
    }

    private static Map<String, Integer> parseMonthlyIntMap(Object raw) {
        Map<String, Object> obj = Json.asObject(raw);
        if (obj == null || obj.isEmpty()) {
            return Map.of();
        }
        Map<String, Integer> out = new TreeMap<>();
        for (Map.Entry<String, Object> e : obj.entrySet()) {
            String key = e.getKey();
            if (key == null) continue;
            try {
                String canonical = YearMonth.parse(key.trim()).toString();
                Integer mins = Json.asInt(e.getValue());
                if (mins != null && mins >= 0) {
                    out.put(canonical, mins);
                }
            } catch (DateTimeParseException | IllegalArgumentException ignored) {
                // Skip malformed month entry
            }
        }
        return out;
    }

    private static List<CoolingTimer> parseCoolingTimers(Object raw) {
        return parseWeeklyTimers(raw, (id, name, enabled, m, days, hour, minute) -> {
            Integer duration = Json.asInt(m.get("durationMinutes"));
            if (duration == null
                    || duration < CoolingTimer.MIN_DURATION_MINUTES
                    || duration > CoolingTimer.MAX_DURATION_MINUTES) {
                return null;
            }
            return new CoolingTimer(id, name, enabled, duration, days, hour, minute);
        });
    }

    private static List<ValloxTempTimer> parseValloxTempTimers(Object raw) {
        return parseWeeklyTimers(raw, (id, name, enabled, m, days, hour, minute) -> {
            Double tempC = Json.asDouble(m.get("targetTempC"));
            if (tempC == null) {
                return null;
            }
            double rounded = ValloxProtocol.validateAndRoundTargetTempC(tempC);
            return new ValloxTempTimer(id, name, enabled, rounded, days, hour, minute);
        });
    }

    @FunctionalInterface
    private interface WeeklyTimerParser<T extends WeeklyTimer<T>> {
        T parse(int id, String name, boolean enabled, Map<String, Object> rawMap, List<String> days, int hour, int minute);
    }

    private static <T extends WeeklyTimer<T>> List<T> parseWeeklyTimers(Object raw, WeeklyTimerParser<T> parser) {
        List<Object> list = Json.asList(raw);
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        List<T> out = new ArrayList<>(list.size());
        Set<Integer> seenIds = new HashSet<>();
        for (Object item : list) {
            try {
                Map<String, Object> m = Json.asObject(item);
                if (m == null) continue;
                Integer id = Json.asInt(m.get("id"));
                String name = Json.asString(m.get("name"));
                Boolean enabled = Json.asBoolean(m.get("enabled"));
                Integer hour = Json.asInt(m.get("hour"));
                Integer minute = Json.asInt(m.get("minute"));
                List<String> days = WeeklySchedule.normalizeLenientDays(Json.asList(m.get("daysOfWeek")));
                if (id == null || id <= 0 || !seenIds.add(id)
                        || name == null || name.isBlank() || name.trim().length() > 64
                        || hour == null || hour < 0 || hour > 23
                        || minute == null || minute < 0 || minute > 59
                        || days.isEmpty()) {
                    continue;
                }
                T parsed = parser.parse(id, name.trim(), !Boolean.FALSE.equals(enabled), m, days, hour, minute);
                if (parsed != null) {
                    out.add(parsed);
                }
            } catch (RuntimeException ignored) {
                // Skip individual malformed entry
            }
        }
        return List.copyOf(out);
    }
}
