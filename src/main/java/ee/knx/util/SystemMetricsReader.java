package ee.knx.util;

import org.jspecify.annotations.Nullable;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Reads lightweight Linux / Raspberry Pi host metrics (CPU temperature, system uptime,
 * and available/total memory) directly from sysfs and procfs without spawning subprocesses.
 */
public final class SystemMetricsReader {

    public static final Path DEFAULT_THERMAL_PATH = Path.of("/sys/class/thermal/thermal_zone0/temp");
    public static final Path DEFAULT_UPTIME_PATH = Path.of("/proc/uptime");
    public static final Path DEFAULT_MEMINFO_PATH = Path.of("/proc/meminfo");

    private static final double MIN_VALID_TEMP_C = -50.0;
    private static final double MAX_VALID_TEMP_C = 150.0;
    private static final long DEMO_BASE_UPTIME_SECONDS = 14L * 86_400L + 6L * 3_600L + 22L * 60L;
    private static final double DEMO_CPU_TEMP_C = 46.8;
    private static final long DEMO_FREE_MEMORY_MB = 612L;
    private static final long DEMO_TOTAL_MEMORY_MB = 923L;

    public record SystemMetrics(
            @Nullable Double cpuTempC,
            @Nullable Long uptimeSeconds,
            @Nullable Long freeMemoryMb,
            @Nullable Long totalMemoryMb
    ) {}

    private record MemorySnapshot(@Nullable Long freeMemoryMb, @Nullable Long totalMemoryMb) {
        static final MemorySnapshot EMPTY = new MemorySnapshot(null, null);
    }

    private final boolean demoMode;
    private final @Nullable Path thermalPath;
    private final @Nullable Path uptimePath;
    private final @Nullable Path meminfoPath;
    private final Clock clock;
    private final Instant demoStartedAt;

    private SystemMetricsReader(
            boolean demoMode,
            @Nullable Path thermalPath,
            @Nullable Path uptimePath,
            @Nullable Path meminfoPath,
            Clock clock
    ) {
        this.demoMode = demoMode;
        this.thermalPath = thermalPath;
        this.uptimePath = uptimePath;
        this.meminfoPath = meminfoPath;
        this.clock = clock;
        this.demoStartedAt = clock.instant();
    }

    public static SystemMetricsReader linux() {
        return new SystemMetricsReader(
                false, DEFAULT_THERMAL_PATH, DEFAULT_UPTIME_PATH, DEFAULT_MEMINFO_PATH, Clock.systemUTC());
    }

    public static SystemMetricsReader fromPaths(
            @Nullable Path thermalPath, @Nullable Path uptimePath, @Nullable Path meminfoPath) {
        return new SystemMetricsReader(false, thermalPath, uptimePath, meminfoPath, Clock.systemUTC());
    }

    public static SystemMetricsReader demo(Clock clock) {
        return new SystemMetricsReader(true, null, null, null, clock);
    }

    public SystemMetrics read() {
        if (demoMode) {
            long elapsed = Math.max(0L, Duration.between(demoStartedAt, clock.instant()).getSeconds());
            return new SystemMetrics(
                    DEMO_CPU_TEMP_C,
                    DEMO_BASE_UPTIME_SECONDS + elapsed,
                    DEMO_FREE_MEMORY_MB,
                    DEMO_TOTAL_MEMORY_MB
            );
        }
        Double cpuTempC = readCpuTempC();
        Long uptimeSeconds = readUptimeSeconds();
        MemorySnapshot mem = readMemory();
        return new SystemMetrics(cpuTempC, uptimeSeconds, mem.freeMemoryMb(), mem.totalMemoryMb());
    }

    private @Nullable Double readCpuTempC() {
        if (thermalPath == null || !Files.isReadable(thermalPath)) {
            return null;
        }
        try {
            String raw = Files.readString(thermalPath, StandardCharsets.UTF_8).trim();
            if (raw.isEmpty()) {
                return null;
            }
            double milliC = Double.parseDouble(raw);
            if (!Double.isFinite(milliC)) {
                return null;
            }
            double tempC = Math.round(milliC / 100.0) / 10.0;
            if (tempC < MIN_VALID_TEMP_C || tempC > MAX_VALID_TEMP_C) {
                return null;
            }
            return tempC;
        } catch (IOException | NumberFormatException ignored) {
            return null;
        }
    }

    private @Nullable Long readUptimeSeconds() {
        if (uptimePath == null || !Files.isReadable(uptimePath)) {
            return null;
        }
        try {
            String raw = Files.readString(uptimePath, StandardCharsets.UTF_8).trim();
            if (raw.isEmpty()) {
                return null;
            }
            int sep = firstWhitespaceIndex(raw);
            String firstToken = sep >= 0 ? raw.substring(0, sep) : raw;
            double seconds = Double.parseDouble(firstToken);
            if (!Double.isFinite(seconds) || seconds < 0.0) {
                return null;
            }
            return (long) Math.floor(seconds);
        } catch (IOException | NumberFormatException ignored) {
            return null;
        }
    }

    private MemorySnapshot readMemory() {
        if (meminfoPath == null || !Files.isReadable(meminfoPath)) {
            return MemorySnapshot.EMPTY;
        }
        Long totalKb = null;
        Long availableKb = null;
        Long freeKb = null;
        try (BufferedReader reader = Files.newBufferedReader(meminfoPath, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (totalKb == null && line.startsWith("MemTotal:")) {
                    totalKb = parseMeminfoKb(line, "MemTotal:");
                } else if (freeKb == null && line.startsWith("MemFree:")) {
                    freeKb = parseMeminfoKb(line, "MemFree:");
                } else if (availableKb == null && line.startsWith("MemAvailable:")) {
                    availableKb = parseMeminfoKb(line, "MemAvailable:");
                }
                if (totalKb != null && availableKb != null && freeKb != null) {
                    break;
                }
            }
        } catch (IOException ignored) {
            return MemorySnapshot.EMPTY;
        }
        Long effectiveFreeKb = availableKb != null ? availableKb : freeKb;
        Long freeMb = effectiveFreeKb != null ? Math.round(effectiveFreeKb / 1024.0) : null;
        Long totalMb = totalKb != null ? Math.round(totalKb / 1024.0) : null;
        return new MemorySnapshot(freeMb, totalMb);
    }

    private static @Nullable Long parseMeminfoKb(String line, String prefix) {
        String rest = line.substring(prefix.length()).trim();
        if (rest.isEmpty()) {
            return null;
        }
        int sep = firstWhitespaceIndex(rest);
        String token = sep >= 0 ? rest.substring(0, sep) : rest;
        try {
            long kb = Long.parseLong(token);
            return kb >= 0L ? kb : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static int firstWhitespaceIndex(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.isWhitespace(text.charAt(i))) {
                return i;
            }
        }
        return -1;
    }
}
