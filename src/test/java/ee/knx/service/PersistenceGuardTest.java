package ee.knx.service;

import ee.knx.util.FlushableStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@link PeriodicDiskFlusher} behavior (including I/O lock serialization on shutdown)
 * and enforces project-wide SD-card write discipline so future features cannot bypass the
 * central 10-minute writer or spawn rogue write timers.
 */
class PersistenceGuardTest {

    private static final Path MAIN_JAVA_ROOT = Path.of("src/main/java");

    /**
     * Approved classes allowed to perform file writes:
     * - Infra: AtomicJsonFile
     * - Tier 1 (ALL 10-minute FlushableStore persistence): PeriodicDiskFlusher ONLY
     * - Tier 2 (rare explicit user UI config): SettingsStore, LocalTimerStore
     */
    private static final Set<String> DISK_WRITE_ALLOWLIST = Set.of(
            "AtomicJsonFile.java",
            "PeriodicDiskFlusher.java",
            "SettingsStore.java",
            "LocalTimerStore.java"
    );

    /**
     * Approved classes allowed to create scheduled timers/executors:
     * - ApartmentController: shared poll &amp; local-timer schedulers (including unified SSE broadcast/heartbeat)
     * - FireplaceMonitorService: active Shelly Plug supervision &amp; 4h ping
     */
    private static final Set<String> SCHEDULER_ALLOWLIST = Set.of(
            "ApartmentController.java",
            "FireplaceMonitorService.java"
    );

    private static final Pattern DISK_WRITE_PATTERN = Pattern.compile(
            "AtomicJsonFile\\.write\\s*\\(|Files\\.write\\w*\\s*\\(|Files\\.newBufferedWriter\\s*\\("
                    + "|Files\\.newOutputStream\\s*\\(|new\\s+FileOutputStream\\s*\\(|new\\s+FileWriter\\s*\\("
    );

    private static final Pattern DIRECT_STORE_FLUSH_PATTERN = Pattern.compile(
            "\\.[ \\t]*(?:prepareWrite|markFlushed|flushIfDirty)\\s*\\(|::[ \\t]*(?:prepareWrite|markFlushed|flushIfDirty)\\b"
    );

    private static final Pattern SCHEDULER_CREATION_PATTERN = Pattern.compile(
            "Executors\\.new(?:SingleThread)?Scheduled|new\\s+ScheduledThreadPoolExecutor\\s*\\("
                    + "|new\\s+java\\.util\\.Timer\\s*\\(|new\\s+Timer\\s*\\("
    );

    private static final Pattern FLUSHABLE_STORE_IMPL_PATTERN = Pattern.compile(
            "class\\s+(\\w+)\\s+[^{]*implements[^{]*\\bFlushableStore\\b"
    );

