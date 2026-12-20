package ee.knx.weather;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Objects;

/**
 * Deterministic offline weather provider for {@code --demo} mode representing typical Tallinn conditions.
 */
public final class DemoWeatherClient implements WeatherClient {

    @Override
    public WeatherBundle fetchDaytimeWeather(LocalDate today, ZoneId zoneId) {
        Objects.requireNonNull(today, "today must not be null");
        return new WeatherBundle(summaryFor(today.minusDays(1)), summaryFor(today));
    }

    private static DayWeatherSummary summaryFor(LocalDate date) {
        int doy = date.getDayOfYear();
        double seasonalAngle = 2.0 * Math.PI * (doy - 15) / 365.0;
        double baseTemp = 6.0 - 11.0 * Math.cos(seasonalAngle);
        double dailyWave = 2.5 * Math.sin(doy * 0.7);
        double avgTemp = Math.round((baseTemp + dailyWave) * 10.0) / 10.0;
        double avgRh = Math.round((76.0 + 10.0 * Math.cos(doy * 0.5)) * 10.0) / 10.0;
        double solarBase = 0.6 + 2.2 * Math.max(0.0, Math.sin(Math.PI * (doy - 20) / 300.0));
        double cloudFactor = 0.55 + 0.45 * Math.abs(Math.sin(doy * 1.1));
        double solarKwh = Math.round(solarBase * cloudFactor * 100.0) / 100.0;
        return new DayWeatherSummary(date, avgTemp, Math.max(30.0, Math.min(98.0, avgRh)), solarKwh);
    }
}
