package ee.knx.service;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Shared thread-safe CRUD, persistence, once-per-minute deduplication, and trigger-result tracking
 * for application-managed weekly timers (Cooling and Vallox Target Temperature).
 */
final class LocalWeeklyTimerService<T> {

    record TriggerOutcome(boolean succeeded, String message) {}

    record TriggerRecord(Instant triggeredAt, boolean succeeded, String message) {}

    @FunctionalInterface
    interface TriggerAction<T> {
        TriggerOutcome execute(T timer) throws Exception;
    }

    private final String entityLabel;
    private final Logger log;
    private final Function<T, Integer> idFn;
    private final Function<T, String> nameFn;
    private final Function<T, Boolean> enabledFn;
    private final Function<T, List<String>> daysFn;
    private final Function<T, Integer> hourFn;
    private final Function<T, Integer> minuteFn;
    private final BiFunction<T, Boolean, T> withEnabledFn;
    private final Supplier<List<T>> loadFn;
    private final Consumer<List<T>> saveFn;
    private final Runnable onStateChanged;

    private final Object lock = new Object();
    private volatile List<T> timers = List.of();
    private int nextId = 1;
    private final Map<Integer, String> lastFiredMinuteKey = new ConcurrentHashMap<>();
    private final Map<Integer, TriggerRecord> lastTriggerRecords = new ConcurrentHashMap<>();

    LocalWeeklyTimerService(
            String entityLabel,
            Logger log,
            Function<T, Integer> idFn,
            Function<T, String> nameFn,
            Function<T, Boolean> enabledFn,
            Function<T, List<String>> daysFn,
            Function<T, Integer> hourFn,
            Function<T, Integer> minuteFn,
            BiFunction<T, Boolean, T> withEnabledFn,
            Supplier<List<T>> loadFn,
            Consumer<List<T>> saveFn,
            Runnable onStateChanged
    ) {
        this.entityLabel = entityLabel;
        this.log = log;
        this.idFn = idFn;
        this.nameFn = nameFn;
        this.enabledFn = enabledFn;
        this.daysFn = daysFn;
        this.hourFn = hourFn;
        this.minuteFn = minuteFn;
        this.withEnabledFn = withEnabledFn;
        this.loadFn = loadFn;
        this.saveFn = saveFn;
        this.onStateChanged = onStateChanged;
    }

    List<T> timers() {
        return timers;
    }

    TriggerRecord lastTriggerRecord(int timerId) {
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
                if (idFn.apply(t) == timerId) {
                    found = true;
                    T nextTimer = updater.apply(t);
                    scheduleChanged = !Objects.equals(hourFn.apply(t), hourFn.apply(nextTimer))
                            || !Objects.equals(minuteFn.apply(t), minuteFn.apply(nextTimer))
                            || !Objects.equals(daysFn.apply(t), daysFn.apply(nextTimer));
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
                if (idFn.apply(t) == timerId) {
                    found = true;
                    updated.add(withEnabledFn.apply(t, enabled));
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
                if (idFn.apply(t) == timerId) {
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
        List<T> snapshot = this.timers;
        if (snapshot.isEmpty()) {
            return;
        }
        String dayKey = WeeklySchedule.toDayKey(now.getDayOfWeek());
        int hour = now.getHour();
        int minute = now.getMinute();
        String minuteKey = null;

        boolean anyTriggered = false;
        for (T timer : snapshot) {
            if (!Boolean.TRUE.equals(enabledFn.apply(timer))) continue;
            if (hourFn.apply(timer) != hour || minuteFn.apply(timer) != minute) continue;
            if (!daysFn.apply(timer).contains(dayKey)) continue;

            if (minuteKey == null) {
                minuteKey = String.format(Locale.ROOT, "%04d-%02d-%02dT%02d:%02d",
                        now.getYear(), now.getMonthValue(), now.getDayOfMonth(), hour, minute);
            }
            int id = idFn.apply(timer);
            String prevKey = lastFiredMinuteKey.put(id, minuteKey);
            if (minuteKey.equals(prevKey)) {
                continue;
            }

            anyTriggered = true;
            try {
                TriggerOutcome outcome = action.execute(timer);
                recordTriggerIfPresent(id, new TriggerRecord(now.toInstant(), outcome.succeeded(), outcome.message()));
            } catch (Exception ex) {
                String detail = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                String msg = "Failed: " + detail;
                recordTriggerIfPresent(id, new TriggerRecord(now.toInstant(), false, msg));
                log.log(Level.WARNING, entityLabel + " '" + nameFn.apply(timer) + "' failed: " + detail);
            }
        }
        if (anyTriggered) {
            onStateChanged.run();
        }
    }

    private void advanceNextIdLocked(List<T> list) {
        int maxId = list.stream().mapToInt(idFn::apply).max().orElse(0);
        if (maxId >= nextId) {
            nextId = maxId + 1;
        }
    }

    private void recordTriggerIfPresent(int timerId, TriggerRecord record) {
        synchronized (lock) {
            for (T t : timers) {
                if (idFn.apply(t) == timerId) {
                    lastTriggerRecords.put(timerId, record);
                    return;
                }
            }
            lastFiredMinuteKey.remove(timerId);
            lastTriggerRecords.remove(timerId);
        }
    }
}
