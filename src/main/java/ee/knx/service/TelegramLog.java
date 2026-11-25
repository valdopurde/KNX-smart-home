package ee.knx.service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Thread-safe bounded ring buffer of recent KNX bus telegrams for live monitoring.
 */
public final class TelegramLog {

    private static final int MAX_TELEGRAMS = 100;
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    public record TelegramRecord(
            String time,
            long epochMs,
            String kind,
            String source,
            String destination,
            String apci,
            String decoded,
            String label
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("time", time);
            m.put("epochMs", epochMs);
            m.put("kind", kind);
            m.put("source", source);
            m.put("destination", destination);
            m.put("apci", apci);
            m.put("decoded", decoded);
            m.put("label", label);
            return m;
        }
    }

    private final Deque<TelegramRecord> telegrams = new ArrayDeque<>(MAX_TELEGRAMS);
    private final Object lock = new Object();

    public TelegramRecord record(
            String kind,
            String source,
            String destination,
            String apci,
            String decoded,
            String label
    ) {
        Instant now = Instant.now();
        TelegramRecord rec = new TelegramRecord(
                TIME_FMT.format(now),
                now.toEpochMilli(),
                kind,
                source,
                destination,
                apci,
                decoded,
                label
        );
        synchronized (lock) {
            telegrams.addFirst(rec);
            while (telegrams.size() > MAX_TELEGRAMS) {
                telegrams.removeLast();
            }
        }
        return rec;
    }

    public List<Map<String, Object>> recentMaps() {
        synchronized (lock) {
            List<Map<String, Object>> list = new ArrayList<>(telegrams.size());
            for (TelegramRecord r : telegrams) {
                list.add(r.toMap());
            }
            return list;
        }
    }
}
