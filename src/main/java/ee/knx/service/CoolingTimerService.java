package ee.knx.service;

import ee.knx.model.CoolingTimer;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.logging.Logger;

/**
 * Manages application-scheduled weekly Cooling timers (1..59 min), persisted in knx-state.json
 * and executed directly against Vallox via CoolingService without relying on KNX/BAOS timers.
 */
public final class CoolingTimerService {

    private static final Logger LOG = Logger.getLogger(CoolingTimerService.class.getName());

    public record TriggerResult(Instant triggeredAt, boolean started, String message) {}

    private final CoolingService coolingService;
    private final LocalWeeklyTimerService<CoolingTimer> delegate;

    public CoolingTimerService(
            StateStore stateStore,
            CoolingService coolingService,
            Runnable onStateChanged
    ) {
        this.coolingService = coolingService;
        this.delegate = new LocalWeeklyTimerService<>(
                "Cooling timer",
                LOG,
                CoolingTimer::id,
                CoolingTimer::name,
                CoolingTimer::enabled,
                CoolingTimer::daysOfWeek,
                CoolingTimer::hour,
                CoolingTimer::minute,
                (t, enabled) -> new CoolingTimer(
                        t.id(), t.name(), enabled, t.durationMinutes(), t.daysOfWeek(), t.hour(), t.minute()),
                stateStore::loadCoolingTimers,
                stateStore::saveCoolingTimers,
                onStateChanged
        );
    }

    public List<CoolingTimer> timers() {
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
                new CoolingTimer(1, "Evening_Cooling", true, 25, WeeklySchedule.ORDERED_DAYS, 21, 30)
        ));
    }

    public int createTimer(
            String rawName,
            int durationMinutes,
            List<String> rawDays,
            int hour,
            int minute
    ) {
        WeeklySchedule.ValidatedCommon common = validate(rawName, durationMinutes, rawDays, hour, minute);
        return delegate.createTimer(id -> new CoolingTimer(
                id, common.name(), true, durationMinutes, common.days(), common.hour(), common.minute()));
    }

    public void updateTimer(
            int timerId,
            String rawName,
            int durationMinutes,
            List<String> rawDays,
            int hour,
            int minute
    ) {
        WeeklySchedule.ValidatedCommon common = validate(rawName, durationMinutes, rawDays, hour, minute);
        delegate.updateTimer(timerId, existing -> new CoolingTimer(
                timerId, common.name(), existing.enabled(), durationMinutes,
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
            CoolingService.TimerTriggerOutcome outcome =
                    coolingService.startCoolingFromTimer(timer.name(), timer.durationMinutes(), false);
            if (outcome.started()) {
                LOG.info("Cooling timer '" + timer.name() + "' started Vallox cooling for "
                        + timer.durationMinutes() + " min");
            } else {
                LOG.info("Cooling timer '" + timer.name() + "' skipped: " + outcome.message());
            }
            return new LocalWeeklyTimerService.TriggerOutcome(outcome.started(), outcome.message());
        });
    }

    public static String toDayKey(DayOfWeek dow) {
        return WeeklySchedule.toDayKey(dow);
    }

    private static WeeklySchedule.ValidatedCommon validate(
            String rawName, int durationMinutes, List<String> rawDays, int hour, int minute
    ) {
        WeeklySchedule.ValidatedCommon common = WeeklySchedule.validateCommon(rawName, rawDays, hour, minute);
        if (durationMinutes < CoolingTimer.MIN_DURATION_MINUTES
                || durationMinutes > CoolingTimer.MAX_DURATION_MINUTES) {
            throw new IllegalArgumentException(
                    "Cooling duration must be between " + CoolingTimer.MIN_DURATION_MINUTES
                            + " and " + CoolingTimer.MAX_DURATION_MINUTES + " minutes");
        }
        return common;
    }
}
