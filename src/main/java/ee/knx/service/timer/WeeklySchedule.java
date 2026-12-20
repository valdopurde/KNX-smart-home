package ee.knx.service.timer;

import ee.knx.json.JsonList;
import org.jspecify.annotations.Nullable;

import java.time.DayOfWeek;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Shared weekly schedule constants, day-of-week normalization, and common timer input validation.
 */
public final class WeeklySchedule {

    public static final List<String> ORDERED_DAYS = List.of("mon", "tue", "wed", "thu", "fri", "sat", "sun");
    public static final Set<String> VALID_DAYS = Set.copyOf(ORDERED_DAYS);

    public record ValidatedCommon(String name, List<String> days, int hour, int minute) {}

    private WeeklySchedule() {}

    public static String toDayKey(DayOfWeek dow) {
        return switch (dow) {
            case MONDAY -> "mon";
            case TUESDAY -> "tue";
            case WEDNESDAY -> "wed";
            case THURSDAY -> "thu";
            case FRIDAY -> "fri";
            case SATURDAY -> "sat";
            case SUNDAY -> "sun";
        };
    }

    public static ValidatedCommon validateCommon(
            @Nullable String rawName, @Nullable List<String> rawDays, int hour, int minute) {
        String name = rawName == null ? "" : rawName.trim();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("Timer name is required");
        }
        if (name.length() > 64) {
            throw new IllegalArgumentException("Timer name must be 64 characters or fewer");
        }
        if (hour < 0 || hour > 23) {
            throw new IllegalArgumentException("Hour must be between 0 and 23");
        }
        if (minute < 0 || minute > 59) {
            throw new IllegalArgumentException("Minute must be between 0 and 59");
        }
        List<String> days = normalizeDays(rawDays);
        if (days.isEmpty()) {
            throw new IllegalArgumentException("Select at least one day of the week");
        }
        return new ValidatedCommon(name, days, hour, minute);
    }

    public static List<String> normalizeDays(@Nullable List<String> rawDays) {
        if (rawDays == null || rawDays.isEmpty()) {
            return List.of();
        }
        Set<String> selected = new LinkedHashSet<>();
        for (String d : rawDays) {
            if (d == null) continue;
            String clean = d.trim().toLowerCase(Locale.ROOT);
            if (!VALID_DAYS.contains(clean)) {
                throw new IllegalArgumentException("Invalid day of week: " + d);
            }
            selected.add(clean);
        }
        return orderSelectedDays(selected);
    }

    public static List<String> normalizeLenientDays(@Nullable JsonList rawDays) {
        if (rawDays == null || rawDays.isEmpty()) {
            return List.of();
        }
        Set<String> selected = new LinkedHashSet<>();
        for (Object d : rawDays) {
            if (d == null) continue;
            String clean = d.toString().trim().toLowerCase(Locale.ROOT);
            if (VALID_DAYS.contains(clean)) {
                selected.add(clean);
            }
        }
        return orderSelectedDays(selected);
    }

    private static List<String> orderSelectedDays(Set<String> selected) {
        if (selected.isEmpty()) {
            return List.of();
        }
        List<String> ordered = new ArrayList<>(selected.size());
        for (String day : ORDERED_DAYS) {
            if (selected.contains(day)) {
                ordered.add(day);
            }
        }
        return List.copyOf(ordered);
    }
}
