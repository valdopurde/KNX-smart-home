package ee.knx.model;

import java.util.List;

/**
 * Application-managed weekly Cooling timer (persisted in knx-state.json, triggered directly
 * against Vallox 096 MV L via A_CYC_EXTRA_TIMER without relying on KNX/BAOS timers).
 */
public record CoolingTimer(
        int id,
        String name,
        boolean enabled,
        int durationMinutes,
        List<String> daysOfWeek,
        int hour,
        int minute
) {
    public static final int MIN_DURATION_MINUTES = 1;
    public static final int MAX_DURATION_MINUTES = 59;

    public String timeFormatted() {
        return String.format("%02d:%02d", hour, minute);
    }
}
