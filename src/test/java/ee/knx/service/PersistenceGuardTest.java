package ee.knx.service;

import ee.knx.util.FlushableStore;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@link PeriodicDiskFlusher} behavior and enforces project-wide SD-card write discipline
 * so future features cannot bypass the central 10-minute flush cycle or spawn rogue write timers.
 */
class PersistenceGuardTest {

    private static final Path MAIN_JAVA_ROOT = Path.of("src/main/java");

    /**
     * Approved classes allowed to perform file writes:
     * - Infra: AtomicJsonFile
     * - Tier 1 (10-minute FlushableStore): KnxBusStateStore, HeatingStatsStore, RoomTemperatureLogService
     * - Tier 2 (rare explicit user UI config): SettingsStore, LocalTimerStore
     * - Temporary one-way legacy fallback: LegacyStateMigration
     */
    private static final Set<String> DISK_WRITE_ALLOWLIST = Set.of(
            "AtomicJsonFile.java",
            "KnxBusStateStore.java",
            "HeatingStatsStore.java",
            "RoomTemperatureLogService.java",
            "SettingsStore.java",
            "LocalTimerStore.java",
            "LegacyStateMigration.java"
    );

    /**
     * Approved classes allowed to create scheduled timers/executors:
     * - ApartmentController: shared poll &amp; local-timer schedulers
     * - FireplaceMonitorService: active Shelly Plug supervision &amp; 4h ping
     * - SseHub: SSE keep-alive heartbeats
     */
    private static final Set<String> SCHEDULER_ALLOWLIST = Set.of(
            "ApartmentController.java",
            "FireplaceMonitorService.java",
            "SseHub.java"
    );

    private static final Pattern DISK_WRITE_PATTERN = Pattern.compile(
            "AtomicJsonFile\\.write\\s*\\(|Files\\.write\\w*\\s*\\(|Files\\.newBufferedWriter\\s*\\("
                    + "|Files\\.newOutputStream\\s*\\(|new\\s+FileOutputStream\\s*\\(|new\\s+FileWriter\\s*\\("
    );

    private static final Pattern EXTERNAL_FLUSH_CALL_PATTERN = Pattern.compile(
            "\\.[ \\t]*flushIfDirty\\s*\\(|::[ \\t]*flushIfDirty\\b"
    );

    private static final Pattern SCHEDULER_CREATION_PATTERN = Pattern.compile(
            "Executors\\.new(?:SingleThread)?Scheduled|new\\s+ScheduledThreadPoolExecutor\\s*\\(|new\\s+java\\.util\\.Timer\\s*\\(|new\\s+Timer\\s*\\("
    );

    private static final Pattern FLUSHABLE_STORE_IMPL_PATTERN = Pattern.compile(
            "class\\s+(\\w+)\\s+[^{]*implements[^{]*\\bFlushableStore\\b"
    );

    @Test
    void periodicDiskFlusherFlushesOnlyDirtyStoresOnTenMinuteBoundaryAndShutdown() {
        AtomicBoolean cleanDirty = new AtomicBoolean(false);
        AtomicInteger cleanFlushes = new AtomicInteger(0);
        AtomicBoolean activeDirty = new AtomicBoolean(false);
        AtomicInteger activeFlushes = new AtomicInteger(0);
        AtomicBoolean failingDirty = new AtomicBoolean(true);

        try (SideEffectExecutor sideEffects = new SideEffectExecutor();
             PeriodicDiskFlusher flusher = new PeriodicDiskFlusher(sideEffects)) {
            flusher.register("clean", new FlushableStore() {
                @Override
                public boolean isDirty() {
                    return cleanDirty.get();
                }

                @Override
                public void flushIfDirty() {
                    cleanFlushes.incrementAndGet();
                    cleanDirty.set(false);
                }
            });
            flusher.register("failing", new FlushableStore() {
                @Override
                public boolean isDirty() {
                    return failingDirty.get();
                }

                @Override
                public void flushIfDirty() {
                    failingDirty.set(false);
                    throw new IllegalStateException("simulated I/O failure");
                }
            });
            flusher.register("active", new FlushableStore() {
                @Override
                public boolean isDirty() {
                    return activeDirty.get();
                }

                @Override
                public void flushIfDirty() {
                    activeFlushes.incrementAndGet();
                    activeDirty.set(false);
                }
            });

            // First tick initializes bucket without flushing
            assertFalse(flusher.onTick(Instant.parse("2026-12-13T10:05:00Z"), false));
            assertEquals(0, cleanFlushes.get());
            assertEquals(0, activeFlushes.get());

            // Same 10-minute bucket does not flush
            activeDirty.set(true);
            assertFalse(flusher.onTick(Instant.parse("2026-12-13T10:09:00Z"), false));
            assertEquals(0, activeFlushes.get());

            // Crossing 10:10 boundary flushes dirty stores (even if one throws) and skips clean stores
            assertTrue(flusher.onTick(Instant.parse("2026-12-13T10:10:00Z"), false));
            assertEquals(0, cleanFlushes.get(), "Clean store must not be flushed");
            assertEquals(1, activeFlushes.get(), "Dirty store must be flushed even after sibling exception");
            assertFalse(activeDirty.get());

            // Next boundary with nothing dirty flushes nothing
            assertTrue(flusher.onTick(Instant.parse("2026-12-13T10:20:00Z"), false));
            assertEquals(1, activeFlushes.get());

            // Dirty store before close() is flushed synchronously on shutdown
            activeDirty.set(true);
        }
        assertEquals(2, activeFlushes.get(), "close() must flush remaining dirty stores");
    }

