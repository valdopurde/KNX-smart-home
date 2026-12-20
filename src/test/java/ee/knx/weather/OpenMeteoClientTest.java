package ee.knx.weather;

import ee.knx.http.InMemoryHttpClient;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class OpenMeteoClientTest {

    @Test
    void fetchesAndAggregatesDaytimeWeatherWithVerticalSouthSolarForTallinn() throws Exception {
        LocalDate yesterday = LocalDate.of(2026, 12, 19);
        LocalDate today = LocalDate.of(2026, 12, 20);
        String payload = buildHourlyJson(yesterday, -2.0, 84.0, 40.0, today, 1.0, 76.0, 120.0);

        AtomicReference<String> seenUrl = new AtomicReference<>();
        InMemoryHttpClient http = new InMemoryHttpClient(req -> {
            seenUrl.set(req.uri().toString());
            return InMemoryHttpClient.StubResponse.json(200, payload);
        });

        try (OpenMeteoClient client = new OpenMeteoClient(
                "https://open-meteo.test",
                WeatherClient.TALLINN_LATITUDE,
                WeatherClient.TALLINN_LONGITUDE,
                http)) {
            WeatherClient.WeatherBundle bundle = client.fetchDaytimeWeather(today, ZoneId.of("Europe/Tallinn"));

            String url = seenUrl.get();
            assertNotNull(url);
            assertTrue(url.contains("latitude=59.436962"), url);
            assertTrue(url.contains("longitude=24.753574"), url);
            assertTrue(url.contains("global_tilted_irradiance"), url);
            assertTrue(url.contains("tilt=90&azimuth=0"), url);
            assertTrue(url.contains("past_days=1&forecast_days=1"), url);

            assertNotNull(bundle.yesterday());
            assertEquals(yesterday, bundle.yesterday().date());
            assertEquals(-2.0, bundle.yesterday().avgTempC(), 0.01);
            assertEquals(84.0, bundle.yesterday().avgRelativeHumidityPct(), 0.01);
            // 17.5 daytime hours (06:00 half + 07..23 full) * 40 W/m² / 1000 = 0.70 kWh/m²
            assertEquals(0.70, bundle.yesterday().solarSouthKwhM2(), 0.01);

            assertNotNull(bundle.today());
            assertEquals(today, bundle.today().date());
            assertEquals(1.0, bundle.today().avgTempC(), 0.01);
            assertEquals(76.0, bundle.today().avgRelativeHumidityPct(), 0.01);
            // 17.5 * 120 W/m² / 1000 = 2.10 kWh/m²
            assertEquals(2.10, bundle.today().solarSouthKwhM2(), 0.01);
        }
    }

    @Test
    void throwsOnHttpErrorOrMissingHourlyPayload() {
        InMemoryHttpClient http500 = new InMemoryHttpClient(
                req -> InMemoryHttpClient.StubResponse.json(503, "{\"error\":true}"));
        try (OpenMeteoClient client = new OpenMeteoClient(
                "https://open-meteo.test", 59.436962, 24.753574, http500)) {
            assertThrows(IOException.class,
                    () -> client.fetchDaytimeWeather(LocalDate.of(2026, 12, 20), ZoneId.of("Europe/Tallinn")));
        }

        InMemoryHttpClient httpEmpty = new InMemoryHttpClient(
                req -> InMemoryHttpClient.StubResponse.json(200, "{\"hourly\":{}}"));
        try (OpenMeteoClient client = new OpenMeteoClient(
                "https://open-meteo.test", 59.436962, 24.753574, httpEmpty)) {
            assertThrows(IOException.class,
                    () -> client.fetchDaytimeWeather(LocalDate.of(2026, 12, 20), ZoneId.of("Europe/Tallinn")));
        }
    }

    private static String buildHourlyJson(
            LocalDate d1, double t1, double rh1, double gti1,
            LocalDate d2, double t2, double rh2, double gti2
    ) {
        StringBuilder times = new StringBuilder();
        StringBuilder temps = new StringBuilder();
        StringBuilder rhs = new StringBuilder();
        StringBuilder gtis = new StringBuilder();
        appendDay(d1, t1, rh1, gti1, times, temps, rhs, gtis, false);
        appendDay(d2, t2, rh2, gti2, times, temps, rhs, gtis, true);
        return "{\"hourly\":{\"time\":[" + times + "],\"temperature_2m\":[" + temps
                + "],\"relative_humidity_2m\":[" + rhs
                + "],\"global_tilted_irradiance\":[" + gtis + "]}}";
    }

    private static void appendDay(
            LocalDate date, double temp, double rh, double gti,
            StringBuilder times, StringBuilder temps, StringBuilder rhs, StringBuilder gtis,
            boolean commaPrefix
    ) {
        for (int h = 0; h < 24; h++) {
            if (commaPrefix || h > 0) {
                times.append(',');
                temps.append(',');
                rhs.append(',');
                gtis.append(',');
            }
            times.append(String.format(Locale.ROOT, "\"%sT%02d:00\"", date, h));
            temps.append(String.format(Locale.ROOT, "%.1f", temp));
            rhs.append(String.format(Locale.ROOT, "%.1f", rh));
            gtis.append(String.format(Locale.ROOT, "%.1f", gti));
        }
    }
}
