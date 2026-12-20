package ee.knx.weather;

import ee.knx.http.HttpClients;
import ee.knx.json.Json;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Zero-dependency Open-Meteo HTTP client fetching daytime (05:30–23:00) temperature, outdoor
 * relative humidity, and vertical south-facing solar irradiance ({@code global_tilted_irradiance},
 * {@code tilt=90}, {@code azimuth=0}) for Tallinn, Estonia ({@code 59.436962, 24.753574}).
 */
public final class OpenMeteoClient implements WeatherClient {

    public static final String DEFAULT_BASE_URL = "https://api.open-meteo.com";
    private static final int MAX_RESPONSE_BYTES = 128 * 1024;
    private static final double MIN_HOUR_WEIGHT = 8.0; // Require at least ~8h of daytime coverage

    private final String baseUrl;
    private final double latitude;
    private final double longitude;
    private final HttpClient http;
    private final boolean ownsHttpClient;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public OpenMeteoClient(@Nullable HttpClient sharedHttp) {
        this(DEFAULT_BASE_URL, TALLINN_LATITUDE, TALLINN_LONGITUDE, sharedHttp);
    }

    public OpenMeteoClient(@Nullable String baseUrl, double latitude, double longitude, @Nullable HttpClient sharedHttp) {
        this.baseUrl = HttpClients.normalizeBaseUrl(baseUrl, DEFAULT_BASE_URL);
        this.latitude = latitude;
        this.longitude = longitude;
        this.ownsHttpClient = (sharedHttp == null);
        this.http = sharedHttp != null
                ? sharedHttp
                : HttpClients.createBoundedClient(Duration.ofSeconds(6));
    }

