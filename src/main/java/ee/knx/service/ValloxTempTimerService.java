package ee.knx.service;

import ee.knx.model.ValloxTempTimer;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Locale;
import java.util.logging.Logger;

/**
 * Manages application-scheduled weekly Vallox Home/Away target temperature timers (5.0..18.0 °C),
 * persisted in knx-state.json and executed directly against Vallox via CoolingService.
 */
public final class ValloxTempTimerService {

    private static final Logger LOG = Logger.getLogger(ValloxTempTimerService.class.getName());

    public record TriggerResult(Instant triggeredAt, boolean applied, String message) {}

    private final CoolingService coolingService;
    private final LocalWeeklyTimerService<ValloxTempTimer> delegate;

    public ValloxTempTimerService(
            StateStore stateStore,
            CoolingService coolingService,
            Runnable onStateChanged
    ) {
        this.coolingService = coolingService;
        this.delegate = new LocalWeeklyTimerService<>(
                "Vallox target temperature timer",
                LOG,
                ValloxTempTimer::id,
                ValloxTempTimer::name,
                ValloxTempTimer::enabled,
                ValloxTempTimer::daysOfWeek,
                ValloxTempTimer::hour,
                ValloxTempTimer::minute,
                (t, enabled) -> new ValloxTempTimer(
                        t.id(), t.name(), enabled, t.targetTempC(), t.daysOfWeek(), t.hour(), t.minute()),
                stateStore::loadValloxTempTimers,
                stateStore::saveValloxTempTimers,
                onStateChanged
        );
    }

    public List<ValloxTempTimer> timers() {
        return delegate.timers();
    }

    public TriggerResult lastTriggerResult(int timerId) {
        LocalWeeklyTimerService.TriggerRecord rec = delegate.lastTriggerRecord(timerId);
        return rec != null ? new TriggerResult(rec.triggeredAt(), rec.succeeded(), rec.message()) : null;
    }

    public void loadFromStore() {
        delegate.loadFromStore();
    }

    public void initDemoTimers() {
        delegate.setTimers(List.of(
                new ValloxTempTimer(1, "Vallox_Day", true, 18.0, WeeklySchedule.ORDERED_DAYS, 7, 0),
                new ValloxTempTimer(2, "Vallox_Night", true, 16.0, WeeklySchedule.ORDERED_DAYS, 22, 0)
        ));
    }

    public int createTimer(
            String rawName,
            double targetTempC,
            List<String> rawDays,
            int hour,
            int minute
    ) {
        double roundedTemp = validateAndRoundTemp(targetTempC);
        WeeklySchedule.ValidatedCommon common = WeeklySchedule.validateCommon(rawName, rawDays, hour, minute);
        return delegate.createTimer(id -> new ValloxTempTimer(
                id, common.name(), true, roundedTemp, common.days(), common.hour(), common.minute()));
    }

    public void updateTimer(
            int timerId,
            String rawName,
            double targetTempC,
            List<String> rawDays,
            int hour,
            int minute
    ) {
        double roundedTemp = validateAndRoundTemp(targetTempC);
        WeeklySchedule.ValidatedCommon common = WeeklySchedule.validateCommon(rawName, rawDays, hour, minute);
        delegate.updateTimer(timerId, existing -> new ValloxTempTimer(
                timerId, common.name(), existing.enabled(), roundedTemp,
                common.days(), common.hour(), common.minute()));
    }

    public void setTimerEnabled(int timerId, boolean enabled) {
        delegate.setTimerEnabled(timerId, enabled);
    }

    public void deleteTimer(int timerId) {
        delegate.deleteTimer(timerId);
    }

    public void checkAndTriggerDueTimers(ZonedDateTime now) {
        delegate.checkAndTriggerDueTimers(now, timer -> {
            coolingService.setHomeAwayTargetTemp(timer.targetTempC(), "Timer '" + timer.name() + "'", false);
            String msg = String.format(Locale.ROOT, "Set %.1f °C", timer.targetTempC());
            LOG.info("Vallox target temp timer '" + timer.name() + "' applied " + msg);
            return new LocalWeeklyTimerService.TriggerOutcome(true, msg);
        });
    }

    public static double validateAndRoundTemp(double rawTempC) {
        if (!Double.isFinite(rawTempC)
                || rawTempC < ValloxTempTimer.MIN_TEMP_C
                || rawTempC > ValloxTempTimer.MAX_TEMP_C) {
            throw new IllegalArgumentException(String.format(Locale.ROOT,
                    "Vallox target temperature must be between %.1f and %.1f °C",
                    ValloxTempTimer.MIN_TEMP_C, ValloxTempTimer.MAX_TEMP_C));
        }
        return Math.round(rawTempC * 2.0) / 2.0;
    }
}
