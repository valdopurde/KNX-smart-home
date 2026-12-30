package ee.knx.co2;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.ZonedDateTime;

/**
 * In-memory simulated Sensirion SCD30 client for --demo mode and deterministic unit tests.
 */
public final class DemoCo2SensorClient implements Co2SensorClient {

    private sealed interface Behavior permits Behavior.Simulated, Behavior.Fixed, Behavior.Failing {
        enum Simulated implements Behavior {
            INSTANCE
        }

        record Fixed(Co2Reading reading) implements Behavior {}

        record Failing(IOException error) implements Behavior {}
    }

    private volatile Behavior behavior = Behavior.Simulated.INSTANCE;

    @Override
    public Co2Reading readMeasurement() throws IOException {
        return switch (this.behavior) {
            case Behavior.Failing f -> throw f.error();
            case Behavior.Fixed fixed -> fixed.reading();
            case Behavior.Simulated ignored -> {
                ZonedDateTime now = ZonedDateTime.now();
                int minuteOfDay = now.getHour() * 60 + now.getMinute();
                double co2 = simulatedCo2Ppm(now.getDayOfWeek().getValue(), minuteOfDay);
                yield new Co2Reading(co2, 21.8, 44.0);
            }
        };
    }

    public static double simulatedCo2Ppm(int dayOfWeek, int minuteOfDay) {
        double phase = (minuteOfDay / 1440.0) * Math.PI * 2.0;
        double base;
        if (dayOfWeek <= 5 && minuteOfDay >= 9 * 60 + 30 && minuteOfDay < 16 * 60) {
            // Weekday daytime Away -> settles near outdoor baseline
            base = 445.0 + 25.0 * Math.sin(phase);
        } else if (minuteOfDay >= 18 * 60 && minuteOfDay < 22 * 60 + 30) {
            // Evening living room occupancy peak
            double peak = Math.sin(((minuteOfDay - 18 * 60) / 270.0) * Math.PI);
            base = 640.0 + 240.0 * Math.max(0.0, peak);
        } else if (minuteOfDay >= 23 * 60 || minuteOfDay < 7 * 60) {
            // Overnight gentle drift
            base = 590.0 + 60.0 * Math.sin(phase + 0.8);
        } else {
            base = 540.0 + 70.0 * Math.sin(phase - 0.6);
        }
        return Math.round(Math.max(410.0, Math.min(1200.0, base)) * 10.0) / 10.0;
    }

    public void setReading(double co2Ppm, @Nullable Double tempC, @Nullable Double rhPct) {
        this.behavior = new Behavior.Fixed(new Co2Reading(co2Ppm, tempC, rhPct));
    }

    public void setError(IOException error) {
        this.behavior = new Behavior.Failing(error);
    }

    @Override
    public String sourceDescription() {
        return "SCD30 /dev/i2c-1 (simulated)";
    }
}
