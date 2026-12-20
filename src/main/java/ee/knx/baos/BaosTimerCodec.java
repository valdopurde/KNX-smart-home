package ee.knx.baos;

import ee.knx.json.Json;
import org.jspecify.annotations.Nullable;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Parses and builds JSON payloads for the BAOS 777 /rest/timers API.
 */
public final class BaosTimerCodec {

    private static final DateTimeFormatter ISO_9075 = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private BaosTimerCodec() {}

    public static BaosRestClient.BaosTimer parseTimer(Map<String, ? extends @Nullable Object> t) {
        Integer id = safeInt(t.get("id"));
        Boolean enabled = safeBoolean(t.get("enabled"));
        Map<String, @Nullable Object> cfg = Json.asObject(t.get("configuration"));
        String desc = cfg != null ? Json.asString(cfg.get("description")) : "";
        Map<String, @Nullable Object> trig = cfg != null ? Json.asObject(cfg.get("trigger")) : null;
        String trigType = trig != null ? Json.asString(trig.get("type")) : "";
        Map<String, @Nullable Object> tp = trig != null ? Json.asObject(trig.get("parameters")) : null;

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
            startDate = Json.asString(tp.get("start_date"));
            String dow = Json.asString(tp.get("day_of_week"));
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
        Map<String, @Nullable Object> job = cfg != null ? Json.asObject(cfg.get("job")) : null;
        Map<String, @Nullable Object> jp = job != null ? Json.asObject(job.get("parameters")) : null;
        Integer targetDp = jp != null ? safeInt(jp.get("id")) : null;
        Object targetVal = jp != null ? jp.get("value") : null;

        return new BaosRestClient.BaosTimer(
                id != null ? id : 0,
                desc != null ? desc : "",
                Boolean.TRUE.equals(enabled),
                trigType != null ? trigType : "",
                schedule,
                days,
                h,
                m,
                s,
                startDate,
                targetDp,
                targetVal,
                cfg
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
    public static Map<String, Object> buildWeeklyTimerPayload(
            String description,
            int dpId,
            Object targetValue,
            List<String> daysOfWeek,
            int hour,
            int minute,
            int second,
            LocalDateTime startDateTime
    ) {
        Map<String, Object> configuration = buildCronConfiguration(
                description, dpId, targetValue, daysOfWeek, hour, minute, second, startDateTime.format(ISO_9075));

        Map<String, Object> timer = new LinkedHashMap<>();
        timer.put("enabled", true);
        timer.put("configuration", configuration);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("timers", List.of(timer));
        return payload;
    }

    public static Map<String, @Nullable Object> buildUpdateTimerEnabledPayload(
            int timerId,
            boolean enabled,
            Map<String, ? extends @Nullable Object> configuration
    ) {
        // Strip null or blank end_date on a shallow copy so caller-owned maps are never mutated in place.
        Map<String, @Nullable Object> configCopy = new LinkedHashMap<>(configuration);
        Map<String, @Nullable Object> trig = Json.asObject(configCopy.get("trigger"));
        Map<String, @Nullable Object> tp = trig != null ? Json.asObject(trig.get("parameters")) : null;
        if (trig != null && tp != null && tp.containsKey("end_date")) {
            Object endDate = tp.get("end_date");
            if (endDate == null || endDate.toString().isBlank()) {
                Map<String, @Nullable Object> tpCopy = new LinkedHashMap<>(tp);
                tpCopy.remove("end_date");
                Map<String, @Nullable Object> trigCopy = new LinkedHashMap<>(trig);
                trigCopy.put("parameters", tpCopy);
                configCopy.put("trigger", trigCopy);
            }
        }

        Map<String, Object> timer = new LinkedHashMap<>();
        timer.put("id", timerId);
        timer.put("enabled", enabled);
        timer.put("configuration", configCopy);

        Map<String, @Nullable Object> payload = new LinkedHashMap<>();
        payload.put("timers", List.of(timer));
        return payload;
    }

    static LocalDateTime defaultPastStartDateTime() {
        // Use a past start_date to avoid timezone/clock skew against BAOS manual time (e.g. Europe/Berlin vs Tallinn).
        return LocalDate.now().minusDays(1).atStartOfDay();
    }

    public static Map<String, @Nullable Object> buildUpdateWeeklyTimerPayload(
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

        Map<String, Object> configuration = buildCronConfiguration(
                description, dpId, targetValue, daysOfWeek, hour, minute, second, effectiveStart);

        return buildUpdateTimerEnabledPayload(timerId, enabled, configuration);
    }

    private static Map<String, Object> buildCronConfiguration(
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
        Map<String, Object> trigParams = new LinkedHashMap<>();
        trigParams.put("day_of_week", String.join(",", daysOfWeek));
        trigParams.put("start_date", startDate);
        trigParams.put("hour", hour);
        trigParams.put("minute", minute);
        trigParams.put("second", Math.floorMod(second, 60));

        Map<String, Object> trigger = new LinkedHashMap<>();
        trigger.put("type", "cron");
        trigger.put("parameters", trigParams);

        Map<String, Object> jobParams = new LinkedHashMap<>();
        jobParams.put("id", dpId);
        jobParams.put("value", targetValue);

        Map<String, Object> job = new LinkedHashMap<>();
        job.put("type", "set_datapoint_value");
        job.put("parameters", jobParams);

        Map<String, Object> configuration = new LinkedHashMap<>();
        configuration.put("description", description);
        configuration.put("trigger", trigger);
        configuration.put("job", job);
        return configuration;
    }
}
