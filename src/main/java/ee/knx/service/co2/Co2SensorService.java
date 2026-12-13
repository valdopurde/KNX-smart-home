package ee.knx.service.co2;

import ee.knx.co2.Co2SensorClient;
import ee.knx.logging.Co2EventLog;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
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

    private final Co2SensorClient client;
    private final Co2EventLog eventLog;
    private final BiConsumer<Co2SensorClient.Co2Reading, Instant> onReading;
    private final Runnable onStateChanged;
    private final ReentrantLock pollLock = new ReentrantLock();

    private volatile Co2SensorClient.Co2Reading latestReading;
    private volatile Instant lastReadingAt;
    private volatile Boolean connected;
    private volatile String lastError;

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
        this.client = Objects.requireNonNull(client, "client must not be null");
        this.eventLog = eventLog != null ? eventLog : new Co2EventLog();
        this.onReading = onReading;
        this.onStateChanged = onStateChanged;
    }

    public Co2SensorClient client() {
        return client;
    }

    public Co2EventLog eventLog() {
        return eventLog;
    }

    public Co2SensorClient.Co2Reading latestReading() {
        return latestReading;
    }

    public Instant lastReadingAt() {
        return lastReadingAt;
    }

    public boolean isConnected() {
        return Boolean.TRUE.equals(connected);
    }

    public String lastError() {
        return lastError;
    }

    public static Map<String, Object> toConnectionSnapshot(Co2SensorService service, int defaultI2cBus) {
        Map<String, Object> co2 = new LinkedHashMap<>();
        if (service != null) {
            Co2SensorClient.Co2Reading reading = service.latestReading();
            Instant lastReadingAt = service.lastReadingAt();
            co2.put("connected", service.isConnected());
            co2.put("source", service.client().sourceDescription());
            co2.put("co2Ppm", reading != null ? Math.round(reading.co2Ppm() * 10.0) / 10.0 : null);
            co2.put("tempC", reading != null && reading.tempC() != null
                    ? Math.round(reading.tempC() * 100.0) / 100.0 : null);
            co2.put("rhPct", reading != null && reading.rhPct() != null
                    ? Math.round(reading.rhPct() * 10.0) / 10.0 : null);
            co2.put("lastReadAt", lastReadingAt != null ? lastReadingAt.toString() : null);
            co2.put("error", service.lastError());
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
            boolean recovered = !Boolean.TRUE.equals(connected);
            this.latestReading = reading;
            this.lastReadingAt = now;
            this.connected = Boolean.TRUE;
            this.lastError = null;
            eventLog.recordReading(reading, now, client.sourceDescription());
            if (recovered) {
                LOG.info("CO2 sensor connected (" + client.sourceDescription() + "): "
                        + String.format(Locale.ROOT, "%.1f", reading.co2Ppm()) + " ppm");
            }
            if (onReading != null) {
                onReading.accept(reading, now);
            }
            if (onStateChanged != null) {
                onStateChanged.run();
            }
            return true;
        } catch (Exception ex) {
            String err = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            boolean errorChanged = !Objects.equals(Boolean.FALSE, connected) || !Objects.equals(err, lastError);
            this.connected = Boolean.FALSE;
            this.lastError = err;
            eventLog.recordError(err, Instant.now(), client.sourceDescription());
            if (errorChanged) {
                LOG.log(Level.WARNING, "CO2 sensor poll failed (" + client.sourceDescription() + "): " + err);
                if (onStateChanged != null) {
                    onStateChanged.run();
                }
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
