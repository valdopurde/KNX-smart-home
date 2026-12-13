package ee.knx.service;

import ee.knx.json.Json;
import ee.knx.knx.GaValueState;
import ee.knx.knx.KnxValueCodec;
import ee.knx.model.CoolingTimer;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.model.ValloxTempTimer;
import ee.knx.model.WeeklyTimer;
import ee.knx.service.timer.WeeklySchedule;
import ee.knx.vallox.ValloxProtocol;

import java.time.Instant;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * JSON section codecs for {@code knx-state.json}: bus-only KNX states, app-managed timers,
 * feature toggles, and monthly heating counters.
 */
final class StateStoreCodec {

    record DecodedState(
            Map<String, Object> rawBusOnlyStates,
            List<CoolingTimer> coolingTimers,
            List<ValloxTempTimer> valloxTempTimers,
            boolean co2AutoEnabled,
            Boolean fireplaceAutoEnabled,
            Map<String, Integer> heatingMinutesByMonth,
            Map<String, Integer> valloxHeatingWattMinutesByMonth
    ) {}

    record BusRestoreResult(Map<String, Object> retainedEntries, int restoredCount) {}

    @FunctionalInterface
    private interface WeeklyTimerParser<T extends WeeklyTimer<T>> {
        T parse(int id, String name, boolean enabled, Map<String, Object> rawMap, List<String> days, int hour, int minute);
    }

    private StateStoreCodec() {}

    static DecodedState decode(Map<String, Object> root) {
        Map<String, Object> bus = Json.asObject(root.get("busOnlyStates"));
        return new DecodedState(
                bus != null ? new LinkedHashMap<>(bus) : null,
                parseCoolingTimers(root.get("coolingTimers")),
                parseValloxTempTimers(root.get("valloxTempTimers")),
                Boolean.TRUE.equals(Json.asBoolean(root.get("co2AutoEnabled"))),
                Json.asBoolean(root.get("fireplaceAutoEnabled")),
                parseMonthlyIntMap(root.get("heatingMinutesByMonth")),
                parseMonthlyIntMap(root.get("valloxHeatingWattMinutesByMonth"))
        );
    }

