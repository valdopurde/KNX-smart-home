package ee.knx.service;

import ee.knx.json.Json;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Atomically persists and restores bus-only KNX states (e.g. per-room Away/Home) so startup
 * can stay strictly passive without transmitting GroupValueRead frames onto the bus.
 */
public final class StateStore {

    private static final Logger LOG = Logger.getLogger(StateStore.class.getName());

    private final Path file;
    private final boolean enabled;
    private final Object fileLock = new Object();

    public StateStore(Path file, boolean enabled) {
        this.file = file;
        this.enabled = enabled && file != null;
    }

    public void loadInto(Map<String, GaValueState> states) {
        if (!enabled || !Files.exists(file)) {
            return;
        }
        synchronized (fileLock) {
            try {
                String content = Files.readString(file, StandardCharsets.UTF_8).trim();
                if (content.isEmpty()) return;
                Map<String, Object> root = Json.parseObject(content);
                Map<String, Object> entries = Json.asObject(root.get("busOnlyStates"));
                if (entries == null) return;
                int restored = 0;
                for (Map.Entry<String, Object> e : entries.entrySet()) {
                    GroupAddressSpec spec = GroupAddressRegistry.byGa(e.getKey());
                    if (spec == null || spec.isBaosExposed()) continue;
                    Map<String, Object> item = Json.asObject(e.getValue());
                    if (item == null) continue;
                    Object normalized = KnxValueCodec.normalizeValue(spec.dpt(), item.get("value"));
                    if (normalized == null) continue;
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
                if (restored > 0) {
                    LOG.info("Restored " + restored + " cached bus-only KNX state(s) from " + file);
                }
            } catch (Exception ex) {
                LOG.log(Level.WARNING, "Could not load persisted KNX state from " + file + ": " + ex.getMessage());
            }
        }
    }

    public void saveAsync(Map<String, GaValueState> states) {
        if (!enabled) return;
        Thread.ofVirtual().name("knx-state-save").start(() -> save(states));
    }

    public void save(Map<String, GaValueState> states) {
        if (!enabled) return;
        synchronized (fileLock) {
            try {
                Map<String, Object> entries = new LinkedHashMap<>();
                for (GroupAddressSpec spec : GroupAddressRegistry.all()) {
                    if (spec.isBaosExposed()) continue;
                    GaValueState st = states.get(spec.ga());
                    if (st == null || st.value() == null) continue;
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("value", st.value());
                    item.put("lastSource", st.lastSource());
                    item.put("updatedAt", st.updatedAt() != null ? st.updatedAt().toString() : null);
                    entries.put(spec.ga(), item);
                }
                Map<String, Object> root = new LinkedHashMap<>();
                root.put("savedAt", Instant.now().toString());
                root.put("busOnlyStates", entries);

                Path parent = file.toAbsolutePath().getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Path tmp = file.resolveSibling(file.getFileName().toString() + ".tmp");
                Files.writeString(tmp, Json.stringify(root), StandardCharsets.UTF_8);
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception ex) {
                LOG.log(Level.WARNING, "Could not persist KNX state to " + file + ": " + ex.getMessage());
            }
        }
    }
}
