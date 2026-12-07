package ee.knx.model;

import ee.knx.json.JsonObject;
import ee.knx.vallox.ValloxProtocol;

import java.util.List;

/**
 * Application-managed weekly timer for setting Vallox Home/Away supply air target temperature
 * (A_CYC_HOME_AIR_TEMP_TARGET 20508 & A_CYC_AWAY_AIR_TEMP_TARGET 20502, 5.0..18.0 °C).
 * Persisted locally in knx-state.json.
 */
@JsonObject
public record ValloxTempTimer(
        int id,
        String name,
        boolean enabled,
        double targetTempC,
        List<String> daysOfWeek,
        int hour,
        int minute
) implements WeeklyTimer<ValloxTempTimer> {
    public static final double MIN_TEMP_C = ValloxProtocol.MIN_TARGET_TEMP_C;
    public static final double MAX_TEMP_C = ValloxProtocol.MAX_TARGET_TEMP_C;

    public ValloxTempTimer {
        daysOfWeek = daysOfWeek != null ? List.copyOf(daysOfWeek) : List.of();
    }

    @Override
    public ValloxTempTimer withEnabled(boolean nextEnabled) {
        return new ValloxTempTimer(id, name, nextEnabled, targetTempC, daysOfWeek, hour, minute);
    }
}
