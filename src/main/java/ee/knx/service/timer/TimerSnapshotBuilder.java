package ee.knx.service.timer;

import ee.knx.baos.BaosRestClient;
import ee.knx.json.Json;
import ee.knx.model.DptType;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.model.RoomId;
import ee.knx.model.WeeklyTimer;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * Builds the timer lists and timer-target metadata sections for /api/state and SSE JSON snapshots.
 */
public final class TimerSnapshotBuilder {

    private static final Comparator<Map<String, @Nullable Object>> TIMER_TIME_COMPARATOR = Comparator
            .comparingInt(TimerSnapshotBuilder::timerTimeSortSeconds)
            .thenComparing(m -> {
                String desc = Json.asString(m.get("description"));
                return desc != null ? desc : "";
            }, String.CASE_INSENSITIVE_ORDER)
            .thenComparingInt(m -> {
                Integer id = Json.asInt(m.get("id"));
                return id != null ? id : 0;
            });

    private static final Comparator<Map<String, @Nullable Object>> BAOS_TIMER_COMPARATOR = Comparator
            .comparing(TimerSnapshotBuilder::timerRoomTargetSortKey, String.CASE_INSENSITIVE_ORDER)
            .thenComparing(TIMER_TIME_COMPARATOR);

    private TimerSnapshotBuilder() {}

    public static List<Map<String, @Nullable Object>> buildTimers(
            TimerService timerService,
            Map<String, String> discoveredRoomNames
    ) {
        List<BaosRestClient.BaosTimer> timers = timerService.timers();
        List<Map<String, @Nullable Object>> list = new ArrayList<>(timers.size());
        for (BaosRestClient.BaosTimer t : timers) {
            Map<String, @Nullable Object> m = new LinkedHashMap<>();
            m.put("id", t.id());
            m.put("description", t.description());
            m.put("enabled", t.enabled());
            m.put("triggerType", t.triggerType());
            m.put("schedule", t.schedule());
            m.put("daysOfWeek", t.daysOfWeek());
            m.put("hour", t.hour());
            m.put("minute", t.minute());
            m.put("second", t.second());
            m.put("timeFormatted", (t.hour() != null && t.minute() != null)
                    ? String.format(Locale.ROOT, "%02d:%02d", t.hour(), t.minute())
                    : "—");
            m.put("targetDpId", t.targetDpId());
            m.put("targetValue", t.targetValue());
            GroupAddressSpec spec = t.targetDpId() != null ? GroupAddressRegistry.byBaosDp(t.targetDpId()) : null;
            m.put("targetLabel", spec != null ? spec.label() : (t.targetDpId() != null ? "DP " + t.targetDpId() : "-"));
            m.put("targetGa", spec != null ? spec.ga() : null);
            m.put("roomId", spec != null ? spec.room().id() : null);
            m.put("roomName", spec != null
                    ? discoveredRoomNames.getOrDefault(spec.room().id(), spec.room().displayName())
                    : null);
            m.put("dpt", spec != null ? spec.dpt().code() : null);
            m.put("formattedValue", formatTimerValue(spec, t.targetValue()));
            list.add(m);
        }
        list.sort(BAOS_TIMER_COMPARATOR);
        return list;
    }

    public static List<Map<String, @Nullable Object>> buildCoolingTimers(
            @Nullable CoolingTimerService coolingTimerService) {
        if (coolingTimerService == null) {
            return List.of();
        }
        return buildLocalTimers(coolingTimerService.timers(), "cooling", "Cooling", (t, m) -> {
            m.put("durationMinutes", t.durationMinutes());
            m.put("targetValue", t.durationMinutes());
            m.put("formattedValue", t.durationMinutes() + " min");
            CoolingTimerService.TriggerResult last = coolingTimerService.lastTriggerResult(t.id());
            if (last != null) {
                m.put("lastTriggeredAt", last.triggeredAt().toString());
                m.put("lastTriggerStarted", last.started());
                m.put("lastTriggerMessage", last.message());
            }
        });
    }

    public static List<Map<String, @Nullable Object>> buildValloxTempTimers(
            @Nullable ValloxTempTimerService valloxTempTimerService) {
        if (valloxTempTimerService == null) {
            return List.of();
        }
        return buildLocalTimers(valloxTempTimerService.timers(), "valloxTemp", "Vallox Target Temp", (t, m) -> {
            m.put("targetTempC", t.targetTempC());
            m.put("targetValue", t.targetTempC());
            m.put("formattedValue", String.format(Locale.ROOT, "%.1f °C", t.targetTempC()));
            m.put("dpt", "vallox-temp");
            ValloxTempTimerService.TriggerResult last = valloxTempTimerService.lastTriggerResult(t.id());
            if (last != null) {
                m.put("lastTriggeredAt", last.triggeredAt().toString());
                m.put("lastTriggerStarted", last.applied());
                m.put("lastTriggerMessage", last.message());
            }
        });
    }

