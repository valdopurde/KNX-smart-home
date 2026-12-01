package ee.knx.service;

import ee.knx.model.ValloxTempTimer;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Manages application-scheduled weekly Vallox Home/Away target temperature timers (5.0..18.0 °C),
 * persisted in knx-state.json and executed directly against Vallox via CoolingService.
 */
public final class ValloxTempTimerService {

    private static final Logger LOG = Logger.getLogger(ValloxTempTimerService.class.getName());
    private static final Set<String> VALID_DAYS = Set.copyOf(TimerService.ORDERED_DAYS);

    public record TriggerResult(Instant triggeredAt, boolean applied, String message) {}

    private final StateStore stateStore;
    private final CoolingService coolingService;
    private final Runnable onStateChanged;
    private final Object lock = new Object();

    private volatile List<ValloxTempTimer> timers = List.of();
    private final Map<Integer, String> lastFiredMinuteKey = new ConcurrentHashMap<>();
    private final Map<Integer, TriggerResult> lastTriggerResults = new ConcurrentHashMap<>();

    public ValloxTempTimerService(
            StateStore stateStore,
            CoolingService coolingService,
            Runnable onStateChanged
    ) {
        this.stateStore = stateStore;
        this.coolingService = coolingService;
        this.onStateChanged = onStateChanged;
    }

    public List<ValloxTempTimer> timers() {
        return timers;
    }

    public TriggerResult lastTriggerResult(int timerId) {
        return lastTriggerResults.get(timerId);
    }

    public void loadFromStore() {
        synchronized (lock) {
            this.timers = stateStore.loadValloxTempTimers();
        }
    }

    public void initDemoTimers() {
        synchronized (lock) {
            this.timers = List.of(
                    new ValloxTempTimer(1, "Vallox_Day", true, 18.0, TimerService.ORDERED_DAYS, 7, 0),
                    new ValloxTempTimer(2, "Vallox_Night", true, 16.0, TimerService.ORDERED_DAYS, 22, 0)
            );
        }
    }

    public int createTimer(
            String rawName,
            double targetTempC,
            List<String> rawDays,
            int hour,
            int minute
    ) {
        ValidatedTimer v = validate(rawName, targetTempC, rawDays, hour, minute);
        int id;
        synchronized (lock) {
            id = timers.stream().mapToInt(ValloxTempTimer::id).max().orElse(0) + 1;
            List<ValloxTempTimer> updated = new ArrayList<>(timers);
            updated.add(new ValloxTempTimer(id, v.name(), true, v.targetTempC(), v.days(), v.hour(), v.minute()));
            List<ValloxTempTimer> next = List.copyOf(updated);
            stateStore.saveValloxTempTimers(next);
            this.timers = next;
        }
        onStateChanged.run();
        return id;
    }

    public void updateTimer(
            int timerId,
            String rawName,
            double targetTempC,
            List<String> rawDays,
            int hour,
            int minute
    ) {
        ValidatedTimer v = validate(rawName, targetTempC, rawDays, hour, minute);
        synchronized (lock) {
            boolean found = false;
            List<ValloxTempTimer> updated = new ArrayList<>(timers.size());
            for (ValloxTempTimer t : timers) {
                if (t.id() == timerId) {
                    found = true;
                    updated.add(new ValloxTempTimer(
                            timerId, v.name(), t.enabled(), v.targetTempC(), v.days(), v.hour(), v.minute()
                    ));
                } else {
                    updated.add(t);
                }
            }
            if (!found) {
                throw new IllegalArgumentException("Vallox target temperature timer not found: " + timerId);
            }
            List<ValloxTempTimer> next = List.copyOf(updated);
            stateStore.saveValloxTempTimers(next);
            this.timers = next;
            lastFiredMinuteKey.remove(timerId);
        }
        onStateChanged.run();
    }

    public void setTimerEnabled(int timerId, boolean enabled) {
        synchronized (lock) {
            boolean found = false;
            List<ValloxTempTimer> updated = new ArrayList<>(timers.size());
            for (ValloxTempTimer t : timers) {
                if (t.id() == timerId) {
                    found = true;
                    updated.add(new ValloxTempTimer(
                            t.id(), t.name(), enabled, t.targetTempC(), t.daysOfWeek(), t.hour(), t.minute()
                    ));
                } else {
                    updated.add(t);
                }
            }
            if (!found) {
                throw new IllegalArgumentException("Vallox target temperature timer not found: " + timerId);
            }
            List<ValloxTempTimer> next = List.copyOf(updated);
            stateStore.saveValloxTempTimers(next);
            this.timers = next;
        }
        onStateChanged.run();
    }