    @Test
    void periodicDiskFlusherFlushesOnlyDirtyStoresOnTenMinuteBoundaryAndShutdown(@TempDir Path dir) throws Exception {
        Path activeFile = dir.resolve("active.json");
        Path cleanFile = dir.resolve("clean.json");
        AtomicBoolean activeDirty = new AtomicBoolean(false);
        AtomicLong activeRev = new AtomicLong(0);
        AtomicInteger activeWrites = new AtomicInteger(0);
        AtomicBoolean failingDirty = new AtomicBoolean(true);

        try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher(true)) {
            flusher.register("clean", new FlushableStore() {
                @Override
                public boolean isDirty() {
                    return false;
                }

                @Override
                public PreparedWrite prepareWrite() {
                    return new PreparedWrite(cleanFile, "{}", 0L);
                }

                @Override
                public void markFlushed(long token) {}
            });
            flusher.register("failing", new FlushableStore() {
                @Override
                public boolean isDirty() {
                    return failingDirty.get();
                }

                @Override
                public PreparedWrite prepareWrite() {
                    failingDirty.set(false);
                    throw new IllegalStateException("simulated serialize failure");
                }

                @Override
                public void markFlushed(long token) {}
            });
            flusher.register("active", new FlushableStore() {
                @Override
                public boolean isDirty() {
                    return activeDirty.get();
                }

                @Override
                public PreparedWrite prepareWrite() {
                    long rev = activeRev.get();
                    return new PreparedWrite(activeFile, "{\"rev\":" + rev + "}", rev);
                }

                @Override
                public void markFlushed(long token) {
                    activeWrites.incrementAndGet();
                    if (activeRev.get() == token) {
                        activeDirty.set(false);
                    }
                }
            });

            // First tick initializes bucket without flushing
            assertFalse(flusher.onTick(Instant.parse("2026-12-13T10:05:00Z"), false));
            assertFalse(Files.exists(activeFile));
            assertFalse(Files.exists(cleanFile));

            // Same 10-minute bucket does not flush
            activeRev.incrementAndGet();
            activeDirty.set(true);
            assertFalse(flusher.onTick(Instant.parse("2026-12-13T10:09:00Z"), false));
            assertFalse(Files.exists(activeFile));

            // Crossing 10:10 boundary flushes dirty stores (even if sibling throws) and skips clean stores
            assertTrue(flusher.onTick(Instant.parse("2026-12-13T10:10:00Z"), false));
            assertFalse(Files.exists(cleanFile), "Clean store must not be written");
            assertEquals("{\"rev\":1}", Files.readString(activeFile));
            assertEquals(1, activeWrites.get());
            assertFalse(activeDirty.get());

            // Next boundary with nothing dirty writes nothing
            assertTrue(flusher.onTick(Instant.parse("2026-12-13T10:20:00Z"), false));
            assertEquals(1, activeWrites.get());

            // Dirty mutation before close() is flushed synchronously on shutdown
            activeRev.incrementAndGet();
            activeDirty.set(true);
        }
        assertEquals(2, activeWrites.get(), "close() must flush remaining dirty stores");
        assertEquals("{\"rev\":2}", Files.readString(activeFile));
    }

    @Test
    void closeWaitsForInFlightFlushLockThenWritesNewerDirtyState(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("raced.json");
        CountDownLatch inFlightEntered = new CountDownLatch(1);
        CountDownLatch releaseInFlight = new CountDownLatch(1);
        AtomicLong rev = new AtomicLong(1);
        AtomicBoolean dirty = new AtomicBoolean(true);

        PeriodicDiskFlusher flusher = new PeriodicDiskFlusher();
        flusher.register("raced", new FlushableStore() {
            @Override
            public boolean isDirty() {
                return dirty.get();
            }

            @Override
            public PreparedWrite prepareWrite() {
                long snap = rev.get();
                if (snap == 1L) {
                    inFlightEntered.countDown();
                    try {
                        releaseInFlight.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
                return new PreparedWrite(file, "{\"rev\":" + snap + "}", snap);
            }

            @Override
            public void markFlushed(long token) {
                if (rev.get() == token) {
                    dirty.set(false);
                }
            }
        });

        Thread inFlight = new Thread(flusher::flushAllDirty, "in-flight-flush");
        inFlight.start();
        assertTrue(inFlightEntered.await(2, TimeUnit.SECONDS));

        // Newer mutation arrives while rev=1 flush is still in flight
        rev.set(2L);
        dirty.set(true);

        // close() starts on shutdown thread and must block on ioLock until rev=1 finishes
        Thread shutdown = new Thread(flusher::close, "shutdown-flush");
        shutdown.start();
        Thread.sleep(30);
        assertTrue(shutdown.isAlive(), "close() must wait for in-flight flush to release ioLock");

        releaseInFlight.countDown();
        inFlight.join(5000);
        shutdown.join(5000);

        assertFalse(dirty.get());
        assertEquals("{\"rev\":2}", Files.readString(file),
                "Final file must hold newer rev=2 rather than being overwritten by slower rev=1");
    }

    @Test
    void asyncDiskFlushIsNotInterruptedOnCloseAndCompletesCleanly(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("async-flush.json");
        CountDownLatch flushEntered = new CountDownLatch(1);
        CountDownLatch releaseFlush = new CountDownLatch(1);
        AtomicBoolean interruptedDuringFlush = new AtomicBoolean(false);
        AtomicBoolean dirty = new AtomicBoolean(true);

        PeriodicDiskFlusher flusher = new PeriodicDiskFlusher(true);
        flusher.register("slowStore", new FlushableStore() {
            @Override
            public boolean isDirty() {
                return dirty.get();
            }

            @Override
            public PreparedWrite prepareWrite() {
                flushEntered.countDown();
                try {
                    releaseFlush.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    interruptedDuringFlush.set(true);
                    Thread.currentThread().interrupt();
                }
                return new PreparedWrite(file, "{\"ok\":true}", 1L);
            }

            @Override
            public void markFlushed(long token) {
                dirty.set(false);
            }
        });

        // Prime initial bucket, then cross 10-minute boundary to trigger async flush on knx-disk-flusher
        flusher.onTick(Instant.parse("2026-12-13T10:05:00Z"), true);
        flusher.onTick(Instant.parse("2026-12-13T10:10:00Z"), true);
        assertTrue(flushEntered.await(2, TimeUnit.SECONDS));

        // close() must wait for the in-flight async flush without interrupting it
        Thread closer = new Thread(flusher::close, "test-flusher-close");
        closer.start();
        Thread.sleep(40);
        assertTrue(closer.isAlive(), "close() must wait on ioLock for in-flight async flush");
        assertFalse(interruptedDuringFlush.get(), "close() must NOT interrupt active disk flush thread");

        releaseFlush.countDown();
        closer.join(5000);

        assertFalse(interruptedDuringFlush.get(), "Active disk flush must complete without interruption");
        assertFalse(dirty.get());
        assertEquals("{\"ok\":true}", Files.readString(file));
    }

    @Test
    void failedNdjsonAppendHealsTornLineWithLeadingNewlineOnRetry(@TempDir Path dir) throws Exception {
        Path baseFile = dir.resolve("knx-temp-log.jsonl");
        ee.knx.service.history.RoomTemperatureLogService logService =
                new ee.knx.service.history.RoomTemperatureLogService(baseFile, true);
        logService.loadFromDisk();

        Instant sampleTime = Instant.now().minusSeconds(600);
        logService.recordSample(new ee.knx.service.history.RoomTemperatureLogService.TempSample(
                sampleTime.getEpochSecond(), 22.0, 21.5, 20.0, false, false, 40, 550));

        // Simulate a failed append: make the target daily path a directory temporarily so FileChannel.open fails
        java.time.LocalDate sampleDate = sampleTime.atZone(java.time.ZoneOffset.UTC).toLocalDate();
        Path dailyFile = dir.resolve("knx-temp-log-" + sampleDate + ".jsonl");
        Files.createDirectory(dailyFile);

        PeriodicDiskFlusher flusher = new PeriodicDiskFlusher();
        flusher.flushStore("roomTempLog", logService);
        assertTrue(logService.isDirty(), "Failed append must leave store dirty for retry");

        // Replace directory with a torn partial JSON line lacking a trailing newline
        Files.delete(dailyFile);
        Files.writeString(dailyFile, "{\"ts\":1765620000,\"elutuba\":21", StandardCharsets.UTF_8);

        // Retry flush -> must prepend '\n' so the retried JSON object starts on its own valid line
        flusher.flushStore("roomTempLog", logService);
        assertFalse(logService.isDirty());

        String content = Files.readString(dailyFile, StandardCharsets.UTF_8);
        String[] lines = content.split("\n");
        assertEquals(2, lines.length, "Retried JSON must be separated onto a new line: " + content);
        assertTrue(lines[1].startsWith("{\"ts\":"), "Second line must be clean JSON: " + lines[1]);

        // Reloading from disk recovers the valid retried sample cleanly
        ee.knx.service.history.RoomTemperatureLogService reloaded =
                new ee.knx.service.history.RoomTemperatureLogService(baseFile, true);
        reloaded.loadFromDisk();
        assertEquals(1, reloaded.recentSamples(sampleTime.plusSeconds(60)).size());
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

            // 1. Direct disk writes allowed ONLY in PeriodicDiskFlusher (+ AtomicJsonFile, Tier-2 config stores, migration)
            if (!DISK_WRITE_ALLOWLIST.contains(fileName) && DISK_WRITE_PATTERN.matcher(code).find()) {
                violations.add(file + " performs direct disk writes outside the allowlist. "
                        + "Implement FlushableStore and register with PeriodicDiskFlusher instead.");
            }

            // 2. Only PeriodicDiskFlusher may invoke store write-lifecycle methods
            if (!"PeriodicDiskFlusher.java".equals(fileName) && DIRECT_STORE_FLUSH_PATTERN.matcher(code).find()) {
                violations.add(file + " invokes prepareWrite/markFlushed/flushIfDirty externally. "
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
        int len = source.length();
        StringBuilder out = new StringBuilder(len);
        int i = 0;
        while (i < len) {
            char c = source.charAt(i);
            char next = (i + 1 < len) ? source.charAt(i + 1) : '\0';
            if (c == '/' && next == '/') {
                out.append(' ');
                i += 2;
                while (i < len && source.charAt(i) != '\n') {
                    i++;
                }
            } else if (c == '/' && next == '*') {
                out.append(' ');
                i += 2;
                while (i + 1 < len && !(source.charAt(i) == '*' && source.charAt(i + 1) == '/')) {
                    i++;
                }
                i = Math.min(len, i + 2);
            } else if (c == '"' && i + 2 < len && source.charAt(i + 1) == '"' && source.charAt(i + 2) == '"') {
                out.append("\"\"");
                i += 3;
                while (i < len) {
                    if (source.charAt(i) == '\\') {
                        i = Math.min(len, i + 2);
                    } else if (i + 2 < len && source.charAt(i) == '"'
                            && source.charAt(i + 1) == '"' && source.charAt(i + 2) == '"') {
                        while (i + 3 < len && source.charAt(i + 3) == '"') {
                            i++;
                        }
                        i += 3;
                        break;
                    } else {
                        i++;
                    }
                }
            } else if (c == '"') {
                out.append("\"\"");
                i++;
                while (i < len) {
                    char ch = source.charAt(i++);
                    if (ch == '\\') {
                        if (i < len) {
                            i++;
                        }
                    } else if (ch == '"' || ch == '\n') {
                        break;
                    }
                }
            } else if (c == '\'') {
                out.append("''");
                i++;
                while (i < len) {
                    char ch = source.charAt(i++);
                    if (ch == '\\') {
                        if (i < len) {
                            i++;
                        }
                    } else if (ch == '\'' || ch == '\n') {
                        break;
                    }
                }
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }
}
