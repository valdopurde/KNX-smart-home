package ee.knx.service;

import ee.knx.model.CoolingTimer;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Manages application-scheduled weekly Cooling timers (1..59 min), persisted in knx-state.json
 * and executed directly against Vallox via CoolingService without relying on KNX/BAOS timers.
 */
public final class CoolingTimerService {

    private static final Logger LOG = Logger.getLogger(CoolingTimerService.class.getName());
    private static final Set<String> VALID_DAYS = Set.copyOf(TimerService.ORDERED_DAYS);

    public record TriggerResult(Instant triggeredAt, boolean started, String message) {}

    private final StateStore stateStore;
    private final CoolingService coolingService;
    private final Runnable onStateChanged;
    private final Object lock = new Object();

    private volatile List<CoolingTimer> timers = List.of();
    private final Map<Integer, String> lastFiredMinuteKey = new ConcurrentHashMap<>();
    private final Map<Integer, TriggerResult> lastTriggerResults = new ConcurrentHashMap<>();

    public CoolingTimerService(
            StateStore stateStore,
            CoolingService coolingService,
            Runnable onStateChanged
    ) {
        this.stateStore = stateStore;
        this.coolingService = coolingService;
        this.onStateChanged = onStateChanged;
    }

    public List<CoolingTimer> timers() {
        return timers;
    }

    public TriggerResult lastTriggerResult(int timerId) {
        return lastTriggerResults.get(timerId);
    }

    public void loadFromStore() {
        synchronized (lock) {
            this.timers = stateStore.loadCoolingTimers();
        }
    }

    public void initDemoTimers() {
        synchronized (lock) {
            this.timers = List.of(
                    new CoolingTimer(1, "Evening_Cooling", true, 25, TimerService.ORDERED_DAYS, 21, 30)
            );
        }
    }

    public int createTimer(
            String rawName,
            int durationMinutes,
            List<String> rawDays,
            int hour,
            int minute
    ) {
        ValidatedCoolingTimer v = validate(rawName, durationMinutes, rawDays, hour, minute);
        int id;
        synchronized (lock) {
            id = timers.stream().mapToInt(CoolingTimer::id).max().orElse(0) + 1;
            List<CoolingTimer> updated = new ArrayList<>(timers);
            updated.add(new CoolingTimer(id, v.name(), true, v.durationMinutes(), v.days(), v.hour(), v.minute()));
            List<CoolingTimer> next = List.copyOf(updated);
            stateStore.saveCoolingTimers(next);
            this.timers = next;
        }
        onStateChanged.run();
        return id;
    }

    public void updateTimer(
            int timerId,
            String rawName,
            int durationMinutes,
            List<String> rawDays,
            int hour,
            int minute
    ) {
        ValidatedCoolingTimer v = validate(rawName, durationMinutes, rawDays, hour, minute);
        synchronized (lock) {
            boolean found = false;
            List<CoolingTimer> updated = new ArrayList<>(timers.size());
            for (CoolingTimer t : timers) {
                if (t.id() == timerId) {
                    found = true;
                    updated.add(new CoolingTimer(
                            timerId, v.name(), t.enabled(), v.durationMinutes(), v.days(), v.hour(), v.minute()
                    ));
                } else {
                    updated.add(t);
                }
            }
            if (!found) {
                throw new IllegalArgumentException("Cooling timer not found: " + timerId);
            }
            List<CoolingTimer> next = List.copyOf(updated);
            stateStore.saveCoolingTimers(next);
            this.timers = next;
            lastFiredMinuteKey.remove(timerId);
        }
        onStateChanged.run();
    }

    public void setTimerEnabled(int timerId, boolean enabled) {
        synchronized (lock) {
            boolean found = false;
            List<CoolingTimer> updated = new ArrayList<>(timers.size());
            for (CoolingTimer t : timers) {
                if (t.id() == timerId) {
                    found = true;
                    updated.add(new CoolingTimer(
                            t.id(), t.name(), enabled, t.durationMinutes(), t.daysOfWeek(), t.hour(), t.minute()
                    ));
                } else {
                    updated.add(t);
                }
            }
            if (!found) {
                throw new IllegalArgumentException("Cooling timer not found: " + timerId);
            }
            List<CoolingTimer> next = List.copyOf(updated);
            stateStore.saveCoolingTimers(next);
            this.timers = next;
        }
        onStateChanged.run();
    }