    public void deleteTimer(int timerId) {
        synchronized (lock) {
            boolean found = false;
            List<ValloxTempTimer> updated = new ArrayList<>(timers.size());
            for (ValloxTempTimer t : timers) {
                if (t.id() == timerId) {
                    found = true;
                } else {
                    updated.add(t);
                }
            }
            if (!found) {
                throw new IllegalArgumentException("Vallox target temperature timer not found: " + timerId);
            }
            List<ValloxTempTimer> next = List.copyOf(updated);
            stateStore.saveValloxTempTimers(next);
            this.timers = next;
            lastFiredMinuteKey.remove(timerId);
            lastTriggerResults.remove(timerId);
        }
        onStateChanged.run();
    }

    /**
     * Evaluate all enabled Vallox target-temperature timers against the given wall-clock time
     * and trigger any that are due for this minute (at most once per timer per minute).
     */
    public void checkAndTriggerDueTimers(ZonedDateTime now) {
        List<ValloxTempTimer> snapshot = this.timers;
        if (snapshot.isEmpty()) {
            return;
        }
        String dayKey = CoolingTimerService.toDayKey(now.getDayOfWeek());
        int hour = now.getHour();
        int minute = now.getMinute();
        String minuteKey = null;

        boolean anyTriggered = false;
        for (ValloxTempTimer timer : snapshot) {
            if (!timer.enabled()) continue;
            if (timer.hour() != hour || timer.minute() != minute) continue;
            if (!timer.daysOfWeek().contains(dayKey)) continue;

            if (minuteKey == null) {
                minuteKey = String.format(Locale.ROOT, "%04d-%02d-%02dT%02d:%02d",
                        now.getYear(), now.getMonthValue(), now.getDayOfMonth(), hour, minute);
            }
            String prevKey = lastFiredMinuteKey.put(timer.id(), minuteKey);
            if (minuteKey.equals(prevKey)) {
                continue;
            }

            anyTriggered = true;
            try {
                coolingService.setHomeAwayTargetTemp(timer.targetTempC(), "Timer '" + timer.name() + "'", false);
                String msg = String.format(Locale.ROOT, "Set %.1f °C", timer.targetTempC());
                lastTriggerResults.put(timer.id(), new TriggerResult(now.toInstant(), true, msg));
                LOG.info("Vallox target temp timer '" + timer.name() + "' applied " + msg);
            } catch (Exception ex) {
                String msg = "Failed: " + ex.getMessage();
                lastTriggerResults.put(timer.id(), new TriggerResult(now.toInstant(), false, msg));
                LOG.log(Level.WARNING, "Vallox target temp timer '" + timer.name() + "' failed: " + ex.getMessage());
            }
        }
        if (anyTriggered) {
            onStateChanged.run();
        }
    }

    private record ValidatedTimer(String name, double targetTempC, List<String> days, int hour, int minute) {}

    public static double validateAndRoundTemp(double rawTempC) {
        if (Double.isNaN(rawTempC) || Double.isInfinite(rawTempC)
                || rawTempC < ValloxTempTimer.MIN_TEMP_C
                || rawTempC > ValloxTempTimer.MAX_TEMP_C) {
            throw new IllegalArgumentException(String.format(Locale.ROOT,
                    "Vallox target temperature must be between %.1f and %.1f °C",
                    ValloxTempTimer.MIN_TEMP_C, ValloxTempTimer.MAX_TEMP_C));
        }
        return Math.round(rawTempC * 2.0) / 2.0;
    }

    private static ValidatedTimer validate(
            String rawName, double targetTempC, List<String> rawDays, int hour, int minute
    ) {
        String name = rawName == null ? "" : rawName.trim();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("Timer name is required");
        }
        if (name.length() > 64) {
            throw new IllegalArgumentException("Timer name must be 64 characters or fewer");
        }
        double roundedTemp = validateAndRoundTemp(targetTempC);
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
        return new ValidatedTimer(name, roundedTemp, days, hour, minute);
    }

    private static List<String> normalizeDays(List<String> rawDays) {
        if (rawDays == null || rawDays.isEmpty()) {
            return List.of();
        }
        Set<String> selected = new LinkedHashSet<>();
        for (String d : rawDays) {
            if (d == null) continue;
            String clean = d.trim().toLowerCase(Locale.ROOT);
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
