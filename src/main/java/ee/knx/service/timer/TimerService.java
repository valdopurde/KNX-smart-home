package ee.knx.service.timer;

import ee.knx.baos.BaosRestClient;
import ee.knx.baos.BaosTimerCodec;
import ee.knx.json.Json;
import ee.knx.knx.GroupAddress;
import ee.knx.knx.KnxValueCodec;
import ee.knx.model.DptType;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.service.knx.KnxWriteRouter;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Manages weekly BAOS 777 timers: input validation, deterministic KNX group-address
 * second staggering with same-minute collision avoidance, and live/demo CRUD.
 */
public final class TimerService {

    private record ValidatedWeeklyTimer(
            String name,
            GroupAddressSpec spec,
            int effectiveDpId,
            Object normalizedValue,
            List<String> normalizedDays,
            int hour,
            int minute
    ) {}

    private final boolean demoMode;
    private final Map<String, Integer> discoveredWriteDp;
    private final Runnable onStateChanged;
    private final ReentrantLock timerLock = new ReentrantLock();
    private final AtomicLong mutationVersion = new AtomicLong(0L);

    private volatile @Nullable BaosRestClient baosClient;
    private volatile List<BaosRestClient.BaosTimer> timers = List.of();

    public TimerService(
            boolean demoMode,
            Map<String, Integer> discoveredWriteDp,
            Runnable onStateChanged
    ) {
        this.demoMode = demoMode;
        this.discoveredWriteDp = discoveredWriteDp;
        this.onStateChanged = onStateChanged;
    }

    public void attachBaosClient(BaosRestClient baosClient) {
        this.baosClient = baosClient;
    }

    public List<BaosRestClient.BaosTimer> timers() {
        return timers;
    }

    public long mutationVersion() {
        return mutationVersion.get();
    }

    /**
     * Replaces cached timers only if no local create/update/toggle/delete occurred since
     * {@code expectedVersion} was sampled, preventing a slow BAOS poll from clobbering
     * newer mutations. Returns {@code true} if the cached list actually changed.
     */
    public boolean setTimersIfUnchanged(List<BaosRestClient.BaosTimer> timers, long expectedVersion) {
        timerLock.lock();
        try {
            if (mutationVersion.get() != expectedVersion) {
                return false;
            }
            List<BaosRestClient.BaosTimer> next = timers != null ? List.copyOf(timers) : List.of();
            boolean changed = !next.equals(this.timers);
            this.timers = next;
            return changed;
        } finally {
            timerLock.unlock();
        }
    }

    public void initDemoTimers() {
        this.timers = List.of(
                demoTimer(0, "Vannituba_Day", true, 5, 23.5, WeeklySchedule.ORDERED_DAYS, 7, 0),
                demoTimer(1, "Vannituba_Night", true, 5, 22.0, WeeklySchedule.ORDERED_DAYS, 23, 0),
                demoTimer(2, "Elutuba_Morning", true, 8, 21.0, WeeklySchedule.ORDERED_DAYS, 7, 0),
                demoTimer(3, "Elutuba_Night", false, 8, 19.0, List.of("mon", "tue", "wed", "thu", "fri"), 22, 30)
        );
    }

    /**
     * Deterministic 5-second slot (0..55) derived from the KNX group address so timers targeting
     * different rooms/devices at the same HH:MM do not collide on the BAOS 777 or KNX TP bus.
     */
    public static int baseSecondForGroupAddress(GroupAddress ga) {
        int slot = Math.floorMod(ga.middle() * 3 + ga.sub() * 5 + ga.main(), 12);
        return slot * 5;
    }

    /**
     * Pick a staggered second (0..59) for a timer at hour:minute, starting from the group address's
     * deterministic 5-second slot and shifting by +5s if another timer already fires within 5s.
     */
    public static int chooseTimerSecond(
            GroupAddress ga,
            int hour,
            int minute,
            @Nullable Integer excludeTimerId,
            @Nullable List<BaosRestClient.BaosTimer> existingTimers
    ) {
        int base = baseSecondForGroupAddress(ga);
        List<Integer> occupied = new ArrayList<>();
        if (existingTimers != null) {
            for (BaosRestClient.BaosTimer t : existingTimers) {
                if (excludeTimerId != null && t.id() == excludeTimerId) continue;
                if (t.hour() != null && t.minute() != null && t.hour() == hour && t.minute() == minute) {
                    occupied.add(t.second() != null ? Math.floorMod(t.second(), 60) : 0);
                }
            }
        }
        if (occupied.isEmpty()) {
            return base;
        }
        for (int step = 0; step < 12; step++) {
            int candidate = (base + step * 5) % 60;
            if (isSeparated(candidate, occupied, 5)) {
                return candidate;
            }
        }
        int bestSec = base;
        int bestDist = -1;
        for (int s = 0; s < 60; s++) {
            int minDist = 60;
            for (int u : occupied) {
                minDist = Math.min(minDist, Math.abs(s - u));
            }
            if (minDist > bestDist) {
                bestDist = minDist;
                bestSec = s;
            }
        }
        return bestSec;
    }

