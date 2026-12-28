package ee.knx.service.timer;

import ee.knx.json.Json;
import ee.knx.json.JsonList;
import ee.knx.json.JsonMap;
import ee.knx.model.ValloxTempTimer;
import ee.knx.model.WeeklyTimer;
import ee.knx.util.AtomicJsonFile;
import ee.knx.vallox.ValloxProtocol;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Crash-safe JSON persistence for a single list of app-managed weekly timers
 * (e.g. {@code vallox-temp-timers.json}).
 */
public final class LocalTimerStore<T extends WeeklyTimer<T>> {

    private static final Logger LOG = Logger.getLogger(LocalTimerStore.class.getName());

    @FunctionalInterface
    public interface TimerItemParser<T extends WeeklyTimer<T>> {
        @Nullable T parse(
                int id,
                String name,
                boolean enabled,
                JsonMap rawMap,
                List<String> days,
                int hour,
                int minute
        );
    }

    private final Path file;
    private final boolean enabled;
    private final String label;
    private final TimerItemParser<T> itemParser;
    private final ReentrantLock fileLock = new ReentrantLock();
    private boolean hydrated = false;

    public LocalTimerStore(Path file, boolean enabled, String label, TimerItemParser<T> itemParser) {
        this.file = file;
        this.enabled = enabled;
        this.label = label;
        this.itemParser = itemParser;
    }

    public static LocalTimerStore<ValloxTempTimer> valloxTempTimers(Path file, boolean enabled) {
        return new LocalTimerStore<>(file, enabled, "Vallox target temp", LocalTimerStore::parseValloxTempItem);
    }

    public List<T> load() {
        if (!enabled) {
            return List.of();
        }
        fileLock.lock();
        try {
            AtomicJsonFile.ReadResult result = AtomicJsonFile.readObject(file, label + " timers");
            if (!result.isSafeToOverwrite()) {
                return List.of();
            }
            hydrated = true;
            JsonMap root = result.root();
            if (result.status() != AtomicJsonFile.ReadStatus.OK || root == null) {
                return List.of();
            }
            List<T> timers = parseWeeklyTimers(root.getList("timers"), itemParser);
            if (!timers.isEmpty()) {
                LOG.info("Restored " + timers.size() + " " + label + " timer(s) from " + file);
            }
            return timers;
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
            if (!hydrated) {
                AtomicJsonFile.ReadResult check = AtomicJsonFile.readObject(file, label + " timers");
                if (!check.isSafeToOverwrite()) {
                    throw new UncheckedIOException(new IOException(
                            "Cannot persist " + label + " timers because existing file " + file + " could not be read"));
                }
                if (check.status() == AtomicJsonFile.ReadStatus.OK && check.root() != null
                        && !parseWeeklyTimers(check.root().getList("timers"), itemParser).isEmpty()) {
                    throw new UncheckedIOException(new IOException(
                            "Refusing to overwrite unread " + label + " timers file " + file));
                }
                hydrated = true;
            }
            JsonMap root = new JsonMap();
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

    private static @Nullable ValloxTempTimer parseValloxTempItem(
            int id, String name, boolean enabled, JsonMap m, List<String> days, int hour, int minute
    ) {
        Double tempC = m.getDouble("targetTempC");
        if (tempC == null) {
            return null;
        }
        double rounded = ValloxProtocol.validateAndRoundTargetTempC(tempC);
        return new ValloxTempTimer(id, name, enabled, rounded, days, hour, minute);
    }

    private static <T extends WeeklyTimer<T>> List<T> parseWeeklyTimers(
            @Nullable JsonList list, TimerItemParser<T> parser) {
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        List<T> out = new ArrayList<>(list.size());
        Set<Integer> seenIds = new HashSet<>();
        for (Object item : list) {
            try {
                JsonMap m = Json.asObject(item);
                if (m == null) continue;
                Integer id = m.getInt("id");
                String name = m.getString("name");
                Boolean enabled = m.getBoolean("enabled");
                Integer hour = m.getInt("hour");
                Integer minute = m.getInt("minute");
                List<String> days = WeeklySchedule.normalizeLenientDays(m.getList("daysOfWeek"));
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
