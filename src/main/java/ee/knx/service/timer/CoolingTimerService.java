package ee.knx.service.timer;

import ee.knx.model.CoolingTimer;
import ee.knx.service.vallox.ValloxService;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.logging.Logger;

/**
 * Manages application-scheduled weekly Cooling timers (1..59 min), persisted in knx-state.json
 * and executed directly against Vallox via ValloxService without relying on KNX/BAOS timers.
 */
public final class CoolingTimerService {

    private static final Logger LOG = Logger.getLogger(CoolingTimerService.class.getName());

    public record TriggerResult(Instant triggeredAt, boolean started, String message) {}

    private final ValloxService valloxService;
    private final LocalWeeklyTimerService<CoolingTimer> delegate;

    public CoolingTimerService(
            LocalTimerStore<CoolingTimer> timerStore,
            ValloxService valloxService,
            Runnable onStateChanged
    ) {
        this.valloxService = valloxService;
        this.delegate = new LocalWeeklyTimerService<>(
                "Cooling timer",
                LOG,
                timerStore::load,
                timerStore::save,
                onStateChanged
        );
    }

    public List<CoolingTimer> timers() {
        return delegate.timers();
    }

    public @Nullable TriggerResult lastTriggerResult(int timerId) {
        LocalWeeklyTimerService.TriggerRecord rec = delegate.lastTriggerRecord(timerId);
        return rec != null ? new TriggerResult(rec.triggeredAt(), rec.succeeded(), rec.message()) : null;
    }

    public void loadFromStore() {
        delegate.loadFromStore();
    }

    public void initDemoTimers() {
        delegate.setTimers(List.of(
                new CoolingTimer(1, "Morning_Cooling", true, 30, WeeklySchedule.ORDERED_DAYS, 8, 30),
                new CoolingTimer(2, "Evening_Cooling", true, 25, WeeklySchedule.ORDERED_DAYS, 21, 30)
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
            ValloxService.TimerTriggerOutcome outcome =
                    valloxService.startCoolingFromTimer(timer.name(), timer.durationMinutes(), false);
            if (outcome.started()) {
                LOG.info("Cooling timer '" + timer.name() + "' started Vallox cooling for "
                        + timer.durationMinutes() + " min");
            } else {
                LOG.info("Cooling timer '" + timer.name() + "' skipped: " + outcome.message());
            }
            return new LocalWeeklyTimerService.TriggerOutcome(outcome.started(), outcome.message());
        });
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
