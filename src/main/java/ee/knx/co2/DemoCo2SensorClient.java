package ee.knx.co2;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.ZonedDateTime;

/**
 * In-memory simulated Sensirion SCD30 client for --demo mode and deterministic unit tests.
 */
public final class DemoCo2SensorClient implements Co2SensorClient {

    private record OverrideState(@Nullable Co2Reading reading, @Nullable IOException nextError) {}

    private volatile @Nullable OverrideState overrideState = null;

    @Override
    public Co2Reading readMeasurement() throws IOException {
        OverrideState ov = this.overrideState;
        if (ov != null) {
            if (ov.nextError() != null) {
                throw ov.nextError();
            }
            if (ov.reading() != null) {
                return ov.reading();
            }
        }
        ZonedDateTime now = ZonedDateTime.now();
        int minuteOfDay = now.getHour() * 60 + now.getMinute();
        double co2 = simulatedCo2Ppm(now.getDayOfWeek().getValue(), minuteOfDay);
        return new Co2Reading(co2, 21.8, 44.0);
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
        this.overrideState = new OverrideState(new Co2Reading(co2Ppm, tempC, rhPct), null);
    }

    public void setError(@Nullable IOException error) {
        OverrideState cur = this.overrideState;
        this.overrideState = new OverrideState(cur != null ? cur.reading() : null, error);
    }

    @Override
    public String sourceDescription() {
        return "SCD30 /dev/i2c-1 (simulated)";
    }
}
