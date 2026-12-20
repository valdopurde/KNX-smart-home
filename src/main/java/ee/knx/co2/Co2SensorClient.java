package ee.knx.co2;

import org.jspecify.annotations.Nullable;

import java.io.IOException;

/**
 * Read-only client for querying a local Sensirion SCD30 CO₂ sensor.
 */
public interface Co2SensorClient extends AutoCloseable {

    record Co2Reading(double co2Ppm, @Nullable Double tempC, @Nullable Double rhPct) {
        public Co2Reading {
            if (!Double.isFinite(co2Ppm)) {
                throw new IllegalArgumentException("co2Ppm must be finite");
            }
            tempC = (tempC != null && Double.isFinite(tempC)) ? tempC : null;
            rhPct = (rhPct != null && Double.isFinite(rhPct)) ? rhPct : null;
        }

        public int roundedPpm() {
            return (int) Math.round(co2Ppm);
        }
    }

    Co2Reading readMeasurement() throws IOException;

    String sourceDescription();

    @Override
    default void close() {}
}