    public int createWeeklyTimer(
            String rawName, int dpId, Object rawValue, List<String> rawDays, int hour, int minute
    ) throws IOException {
        ValidatedWeeklyTimer v = validateWeeklyTimer(rawName, dpId, rawValue, rawDays, hour, minute);

        int resultId;
        timerLock.lock();
        try {
            List<BaosRestClient.BaosTimer> currentTimers = (!demoMode && baosClient != null)
                    ? safeFetchTimers()
                    : this.timers;
            int second = chooseTimerSecond(v.spec().parsedGa(), v.hour(), v.minute(), null, currentTimers);

            if (demoMode) {
                int nextId = timers.stream().mapToInt(BaosRestClient.BaosTimer::id).max().orElse(-1) + 1;
                Map<String, Object> payload = BaosTimerCodec.buildWeeklyTimerPayload(
                        v.name(), v.effectiveDpId(), v.normalizedValue(), v.normalizedDays(),
                        v.hour(), v.minute(), second, LocalDateTime.now());
                Map<String, @Nullable Object> createdMap = new LinkedHashMap<>(firstTimerMap(payload));
                createdMap.put("id", nextId);
                List<BaosRestClient.BaosTimer> updated = new ArrayList<>(timers);
                updated.add(BaosTimerCodec.parseTimer(createdMap));
                this.timers = List.copyOf(updated);
                mutationVersion.incrementAndGet();
                resultId = nextId;
            } else {
                if (baosClient == null) {
                    throw new IOException("BAOS REST client is not initialized");
                }
                Integer createdId = baosClient.createWeeklyTimer(
                        v.name(), v.effectiveDpId(), v.normalizedValue(), v.normalizedDays(),
                        v.hour(), v.minute(), second);
                mutationVersion.incrementAndGet();
                safeFetchTimers();
                resultId = createdId != null ? createdId : -1;
            }
        } finally {
            timerLock.unlock();
        }
        onStateChanged.run();
        return resultId;
    }

    public void updateWeeklyTimer(
            int timerId, String rawName, int dpId, Object rawValue, List<String> rawDays, int hour, int minute
    ) throws IOException {
        ValidatedWeeklyTimer v = validateWeeklyTimer(rawName, dpId, rawValue, rawDays, hour, minute);

        timerLock.lock();
        try {
            List<BaosRestClient.BaosTimer> currentTimers = (!demoMode && baosClient != null)
                    ? safeFetchTimers()
                    : this.timers;
            int second = chooseTimerSecond(v.spec().parsedGa(), v.hour(), v.minute(), timerId, currentTimers);

            if (demoMode) {
                boolean found = false;
                List<BaosRestClient.BaosTimer> updated = new ArrayList<>(timers.size());
                for (BaosRestClient.BaosTimer t : timers) {
                    if (t.id() == timerId) {
                        found = true;
                        Map<String, @Nullable Object> payload = BaosTimerCodec.buildUpdateWeeklyTimerPayload(
                                timerId, t.enabled(), v.name(), v.effectiveDpId(), v.normalizedValue(),
                                v.normalizedDays(), v.hour(), v.minute(), second, t.startDate());
                        updated.add(BaosTimerCodec.parseTimer(firstTimerMap(payload)));
                    } else {
                        updated.add(t);
                    }
                }
                if (!found) {
                    throw new IllegalArgumentException("Timer not found: " + timerId);
                }
                this.timers = List.copyOf(updated);
                mutationVersion.incrementAndGet();
            } else {
                if (baosClient == null) {
                    throw new IOException("BAOS REST client is not initialized");
                }
                baosClient.updateWeeklyTimer(
                        timerId, v.name(), v.effectiveDpId(), v.normalizedValue(), v.normalizedDays(),
                        v.hour(), v.minute(), second);
                mutationVersion.incrementAndGet();
                safeFetchTimers();
            }
        } finally {
            timerLock.unlock();
        }
        onStateChanged.run();
    }

    public void setTimerEnabled(int timerId, boolean enabled) throws IOException {
        timerLock.lock();
        try {
            if (demoMode) {
                boolean found = false;
                List<BaosRestClient.BaosTimer> updated = new ArrayList<>(timers.size());
                for (BaosRestClient.BaosTimer t : timers) {
                    if (t.id() == timerId) {
                        found = true;
                        updated.add(new BaosRestClient.BaosTimer(
                                t.id(), t.description(), enabled, t.triggerType(), t.schedule(),
                                t.daysOfWeek(), t.hour(), t.minute(), t.second(), t.startDate(),
                                t.targetDpId(), t.targetValue(), t.rawConfiguration()
                        ));
                    } else {
                        updated.add(t);
                    }
                }
                if (!found) {
                    throw new IllegalArgumentException("Timer not found: " + timerId);
                }
                this.timers = List.copyOf(updated);
                mutationVersion.incrementAndGet();
            } else {
                if (baosClient == null) {
                    throw new IOException("BAOS REST client is not initialized");
                }
                baosClient.setTimerEnabled(timerId, enabled);
                mutationVersion.incrementAndGet();
                safeFetchTimers();
            }
        } finally {
            timerLock.unlock();
        }
        onStateChanged.run();
    }

