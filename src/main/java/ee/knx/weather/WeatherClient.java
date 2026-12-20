package ee.knx.weather;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.LocalDate;
import java.time.ZoneId;

/**
 * Weather forecast & recent-observation client for daytime (05:30–23:00) heating finetuning inputs.
 */
public interface WeatherClient extends AutoCloseable {

    double TALLINN_LATITUDE = 59.436962;
    double TALLINN_LONGITUDE = 24.753574;
    String DEFAULT_TIMEZONE = "Europe/Tallinn";

    /**
     * Aggregated daytime (05:30–23:00) weather summary for a single calendar date.
     *
     * @param date                   local calendar date
     * @param avgTempC               daytime mean outdoor air temperature (°C)
     * @param avgRelativeHumidityPct daytime mean outdoor relative humidity (%)
     * @param solarSouthKwhM2        integrated vertical south-facing solar energy (kWh/m²)
     */
    record DayWeatherSummary(
            LocalDate date,
            double avgTempC,
            double avgRelativeHumidityPct,
            double solarSouthKwhM2
    ) {}

    /**
     * Pair of daytime weather summaries returned by a single 05:30 cycle fetch:
     * yesterday's observed/actuals and today's forecast.
     */
    record WeatherBundle(
            @Nullable DayWeatherSummary yesterday,
            DayWeatherSummary today
    ) {}

    /**
     * Fetches daytime (05:30–23:00) weather summaries for {@code today.minusDays(1)} and {@code today}
     * at the configured Tallinn coordinates.
     */
    WeatherBundle fetchDaytimeWeather(LocalDate today, @Nullable ZoneId zoneId) throws IOException;

    @Override
    default void close() {}
}
