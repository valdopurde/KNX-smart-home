package ee.knx.baos;

import ee.knx.json.Json;
import ee.knx.json.JsonMap;
import org.jspecify.annotations.Nullable;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Parses and builds JSON payloads for the BAOS 777 /rest/timers API.
 */
public final class BaosTimerCodec {

    private static final DateTimeFormatter ISO_9075 = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private BaosTimerCodec() {}

    public static BaosRestClient.BaosTimer parseTimer(JsonMap t) {
        Integer id = safeInt(t.get("id"));
        Boolean enabled = safeBoolean(t.get("enabled"));
        JsonMap cfg = t.getObject("configuration");
        String desc = cfg != null ? cfg.getString("description") : "";
        JsonMap trig = cfg != null ? cfg.getObject("trigger") : null;
        String trigType = trig != null ? trig.getString("type") : "";
        JsonMap tp = trig != null ? trig.getObject("parameters") : null;

        Integer h = null;
        Integer m = null;
        Integer s = null;
        String startDate = null;
        List<String> days = List.of();
        String schedule = "";
        if (tp != null) {
            Object rawH = tp.get("hour");
            Object rawM = tp.get("minute");
            Object rawS = tp.get("second");
            h = safeInt(rawH);
            m = safeInt(rawM);
            s = safeInt(rawS);
            startDate = tp.getString("start_date");
            String dow = tp.getString("day_of_week");
            if (dow != null && !dow.isBlank()) {
                List<String> parsedDays = new ArrayList<>();
                for (String part : dow.split(",")) {
                    String clean = part.trim().toLowerCase(Locale.ROOT);
                    if (!clean.isEmpty()) parsedDays.add(clean);
                }
                days = List.copyOf(parsedDays);
            }
            String dowLabel = dow != null && !dow.isBlank() ? dow : "*";
            boolean hasNonIntCron = (rawH != null && h == null)
                    || (rawM != null && m == null)
                    || (rawS != null && s == null);
            if (hasNonIntCron) {
                schedule = String.format(Locale.ROOT, "%s:%s:%s (%s)",
                        formatCronField(h, rawH),
                        formatCronField(m, rawM),
                        formatCronField(s, rawS),
                        dowLabel);
            } else {
                schedule = String.format(Locale.ROOT, "%02d:%02d:%02d (%s)",
                        h != null ? h : 0,
                        m != null ? m : 0,
                        s != null ? s : 0,
                        dowLabel);
            }
        }
        JsonMap job = cfg != null ? cfg.getObject("job") : null;
        JsonMap jp = job != null ? job.getObject("parameters") : null;
        Integer targetDp = jp != null ? safeInt(jp.get("id")) : null;
        Object targetVal = jp != null ? jp.get("value") : null;

        BaosRestClient.CronTime cronTime = (h != null && m != null)
                ? new BaosRestClient.CronTime(h, m, s != null ? s : 0)
                : null;
        BaosRestClient.TimerTarget target = targetDp != null
                ? new BaosRestClient.TimerTarget(targetDp, targetVal)
                : null;

        return new BaosRestClient.BaosTimer(
                id != null ? id : 0,
                desc != null ? desc : "",
                Boolean.TRUE.equals(enabled),
                trigType != null ? trigType : "",
                schedule,
                days,
                cronTime,
                startDate,
                target
        );
    }

    private static String formatCronField(@Nullable Integer parsed, @Nullable Object raw) {
        if (parsed != null) {
            return String.format(Locale.ROOT, "%02d", parsed);
        }
        if (raw != null) {
            String text = raw.toString().trim();
            if (!text.isEmpty()) {
                return text;
            }
        }
        return "00";
    }