    public void deleteTimer(int timerId) {
        synchronized (lock) {
            boolean found = false;
            List<CoolingTimer> updated = new ArrayList<>(timers.size());
            for (CoolingTimer t : timers) {
                if (t.id() == timerId) {
                    found = true;
                } else {
                    updated.add(t);
                }
            }
            if (!found) {
                throw new IllegalArgumentException("Cooling timer not found: " + timerId);
            }
            List<CoolingTimer> next = List.copyOf(updated);
            stateStore.saveCoolingTimers(next);
            this.timers = next;
            lastFiredMinuteKey.remove(timerId);
            lastTriggerResults.remove(timerId);
        }
        onStateChanged.run();
    }

    /**
     * Evaluate all enabled Cooling timers against the given wall-clock time and trigger any
     * that are due for this minute (at most once per timer per minute).
     */
    public void checkAndTriggerDueTimers(ZonedDateTime now) {
        List<CoolingTimer> snapshot = this.timers;
        if (snapshot.isEmpty()) {
            return;
        }
        String dayKey = toDayKey(now.getDayOfWeek());
        int hour = now.getHour();
        int minute = now.getMinute();
        String minuteKey = null;

        boolean anyTriggered = false;
        for (CoolingTimer timer : snapshot) {
            if (!timer.enabled()) continue;
            if (timer.hour() != hour || timer.minute() != minute) continue;
            if (!timer.daysOfWeek().contains(dayKey)) continue;

            if (minuteKey == null) {
                minuteKey = String.format(java.util.Locale.ROOT, "%04d-%02d-%02dT%02d:%02d",
                        now.getYear(), now.getMonthValue(), now.getDayOfMonth(), hour, minute);
            }
            String prevKey = lastFiredMinuteKey.put(timer.id(), minuteKey);
            if (minuteKey.equals(prevKey)) {
                continue;
            }

            anyTriggered = true;
            try {
                CoolingService.TimerTriggerOutcome outcome =
                        coolingService.startCoolingFromTimer(timer.name(), timer.durationMinutes(), false);
                lastTriggerResults.put(timer.id(), new TriggerResult(now.toInstant(), outcome.started(), outcome.message()));
                if (outcome.started()) {
                    LOG.info("Cooling timer '" + timer.name() + "' started Vallox cooling for "
                            + timer.durationMinutes() + " min");
                } else {
                    LOG.info("Cooling timer '" + timer.name() + "' skipped: " + outcome.message());
                }
            } catch (Exception ex) {
                String msg = "Failed: " + ex.getMessage();
                lastTriggerResults.put(timer.id(), new TriggerResult(now.toInstant(), false, msg));
                LOG.log(Level.WARNING, "Cooling timer '" + timer.name() + "' failed: " + ex.getMessage());
            }
        }
        if (anyTriggered) {
            onStateChanged.run();
        }
    }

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

    private record ValidatedCoolingTimer(String name, int durationMinutes, List<String> days, int hour, int minute) {}

    private static ValidatedCoolingTimer validate(
            String rawName, int durationMinutes, List<String> rawDays, int hour, int minute
    ) {
        String name = rawName == null ? "" : rawName.trim();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("Timer name is required");
        }
        if (name.length() > 64) {
            throw new IllegalArgumentException("Timer name must be 64 characters or fewer");
        }
        if (durationMinutes < CoolingTimer.MIN_DURATION_MINUTES
                || durationMinutes > CoolingTimer.MAX_DURATION_MINUTES) {
            throw new IllegalArgumentException(
                    "Cooling duration must be between " + CoolingTimer.MIN_DURATION_MINUTES
                            + " and " + CoolingTimer.MAX_DURATION_MINUTES + " minutes");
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
        return new ValidatedCoolingTimer(name, durationMinutes, days, hour, minute);
    }

    private static List<String> normalizeDays(List<String> rawDays) {
        if (rawDays == null || rawDays.isEmpty()) {
            return List.of();
        }
        Set<String> selected = new LinkedHashSet<>();
        for (String d : rawDays) {
            if (d == null) continue;
            String clean = d.trim().toLowerCase(java.util.Locale.ROOT);
            if (!VALID_DAYS.contains(clean)) {
                throw new IllegalArgumentException("Invalid day of week: " + d);
            }
            selected.add(clean);
        }
        List<String> ordered = new ArrayList<>();
        for (String day : TimerService.ORDERED_DAYS) {
            if (selected.contains(day)) {
                ordered.add(day);
            }
        }
        return List.copyOf(ordered);
    }
}
