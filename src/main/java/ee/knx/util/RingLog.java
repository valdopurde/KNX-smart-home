package ee.knx.util;

import org.jspecify.annotations.Nullable;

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
 * Thread-safe bounded newest-first ring buffer shared by AppLog, TelegramLog, ValloxEventLog, and Co2EventLog.
 * Evicts before inserting so the backing ArrayDeque never doubles past its configured capacity.
 */
public final class RingLog<T> {

    public static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    private record Entry<T>(long seq, T value) {}

    private final int maxEntries;
    private final Deque<Entry<T>> entries;
    private final Object lock = new Object();
    private long seq = 0L;

    public RingLog(int maxEntries) {
        this.maxEntries = Math.max(1, maxEntries);
        this.entries = new ArrayDeque<>(this.maxEntries);
    }

    public static String formatTime(Instant instant) {
        return TIME_FMT.format(instant);
    }

    public long append(T entry) {
        synchronized (lock) {
            while (entries.size() >= maxEntries) {
                entries.removeLast();
            }
            long nextSeq = ++seq;
            entries.addFirst(new Entry<>(nextSeq, entry));
            return nextSeq;
        }
    }

    public long latestSeq() {
        synchronized (lock) {
            return seq;
        }
    }

    public List<T> recent() {
        return recentSince(0L);
    }

    public List<T> recentSince(long sinceSeq) {
        synchronized (lock) {
            if (entries.isEmpty()) {
                return List.of();
            }
            // If sinceSeq > seq, the server restarted with a fresh sequence counter: return full buffer.
            long effectiveSince = sinceSeq > seq ? 0L : sinceSeq;
            if (effectiveSince == seq) {
                return List.of();
            }
            List<T> list = new ArrayList<>();
            for (Entry<T> entry : entries) {
                if (entry.seq() <= effectiveSince) {
                    break;
                }
                list.add(entry.value());
            }
            return list;
        }
    }

    public List<Map<String, @Nullable Object>> recentMaps(Function<T, Map<String, @Nullable Object>> mapper) {
        return recentMapsSince(0L, mapper);
    }

    public List<Map<String, @Nullable Object>> recentMapsSince(
            long sinceSeq, Function<T, Map<String, @Nullable Object>> mapper) {
        List<T> items = recentSince(sinceSeq);
        if (items.isEmpty()) {
            return List.of();
        }
        List<Map<String, @Nullable Object>> list = new ArrayList<>(items.size());
        for (T item : items) {
            list.add(mapper.apply(item));
        }
        return list;
    }
}
