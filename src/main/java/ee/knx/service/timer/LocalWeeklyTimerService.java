package ee.knx.service.timer;

import ee.knx.model.WeeklyTimer;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Shared thread-safe CRUD, persistence, once-per-minute deduplication, and trigger-result tracking
 * for application-managed weekly timers (Cooling and Vallox Target Temperature).
 */
final class LocalWeeklyTimerService<T extends WeeklyTimer<T>> {

    record TriggerOutcome(boolean succeeded, String message) {}

    record TriggerRecord(Instant triggeredAt, boolean succeeded, String message) {}

    @FunctionalInterface
    interface TriggerAction<T> {
        TriggerOutcome execute(T timer) throws Exception;
    }

    private final String entityLabel;
    private final Logger log;
    private final Supplier<List<T>> loadFn;
    private final Consumer<List<T>> saveFn;
    private final Runnable onStateChanged;
    private final int maxTimers;

    private final Object lock = new Object();
    private volatile List<T> timers = List.of();
    private int nextId = 1;
    private final Map<Integer, String> lastFiredMinuteKey = new ConcurrentHashMap<>();
    private final Map<Integer, TriggerRecord> lastTriggerRecords = new ConcurrentHashMap<>();

    LocalWeeklyTimerService(
            String entityLabel,
            Logger log,
            Supplier<List<T>> loadFn,
            Consumer<List<T>> saveFn,
            Runnable onStateChanged
    ) {
        this(entityLabel, log, loadFn, saveFn, onStateChanged, 0);
    }

    LocalWeeklyTimerService(
            String entityLabel,
            Logger log,
            Supplier<List<T>> loadFn,
            Consumer<List<T>> saveFn,
            Runnable onStateChanged,
            int maxTimers
    ) {
        this.entityLabel = entityLabel;
        this.log = log;
        this.loadFn = loadFn;
        this.saveFn = saveFn;
        this.onStateChanged = onStateChanged;
        this.maxTimers = maxTimers;
    }

    List<T> timers() {
        return timers;
    }

    @Nullable TriggerRecord lastTriggerRecord(int timerId) {
        return lastTriggerRecords.get(timerId);
    }

    void loadFromStore() {
        synchronized (lock) {
            List<T> loaded = List.copyOf(loadFn.get());
            this.timers = loaded;
            advanceNextIdLocked(loaded);
        }
    }

    void setTimers(List<T> initialTimers) {
        synchronized (lock) {
            List<T> next = List.copyOf(initialTimers);
            this.timers = next;
            advanceNextIdLocked(next);
        }
    }

    int createTimer(IntFunction<T> factory) {
        int id;
        synchronized (lock) {
            if (maxTimers > 0 && timers.size() >= maxTimers) {
                throw new IllegalArgumentException(
                        "Maximum of " + maxTimers + " " + entityLabel + "s allowed");
            }
            advanceNextIdLocked(timers);
            id = nextId++;
            List<T> updated = new ArrayList<>(timers.size() + 1);
            updated.addAll(timers);
            updated.add(factory.apply(id));
            List<T> next = List.copyOf(updated);
            saveFn.accept(next);
            this.timers = next;
        }
        onStateChanged.run();
        return id;
    }

    void updateTimer(int timerId, UnaryOperator<T> updater) {
        synchronized (lock) {
            boolean found = false;
            boolean scheduleChanged = false;
            List<T> updated = new ArrayList<>(timers.size());
            for (T t : timers) {
                if (t.id() == timerId) {
                    found = true;
                    T nextTimer = updater.apply(t);
                    scheduleChanged = t.hour() != nextTimer.hour()
                            || t.minute() != nextTimer.minute()
                            || !Objects.equals(t.daysOfWeek(), nextTimer.daysOfWeek());
                    updated.add(nextTimer);
                } else {
                    updated.add(t);
                }
            }
            if (!found) {
                throw new IllegalArgumentException(entityLabel + " not found: " + timerId);
            }
            List<T> next = List.copyOf(updated);
            saveFn.accept(next);
            this.timers = next;
            if (scheduleChanged) {
                lastFiredMinuteKey.remove(timerId);
            }
        }
        onStateChanged.run();
    }

    void setTimerEnabled(int timerId, boolean enabled) {
        synchronized (lock) {
            boolean found = false;
            List<T> updated = new ArrayList<>(timers.size());
            for (T t : timers) {
                if (t.id() == timerId) {
                    found = true;
                    updated.add(t.withEnabled(enabled));
                } else {
                    updated.add(t);
                }
            }
            if (!found) {
                throw new IllegalArgumentException(entityLabel + " not found: " + timerId);
            }
            List<T> next = List.copyOf(updated);
            saveFn.accept(next);
            this.timers = next;
        }
        onStateChanged.run();
    }

    void deleteTimer(int timerId) {
        synchronized (lock) {
            boolean found = false;
            List<T> updated = new ArrayList<>(timers.size());
            for (T t : timers) {
                if (t.id() == timerId) {
                    found = true;
                } else {
                    updated.add(t);
                }
            }
            if (!found) {
                throw new IllegalArgumentException(entityLabel + " not found: " + timerId);
            }
            List<T> next = List.copyOf(updated);
            saveFn.accept(next);
            this.timers = next;
            lastFiredMinuteKey.remove(timerId);
            lastTriggerRecords.remove(timerId);
        }
        onStateChanged.run();
    }

    void checkAndTriggerDueTimers(ZonedDateTime now, TriggerAction<T> action) {
        String dayKey = WeeklySchedule.toDayKey(now.getDayOfWeek());
        int hour = now.getHour();
        int minute = now.getMinute();
        String minuteKey = String.format(Locale.ROOT, "%04d-%02d-%02dT%02d:%02d",
                now.getYear(), now.getMonthValue(), now.getDayOfMonth(), hour, minute);

        List<T> dueTimers;
        synchronized (lock) {
            if (timers.isEmpty()) {
                return;
            }
            dueTimers = new ArrayList<>();
            for (T timer : timers) {
                if (!timer.enabled()) continue;
                if (timer.hour() != hour || timer.minute() != minute) continue;
                if (!timer.daysOfWeek().contains(dayKey)) continue;
                String prevKey = lastFiredMinuteKey.put(timer.id(), minuteKey);
                if (!minuteKey.equals(prevKey)) {
                    dueTimers.add(timer);
                }
            }
        }
        if (dueTimers.isEmpty()) {
            return;
        }

        for (T timer : dueTimers) {
            int id = timer.id();
            try {
                TriggerOutcome outcome = action.execute(timer);
                recordTriggerIfPresent(id, new TriggerRecord(now.toInstant(), outcome.succeeded(), outcome.message()));
            } catch (Exception ex) {
                String detail = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                String msg = "Failed: " + detail;
                recordTriggerIfPresent(id, new TriggerRecord(now.toInstant(), false, msg));
                log.log(Level.WARNING, entityLabel + " '" + timer.name() + "' failed: " + detail);
            }
        }
        onStateChanged.run();
    }

    private void advanceNextIdLocked(List<T> list) {
        int maxId = list.stream().mapToInt(WeeklyTimer::id).max().orElse(0);
        if (maxId >= nextId) {
            nextId = maxId + 1;
        }
    }

    private void recordTriggerIfPresent(int timerId, TriggerRecord record) {
        synchronized (lock) {
            for (T t : timers) {
                if (t.id() == timerId) {
                    lastTriggerRecords.put(timerId, record);
                    return;
                }
            }
            lastFiredMinuteKey.remove(timerId);
            lastTriggerRecords.remove(timerId);
        }
    }
}