    public static @Nullable Integer safeInt(@Nullable Object v) {
        if (v == null) return null;
        try {
            return Json.asInt(v);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    public static @Nullable Boolean safeBoolean(@Nullable Object v) {
        if (v == null) return null;
        try {
            return Json.asBoolean(v);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    /**
     * Build the exact BAOS 777 POST /rest/timers payload for a weekly (cron) static-time timer.
     * Active is always true, start_date is ISO 9075, end_date is omitted (BAOS 777 does not fire
     * cron timers containing end_date: ""), and second is staggered (0..59).
     */
    public static JsonMap buildWeeklyTimerPayload(
            String description,
            int dpId,
            Object targetValue,
            List<String> daysOfWeek,
            int hour,
            int minute,
            int second,
            LocalDateTime startDateTime
    ) {
        JsonMap configuration = buildCronConfiguration(
                description, dpId, targetValue, daysOfWeek, hour, minute, second, startDateTime.format(ISO_9075));

        JsonMap timer = new JsonMap();
        timer.put("enabled", true);
        timer.put("configuration", configuration);

        JsonMap payload = new JsonMap();
        payload.put("timers", List.of(timer));
        return payload;
    }

    public static JsonMap buildUpdateTimerEnabledPayload(
            int timerId,
            boolean enabled,
            JsonMap configuration
    ) {
        // Strip null or blank end_date on a shallow copy so caller-owned maps are never mutated in place.
        JsonMap configCopy = JsonMap.copyOf(configuration);
        JsonMap trig = configCopy.getObject("trigger");
        JsonMap tp = trig != null ? trig.getObject("parameters") : null;
        if (trig != null && tp != null && tp.containsKey("end_date")) {
            Object endDate = tp.get("end_date");
            if (endDate == null || endDate.toString().isBlank()) {
                JsonMap tpCopy = JsonMap.copyOf(tp);
                tpCopy.remove("end_date");
                JsonMap trigCopy = JsonMap.copyOf(trig);
                trigCopy.put("parameters", tpCopy);
                configCopy.put("trigger", trigCopy);
            }
        }

        JsonMap timer = new JsonMap();
        timer.put("id", timerId);
        timer.put("enabled", enabled);
        timer.put("configuration", configCopy);

        JsonMap payload = new JsonMap();
        payload.put("timers", List.of(timer));
        return payload;
    }

    static LocalDateTime defaultPastStartDateTime() {
        // Use a past start_date to avoid timezone/clock skew against BAOS manual time (e.g. Europe/Berlin vs Tallinn).
        return LocalDate.now().minusDays(1).atStartOfDay();
    }

    public static JsonMap buildUpdateWeeklyTimerPayload(
            int timerId,
            boolean enabled,
            String description,
            int dpId,
            Object targetValue,
            List<String> daysOfWeek,
            int hour,
            int minute,
            int second,
            @Nullable String startDate
    ) {
        String effectiveStart = (startDate != null && !startDate.isBlank())
                ? startDate
                : defaultPastStartDateTime().format(ISO_9075);

        JsonMap configuration = buildCronConfiguration(
                description, dpId, targetValue, daysOfWeek, hour, minute, second, effectiveStart);

        return buildUpdateTimerEnabledPayload(timerId, enabled, configuration);
    }

    private static JsonMap buildCronConfiguration(
            String description,
            int dpId,
            Object targetValue,
            List<String> daysOfWeek,
            int hour,
            int minute,
            int second,
            String startDate
    ) {
        if (description == null) {
            throw new IllegalArgumentException("Timer description must not be null");
        }
        if (daysOfWeek == null || daysOfWeek.isEmpty()) {
            throw new IllegalArgumentException("Timer daysOfWeek must not be empty");
        }
        if (hour < 0 || hour > 23) {
            throw new IllegalArgumentException("Timer hour out of range 0..23: " + hour);
        }
        if (minute < 0 || minute > 59) {
            throw new IllegalArgumentException("Timer minute out of range 0..59: " + minute);
        }
        JsonMap trigParams = new JsonMap();
        trigParams.put("day_of_week", String.join(",", daysOfWeek));
        trigParams.put("start_date", startDate);
        trigParams.put("hour", hour);
        trigParams.put("minute", minute);
        trigParams.put("second", Math.floorMod(second, 60));

        JsonMap trigger = new JsonMap();
        trigger.put("type", "cron");
        trigger.put("parameters", trigParams);

        JsonMap jobParams = new JsonMap();
        jobParams.put("id", dpId);
        jobParams.put("value", targetValue);

        JsonMap job = new JsonMap();
        job.put("type", "set_datapoint_value");
        job.put("parameters", jobParams);

        JsonMap configuration = new JsonMap();
        configuration.put("description", description);
        configuration.put("trigger", trigger);
        configuration.put("job", job);
        return configuration;
    }
}