    static Map<String, Object> encode(
            Map<String, Object> busOnlyStates,
            List<CoolingTimer> coolingTimers,
            List<ValloxTempTimer> valloxTempTimers,
            boolean co2AutoEnabled,
            boolean fireplaceAutoEnabled,
            Map<String, Integer> heatingMinutesByMonth,
            Map<String, Integer> valloxHeatingWattMinutesByMonth
    ) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("savedAt", Instant.now().toString());
        root.put("busOnlyStates", busOnlyStates);
        if (!coolingTimers.isEmpty()) {
            root.put("coolingTimers", coolingTimers);
        }
        if (!valloxTempTimers.isEmpty()) {
            root.put("valloxTempTimers", valloxTempTimers);
        }
        if (co2AutoEnabled) {
            root.put("co2AutoEnabled", true);
        }
        if (!fireplaceAutoEnabled) {
            root.put("fireplaceAutoEnabled", false);
        }
        if (!heatingMinutesByMonth.isEmpty()) {
            root.put("heatingMinutesByMonth", heatingMinutesByMonth);
        }
        if (!valloxHeatingWattMinutesByMonth.isEmpty()) {
            root.put("valloxHeatingWattMinutesByMonth", valloxHeatingWattMinutesByMonth);
        }
        return root;
    }

    static Map<String, Object> buildBusOnlyEntries(Map<String, GaValueState> states) {
        Map<String, Object> entries = new LinkedHashMap<>();
        for (GroupAddressSpec spec : GroupAddressRegistry.all()) {
            if (spec.isBaosExposed()) continue;
            GaValueState st = states.get(spec.ga());
            if (st == null) continue;
            GaValueState.Snapshot snap = st.snapshot();
            if (snap.value() == null) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("value", snap.value());
            item.put("lastSource", snap.lastSource());
            item.put("updatedAt", snap.updatedAt() != null ? snap.updatedAt().toString() : null);
            entries.put(spec.ga(), item);
        }
        return entries;
    }

    static BusRestoreResult restoreBusOnlyStates(
            Map<String, Object> entries, Map<String, GaValueState> states
    ) {
        Map<String, Object> retained = new LinkedHashMap<>();
        int restored = 0;
        for (Map.Entry<String, Object> e : entries.entrySet()) {
            GroupAddressSpec spec = GroupAddressRegistry.byGa(e.getKey());
            if (spec == null || spec.isBaosExposed()) continue;
            Map<String, Object> item = Json.asObject(e.getValue());
            if (item == null) continue;
            Object normalized = KnxValueCodec.normalizeValue(spec.dpt(), item.get("value"));
            if (normalized == null) continue;
            retained.put(spec.ga(), item);
            GaValueState st = states.get(spec.ga());
            if (st != null && st.value() == null) {
                String ts = Json.asString(item.get("updatedAt"));
                Instant updated;
                try {
                    updated = ts != null ? Instant.parse(ts) : Instant.now();
                } catch (Exception ignored) {
                    updated = Instant.now();
                }
                String src = Json.asString(item.get("lastSource"));
                st.restore(normalized, updated, src != null ? src : "cache", "CACHE");
                restored++;
            }
        }
        return new BusRestoreResult(retained, restored);
    }

    private static Map<String, Integer> parseMonthlyIntMap(Object raw) {
        Map<String, Object> obj = Json.asObject(raw);
        if (obj == null || obj.isEmpty()) {
            return Map.of();
        }
        Map<String, Integer> out = new TreeMap<>();
        for (Map.Entry<String, Object> e : obj.entrySet()) {
            String key = e.getKey();
            if (key == null) continue;
            try {
                String canonical = YearMonth.parse(key.trim()).toString();
                Integer mins = Json.asInt(e.getValue());
                if (mins != null && mins >= 0) {
                    out.put(canonical, mins);
                }
            } catch (DateTimeParseException | IllegalArgumentException ignored) {
                // Skip malformed month entry
            }
        }
        return out;
    }

    private static List<CoolingTimer> parseCoolingTimers(Object raw) {
        return parseWeeklyTimers(raw, (id, name, enabled, m, days, hour, minute) -> {
            Integer duration = Json.asInt(m.get("durationMinutes"));
            if (duration == null
                    || duration < CoolingTimer.MIN_DURATION_MINUTES
                    || duration > CoolingTimer.MAX_DURATION_MINUTES) {
                return null;
            }
            return new CoolingTimer(id, name, enabled, duration, days, hour, minute);
        });
    }

    private static List<ValloxTempTimer> parseValloxTempTimers(Object raw) {
        return parseWeeklyTimers(raw, (id, name, enabled, m, days, hour, minute) -> {
            Double tempC = Json.asDouble(m.get("targetTempC"));
            if (tempC == null) {
                return null;
            }
            double rounded = ValloxProtocol.validateAndRoundTargetTempC(tempC);
            return new ValloxTempTimer(id, name, enabled, rounded, days, hour, minute);
        });
    }

    private static <T extends WeeklyTimer<T>> List<T> parseWeeklyTimers(Object raw, WeeklyTimerParser<T> parser) {
        List<Object> list = Json.asList(raw);
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        List<T> out = new ArrayList<>(list.size());
        Set<Integer> seenIds = new HashSet<>();
        for (Object item : list) {
            try {
                Map<String, Object> m = Json.asObject(item);
                if (m == null) continue;
                Integer id = Json.asInt(m.get("id"));
                String name = Json.asString(m.get("name"));
                Boolean enabled = Json.asBoolean(m.get("enabled"));
                Integer hour = Json.asInt(m.get("hour"));
                Integer minute = Json.asInt(m.get("minute"));
                List<String> days = WeeklySchedule.normalizeLenientDays(Json.asList(m.get("daysOfWeek")));
                if (id == null || id <= 0 || !seenIds.add(id)
                        || name == null || name.isBlank() || name.trim().length() > 64
                        || hour == null || hour < 0 || hour > 23
                        || minute == null || minute < 0 || minute > 59
                        || days.isEmpty()) {
                    continue;
                }
                T parsed = parser.parse(id, name.trim(), !Boolean.FALSE.equals(enabled), m, days, hour, minute);
                if (parsed != null) {
                    out.add(parsed);
                }
            } catch (RuntimeException ignored) {
                // Skip individual malformed entry
            }
        }
        return List.copyOf(out);
    }
}