    public static List<Map<String, Object>> buildTimerTargets(
            Map<String, Integer> discoveredWriteDp,
            Map<String, String> discoveredRoomNames
    ) {
        List<Map<String, Object>> rooms = new ArrayList<>();
        for (RoomId room : List.of(RoomId.VANNITUBA, RoomId.ELUTUBA, RoomId.MAGAMISTUBA, RoomId.APARTMENT)) {
            List<Map<String, Object>> datapoints = new ArrayList<>();
            for (GroupAddressSpec spec : GroupAddressRegistry.all()) {
                if (spec.room() != room || !spec.writable() || !spec.isBaosExposed()) {
                    continue;
                }
                int dpId = discoveredWriteDp.getOrDefault(spec.ga(),
                        spec.defaultWriteDp() != null ? spec.defaultWriteDp() : spec.baosDps().get(0));
                Map<String, Object> dp = new LinkedHashMap<>();
                dp.put("dpId", dpId);
                dp.put("ga", spec.ga());
                String label;
                if (spec.dpt() == DptType.DPT_9_001) {
                    label = "Temperature Setpoint";
                } else if (GroupAddressRegistry.GA_COMFORT_MODE.equals(spec.ga())) {
                    label = "All Rooms (Away / Home)";
                } else if (GroupAddressRegistry.GA_VENTILATION.equals(spec.ga())) {
                    label = "Ventilatsioon (Away / Home)";
                } else {
                    label = spec.label();
                }
                dp.put("label", label);
                dp.put("dpt", spec.dpt().code());
                dp.put("unit", spec.dpt().unit());
                if (spec.dpt() == DptType.DPT_1) {
                    dp.put("trueLabel", "Home");
                    dp.put("falseLabel", "Away");
                }
                datapoints.add(dp);
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("roomId", room.id());
            entry.put("name", room == RoomId.APARTMENT
                    ? room.displayName()
                    : discoveredRoomNames.getOrDefault(room.id(), room.displayName()));
            entry.put("englishName", room.englishName());
            entry.put("datapoints", datapoints);
            rooms.add(entry);
        }
        return rooms;
    }

    private static <T extends WeeklyTimer<T>> List<Map<String, @Nullable Object>> buildLocalTimers(
            List<T> source, String kind, String targetLabel, BiConsumer<T, Map<String, @Nullable Object>> populateExtras
    ) {
        List<Map<String, @Nullable Object>> list = new ArrayList<>(source.size());
        for (T t : source) {
            Map<String, @Nullable Object> m = new LinkedHashMap<>();
            m.put("id", t.id());
            m.put("kind", kind);
            m.put("description", t.name());
            m.put("enabled", t.enabled());
            m.put("daysOfWeek", t.daysOfWeek());
            m.put("hour", t.hour());
            m.put("minute", t.minute());
            m.put("second", 0);
            m.put("timeFormatted", t.timeFormatted());
            m.put("roomId", RoomId.APARTMENT.id());
            m.put("roomName", RoomId.APARTMENT.displayName());
            m.put("targetLabel", targetLabel);
            m.put("targetGa", null);
            populateExtras.accept(t, m);
            list.add(m);
        }
        list.sort(TIMER_TIME_COMPARATOR);
        return list;
    }

    private static String timerRoomTargetSortKey(Map<String, @Nullable Object> m) {
        String room = Json.asString(m.get("roomName"));
        String target = Json.asString(m.get("targetLabel"));
        if (room != null && !room.isBlank()) {
            return room + " · " + (target != null ? target : "");
        }
        return target != null ? target : "";
    }

    private static int timerTimeSortSeconds(Map<String, @Nullable Object> m) {
        Integer h = Json.asInt(m.get("hour"));
        Integer min = Json.asInt(m.get("minute"));
        Integer sec = Json.asInt(m.get("second"));
        if (h == null || min == null) {
            return Integer.MAX_VALUE;
        }
        return h * 3600 + min * 60 + (sec != null ? sec : 0);
    }

    private static String formatTimerValue(@Nullable GroupAddressSpec spec, @Nullable Object value) {
        if (value == null) return "—";
        if (spec != null && spec.dpt() == DptType.DPT_9_001 && value instanceof Number n) {
            return String.format(Locale.ROOT, "%.1f °C", n.doubleValue());
        }
        if (spec != null && spec.dpt() == DptType.DPT_1) {
            try {
                boolean b = Boolean.TRUE.equals(Json.asBoolean(value));
                return b ? "Home" : "Away";
            } catch (IllegalArgumentException ignored) {
                return String.valueOf(value);
            }
        }
        return String.valueOf(value);
    }
}