    @Test
    void enforcesSingleTenMinutePersistenceDisciplineAcrossMainSources() throws IOException {
        List<Path> javaFiles = listMainJavaFiles();
        assertFalse(javaFiles.isEmpty(), "Expected main Java source files under " + MAIN_JAVA_ROOT);

        List<String> violations = new ArrayList<>();
        List<String> flushableStoreClasses = new ArrayList<>();

        for (Path file : javaFiles) {
            String fileName = file.getFileName().toString();
            String code = stripCommentsAndStrings(Files.readString(file, StandardCharsets.UTF_8));

            // 1. Direct disk writes allowed only in explicitly allowlisted persistence classes
            if (!DISK_WRITE_ALLOWLIST.contains(fileName) && DISK_WRITE_PATTERN.matcher(code).find()) {
                violations.add(file + " performs direct disk writes outside the allowlist. "
                        + "Implement FlushableStore and register with PeriodicDiskFlusher instead.");
            }

            // 2. Only PeriodicDiskFlusher may invoke external .flushIfDirty() calls
            if (!"PeriodicDiskFlusher.java".equals(fileName) && EXTERNAL_FLUSH_CALL_PATTERN.matcher(code).find()) {
                violations.add(file + " invokes flushIfDirty() externally. "
                        + "All periodic flushes must go through PeriodicDiskFlusher.");
            }

            // 3. No rogue background schedulers/timers outside allowlisted classes
            if (!SCHEDULER_ALLOWLIST.contains(fileName) && SCHEDULER_CREATION_PATTERN.matcher(code).find()) {
                violations.add(file + " creates a ScheduledExecutorService or Timer outside the allowlist. "
                        + "Use PeriodicDiskFlusher or ApartmentController's shared schedulers.");
            }

            Matcher implMatcher = FLUSHABLE_STORE_IMPL_PATTERN.matcher(code);
            while (implMatcher.find()) {
                flushableStoreClasses.add(implMatcher.group(1));
            }
        }

        // 4. Every FlushableStore implementation must be wired into diskFlusher.register(...) in ApartmentController
        String controllerCode = stripCommentsAndStrings(
                Files.readString(MAIN_JAVA_ROOT.resolve("ee/knx/service/ApartmentController.java"),
                        StandardCharsets.UTF_8));
        assertFalse(flushableStoreClasses.isEmpty(), "Expected at least one FlushableStore implementation");
        for (String storeClass : flushableStoreClasses) {
            Pattern fieldDecl = Pattern.compile("\\b" + Pattern.quote(storeClass) + "\\s+(\\w+)");
            Matcher m = fieldDecl.matcher(controllerCode);
            boolean registered = false;
            while (m.find()) {
                String varName = m.group(1);
                Pattern regCall = Pattern.compile("diskFlusher\\.register\\s*\\([^,]+,\\s*"
                        + Pattern.quote(varName) + "\\s*\\)");
                if (regCall.matcher(controllerCode).find()) {
                    registered = true;
                    break;
                }
            }
            if (!registered) {
                violations.add("FlushableStore implementation " + storeClass
                        + " is not registered with diskFlusher.register(...) in ApartmentController.");
            }
        }

        assertTrue(violations.isEmpty(), "Persistence architecture violations:\n - " + String.join("\n - ", violations));
    }

    private static List<Path> listMainJavaFiles() throws IOException {
        try (Stream<Path> walk = Files.walk(MAIN_JAVA_ROOT)) {
            return walk.filter(p -> p.toString().endsWith(".java")).sorted().toList();
        }
    }

    private static String stripCommentsAndStrings(String source) {
        String noBlockComments = source.replaceAll("(?s)/\\*.*?\\*/", " ");
        String noLineComments = noBlockComments.replaceAll("//.*", " ");
        return noLineComments.replaceAll("\"(?:\\\\.|[^\"\\\\])*\"", "\"\"");
    }
}
