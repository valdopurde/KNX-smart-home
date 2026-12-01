package ee.knx.model;

import java.util.List;
import java.util.Locale;

/**
 * Shared contract for application-managed weekly schedules persisted locally in knx-state.json.
 */
public interface WeeklyTimer<T extends WeeklyTimer<T>> {

    int id();

    String name();

    boolean enabled();

    List<String> daysOfWeek();

    int hour();

    int minute();

    T withEnabled(boolean enabled);

    default String timeFormatted() {
        return String.format(Locale.ROOT, "%02d:%02d", hour(), minute());
    }
}
