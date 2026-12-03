package ee.knx.service;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Thread-safe bounded ring buffer of recent Vallox WebSocket events (polls, writes, safety stops, errors).
 */
public final class ValloxEventLog {

    private static final int MAX_EVENTS = 100;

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

    private final RingLog<ValloxEventRecord> ring = new RingLog<>(MAX_EVENTS);

    public ValloxEventRecord record(String kind, String command, String summary, String details) {
        Instant now = Instant.now();
        ValloxEventRecord rec = new ValloxEventRecord(
                RingLog.formatTime(now),
                now.toEpochMilli(),
                kind,
                command,
                summary != null ? summary : "",
                details != null ? details : ""
        );
        ring.append(rec);
        return rec;
    }

    public long latestSeq() {
        return ring.latestSeq();
    }

    public List<Map<String, Object>> recentMaps() {
        return ring.recentMaps(ValloxEventRecord::toMap);
    }

    public List<Map<String, Object>> recentMapsSince(long sinceSeq) {
        return ring.recentMapsSince(sinceSeq, ValloxEventRecord::toMap);
    }
}
