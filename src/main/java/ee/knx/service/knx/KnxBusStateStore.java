package ee.knx.service.knx;

import ee.knx.json.Json;
import ee.knx.knx.GaValueState;
import ee.knx.knx.KnxValueCodec;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.util.AtomicJsonFile;
import ee.knx.util.FlushableStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Crash-safe persistence for bus-only KNX group address states ({@code knx-bus-state.json}).
 * Changes are marked dirty in memory and flushed on the 10-minute bucket rollover via
 * {@link #flushIfDirty()} and synchronously on {@link #close()}.
 */
public final class KnxBusStateStore implements FlushableStore {

    private static final Logger LOG = Logger.getLogger(KnxBusStateStore.class.getName());

    private final Path file;
    private final boolean enabled;
    private final ReentrantLock fileLock = new ReentrantLock();
    private final AtomicBoolean dirty = new AtomicBoolean(false);
    private volatile Map<String, GaValueState> pendingStates;
    private Map<String, Object> lastWrittenEntries = Map.of();

    public KnxBusStateStore(Path file, boolean enabled) {
        this.file = file;
        this.enabled = enabled && file != null;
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

    public void markDirty(Map<String, GaValueState> states) {
        if (!enabled || states == null) {
            return;
        }
        this.pendingStates = states;
        dirty.set(true);
    }

    @Override
    public boolean isDirty() {
        return enabled && dirty.get();
    }

    @Override
    public void flushIfDirty() {
        if (!isDirty()) {
            return;
        }
        Map<String, GaValueState> target = this.pendingStates;
        if (target != null) {
            save(target);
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
        flushIfDirty();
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
