package ee.knx.service;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Thread-safe bounded ring buffer of recent KNX bus telegrams for live monitoring.
 */
public final class TelegramLog {

    private static final int MAX_TELEGRAMS = 100;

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

    private final RingLog<TelegramRecord> ring = new RingLog<>(MAX_TELEGRAMS);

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
                RingLog.formatTime(now),
                now.toEpochMilli(),
                kind,
                source,
                destination,
                apci,
                decoded,
                label
        );
        ring.append(rec);
        return rec;
    }

    public long latestSeq() {
        return ring.latestSeq();
    }

    public List<Map<String, Object>> recentMaps() {
        return ring.recentMaps(TelegramRecord::toMap);
    }

    public List<Map<String, Object>> recentMapsSince(long sinceSeq) {
        return ring.recentMapsSince(sinceSeq, TelegramRecord::toMap);
    }
}
