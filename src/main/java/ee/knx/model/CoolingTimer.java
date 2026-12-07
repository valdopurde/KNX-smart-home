package ee.knx.model;

import ee.knx.json.JsonObject;

import java.util.List;

/**
 * Application-managed weekly Cooling timer (persisted in knx-state.json, triggered directly
 * against Vallox 096 MV L via A_CYC_EXTRA_TIMER without relying on KNX/BAOS timers).
 */
@JsonObject
public record CoolingTimer(
        int id,
        String name,
        boolean enabled,
        int durationMinutes,
        List<String> daysOfWeek,
        int hour,
        int minute
) implements WeeklyTimer<CoolingTimer> {
    public static final int MIN_DURATION_MINUTES = 1;
    public static final int MAX_DURATION_MINUTES = 59;

    public CoolingTimer {
        daysOfWeek = daysOfWeek != null ? List.copyOf(daysOfWeek) : List.of();
    }

    @Override
    public CoolingTimer withEnabled(boolean nextEnabled) {
        return new CoolingTimer(id, name, nextEnabled, durationMinutes, daysOfWeek, hour, minute);
    }
}
