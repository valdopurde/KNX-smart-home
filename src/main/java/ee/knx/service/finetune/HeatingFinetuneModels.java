package ee.knx.service.finetune;

import ee.knx.json.JsonObject;
import org.jspecify.annotations.Nullable;

/**
 * Persistence and status record models for the Heating Finetuning Engine.
 */
public final class HeatingFinetuneModels {

    private HeatingFinetuneModels() {}

    @JsonObject(omitNulls = true)
    public record DailyRecord(
            String date,
            double tStartElutuba,
            double tEndElutuba,
            double targetTempC,
            int elutubaEndMin,
            double elutubaArea,
            double otherArea,
            @Nullable Double valloxOutTempC,
            @Nullable Double openMeteoOutTempC,
            double usedOutTempC,
            double valloxOffsetC,
            double outRhPct,
            double inRh530Pct,
            double solarSouthKwh,
            @Nullable Integer predictedEndMin,
            @Nullable Double predictedEndTempC,
            boolean excluded
    ) {}

    @JsonObject(omitNulls = true)
    public record ActiveDayState(
            String date,
            @Nullable Double tStartElutuba,
            @Nullable Double tStartVannituba,
            @Nullable Double tStartMagamistuba,
            @Nullable Double inRh530Pct,
            double valloxOutTempSum,
            int valloxOutTempCount,
            @Nullable Double forecastOutTempC,
            @Nullable Double forecastOutRhPct,
            @Nullable Double forecastSolarSouthKwh,
            @Nullable Double tEndElutuba2300,
            @Nullable Integer elutubaEndMin,
            @Nullable Double elutubaArea,
            @Nullable Double otherArea,
            @Nullable Integer predictedEndMin,
            @Nullable Double predictedEndTempC,
            @Nullable Integer currentScheduledEndMin,
            boolean controlStartHomeApplied,
            @Nullable Integer controlCutoffMin,
            boolean controlCutoffTriggered,
            @Nullable Integer controlCutoffExecutedMin
    ) {
        public ActiveDayState(
                String date,
                @Nullable Double tStartElutuba,
                @Nullable Double tStartVannituba,
                @Nullable Double tStartMagamistuba,
                @Nullable Double inRh530Pct,
                double valloxOutTempSum,
                int valloxOutTempCount,
                @Nullable Double forecastOutTempC,
                @Nullable Double forecastOutRhPct,
                @Nullable Double forecastSolarSouthKwh,
                @Nullable Double tEndElutuba2300,
                @Nullable Integer elutubaEndMin,
                @Nullable Double elutubaArea,
                @Nullable Double otherArea,
                @Nullable Integer predictedEndMin,
                @Nullable Double predictedEndTempC,
                @Nullable Integer currentScheduledEndMin
        ) {
            this(date, tStartElutuba, tStartVannituba, tStartMagamistuba, inRh530Pct,
                    valloxOutTempSum, valloxOutTempCount, forecastOutTempC, forecastOutRhPct,
                    forecastSolarSouthKwh, tEndElutuba2300, elutubaEndMin, elutubaArea, otherArea,
                    predictedEndMin, predictedEndTempC, currentScheduledEndMin,
                    false, null, false, null);
        }

        public @Nullable Double valloxOutTempAvg() {
            return valloxOutTempCount > 0 ? valloxOutTempSum / valloxOutTempCount : null;
        }

        ActiveDayState withControlState(
                boolean nextStartHomeApplied,
                @Nullable Integer nextCutoffMin,
                boolean nextCutoffTriggered,
                @Nullable Integer nextCutoffExecutedMin
        ) {
            return new ActiveDayState(
                    date, tStartElutuba, tStartVannituba, tStartMagamistuba, inRh530Pct,
                    valloxOutTempSum, valloxOutTempCount, forecastOutTempC, forecastOutRhPct,
                    forecastSolarSouthKwh, tEndElutuba2300, elutubaEndMin, elutubaArea, otherArea,
                    predictedEndMin, predictedEndTempC, currentScheduledEndMin,
                    nextStartHomeApplied, nextCutoffMin, nextCutoffTriggered, nextCutoffExecutedMin);
        }
    }

    @JsonObject(omitNulls = true)
    public record PredictionState(
            String date,
            int predictedEndMin,
            String predictedEndTime,
            int currentScheduledEndMin,
            String currentScheduledEndTime,
            int deltaMinutes,
            double startTempElutubaC,
            double forecastOutTempC,
            double calibratedOutTempC,
            double valloxOffsetC,
            double forecastOutRhPct,
            double startInRhPct,
            double forecastSolarSouthKwh,
            double targetTempC,
            @Nullable String computedAt
    ) {}

    @JsonObject(omitNulls = true)
    public record FinetuneStatus(
            boolean enabled,
            boolean controlMode,
            double targetTempC,
            boolean waitingForCycle,
            boolean excludeCurrentDay,
            @Nullable String predictionDate,
            @Nullable Integer predictedEndMin,
            @Nullable String predictedEndTime,
            @Nullable Integer currentScheduledEndMin,
            @Nullable String currentScheduledEndTime,
            @Nullable Integer deltaMinutes,
            @Nullable Integer controlCutoffMin,
            @Nullable String controlCutoffTime,
            boolean controlCutoffTriggered,
            @Nullable String controlCutoffExecutedTime,
            @Nullable Double startTempElutubaC,
            @Nullable Double forecastOutTempC,
            @Nullable Double calibratedOutTempC,
            double valloxOffsetC,
            int valloxOffsetSamples,
            @Nullable Double forecastOutRhPct,
            @Nullable Double startInRhPct,
            @Nullable Double forecastSolarSouthKwh,
            int trainedDays,
            int excludedDays,
            @Nullable Double maeC,
            @Nullable String lastError
    ) {}
}
