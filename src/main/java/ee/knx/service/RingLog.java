package ee.knx.service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Thread-safe bounded newest-first ring buffer shared by AppLog, TelegramLog, and ValloxEventLog.
 * Evicts before inserting so the backing ArrayDeque never doubles past its configured capacity.
 */
final class RingLog<T> {

    static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    private final int maxEntries;
    private final Deque<T> entries;
    private final Object lock = new Object();

    RingLog(int maxEntries) {
        this.maxEntries = Math.max(1, maxEntries);
        this.entries = new ArrayDeque<>(this.maxEntries);
    }

    static String formatTime(Instant instant) {
        return TIME_FMT.format(instant);
    }

    void append(T entry) {
        synchronized (lock) {
            while (entries.size() >= maxEntries) {
                entries.removeLast();
            }
            entries.addFirst(entry);
        }
    }

    List<Map<String, Object>> recentMaps(Function<T, Map<String, Object>> mapper) {
        synchronized (lock) {
            List<Map<String, Object>> list = new ArrayList<>(entries.size());
            for (T entry : entries) {
                list.add(mapper.apply(entry));
            }
            return list;
        }
    }
}
