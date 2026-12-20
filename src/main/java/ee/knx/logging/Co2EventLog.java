package ee.knx.logging;

import ee.knx.co2.Co2SensorClient;
import ee.knx.json.Json;
import ee.knx.json.JsonObject;
import ee.knx.util.RingLog;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Thread-safe bounded ring buffer of recent SCD30 CO₂ sensor poll readings and errors.
 */
public final class Co2EventLog {

    private static final int MAX_EVENTS = 100;

    @JsonObject
    public record Co2EventRecord(
            String time,
            long epochMs,
            String kind,
            @Nullable Double co2Ppm,
            @Nullable Double tempC,
            @Nullable Double rhPct,
            String summary,
            String details
    ) {}

    private final RingLog<Co2EventRecord> ring = new RingLog<>(MAX_EVENTS);

    public Co2EventRecord recordReading(
            Co2SensorClient.Co2Reading reading, @Nullable Instant at, @Nullable String source) {
        Instant ts = at != null ? at : Instant.now();
        Double co2 = round1(reading.co2Ppm());
        Double temp = reading.tempC() != null ? round2(reading.tempC()) : null;
        Double rh = reading.rhPct() != null ? round1(reading.rhPct()) : null;
        String summary = String.format(
                Locale.ROOT,
                "CO2: %.1f ppm | Temp: %s | RH: %s",
                co2,
                temp != null ? String.format(Locale.ROOT, "%.2f °C", temp) : "—",
                rh != null ? String.format(Locale.ROOT, "%.1f %%", rh) : "—"
        );
        Co2EventRecord rec = new Co2EventRecord(
                RingLog.formatTime(ts),
                ts.toEpochMilli(),
                "RX",
                co2,
                temp,
                rh,
                summary,
                source != null ? source : ""
        );
        ring.append(rec);
        return rec;
    }

    public Co2EventRecord recordError(@Nullable String error, @Nullable Instant at, @Nullable String source) {
        Instant ts = at != null ? at : Instant.now();
        Co2EventRecord rec = new Co2EventRecord(
                RingLog.formatTime(ts),
                ts.toEpochMilli(),
                "ERR",
                null,
                null,
                null,
                error != null ? error : "Unknown error",
                source != null ? source : ""
        );
        ring.append(rec);
        return rec;
    }

    public long latestSeq() {
        return ring.latestSeq();
    }

    public List<Co2EventRecord> recent() {
        return ring.recent();
    }

    public List<Co2EventRecord> recentSince(long sinceSeq) {
        return ring.recentSince(sinceSeq);
    }

    public List<Map<String, @Nullable Object>> recentMaps() {
        return ring.recentMaps(Json::toMap);
    }

    public List<Map<String, @Nullable Object>> recentMapsSince(long sinceSeq) {
        return ring.recentMapsSince(sinceSeq, Json::toMap);
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
