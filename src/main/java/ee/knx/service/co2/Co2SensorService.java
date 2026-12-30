package ee.knx.service.co2;

import ee.knx.co2.Co2SensorClient;
import ee.knx.json.JsonMap;
import ee.knx.logging.Co2EventLog;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Serialized single-flight poller for the local SCD30 CO₂ sensor.
 */
public final class Co2SensorService implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(Co2SensorService.class.getName());

    private record TimedReading(Co2SensorClient.Co2Reading reading, Instant readAt) {}

    private sealed interface SensorState
            permits SensorState.Initial, SensorState.Connected, SensorState.Disconnected {
        record Initial() implements SensorState {}

        record Connected(TimedReading timedReading) implements SensorState {}

        record Disconnected(@Nullable TimedReading lastReading, String error) implements SensorState {}

        default @Nullable TimedReading latestTimedReading() {
            return switch (this) {
                case Initial ignored -> null;
                case Connected c -> c.timedReading();
                case Disconnected d -> d.lastReading();
            };
        }
    }

    private final Co2SensorClient client;
    private final Co2EventLog eventLog;
    private final BiConsumer<Co2SensorClient.Co2Reading, Instant> onReading;
    private final Runnable onStateChanged;
    private final ReentrantLock pollLock = new ReentrantLock();

    private volatile SensorState state = new SensorState.Initial();

    public Co2SensorService(
            Co2SensorClient client,
            BiConsumer<Co2SensorClient.Co2Reading, Instant> onReading,
            Runnable onStateChanged
    ) {
        this(client, new Co2EventLog(), onReading, onStateChanged);
    }

    public Co2SensorService(
            Co2SensorClient client,
            Co2EventLog eventLog,
            BiConsumer<Co2SensorClient.Co2Reading, Instant> onReading,
            Runnable onStateChanged
    ) {
        this.client = client;
        this.eventLog = eventLog;
        this.onReading = onReading;
        this.onStateChanged = onStateChanged;
    }

    public Co2SensorClient client() {
        return client;
    }

    public Co2EventLog eventLog() {
        return eventLog;
    }

    public Co2SensorClient.@Nullable Co2Reading latestReading() {
        TimedReading tr = state.latestTimedReading();
        return tr != null ? tr.reading() : null;
    }

    public @Nullable Instant lastReadingAt() {
        TimedReading tr = state.latestTimedReading();
        return tr != null ? tr.readAt() : null;
    }

    public boolean isConnected() {
        return state instanceof SensorState.Connected;
    }

    public @Nullable String lastError() {
        return state instanceof SensorState.Disconnected d ? d.error() : null;
    }

    public static JsonMap toConnectionSnapshot(
            @Nullable Co2SensorService service, int defaultI2cBus) {
        JsonMap co2 = new JsonMap();
        if (service != null) {
            SensorState snap = service.state;
            TimedReading tr = snap.latestTimedReading();
            Co2SensorClient.Co2Reading reading = tr != null ? tr.reading() : null;
            co2.put("connected", snap instanceof SensorState.Connected);
            co2.put("source", service.client().sourceDescription());
            co2.put("co2Ppm", reading != null ? Math.round(reading.co2Ppm() * 10.0) / 10.0 : null);
            co2.put("tempC", reading != null && reading.tempC() != null
                    ? Math.round(reading.tempC() * 100.0) / 100.0 : null);
            co2.put("rhPct", reading != null && reading.rhPct() != null
                    ? Math.round(reading.rhPct() * 10.0) / 10.0 : null);
            co2.put("lastReadAt", tr != null ? tr.readAt().toString() : null);
            co2.put("error", snap instanceof SensorState.Disconnected d ? d.error() : null);
        } else {
            co2.put("connected", false);
            co2.put("source", "SCD30 /dev/i2c-" + defaultI2cBus);
            co2.put("co2Ppm", null);
            co2.put("tempC", null);
            co2.put("rhPct", null);
            co2.put("lastReadAt", null);
            co2.put("error", null);
        }
        return co2;
    }

    /**
     * Poll the CO₂ sensor once (single-flight). Suppresses repeated identical error logs
     * while offline and logs once when connectivity changes.
     */
    public boolean pollQuietly() {
        if (!pollLock.tryLock()) {
            return false;
        }
        try {
            Co2SensorClient.Co2Reading reading = client.readMeasurement();
            Instant now = Instant.now();
            boolean recovered = !(this.state instanceof SensorState.Connected);
            this.state = new SensorState.Connected(new TimedReading(reading, now));
            eventLog.recordReading(reading, now, client.sourceDescription());
            if (recovered) {
                LOG.info("CO2 sensor connected (" + client.sourceDescription() + "): "
                        + String.format(Locale.ROOT, "%.1f", reading.co2Ppm()) + " ppm");
            }
            onReading.accept(reading, now);
            onStateChanged.run();
            return true;
        } catch (Exception ex) {
            String err = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            SensorState prev = this.state;
            boolean errorChanged = !(prev instanceof SensorState.Disconnected d) || !Objects.equals(err, d.error());
            this.state = new SensorState.Disconnected(prev.latestTimedReading(), err);
            eventLog.recordError(err, Instant.now(), client.sourceDescription());
            if (errorChanged) {
                LOG.log(Level.WARNING, "CO2 sensor poll failed (" + client.sourceDescription() + "): " + err);
                onStateChanged.run();
            }
            return false;
        } finally {
            pollLock.unlock();
        }
    }

    @Override
    public void close() {
        client.close();
    }
}
