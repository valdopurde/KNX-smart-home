package ee.knx.service;

import java.time.YearMonth;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Thread-safe in-memory accumulator for monthly KNX heating minutes and Vallox post-heater
 * watt-minutes, tracking revision &amp; dirty state for periodic persistence by {@link StateStore}.
 */
final class MonthlyCounterStore {

    record WriteSnapshot(
            Map<String, Integer> heatingMinutesByMonth,
            Map<String, Integer> valloxHeatingWattMinutesByMonth,
            long revision
    ) {}

    private final boolean persistenceEnabled;
    private final Object lock = new Object();
    private final AtomicBoolean dirty = new AtomicBoolean(false);
    private final NavigableMap<String, Integer> heatingMinutesByMonth = new TreeMap<>();
    private final NavigableMap<String, Integer> valloxHeatingWattMinutesByMonth = new TreeMap<>();
    private long revision = 0L;

    MonthlyCounterStore(boolean persistenceEnabled) {
        this.persistenceEnabled = persistenceEnabled;
    }

    void recordHeatingMinutes(YearMonth month, int minutes) {
        addMonthly(heatingMinutesByMonth, month, minutes);
    }

    void recordValloxHeatingWattMinutes(YearMonth month, int wattMinutes) {
        addMonthly(valloxHeatingWattMinutesByMonth, month, wattMinutes);
    }

    void initDemoHeatingMinutes(Map<String, Integer> demoMonths) {
        initDemo(heatingMinutesByMonth, demoMonths);
    }

    void initDemoValloxHeatingWattMinutes(Map<String, Integer> demoMonths) {
        initDemo(valloxHeatingWattMinutesByMonth, demoMonths);
    }

    boolean isDirty() {
        return persistenceEnabled && dirty.get();
    }

    Map<String, Integer> heatingMinutesByMonth() {
        return copyMap(heatingMinutesByMonth);
    }

    Map<String, Integer> valloxHeatingWattMinutesByMonth() {
        return copyMap(valloxHeatingWattMinutesByMonth);
    }

    void replaceFromDisk(Map<String, Integer> loadedHeating, Map<String, Integer> loadedValloxHeating) {
        synchronized (lock) {
            heatingMinutesByMonth.clear();
            heatingMinutesByMonth.putAll(loadedHeating);
            valloxHeatingWattMinutesByMonth.clear();
            valloxHeatingWattMinutesByMonth.putAll(loadedValloxHeating);
            dirty.set(false);
        }
    }

    void mergeFromDisk(Map<String, Integer> diskHeating, Map<String, Integer> diskValloxHeating) {
        if (diskHeating.isEmpty() && diskValloxHeating.isEmpty()) {
            return;
        }
        synchronized (lock) {
            mergeInto(heatingMinutesByMonth, diskHeating);
            mergeInto(valloxHeatingWattMinutesByMonth, diskValloxHeating);
        }
    }

    WriteSnapshot snapshotForWrite() {
        synchronized (lock) {
            Map<String, Integer> heating = heatingMinutesByMonth.isEmpty()
                    ? Map.of()
                    : new LinkedHashMap<>(heatingMinutesByMonth);
            Map<String, Integer> vallox = valloxHeatingWattMinutesByMonth.isEmpty()
                    ? Map.of()
                    : new LinkedHashMap<>(valloxHeatingWattMinutesByMonth);
            return new WriteSnapshot(heating, vallox, revision);
        }
    }

    void markFlushedIfRevisionMatches(long writtenRevision) {
        synchronized (lock) {
            if (revision == writtenRevision) {
                dirty.set(false);
            }
        }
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
            if (persistenceEnabled) {
                dirty.set(true);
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
            dirty.set(false);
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
}
