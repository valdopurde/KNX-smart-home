package ee.knx.logging;

import ee.knx.json.Json;
import ee.knx.json.JsonObject;
import ee.knx.util.RingLog;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Thread-safe bounded ring buffer of recent Vallox WebSocket events (polls, writes, safety stops, errors).
 */
public final class ValloxEventLog {

    private static final int MAX_EVENTS = 100;

    @JsonObject
    public record ValloxEventRecord(
            String time,
            long epochMs,
            String kind,
            String command,
            String summary,
            String details
    ) {}

    private final RingLog<ValloxEventRecord> ring = new RingLog<>(MAX_EVENTS);

    public ValloxEventRecord record(String kind, String command, @Nullable String summary, @Nullable String details) {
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

    public List<ValloxEventRecord> recent() {
        return ring.recent();
    }

    public List<ValloxEventRecord> recentSince(long sinceSeq) {
        return ring.recentSince(sinceSeq);
    }

    public List<Map<String, @Nullable Object>> recentMaps() {
        return ring.recentMaps(Json::toMap);
    }

    public List<Map<String, @Nullable Object>> recentMapsSince(long sinceSeq) {
        return ring.recentMapsSince(sinceSeq, Json::toMap);
    }
}
