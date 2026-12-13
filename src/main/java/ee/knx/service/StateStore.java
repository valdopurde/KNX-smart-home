package ee.knx.service;

import ee.knx.json.Json;
import ee.knx.knx.GaValueState;
import ee.knx.model.CoolingTimer;
import ee.knx.model.ValloxTempTimer;
import ee.knx.model.WeeklyTimer;
import ee.knx.util.AtomicJsonFile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * Crash-safe debounced persistence engine for {@code knx-state.json}: coordinates disk hydration,
 * atomic writes, rollback on failure, and debounced bus-only state flushing.
 * JSON section encoding lives in {@link StateStoreCodec}; monthly counters in {@link MonthlyCounterStore}.
 */
public final class StateStore implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(StateStore.class.getName());
    public static final long DEFAULT_ASYNC_DEBOUNCE_MS = 15_000L;

    private final Path file;
    private final boolean enabled;
    private final long asyncDebounceMs;
    private final ReentrantLock fileLock = new ReentrantLock();
    private final Object asyncLock = new Object();
    private final ScheduledExecutorService asyncSaver;
    private final AtomicBoolean busOnlyDirty = new AtomicBoolean(false);
    private final MonthlyCounterStore counters;
    private ScheduledFuture<?> pendingAsyncFuture;
    private volatile Map<String, GaValueState> pendingStates;
    private volatile boolean closed = false;

    private Map<String, Object> cachedBusOnlyStates = new LinkedHashMap<>();
    private List<CoolingTimer> cachedCoolingTimers = List.of();
    private List<ValloxTempTimer> cachedValloxTempTimers = List.of();
    private boolean cachedCo2AutoEnabled = false;
    private boolean cachedFireplaceAutoEnabled = true;
    private boolean initializedFromDisk = false;

    public StateStore(Path file, boolean enabled) {
        this(file, enabled, DEFAULT_ASYNC_DEBOUNCE_MS);
    }

    StateStore(Path file, boolean enabled, long asyncDebounceMs) {
        this.file = file;
        this.enabled = enabled && file != null;
        this.asyncDebounceMs = Math.max(0L, asyncDebounceMs);
        this.counters = new MonthlyCounterStore(this.enabled);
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
            StateStoreCodec.DecodedState decoded = StateStoreCodec.decode(root);
            this.cachedCoolingTimers = decoded.coolingTimers();
            this.cachedValloxTempTimers = decoded.valloxTempTimers();
            this.cachedCo2AutoEnabled = decoded.co2AutoEnabled();
            this.cachedFireplaceAutoEnabled = decoded.fireplaceAutoEnabled() != null
                    ? decoded.fireplaceAutoEnabled()
                    : true;
            counters.replaceFromDisk(decoded.heatingMinutesByMonth(), decoded.valloxHeatingWattMinutesByMonth());
            this.initializedFromDisk = true;

            if (decoded.rawBusOnlyStates() == null) return;
            StateStoreCodec.BusRestoreResult result =
                    StateStoreCodec.restoreBusOnlyStates(decoded.rawBusOnlyStates(), states);
            this.cachedBusOnlyStates = result.retainedEntries();
            if (result.restoredCount() > 0) {
                LOG.info("Restored " + result.restoredCount() + " cached bus-only KNX state(s) from " + file);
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
        return loadBooleanSection("CO2 auto setting", false, () -> this.cachedCo2AutoEnabled);
    }

    public void saveCo2AutoEnabled(boolean co2AutoEnabled) {
        saveSectionLocked("CO2 auto setting", co2AutoEnabled,
                () -> this.cachedCo2AutoEnabled, v -> this.cachedCo2AutoEnabled = v);
    }

    public boolean loadFireplaceAutoEnabled() {
        return loadBooleanSection("Automatic Fireplace mode setting", true, () -> this.cachedFireplaceAutoEnabled);
    }

    public void saveFireplaceAutoEnabled(boolean fireplaceAutoEnabled) {
        saveSectionLocked("Automatic Fireplace mode setting", fireplaceAutoEnabled,
                () -> this.cachedFireplaceAutoEnabled, v -> this.cachedFireplaceAutoEnabled = v);
    }

    public void saveCoolingTimers(List<CoolingTimer> timers) {
        List<CoolingTimer> copy = timers != null ? List.copyOf(timers) : List.of();
        saveSectionLocked("Cooling timers", copy,
                () -> this.cachedCoolingTimers, v -> this.cachedCoolingTimers = v);
    }

    public void saveValloxTempTimers(List<ValloxTempTimer> timers) {
        List<ValloxTempTimer> copy = timers != null ? List.copyOf(timers) : List.of();
        saveSectionLocked("Vallox temp timers", copy,
                () -> this.cachedValloxTempTimers, v -> this.cachedValloxTempTimers = v);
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

    public void save(Map<String, GaValueState> states) {
        if (!enabled) return;
        fileLock.lock();
        try {
            if (!ensureDiskSectionHydrated()) {
                LOG.warning("Skipping KNX state save to " + file + " because existing file could not be read");
                return;
            }
            boolean wasDirty = busOnlyDirty.getAndSet(false);
            Map<String, Object> entries = StateStoreCodec.buildBusOnlyEntries(states);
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

    public void recordHeatingMinutes(YearMonth month, int minutes) {
        counters.recordHeatingMinutes(month, minutes);
    }

    public void initDemoHeatingMinutes(Map<String, Integer> demoMonths) {
        counters.initDemoHeatingMinutes(demoMonths);
    }

    public boolean isHeatingMinutesDirty() {
        return counters.isDirty();
    }

    public Map<String, Integer> heatingMinutesByMonth() {
        return counters.heatingMinutesByMonth();
    }

    public void recordValloxHeatingWattMinutes(YearMonth month, int wattMinutes) {
        counters.recordValloxHeatingWattMinutes(month, wattMinutes);
    }

    public void initDemoValloxHeatingWattMinutes(Map<String, Integer> demoMonths) {
        counters.initDemoValloxHeatingWattMinutes(demoMonths);
    }

    public Map<String, Integer> valloxHeatingWattMinutesByMonth() {
        return counters.valloxHeatingWattMinutesByMonth();
    }

    public void flushHeatingMinutesIfDirty() {
        if (!counters.isDirty()) {
            return;
        }
        fileLock.lock();
        try {
            if (!ensureDiskSectionHydrated()) {
                LOG.warning("Skipping heating minutes save to " + file
                        + " because existing file could not be read");
                return;
            }
            if (!counters.isDirty()) {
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

    private boolean loadBooleanSection(String label, boolean defaultValue, Supplier<Boolean> getter) {
        if (!enabled || !Files.exists(file)) {
            return defaultValue;
        }
        fileLock.lock();
        try {
            if (!ensureDiskSectionHydrated()) {
                return defaultValue;
            }
            return getter.get();
        } catch (Exception ex) {
            LOG.log(Level.WARNING, "Could not load " + label + " from " + file + ": " + ex.getMessage());
            return defaultValue;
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

    private <T> void saveSectionLocked(String label, T nextValue, Supplier<T> getter, Consumer<T> setter) {
        if (!enabled) return;
        fileLock.lock();
        try {
            if (!ensureDiskSectionHydrated()) {
                throw new UncheckedIOException(new IOException(
                        "Cannot persist " + label + " because existing state file " + file + " could not be read"));
            }
            T prevValue = getter.get();
            Map<String, Object> prevBus = this.cachedBusOnlyStates;
            boolean foldedBus = foldPendingBusStatesLocked();
            setter.accept(nextValue);
            try {
                writeAtomically(true);
            } catch (RuntimeException ex) {
                setter.accept(prevValue);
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

    private boolean foldPendingBusStatesLocked() {
        if (!busOnlyDirty.getAndSet(false)) {
            return false;
        }
        Map<String, GaValueState> target = this.pendingStates;
        if (target == null) {
            return false;
        }
        this.cachedBusOnlyStates = StateStoreCodec.buildBusOnlyEntries(target);
        return true;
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
                StateStoreCodec.DecodedState decoded = StateStoreCodec.decode(root);
                if (cachedBusOnlyStates.isEmpty() && decoded.rawBusOnlyStates() != null) {
                    cachedBusOnlyStates = decoded.rawBusOnlyStates();
                }
                if (cachedCoolingTimers.isEmpty()) {
                    cachedCoolingTimers = decoded.coolingTimers();
                }
                if (cachedValloxTempTimers.isEmpty()) {
                    cachedValloxTempTimers = decoded.valloxTempTimers();
                }
                if (!cachedCo2AutoEnabled) {
                    cachedCo2AutoEnabled = decoded.co2AutoEnabled();
                }
                if (decoded.fireplaceAutoEnabled() != null) {
                    cachedFireplaceAutoEnabled = decoded.fireplaceAutoEnabled();
                }
                counters.mergeFromDisk(decoded.heatingMinutesByMonth(), decoded.valloxHeatingWattMinutesByMonth());
            }
            initializedFromDisk = true;
            return true;
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Could not hydrate existing KNX state from " + file + ": " + ex.getMessage());
            return false;
        } catch (RuntimeException ex) {
            LOG.log(Level.WARNING, "Existing KNX state file " + file + " is corrupt ("
                    + ex.getMessage() + "); backing up before rewrite");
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
        MonthlyCounterStore.WriteSnapshot counterSnap = counters.snapshotForWrite();
        Map<String, Object> root = StateStoreCodec.encode(
                cachedBusOnlyStates,
                cachedCoolingTimers,
                cachedValloxTempTimers,
                cachedCo2AutoEnabled,
                cachedFireplaceAutoEnabled,
                counterSnap.heatingMinutesByMonth(),
                counterSnap.valloxHeatingWattMinutesByMonth());
        try {
            AtomicJsonFile.write(file, Json.stringify(root));
            counters.markFlushedIfRevisionMatches(counterSnap.revision());
            return true;
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Could not persist KNX state to " + file + ": " + ex.getMessage());
            if (throwOnError) {
                throw new UncheckedIOException("Could not persist KNX state to " + file, ex);
            }
            return false;
        }
    }
}
