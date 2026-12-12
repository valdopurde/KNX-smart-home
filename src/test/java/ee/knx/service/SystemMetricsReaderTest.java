package ee.knx.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class SystemMetricsReaderTest {

    @Test
    void readsLinuxThermalUptimeAndMemAvailable(@TempDir Path tempDir) throws Exception {
        Path thermal = tempDir.resolve("temp");
        Path uptime = tempDir.resolve("uptime");
        Path meminfo = tempDir.resolve("meminfo");

        Files.writeString(thermal, "47260\n");
        Files.writeString(uptime, "123456.78 456789.01\n");
        Files.writeString(meminfo, """
                MemTotal:         945340 kB
                MemFree:          112456 kB
                MemAvailable:     612340 kB
                Buffers:           48120 kB
                """);

        SystemMetricsReader reader = SystemMetricsReader.fromPaths(thermal, uptime, meminfo);
        SystemMetricsReader.SystemMetrics metrics = reader.read();

        assertEquals(47.3, metrics.cpuTempC(), 0.001);
        assertEquals(123456L, metrics.uptimeSeconds());
        assertEquals(598L, metrics.freeMemoryMb());
        assertEquals(923L, metrics.totalMemoryMb());
    }

    @Test
    void fallsBackToMemFreeWhenMemAvailableIsAbsent(@TempDir Path tempDir) throws Exception {
        Path meminfo = tempDir.resolve("meminfo");
        Files.writeString(meminfo, """
                MemTotal:         524288 kB
                MemFree:          262144 kB
                """);

        SystemMetricsReader reader = SystemMetricsReader.fromPaths(
                tempDir.resolve("missing-temp"),
                tempDir.resolve("missing-uptime"),
                meminfo
        );
        SystemMetricsReader.SystemMetrics metrics = reader.read();

        assertNull(metrics.cpuTempC());
        assertNull(metrics.uptimeSeconds());
        assertEquals(256L, metrics.freeMemoryMb());
        assertEquals(512L, metrics.totalMemoryMb());
    }

    @Test
    void returnsNullsGracefullyOnMalformedOrOutOfRangeValues(@TempDir Path tempDir) throws Exception {
        Path thermal = tempDir.resolve("temp");
        Path uptime = tempDir.resolve("uptime");
        Path meminfo = tempDir.resolve("meminfo");

        Files.writeString(thermal, "999000\n");
        Files.writeString(uptime, "-5.0 10.0\n");
        Files.writeString(meminfo, "MemTotal: invalid kB\nMemAvailable: -10 kB\n");

        SystemMetricsReader reader = SystemMetricsReader.fromPaths(thermal, uptime, meminfo);
        SystemMetricsReader.SystemMetrics metrics = reader.read();

        assertNull(metrics.cpuTempC());
        assertNull(metrics.uptimeSeconds());
        assertNull(metrics.freeMemoryMb());
        assertNull(metrics.totalMemoryMb());
    }

    @Test
    void demoReaderReturnsSimulatedMetricsWithAdvancingUptime() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-12T20:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };

        SystemMetricsReader reader = SystemMetricsReader.demo(mutableClock);
        SystemMetricsReader.SystemMetrics first = reader.read();
        assertEquals(46.8, first.cpuTempC(), 0.001);
        assertEquals(14L * 86_400L + 6L * 3_600L + 22L * 60L, first.uptimeSeconds());
        assertEquals(612L, first.freeMemoryMb());
        assertEquals(923L, first.totalMemoryMb());

        now.set(now.get().plusSeconds(95));
        SystemMetricsReader.SystemMetrics later = reader.read();
        assertEquals(first.uptimeSeconds() + 95L, later.uptimeSeconds());
    }
}
