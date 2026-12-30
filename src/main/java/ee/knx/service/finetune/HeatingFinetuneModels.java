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

    public record MorningReadings(
            double tStartElutuba,
            @Nullable Double tStartVannituba,
            @Nullable Double tStartMagamistuba,
            double inRh530Pct
    ) {}

    public record ValloxOutdoorAccumulator(double sum, int count) {
        public static final ValloxOutdoorAccumulator EMPTY = new ValloxOutdoorAccumulator(0.0, 0);

        public ValloxOutdoorAccumulator add(double outdoorTempC) {
            return new ValloxOutdoorAccumulator(sum + outdoorTempC, count + 1);
        }

        public @Nullable Double average() {
            return count > 0 ? sum / count : null;
        }
    }

    public record ForecastSnapshot(
            double outTempC,
            double outRhPct,
            double solarSouthKwh
    ) {}

    public record DayPlan(
            int predictedEndMin,
            double predictedEndTempC,
            int currentScheduledEndMin,
            double scheduledElutubaArea,
            double otherArea
    ) {}

    public record EveningSnapshot(
            double tEndElutuba2300,
            int elutubaEndMin,
            double elutubaArea,
            double otherArea
    ) {}

    public record ControlDayState(
            boolean startHomeApplied,
            @Nullable Integer cutoffMin,
            @Nullable Integer cutoffExecutedMin
    ) {
        public static final ControlDayState NONE = new ControlDayState(false, null, null);

        public boolean cutoffTriggered() {
            return cutoffExecutedMin != null;
        }
    }

    public record ActiveDayState(
            String date,
            MorningReadings morning,
            ValloxOutdoorAccumulator valloxOutdoor,
            ForecastSnapshot forecast,
            DayPlan plan,
            @Nullable EveningSnapshot evening,
            ControlDayState control
    ) {
        public ActiveDayState(
                String date,
                MorningReadings morning,
                ValloxOutdoorAccumulator valloxOutdoor,
                ForecastSnapshot forecast,
                DayPlan plan,
                @Nullable EveningSnapshot evening
        ) {
            this(date, morning, valloxOutdoor, forecast, plan, evening, ControlDayState.NONE);
        }

        public boolean isFinished() {
            return evening != null;
        }

        ActiveDayState withValloxOutdoor(ValloxOutdoorAccumulator next) {
            return new ActiveDayState(date, morning, next, forecast, plan, evening, control);
        }

        ActiveDayState withEvening(EveningSnapshot nextEvening) {
            return new ActiveDayState(date, morning, valloxOutdoor, forecast, plan, nextEvening, control);
        }

        ActiveDayState withPlanAndControl(DayPlan nextPlan, ControlDayState nextControl) {
            return new ActiveDayState(date, morning, valloxOutdoor, forecast, nextPlan, evening, nextControl);
        }

        ActiveDayState withControl(ControlDayState nextControl) {
            return new ActiveDayState(date, morning, valloxOutdoor, forecast, plan, evening, nextControl);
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
    ) {
        static FinetuneStatus withoutPrediction(
                boolean enabled,
                boolean controlMode,
                double targetTempC,
                boolean excludeCurrentDay,
                double valloxOffsetC,
                int valloxOffsetSamples,
                int trainedDays,
                int excludedDays,
                @Nullable Double maeC,
                @Nullable String lastError
        ) {
            return new FinetuneStatus(
                    enabled,
                    controlMode,
                    round2(targetTempC),
                    enabled,
                    excludeCurrentDay,
                    null, null, null, null, null, null,
                    null, null, false, null,
                    null, null, null,
                    round2(valloxOffsetC),
                    valloxOffsetSamples,
                    null, null, null,
                    trainedDays,
                    excludedDays,
                    maeC != null ? round2(maeC) : null,
                    lastError
            );
        }

        static FinetuneStatus withPrediction(
                boolean enabled,
                boolean controlMode,
                double targetTempC,
                boolean excludeCurrentDay,
                PredictionState pred,
                int liveScheduledEndMin,
                @Nullable ControlDayState activeControl,
                double valloxOffsetC,
                int valloxOffsetSamples,
                int trainedDays,
                int excludedDays,
                @Nullable Double maeC,
                @Nullable String lastError
        ) {
            Integer cutoffMin = activeControl != null ? activeControl.cutoffMin() : null;
            boolean cutoffTriggered = activeControl != null && activeControl.cutoffTriggered();
            Integer cutoffExecMin = activeControl != null ? activeControl.cutoffExecutedMin() : null;
            return new FinetuneStatus(
                    enabled,
                    controlMode,
                    round2(targetTempC),
                    false,
                    excludeCurrentDay,
                    pred.date(),
                    pred.predictedEndMin(),
                    pred.predictedEndTime(),
                    liveScheduledEndMin,
                    ScheduleAreaCalculator.formatMinuteOfDay(liveScheduledEndMin),
                    pred.predictedEndMin() - liveScheduledEndMin,
                    cutoffMin,
                    cutoffMin != null ? ScheduleAreaCalculator.formatMinuteOfDay(cutoffMin) : null,
                    cutoffTriggered,
                    cutoffExecMin != null ? ScheduleAreaCalculator.formatMinuteOfDay(cutoffExecMin) : null,
                    round1(pred.startTempElutubaC()),
                    round1(pred.forecastOutTempC()),
                    round1(pred.calibratedOutTempC()),
                    round2(valloxOffsetC),
                    valloxOffsetSamples,
                    round1(pred.forecastOutRhPct()),
                    round1(pred.startInRhPct()),
                    round2(pred.forecastSolarSouthKwh()),
                    trainedDays,
                    excludedDays,
                    maeC != null ? round2(maeC) : null,
                    lastError
            );
        }
    }

    static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
