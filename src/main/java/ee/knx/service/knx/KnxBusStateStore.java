package ee.knx.service.knx;

import ee.knx.json.Json;
import ee.knx.knx.GaValueState;
import ee.knx.knx.KnxValueCodec;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.util.AtomicJsonFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Crash-safe debounced persistence for bus-only KNX group address states ({@code knx-bus-state.json}).
 */
public final class KnxBusStateStore implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(KnxBusStateStore.class.getName());
    public static final long DEFAULT_ASYNC_DEBOUNCE_MS = 15_000L;

    private final Path file;
    private final boolean enabled;
    private final long asyncDebounceMs;
    private final ReentrantLock fileLock = new ReentrantLock();
    private final Object asyncLock = new Object();
    private final ScheduledExecutorService asyncSaver;
    private final AtomicBoolean dirty = new AtomicBoolean(false);
    private ScheduledFuture<?> pendingFuture;
    private volatile Map<String, GaValueState> pendingStates;
    private volatile boolean closed = false;
    private Map<String, Object> lastWrittenEntries = Map.of();

    public KnxBusStateStore(Path file, boolean enabled) {
        this(file, enabled, DEFAULT_ASYNC_DEBOUNCE_MS);
    }

    public KnxBusStateStore(Path file, boolean enabled, long asyncDebounceMs) {
        this.file = file;
        this.enabled = enabled && file != null;
        this.asyncDebounceMs = Math.max(0L, asyncDebounceMs);
        this.asyncSaver = this.enabled
                ? Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "knx-bus-state-saver");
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
            String content = Files.readString(file, StandardCharsets.UTF_8).trim();
            if (content.isEmpty()) {
                return;
            }
            Map<String, Object> root = Json.parseObject(content);
            Map<String, Object> entries = Json.asObject(root.get("busOnlyStates"));
            if (entries == null) {
                return;
            }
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
            this.lastWrittenEntries = retained;
            if (restored > 0) {
                LOG.info("Restored " + restored + " cached bus-only KNX state(s) from " + file);
            }
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Could not load persisted KNX bus state from " + file + ": " + ex.getMessage());
        } catch (RuntimeException ex) {
            LOG.log(Level.WARNING, "KNX bus state file " + file + " is corrupt ("
                    + ex.getMessage() + "); backing up before next write");
            AtomicJsonFile.backupCorruptFileQuietly(file);
        } finally {
            fileLock.unlock();
        }
    }

    public void saveAsync(Map<String, GaValueState> states) {
        if (!enabled || closed || asyncSaver == null) {
            return;
        }
        this.pendingStates = states;
        dirty.set(true);
        synchronized (asyncLock) {
            if (closed || pendingFuture != null) {
                return;
            }
            try {
                pendingFuture = asyncSaver.schedule(this::flushPendingAsync, asyncDebounceMs, TimeUnit.MILLISECONDS);
            } catch (RuntimeException ignored) {
            }
        }
    }

    public void save(Map<String, GaValueState> states) {
        if (!enabled || states == null) {
            return;
        }
        fileLock.lock();
        try {
            boolean wasDirty = dirty.getAndSet(false);
            Map<String, Object> entries = buildEntries(states);
            if (entries.equals(this.lastWrittenEntries) && Files.exists(file)) {
                return;
            }
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("savedAt", Instant.now().toString());
            root.put("busOnlyStates", entries);
            try {
                AtomicJsonFile.write(file, Json.stringify(root));
                this.lastWrittenEntries = entries;
            } catch (IOException ex) {
                if (wasDirty) {
                    dirty.set(true);
                }
                LOG.log(Level.WARNING, "Could not persist KNX bus state to " + file + ": " + ex.getMessage());
            }
        } finally {
            fileLock.unlock();
        }
    }

    @Override
    public void close() {
        closed = true;
        synchronized (asyncLock) {
            if (pendingFuture != null) {
                pendingFuture.cancel(false);
                pendingFuture = null;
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
    }

    private void flushPendingAsync() {
        synchronized (asyncLock) {
            pendingFuture = null;
        }
        saveIfDirty();
    }

    private void saveIfDirty() {
        if (!enabled || !dirty.get()) {
            return;
        }
        Map<String, GaValueState> target = this.pendingStates;
        if (target != null) {
            save(target);
        }
    }

    public static Map<String, Object> buildEntries(Map<String, GaValueState> states) {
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
}
