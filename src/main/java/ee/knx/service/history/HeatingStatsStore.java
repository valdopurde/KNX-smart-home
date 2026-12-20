package ee.knx.service.history;

import ee.knx.json.Json;
import ee.knx.util.AtomicJsonFile;
import ee.knx.util.FlushableStore;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.time.Instant;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * Thread-safe monthly accumulator for KNX heating minutes and Vallox post-heater watt-minutes
 * ({@code knx-heating-stats.json}). Disk writes and I/O locking are handled centrally by
 * {@code PeriodicDiskFlusher}.
 */
public final class HeatingStatsStore implements FlushableStore {

    private final @Nullable Path file;
    private final boolean enabled;
    private final Object lock = new Object();
    private final NavigableMap<String, Integer> heatingMinutesByMonth = new TreeMap<>();
    private final NavigableMap<String, Integer> valloxHeatingWattMinutesByMonth = new TreeMap<>();
    private boolean dirty = false;
    private long revision = 0L;
    private volatile boolean hydrated = false;

    public HeatingStatsStore(@Nullable Path file, boolean enabled) {
        this.file = file;
        this.enabled = enabled && file != null;
    }

    public void loadFromDisk() {
        if (!enabled) {
            return;
        }
        AtomicJsonFile.ReadResult result = AtomicJsonFile.readObject(file, "heating stats");
        if (!result.isSafeToOverwrite()) {
            return;
        }
        Map<String, @Nullable Object> root = result.root();
        if (result.status() == AtomicJsonFile.ReadStatus.OK && root != null) {
            Map<String, Integer> loadedHeating = parseMonthlyIntMap(root.get("heatingMinutesByMonth"));
            Map<String, Integer> loadedVallox = parseMonthlyIntMap(root.get("valloxHeatingWattMinutesByMonth"));
            synchronized (lock) {
                heatingMinutesByMonth.clear();
                heatingMinutesByMonth.putAll(loadedHeating);
                valloxHeatingWattMinutesByMonth.clear();
                valloxHeatingWattMinutesByMonth.putAll(loadedVallox);
                dirty = false;
            }
        }
        hydrated = true;
    }

    public void recordHeatingMinutes(YearMonth month, int minutes) {
        addMonthly(heatingMinutesByMonth, month, minutes);
    }

    public void recordValloxHeatingWattMinutes(YearMonth month, int wattMinutes) {
        addMonthly(valloxHeatingWattMinutesByMonth, month, wattMinutes);
    }

    public void initDemoHeatingMinutes(Map<String, Integer> demoMonths) {
        initDemo(heatingMinutesByMonth, demoMonths);
    }

    public void initDemoValloxHeatingWattMinutes(Map<String, Integer> demoMonths) {
        initDemo(valloxHeatingWattMinutesByMonth, demoMonths);
    }

    @Override
    public boolean isDirty() {
        if (!enabled) {
            return false;
        }
        synchronized (lock) {
            return dirty;
        }
    }

    public Map<String, Integer> heatingMinutesByMonth() {
        return copyMap(heatingMinutesByMonth);
    }

    public Map<String, Integer> valloxHeatingWattMinutesByMonth() {
        return copyMap(valloxHeatingWattMinutesByMonth);
    }

    @Override
    public @Nullable PreparedWrite prepareWrite() {
        if (!enabled || file == null || !ensureHydratedForWrite()) {
            return null;
        }
        Map<String, Integer> heatingSnap;
        Map<String, Integer> valloxSnap;
        long revSnap;
        synchronized (lock) {
            if (!dirty) {
                return null;
            }
            heatingSnap = heatingMinutesByMonth.isEmpty() ? Map.of() : new LinkedHashMap<>(heatingMinutesByMonth);
            valloxSnap = valloxHeatingWattMinutesByMonth.isEmpty()
                    ? Map.of()
                    : new LinkedHashMap<>(valloxHeatingWattMinutesByMonth);
            revSnap = revision;
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("savedAt", Instant.now().toString());
        if (!heatingSnap.isEmpty()) {
            root.put("heatingMinutesByMonth", heatingSnap);
        }
        if (!valloxSnap.isEmpty()) {
            root.put("valloxHeatingWattMinutesByMonth", valloxSnap);
        }
        return new PreparedWrite(file, Json.stringify(root), revSnap);
    }

    @Override
    public void markFlushed(long token) {
        synchronized (lock) {
            if (revision == token) {
                dirty = false;
            }
        }
    }

    private boolean ensureHydratedForWrite() {
        if (hydrated) {
            return true;
        }
        AtomicJsonFile.ReadResult result = AtomicJsonFile.readObject(file, "heating stats");
        if (!result.isSafeToOverwrite()) {
            return false;
        }
        Map<String, @Nullable Object> root = result.root();
        if (result.status() == AtomicJsonFile.ReadStatus.OK && root != null) {
            Map<String, Integer> diskHeating = parseMonthlyIntMap(root.get("heatingMinutesByMonth"));
            Map<String, Integer> diskVallox = parseMonthlyIntMap(root.get("valloxHeatingWattMinutesByMonth"));
            synchronized (lock) {
                mergeInto(heatingMinutesByMonth, diskHeating);
                mergeInto(valloxHeatingWattMinutesByMonth, diskVallox);
            }
        }
        hydrated = true;
        return true;
    }

    private void addMonthly(NavigableMap<String, Integer> map, YearMonth month, int delta) {
        if (month == null || delta <= 0) {
            return;
        }
        String key = month.toString();
        synchronized (lock) {
            int cur = map.getOrDefault(key, 0);
            int next = (int) Math.min(Integer.MAX_VALUE, (long) cur + delta);
            map.put(key, next);
            revision++;
            if (enabled) {
                dirty = true;
            }
        }
    }

    private void initDemo(NavigableMap<String, Integer> map, Map<String, Integer> demoMonths) {
        if (demoMonths == null) {
            return;
        }
        synchronized (lock) {
            map.clear();
            for (Map.Entry<String, Integer> e : demoMonths.entrySet()) {
                if (e.getKey() != null && e.getValue() != null && e.getValue() >= 0) {
                    map.put(e.getKey(), e.getValue());
                }
            }
            revision++;
            dirty = false;
        }
    }

    private Map<String, Integer> copyMap(NavigableMap<String, Integer> map) {
        synchronized (lock) {
            if (map.isEmpty()) {
                return Map.of();
            }
            return Collections.unmodifiableMap(new LinkedHashMap<>(map));
        }
    }

    private static void mergeInto(NavigableMap<String, Integer> target, Map<String, Integer> disk) {
        for (Map.Entry<String, Integer> e : disk.entrySet()) {
            int inMem = target.getOrDefault(e.getKey(), 0);
            int merged = (int) Math.min(Integer.MAX_VALUE, (long) e.getValue() + inMem);
            target.put(e.getKey(), merged);
        }
    }

    public static Map<String, Integer> parseMonthlyIntMap(@Nullable Object raw) {
        Map<String, @Nullable Object> obj = Json.asObject(raw);
        if (obj == null || obj.isEmpty()) {
            return Map.of();
        }
        Map<String, Integer> out = new TreeMap<>();
        for (Map.Entry<String, @Nullable Object> e : obj.entrySet()) {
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
}
