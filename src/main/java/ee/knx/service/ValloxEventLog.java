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
 * Thread-safe bounded ring buffer of recent Vallox WebSocket events (polls, writes, safety stops, errors).
 */
public final class ValloxEventLog {

    private static final int MAX_EVENTS = 100;
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    public record ValloxEventRecord(
            String time,
            long epochMs,
            String kind,
            String command,
            String summary,
            String details
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("time", time);
            m.put("epochMs", epochMs);
            m.put("kind", kind);
            m.put("command", command);
            m.put("summary", summary);
            m.put("details", details);
            return m;
        }
    }

    private final Deque<ValloxEventRecord> events = new ArrayDeque<>(MAX_EVENTS);
    private final Object lock = new Object();

    public ValloxEventRecord record(String kind, String command, String summary, String details) {
        Instant now = Instant.now();
        ValloxEventRecord rec = new ValloxEventRecord(
                TIME_FMT.format(now),
                now.toEpochMilli(),
                kind,
                command,
                summary != null ? summary : "",
                details != null ? details : ""
        );
        synchronized (lock) {
            events.addFirst(rec);
            while (events.size() > MAX_EVENTS) {
                events.removeLast();
            }
        }
        return rec;
    }

    public List<Map<String, Object>> recentMaps() {
        synchronized (lock) {
            List<Map<String, Object>> list = new ArrayList<>(events.size());
            for (ValloxEventRecord r : events) {
                list.add(r.toMap());
            }
            return list;
        }
    }
}