    public void deleteTimer(int timerId) throws IOException {
        timerLock.lock();
        try {
            if (demoMode) {
                List<BaosRestClient.BaosTimer> updated = new ArrayList<>(timers.size());
                boolean found = false;
                for (BaosRestClient.BaosTimer t : timers) {
                    if (t.id() == timerId) {
                        found = true;
                    } else {
                        updated.add(t);
                    }
                }
                if (!found) {
                    throw new IllegalArgumentException("Timer not found: " + timerId);
                }
                this.timers = List.copyOf(updated);
                mutationVersion.incrementAndGet();
            } else {
                if (baosClient == null) {
                    throw new IOException("BAOS REST client is not initialized");
                }
                baosClient.deleteTimer(timerId);
                mutationVersion.incrementAndGet();
                safeFetchTimers();
            }
        } finally {
            timerLock.unlock();
        }
        onStateChanged.run();
    }

    private ValidatedWeeklyTimer validateWeeklyTimer(
            String rawName, int dpId, Object rawValue, List<String> rawDays, int hour, int minute
    ) {
        WeeklySchedule.ValidatedCommon common = WeeklySchedule.validateCommon(rawName, rawDays, hour, minute);

        GroupAddressSpec spec = GroupAddressRegistry.byBaosDp(dpId);
        if (spec == null || !spec.writable()) {
            throw new IllegalArgumentException("Datapoint DP " + dpId + " is not a writable BAOS timer target");
        }
        int effectiveDpId = discoveredWriteDp.getOrDefault(spec.ga(),
                spec.defaultWriteDp() != null ? spec.defaultWriteDp() : dpId);

        Object normalizedVal = KnxValueCodec.normalizeValue(spec.dpt(), rawValue);
        if (normalizedVal == null) {
            throw new IllegalArgumentException("Invalid target value: " + rawValue);
        }
        if (spec.dpt() == DptType.DPT_9_001) {
            double v = (Double) normalizedVal;
            if (v < KnxWriteRouter.MIN_SETPOINT_C || v > KnxWriteRouter.MAX_SETPOINT_C) {
                throw new IllegalArgumentException(String.format(Locale.ROOT,
                        "Target temperature must be between %.1f and %.1f °C",
                        KnxWriteRouter.MIN_SETPOINT_C, KnxWriteRouter.MAX_SETPOINT_C));
            }
        }
        return new ValidatedWeeklyTimer(
                common.name(), spec, effectiveDpId, normalizedVal, common.days(), common.hour(), common.minute());
    }

    private List<BaosRestClient.BaosTimer> safeFetchTimers() {
        BaosRestClient client = this.baosClient;
        if (client == null) {
            return this.timers;
        }
        try {
            List<BaosRestClient.BaosTimer> fresh = List.copyOf(client.getTimers());
            this.timers = fresh;
            return fresh;
        } catch (IOException ex) {
            return this.timers;
        }
    }

    private static Map<String, @Nullable Object> firstTimerMap(Map<String, ? extends @Nullable Object> payload) {
        List<@Nullable Object> timersList = Json.asList(payload.get("timers"));
        Map<String, @Nullable Object> first = (timersList != null && !timersList.isEmpty())
                ? Json.asObject(timersList.get(0))
                : null;
        if (first == null) {
            throw new IllegalStateException("Timer payload missing first timer object");
        }
        return first;
    }

    private static boolean isSeparated(int candidate, List<Integer> occupied, int minGapSeconds) {
        for (int u : occupied) {
            if (Math.abs(candidate - u) < minGapSeconds) {
                return false;
            }
        }
        return true;
    }

    private static BaosRestClient.BaosTimer demoTimer(
            int id, String name, boolean enabled, int dpId, Object value,
            List<String> days, int hour, int minute
    ) {
        GroupAddressSpec spec = GroupAddressRegistry.byBaosDp(dpId);
        int second = spec != null ? baseSecondForGroupAddress(spec.parsedGa()) : 0;
        Map<String, Object> payload = BaosTimerCodec.buildWeeklyTimerPayload(
                name, dpId, value, days, hour, minute, second, LocalDateTime.now());
        Map<String, @Nullable Object> m = new LinkedHashMap<>(firstTimerMap(payload));
        m.put("id", id);
        m.put("enabled", enabled);
        return BaosTimerCodec.parseTimer(m);
    }
}
