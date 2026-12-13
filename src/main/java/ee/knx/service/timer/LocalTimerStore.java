package ee.knx.service.timer;

import ee.knx.json.Json;
import ee.knx.model.CoolingTimer;
import ee.knx.model.ValloxTempTimer;
import ee.knx.model.WeeklyTimer;
import ee.knx.util.AtomicJsonFile;
import ee.knx.vallox.ValloxProtocol;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Crash-safe JSON persistence for a single list of app-managed weekly timers
 * (e.g. {@code cooling-timers.json} or {@code vallox-temp-timers.json}).
 */
public final class LocalTimerStore<T extends WeeklyTimer<T>> {

    private static final Logger LOG = Logger.getLogger(LocalTimerStore.class.getName());

    @FunctionalInterface
    public interface TimerItemParser<T extends WeeklyTimer<T>> {
        T parse(int id, String name, boolean enabled, Map<String, Object> rawMap, List<String> days, int hour, int minute);
    }

    private final Path file;
    private final boolean enabled;
    private final String label;
    private final TimerItemParser<T> itemParser;
    private final ReentrantLock fileLock = new ReentrantLock();

    public LocalTimerStore(Path file, boolean enabled, String label, TimerItemParser<T> itemParser) {
        this.file = file;
        this.enabled = enabled && file != null;
        this.label = label;
        this.itemParser = itemParser;
    }

    public static LocalTimerStore<CoolingTimer> coolingTimers(Path file, boolean enabled) {
        return new LocalTimerStore<>(file, enabled, "Cooling", LocalTimerStore::parseCoolingItem);
    }

    public static LocalTimerStore<ValloxTempTimer> valloxTempTimers(Path file, boolean enabled) {
        return new LocalTimerStore<>(file, enabled, "Vallox target temp", LocalTimerStore::parseValloxTempItem);
    }

    public List<T> load() {
        if (!enabled || !Files.exists(file)) {
            return List.of();
        }
        fileLock.lock();
        try {
            String content = Files.readString(file, StandardCharsets.UTF_8).trim();
            if (content.isEmpty()) {
                return List.of();
            }
            Map<String, Object> root = Json.parseObject(content);
            List<T> timers = parseWeeklyTimers(root.get("timers"), itemParser);
            if (!timers.isEmpty()) {
                LOG.info("Restored " + timers.size() + " " + label + " timer(s) from " + file);
            }
            return timers;
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Could not load " + label + " timers from " + file + ": " + ex.getMessage());
            return List.of();
        } catch (RuntimeException ex) {
            LOG.log(Level.WARNING, label + " timers file " + file + " is corrupt ("
                    + ex.getMessage() + "); backing up before next write");
            AtomicJsonFile.backupCorruptFileQuietly(file);
            return List.of();
        } finally {
            fileLock.unlock();
        }
    }

    public void save(List<T> timers) {
        if (!enabled) {
            return;
        }
        fileLock.lock();
        try {
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("savedAt", Instant.now().toString());
            root.put("timers", timers != null ? List.copyOf(timers) : List.of());
            AtomicJsonFile.write(file, Json.stringify(root));
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Could not persist " + label + " timers to " + file + ": " + ex.getMessage());
            throw new UncheckedIOException("Could not persist " + label + " timers to " + file, ex);
        } finally {
            fileLock.unlock();
        }
    }

    public static List<CoolingTimer> parseCoolingList(Object raw) {
        return parseWeeklyTimers(raw, LocalTimerStore::parseCoolingItem);
    }

    public static List<ValloxTempTimer> parseValloxTempList(Object raw) {
        return parseWeeklyTimers(raw, LocalTimerStore::parseValloxTempItem);
    }

    private static CoolingTimer parseCoolingItem(
            int id, String name, boolean enabled, Map<String, Object> m, List<String> days, int hour, int minute
    ) {
        Integer duration = Json.asInt(m.get("durationMinutes"));
        if (duration == null
                || duration < CoolingTimer.MIN_DURATION_MINUTES
                || duration > CoolingTimer.MAX_DURATION_MINUTES) {
            return null;
        }
        return new CoolingTimer(id, name, enabled, duration, days, hour, minute);
    }

    private static ValloxTempTimer parseValloxTempItem(
            int id, String name, boolean enabled, Map<String, Object> m, List<String> days, int hour, int minute
    ) {
        Double tempC = Json.asDouble(m.get("targetTempC"));
        if (tempC == null) {
            return null;
        }
        double rounded = ValloxProtocol.validateAndRoundTargetTempC(tempC);
        return new ValloxTempTimer(id, name, enabled, rounded, days, hour, minute);
    }

    private static <T extends WeeklyTimer<T>> List<T> parseWeeklyTimers(Object raw, TimerItemParser<T> parser) {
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
