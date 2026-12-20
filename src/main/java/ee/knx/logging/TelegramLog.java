package ee.knx.logging;

import ee.knx.json.Json;
import ee.knx.json.JsonObject;
import ee.knx.util.RingLog;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Thread-safe bounded ring buffer of recent KNX bus telegrams for live monitoring.
 */
public final class TelegramLog {

    private static final int MAX_TELEGRAMS = 100;

    @JsonObject
    public record TelegramRecord(
            String time,
            long epochMs,
            String kind,
            String source,
            String destination,
            String apci,
            String decoded,
            String label
    ) {}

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

    public List<TelegramRecord> recent() {
        return ring.recent();
    }

    public List<TelegramRecord> recentSince(long sinceSeq) {
        return ring.recentSince(sinceSeq);
    }

    public List<Map<String, @Nullable Object>> recentMaps() {
        return ring.recentMaps(Json::toMap);
    }

    public List<Map<String, @Nullable Object>> recentMapsSince(long sinceSeq) {
        return ring.recentMapsSince(sinceSeq, Json::toMap);
    }
}