    @Override
    public WeatherBundle fetchDaytimeWeather(LocalDate today, @Nullable ZoneId zoneId) throws IOException {
        if (closed.get()) {
            throw new IOException("Open-Meteo client is closed");
        }
        String tz = zoneId != null ? zoneId.getId() : DEFAULT_TIMEZONE;
        URI uri = buildForecastUri(tz);
        HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(10))
                .header("Accept", "application/json")
                .GET()
                .build();
        try {
            HttpClients.BoundedResponse resp = HttpClients.sendBounded(
                    http, req, MAX_RESPONSE_BYTES, "Open-Meteo GET /v1/forecast");
            if (resp.statusCode() != 200) {
                throw new IOException("Open-Meteo HTTP " + resp.statusCode() + " from " + uri);
            }
            Map<String, @Nullable Object> root = Json.parseObject(resp.body());
            return parseBundle(root, today);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while fetching Open-Meteo forecast", ie);
        } catch (IllegalArgumentException parseEx) {
            throw new IOException("Invalid JSON from Open-Meteo: " + parseEx.getMessage(), parseEx);
        }
    }

    URI buildForecastUri(String tz) {
        String encodedTz = URLEncoder.encode(tz, StandardCharsets.UTF_8);
        String url = String.format(
                Locale.ROOT,
                "%s/v1/forecast?latitude=%.6f&longitude=%.6f"
                        + "&hourly=temperature_2m,relative_humidity_2m,global_tilted_irradiance"
                        + "&tilt=90&azimuth=0&timezone=%s&past_days=1&forecast_days=1",
                baseUrl, latitude, longitude, encodedTz);
        return URI.create(url);
    }

    static WeatherBundle parseBundle(Map<String, @Nullable Object> root, LocalDate today) throws IOException {
        Map<String, @Nullable Object> hourly = Json.asObject(root.get("hourly"));
        if (hourly == null) {
            throw new IOException("Open-Meteo response missing 'hourly' object");
        }
        List<@Nullable Object> times = Json.asList(hourly.get("time"));
        List<@Nullable Object> temps = Json.asList(hourly.get("temperature_2m"));
        List<@Nullable Object> rhs = Json.asList(hourly.get("relative_humidity_2m"));
        List<@Nullable Object> gtis = Json.asList(hourly.get("global_tilted_irradiance"));
        if (times == null || temps == null || rhs == null || gtis == null) {
            throw new IOException("Open-Meteo response missing required hourly arrays");
        }
        int len = Math.min(Math.min(times.size(), temps.size()), Math.min(rhs.size(), gtis.size()));
        if (len == 0) {
            throw new IOException("Open-Meteo hourly arrays are empty");
        }

        LocalDate yesterday = today.minusDays(1);
        DayAccumulator yesterdayAcc = new DayAccumulator(yesterday);
        DayAccumulator todayAcc = new DayAccumulator(today);

        for (int i = 0; i < len; i++) {
            String rawTime = Json.asString(times.get(i));
            if (rawTime == null || rawTime.isBlank()) {
                continue;
            }
            LocalDateTime dt;
            try {
                dt = LocalDateTime.parse(rawTime.trim());
            } catch (DateTimeParseException ignored) {
                continue;
            }
            LocalDate date = dt.toLocalDate();
            DayAccumulator targetAcc;
            if (date.equals(yesterday)) {
                targetAcc = yesterdayAcc;
            } else if (date.equals(today)) {
                targetAcc = todayAcc;
            } else {
                continue;
            }
            int hour = dt.getHour();
            Double temp = Json.asDouble(temps.get(i));
            Double rh = Json.asDouble(rhs.get(i));
            Double gti = Json.asDouble(gtis.get(i));

            // Temperature & RH are instantaneous at HH:00: 05:30–23:00 covers 05:00 (0.5h) + 06..22 (1h each).
            double tempRhWeight = tempRhWeight(hour);
            if (tempRhWeight > 0.0) {
                if (temp != null && Double.isFinite(temp)) {
                    targetAcc.addTemp(temp, tempRhWeight);
                }
                if (rh != null && Double.isFinite(rh)) {
                    targetAcc.addRh(rh, tempRhWeight);
                }
            }

            // Open-Meteo global_tilted_irradiance at HH:00 is the mean W/m² over the preceding hour
            // ((HH-1):00..HH:00), so 05:30–23:00 integrates 06:00 (0.5h) + 07..23 (1h each).
            double solarWeight = solarWeight(hour);
            if (solarWeight > 0.0 && gti != null && Double.isFinite(gti) && gti >= 0.0) {
                targetAcc.addSolar(gti, solarWeight);
            }
        }

        DayWeatherSummary todaySummary = todayAcc.buildOrNull();
        if (todaySummary == null) {
            throw new IOException("Open-Meteo response lacked sufficient daytime data for " + today);
        }
        return new WeatherBundle(yesterdayAcc.buildOrNull(), todaySummary);
    }

    private static double tempRhWeight(int hour) {
        if (hour == 5) {
            return 0.5;
        }
        if (hour >= 6 && hour <= 22) {
            return 1.0;
        }
        return 0.0;
    }

    private static double solarWeight(int hour) {
        if (hour == 6) {
            return 0.5;
        }
        if (hour >= 7 && hour <= 23) {
            return 1.0;
        }
        return 0.0;
    }

    private static final class DayAccumulator {
        private final LocalDate date;
        private double tempWeightedSum;
        private double tempWeight;
        private double rhWeightedSum;
        private double rhWeight;
        private double solarWhM2;
        private double solarWeight;

        private DayAccumulator(LocalDate date) {
            this.date = date;
        }

        void addTemp(double tempC, double w) {
            tempWeightedSum += tempC * w;
            tempWeight += w;
        }

        void addRh(double rhPct, double w) {
            rhWeightedSum += rhPct * w;
            rhWeight += w;
        }

        void addSolar(double gtiWm2, double w) {
            solarWhM2 += gtiWm2 * w;
            solarWeight += w;
        }

        @Nullable DayWeatherSummary buildOrNull() {
            if (tempWeight < MIN_HOUR_WEIGHT || rhWeight < MIN_HOUR_WEIGHT || solarWeight < MIN_HOUR_WEIGHT) {
                return null;
            }
            double avgTemp = tempWeightedSum / tempWeight;
            double avgRh = Math.max(0.0, Math.min(100.0, rhWeightedSum / rhWeight));
            double solarKwhM2 = Math.max(0.0, solarWhM2 / 1000.0);
            return new DayWeatherSummary(date, avgTemp, avgRh, solarKwhM2);
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true) && ownsHttpClient) {
            HttpClients.close(http);
        }
    }
}
