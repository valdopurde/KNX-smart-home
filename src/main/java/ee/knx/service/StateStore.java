package ee.knx.service;

import ee.knx.json.Json;
import ee.knx.model.CoolingTimer;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.model.ValloxTempTimer;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Atomically persists and restores bus-only KNX states (e.g. per-room Away/Home) and
 * app-managed Vallox Cooling timers in knx-state.json so startup stays strictly passive
 * and local schedules survive restarts.
 */
public final class StateStore {

    private static final Logger LOG = Logger.getLogger(StateStore.class.getName());

    private final Path file;
    private final boolean enabled;
    private final Object fileLock = new Object();

    private Map<String, Object> cachedBusOnlyStates = new LinkedHashMap<>();
    private List<CoolingTimer> cachedCoolingTimers = List.of();
    private List<ValloxTempTimer> cachedValloxTempTimers = List.of();
    private boolean initializedFromDisk = false;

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
                Map<String, Object> root = readRootQuietly();
                if (root == null) return;
                this.cachedCoolingTimers = parseCoolingTimers(root.get("coolingTimers"));
                this.cachedValloxTempTimers = parseValloxTempTimers(root.get("valloxTempTimers"));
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
            }
        }
    }

    public List<CoolingTimer> loadCoolingTimers() {
        if (!enabled || !Files.exists(file)) {
            return List.of();
        }
        synchronized (fileLock) {
            try {
                Map<String, Object> root = readRootQuietly();
                if (root == null) return List.of();
                List<CoolingTimer> timers = parseCoolingTimers(root.get("coolingTimers"));
                this.cachedCoolingTimers = timers;
                if (this.cachedValloxTempTimers.isEmpty()) {
                    this.cachedValloxTempTimers = parseValloxTempTimers(root.get("valloxTempTimers"));
                }
                Map<String, Object> bus = Json.asObject(root.get("busOnlyStates"));
                if (bus != null && this.cachedBusOnlyStates.isEmpty()) {
                    this.cachedBusOnlyStates = new LinkedHashMap<>(bus);
                }
                this.initializedFromDisk = true;
                if (!timers.isEmpty()) {
                    LOG.info("Restored " + timers.size() + " Cooling timer(s) from " + file);
                }
                return timers;
            } catch (Exception ex) {
                LOG.log(Level.WARNING, "Could not load Cooling timers from " + file + ": " + ex.getMessage());
                return List.of();
            }
        }
    }

    public List<ValloxTempTimer> loadValloxTempTimers() {
        if (!enabled || !Files.exists(file)) {
            return List.of();
        }
        synchronized (fileLock) {
            try {
                Map<String, Object> root = readRootQuietly();
                if (root == null) return List.of();
                List<ValloxTempTimer> timers = parseValloxTempTimers(root.get("valloxTempTimers"));
                this.cachedValloxTempTimers = timers;
                if (this.cachedCoolingTimers.isEmpty()) {
                    this.cachedCoolingTimers = parseCoolingTimers(root.get("coolingTimers"));
                }
                Map<String, Object> bus = Json.asObject(root.get("busOnlyStates"));
                if (bus != null && this.cachedBusOnlyStates.isEmpty()) {
                    this.cachedBusOnlyStates = new LinkedHashMap<>(bus);
                }
                this.initializedFromDisk = true;
                if (!timers.isEmpty()) {
                    LOG.info("Restored " + timers.size() + " Vallox target temp timer(s) from " + file);
                }
                return timers;
            } catch (Exception ex) {
                LOG.log(Level.WARNING, "Could not load Vallox target temp timers from " + file + ": " + ex.getMessage());
                return List.of();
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
            ensureDiskSectionHydrated();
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
            this.cachedBusOnlyStates = entries;
            writeAtomically();
        }
    }

    public void saveCoolingTimers(List<CoolingTimer> timers) {
        if (!enabled) return;
        synchronized (fileLock) {
            ensureDiskSectionHydrated();
            this.cachedCoolingTimers = timers != null ? List.copyOf(timers) : List.of();
            writeAtomically();
        }
    }

    public void saveValloxTempTimers(List<ValloxTempTimer> timers) {
        if (!enabled) return;
        synchronized (fileLock) {
            ensureDiskSectionHydrated();
            this.cachedValloxTempTimers = timers != null ? List.copyOf(timers) : List.of();
            writeAtomically();
        }
    }

    private void ensureDiskSectionHydrated() {
        if (initializedFromDisk || !Files.exists(file)) {
            initializedFromDisk = true;
            return;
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
            }
        } catch (Exception ignored) {
        } finally {
            initializedFromDisk = true;
        }
    }

    private Map<String, Object> readRootQuietly() throws Exception {
        String content = Files.readString(file, StandardCharsets.UTF_8).trim();
        if (content.isEmpty()) return null;
        return Json.parseObject(content);
    }

    private void writeAtomically() {
        try {
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("savedAt", Instant.now().toString());
            root.put("busOnlyStates", cachedBusOnlyStates);
            if (!cachedCoolingTimers.isEmpty()) {
                root.put("coolingTimers", serializeCoolingTimers(cachedCoolingTimers));
            }
            if (!cachedValloxTempTimers.isEmpty()) {
                root.put("valloxTempTimers", serializeValloxTempTimers(cachedValloxTempTimers));
            }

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

    private static List<Map<String, Object>> serializeCoolingTimers(List<CoolingTimer> timers) {
        List<Map<String, Object>> list = new ArrayList<>(timers.size());
        for (CoolingTimer t : timers) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.id());
            m.put("name", t.name());
            m.put("enabled", t.enabled());
            m.put("durationMinutes", t.durationMinutes());
            m.put("daysOfWeek", t.daysOfWeek());
            m.put("hour", t.hour());
            m.put("minute", t.minute());
            list.add(m);
        }
        return list;
    }

    private static List<CoolingTimer> parseCoolingTimers(Object raw) {
        List<Object> list = Json.asList(raw);
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        List<CoolingTimer> out = new ArrayList<>(list.size());
        for (Object item : list) {
            Map<String, Object> m = Json.asObject(item);
            if (m == null) continue;
            Integer id = Json.asInt(m.get("id"));
            String name = Json.asString(m.get("name"));
            Boolean enabled = Json.asBoolean(m.get("enabled"));
            Integer duration = Json.asInt(m.get("durationMinutes"));
            Integer hour = Json.asInt(m.get("hour"));
            Integer minute = Json.asInt(m.get("minute"));
            List<Object> rawDays = Json.asList(m.get("daysOfWeek"));
            if (id == null || name == null || name.isBlank() || duration == null
                    || duration < CoolingTimer.MIN_DURATION_MINUTES || duration > CoolingTimer.MAX_DURATION_MINUTES
                    || hour == null || hour < 0 || hour > 23
                    || minute == null || minute < 0 || minute > 59
                    || rawDays == null || rawDays.isEmpty()) {
                continue;
            }
            List<String> days = new ArrayList<>();
            for (Object d : rawDays) {
                if (d != null) {
                    String s = d.toString().trim().toLowerCase();
                    if (TimerService.ORDERED_DAYS.contains(s) && !days.contains(s)) {
                        days.add(s);
                    }
                }
            }
            if (days.isEmpty()) continue;
            out.add(new CoolingTimer(id, name.trim(), !Boolean.FALSE.equals(enabled), duration, List.copyOf(days), hour, minute));
        }
        return List.copyOf(out);
    }

    private static List<Map<String, Object>> serializeValloxTempTimers(List<ValloxTempTimer> timers) {
        List<Map<String, Object>> list = new ArrayList<>(timers.size());
        for (ValloxTempTimer t : timers) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.id());
            m.put("name", t.name());
            m.put("enabled", t.enabled());
            m.put("targetTempC", t.targetTempC());
            m.put("daysOfWeek", t.daysOfWeek());
            m.put("hour", t.hour());
            m.put("minute", t.minute());
            list.add(m);
        }
        return list;
    }

    private static List<ValloxTempTimer> parseValloxTempTimers(Object raw) {
        List<Object> list = Json.asList(raw);
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        List<ValloxTempTimer> out = new ArrayList<>(list.size());
        for (Object item : list) {
            Map<String, Object> m = Json.asObject(item);
            if (m == null) continue;
            Integer id = Json.asInt(m.get("id"));
            String name = Json.asString(m.get("name"));
            Boolean enabled = Json.asBoolean(m.get("enabled"));
            Double tempC = Json.asDouble(m.get("targetTempC"));
            Integer hour = Json.asInt(m.get("hour"));
            Integer minute = Json.asInt(m.get("minute"));
            List<Object> rawDays = Json.asList(m.get("daysOfWeek"));
            if (id == null || name == null || name.isBlank() || tempC == null
                    || tempC < ValloxTempTimer.MIN_TEMP_C || tempC > ValloxTempTimer.MAX_TEMP_C
                    || hour == null || hour < 0 || hour > 23
                    || minute == null || minute < 0 || minute > 59
                    || rawDays == null || rawDays.isEmpty()) {
                continue;
            }
            List<String> days = new ArrayList<>();
            for (Object d : rawDays) {
                if (d != null) {
                    String s = d.toString().trim().toLowerCase();
                    if (TimerService.ORDERED_DAYS.contains(s) && !days.contains(s)) {
                        days.add(s);
                    }
                }
            }
            if (days.isEmpty()) continue;
            double rounded = Math.round(tempC * 2.0) / 2.0;
            out.add(new ValloxTempTimer(id, name.trim(), !Boolean.FALSE.equals(enabled), rounded, List.copyOf(days), hour, minute));
        }
        return List.copyOf(out);
    }
}
