package ee.knx.service.knx;

import ee.knx.json.Json;
import ee.knx.json.JsonMap;
import ee.knx.knx.GaValueState;
import ee.knx.knx.KnxValueCodec;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.util.AtomicJsonFile;
import ee.knx.util.FlushableStore;
import org.jspecify.annotations.Nullable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.logging.Logger;

/**
 * In-memory persistence state for bus-only KNX group addresses ({@code knx-bus-state.json}).
 * Disk writes and I/O locking are handled centrally by {@code PeriodicDiskFlusher}.
 */
public final class KnxBusStateStore implements FlushableStore {

    private static final Logger LOG = Logger.getLogger(KnxBusStateStore.class.getName());

    private static final Path DISABLED_PATH = Path.of("disabled");

    private final Path file;
    private final boolean enabled;
    private final Object stateLock = new Object();
    private boolean dirty = false;
    private long revision = 0L;
    private volatile boolean hydrated = false;
    private @Nullable Map<String, GaValueState> pendingStates;
    private Map<String, Object> lastWrittenEntries = Map.of();
    private Map<String, Object> lastPreparedEntries = Map.of();

    public static KnxBusStateStore disabled() {
        return new KnxBusStateStore(DISABLED_PATH, false);
    }

    public KnxBusStateStore(Path file, boolean enabled) {
        this.file = file;
        this.enabled = enabled;
    }

    public void loadInto(Map<String, GaValueState> states) {
        if (!enabled) {
            return;
        }
        AtomicJsonFile.ReadResult result = AtomicJsonFile.readObject(file, "KNX bus state");
        if (!result.isSafeToOverwrite()) {
            return;
        }
        applyLoadedResult(result, states);
        hydrated = true;
    }

    private boolean ensureHydratedForWrite(Map<String, GaValueState> states) {
        if (hydrated) {
            return true;
        }
        AtomicJsonFile.ReadResult result = AtomicJsonFile.readObject(file, "KNX bus state");
        if (!result.isSafeToOverwrite()) {
            return false;
        }
        applyLoadedResult(result, states);
        hydrated = true;
        return true;
    }

    private void applyLoadedResult(AtomicJsonFile.ReadResult result, Map<String, GaValueState> states) {
        JsonMap root = result.root();
        if (result.status() != AtomicJsonFile.ReadStatus.OK || root == null) {
            return;
        }
        JsonMap entries = root.getObject("busOnlyStates");
        if (entries == null) {
            return;
        }
        Map<String, Object> retained = new LinkedHashMap<>();
        int restored = 0;
        for (String ga : entries.keySet()) {
            GroupAddressSpec spec = GroupAddressRegistry.byGa(ga);
            if (spec == null || spec.isBaosExposed()) continue;
            JsonMap item = entries.getObject(ga);
            if (item == null) continue;
            Object normalized = KnxValueCodec.normalizeValue(spec.dpt(), item.get("value"));
            if (normalized == null) continue;
            retained.put(spec.ga(), item);
            GaValueState st = states.get(spec.ga());
            if (st != null && st.value() == null) {
                String ts = item.getString("updatedAt");
                Instant updated;
                try {
                    updated = ts != null ? Instant.parse(ts) : Instant.now();
                } catch (Exception ignored) {
                    updated = Instant.now();
                }
                String src = item.getString("lastSource");
                st.restore(normalized, updated, src != null ? src : "cache", "CACHE");
                restored++;
            }
        }
        synchronized (stateLock) {
            this.lastWrittenEntries = retained;
        }
        if (restored > 0) {
            LOG.info("Restored " + restored + " cached bus-only KNX state(s) from " + file);
        }
    }

    public void markDirty(Map<String, GaValueState> states) {
        if (!enabled || states == null) {
            return;
        }
        synchronized (stateLock) {
            this.pendingStates = states;
            this.dirty = true;
            this.revision++;
        }
    }

    @Override
    public boolean isDirty() {
        if (!enabled) {
            return false;
        }
        synchronized (stateLock) {
            return dirty;
        }
    }

    @Override
    public @Nullable PreparedWrite prepareWrite() {
        if (!enabled) {
            return null;
        }
        Map<String, GaValueState> target;
        long revSnap;
        synchronized (stateLock) {
            if (!dirty || pendingStates == null) {
                return null;
            }
            target = pendingStates;
            revSnap = revision;
        }
        if (!ensureHydratedForWrite(target)) {
            return null;
        }
        Map<String, Object> previous;
        synchronized (stateLock) {
            previous = lastWrittenEntries;
        }
        Map<String, Object> entries = buildEntries(target);
        if (entries.equals(previous) && Files.exists(file)) {
            synchronized (stateLock) {
                if (revision == revSnap) {
                    dirty = false;
                }
            }
            return null;
        }
        synchronized (stateLock) {
            this.lastPreparedEntries = entries;
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("savedAt", Instant.now().toString());
        root.put("busOnlyStates", entries);
        return new PreparedWrite(file, Json.stringify(root), revSnap);
    }

    @Override
    public void markFlushed(long token) {
        synchronized (stateLock) {
            this.lastWrittenEntries = this.lastPreparedEntries;
            if (revision == token) {
                dirty = false;
            }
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
            JsonMap item = new JsonMap();
            item.put("value", snap.value());
            item.put("lastSource", snap.lastSource());
            item.put("updatedAt", snap.updatedAt() != null ? snap.updatedAt().toString() : null);
            entries.put(spec.ga(), item);
        }
        return entries;
    }
}
