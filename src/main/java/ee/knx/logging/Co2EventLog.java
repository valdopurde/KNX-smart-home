package ee.knx.logging;

import ee.knx.co2.Co2SensorClient;
import ee.knx.json.Json;
import ee.knx.json.JsonMap;
import ee.knx.json.JsonObject;
import ee.knx.json.JsonProperty;
import ee.knx.util.RingLog;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * Thread-safe bounded ring buffer of recent SCD30 CO₂ sensor poll readings and errors.
 */
public final class Co2EventLog {

    private static final int MAX_EVENTS = 100;

    public sealed interface Co2Event permits Co2Event.Reading, Co2Event.Error {
        String time();

        long epochMs();

        String kind();

        String summary();

        String details();

        @JsonObject
        record Reading(
                String time,
                long epochMs,
                double co2Ppm,
                @Nullable Double tempC,
                @Nullable Double rhPct,
                String summary,
                String details
        ) implements Co2Event {
            @Override
            @JsonProperty("kind")
            public String kind() {
                return "RX";
            }
        }

        @JsonObject
        record Error(
                String time,
                long epochMs,
                String summary,
                String details
        ) implements Co2Event {
            @Override
            @JsonProperty("kind")
            public String kind() {
                return "ERR";
            }
        }
    }

    private final RingLog<Co2Event> ring = new RingLog<>(MAX_EVENTS);

    public Co2Event.Reading recordReading(
            Co2SensorClient.Co2Reading reading, @Nullable Instant at, @Nullable String source) {
        Instant ts = at != null ? at : Instant.now();
        double co2 = round1(reading.co2Ppm());
        Double temp = reading.tempC() != null ? round2(reading.tempC()) : null;
        Double rh = reading.rhPct() != null ? round1(reading.rhPct()) : null;
        String summary = String.format(
                Locale.ROOT,
                "CO2: %.1f ppm | Temp: %s | RH: %s",
                co2,
                temp != null ? String.format(Locale.ROOT, "%.2f °C", temp) : "—",
                rh != null ? String.format(Locale.ROOT, "%.1f %%", rh) : "—"
        );
        Co2Event.Reading rec = new Co2Event.Reading(
                RingLog.formatTime(ts),
                ts.toEpochMilli(),
                co2,
                temp,
                rh,
                summary,
                source != null ? source : ""
        );
        ring.append(rec);
        return rec;
    }

    public Co2Event.Error recordError(@Nullable String error, @Nullable Instant at, @Nullable String source) {
        Instant ts = at != null ? at : Instant.now();
        Co2Event.Error rec = new Co2Event.Error(
                RingLog.formatTime(ts),
                ts.toEpochMilli(),
                error != null ? error : "Unknown error",
                source != null ? source : ""
        );
        ring.append(rec);
        return rec;
    }

    public long latestSeq() {
        return ring.latestSeq();
    }

    public List<Co2Event> recent() {
        return ring.recent();
    }

    public List<Co2Event> recentSince(long sinceSeq) {
        return ring.recentSince(sinceSeq);
    }

    public List<JsonMap> recentMaps() {
        return ring.recentMaps(Json::toMap);
    }

    public List<JsonMap> recentMapsSince(long sinceSeq) {
        return ring.recentMapsSince(sinceSeq, Json::toMap);
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
