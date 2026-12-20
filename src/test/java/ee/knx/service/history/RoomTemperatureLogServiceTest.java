package ee.knx.service.history;

import ee.knx.config.AppConfig;
import ee.knx.json.Json;
import ee.knx.json.JsonMap;
import ee.knx.knx.CemiFrame;
import ee.knx.knx.DptCodec;
import ee.knx.knx.GaValueState;
import ee.knx.knx.GroupAddress;
import ee.knx.knx.PhysicalAddress;
import ee.knx.logging.Co2EventLog;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.service.ApartmentController;
import ee.knx.service.PeriodicDiskFlusher;
import ee.knx.service.history.RoomTemperatureLogService.TempSample;
import ee.knx.web.SseHub;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class RoomTemperatureLogServiceTest {

    @Test
    void selectsHigherBathroomSensorAndQuantizesTo10MinBuckets() throws Exception {
        Path logFile = Files.createTempFile("temp-log-bath-", ".json");
        try {
            Files.deleteIfExists(logFile);
            RoomTemperatureLogService svc = new RoomTemperatureLogService(logFile, true);

            Map<String, GaValueState> states = new ConcurrentHashMap<>();
            for (var spec : GroupAddressRegistry.all()) {
                states.put(spec.ga(), new GaValueState());
            }

            Instant t0 = Instant.parse("2026-11-29T10:14:25Z"); // aligns to 10:10:00Z
            // Initially only Bathroom air (23.1), Living (21.8), Bedroom (20.2)
            states.get(GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP).update(23.1, "1.1.11", "BAOS_REST");
            states.get(GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP).update(21.8, "1.1.12", "BAOS_REST");
            states.get(GroupAddressRegistry.GA_MAGAMISTUBA_AIR_TEMP).update(20.2, "1.1.13", "BAOS_REST");
            assertTrue(svc.recordFromStates(states, t0));

            // 5 seconds later in the SAME 10-minute bucket, Bathroom floor (25.4 > 23.1) arrives -> upgrades to 25.4
            states.get(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP).update(25.4, "1.1.1", "KNX_BUS");
            assertTrue(svc.recordFromStates(states, t0.plusSeconds(5)));

            List<JsonMap> maps = svc.recentMaps(t0.plusSeconds(10));
            assertEquals(1, maps.size());
            assertEquals(Instant.parse("2026-11-29T10:10:00Z").getEpochSecond(), ((Number) maps.get(0).get("ts")).longValue());
            assertEquals(25.4, Json.asDouble(maps.get(0).get("vannituba")), 0.01);
            assertEquals(21.8, Json.asDouble(maps.get(0).get("elutuba")), 0.01);
            assertEquals(20.2, Json.asDouble(maps.get(0).get("magamistuba")), 0.01);

            // Next bucket (10:20:00Z): Bathroom air (24.6) is higher than floor (22.9) -> logs 24.6
            Instant t1 = Instant.parse("2026-11-29T10:21:00Z");
            states.get(GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP).update(24.6, "1.1.11", "BAOS_REST");
            states.get(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP).update(22.9, "1.1.1", "KNX_BUS");
            assertTrue(svc.recordFromStates(states, t1));

            List<JsonMap> maps2 = svc.recentMaps(t1);
            assertEquals(2, maps2.size());
            assertEquals(24.6, Json.asDouble(maps2.get(1).get("vannituba")), 0.01);
        } finally {
            Files.deleteIfExists(logFile);
            Files.deleteIfExists(logFile.resolveSibling(logFile.getFileName() + ".tmp"));
        }
    }

    private static void deleteTempLogFiles(Path baseFile) throws Exception {
        if (baseFile == null) {
            return;
        }
        Files.deleteIfExists(baseFile);
        Files.deleteIfExists(baseFile.resolveSibling(baseFile.getFileName() + ".tmp"));
        Path dir = baseFile.toAbsolutePath().normalize().getParent();
        if (dir == null || !Files.isDirectory(dir)) {
            return;
        }
        String prefix = RoomTemperatureLogService.dailyFilePrefix(baseFile);
        try (Stream<Path> stream = Files.list(dir)) {
            for (Path p : stream.toList()) {
                String name = p.getFileName().toString();
                if (name.startsWith(prefix) && name.endsWith(".jsonl")) {
                    Files.deleteIfExists(p);
                }
            }
        }
    }

    @Test
    void maintains7DayRollingBufferPersistsToDiskAndReadsFromMemory() throws Exception {
        Path dir = Files.createTempDirectory("temp-log-rolling-");
        Path logFile = dir.resolve("knx-temp-log.json");
        try {
            RoomTemperatureLogService writer = new RoomTemperatureLogService(logFile, true);

            Instant base = Instant.parse("2026-11-22T08:00:00Z");
            // Write 1,020 samples spaced 10 minutes apart (170 hours total > 168h / 7 days).
            for (int i = 0; i < 1020; i++) {
                Instant ts = base.plusSeconds(i * 600L);
                writer.recordSample(TempSample.builder(ts)
                        .vannituba(24.0 + (i % 5) * 0.1).elutuba(21.5).magamistuba(20.0).build());
            }
            new PeriodicDiskFlusher().flushStore("roomTempLog", writer);

            Instant latest = base.plusSeconds(1019 * 600L);
            // Rolling 7-day buffer holds strictly the previous 7 days = 1,008 10-minute buckets
            List<JsonMap> inMem = writer.recentMaps(latest);
            assertEquals(1008, inMem.size());
            long oldestExpected = RoomTemperatureLogService.alignToBucket(latest.getEpochSecond())
                    - RoomTemperatureLogService.RETENTION_SECONDS
                    + RoomTemperatureLogService.BUCKET_SECONDS;
            assertEquals(oldestExpected, ((Number) inMem.get(0).get("ts")).longValue());
            assertFalse(Files.exists(logFile), "Legacy single JSON file must not be rewritten");
            Path latestDailyFile = RoomTemperatureLogService.dailyFileFor(logFile, LocalDate.of(2026, 11, 29));
            assertTrue(Files.exists(latestDailyFile), "Daily NDJSON log file must be written");

            // Simulate app restart 2 hours later: loadFromDisk prunes entries now older than 7 days
            Instant restartTime = latest.plusSeconds(2 * 3600L);
            RoomTemperatureLogService reader = new RoomTemperatureLogService(logFile, true);
            reader.loadFromDisk(restartTime);
            assertEquals(996, reader.size(), "2 hours (12 buckets) expired during 2h downtime");

            // Delete daily files after startup -> runtime reads come strictly from memory cache
            deleteTempLogFiles(logFile);
            assertEquals(996, reader.recentMaps(restartTime).size());
        } finally {
            deleteTempLogFiles(logFile);
            Files.deleteIfExists(dir);
        }
    }

    @Test
    void integratesWithApartmentControllerInLiveAndDemoModes() throws Exception {
        // Demo mode initializes 1,008 10-minute samples (7 days) in snapshot
        AppConfig demoCfg = new AppConfig(
                "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"),
                "127.0.0.1", 0, 30, true
        );
        try (SseHub sse = new SseHub();
             ApartmentController demoCtrl = new ApartmentController(demoCfg, sse)) {
            demoCtrl.start();
            Map<String, Object> demoSnap = demoCtrl.snapshot();
            List<Object> demoLog = Json.asList(demoSnap.get("roomTempLog"));
            assertNotNull(demoLog);
            assertEquals(1008, demoLog.size());
            assertTrue(demoLog.stream().map(Json::asObject).allMatch(e -> {
                Integer fp = Json.asInt(e.get("fanPct"));
                return fp != null && fp >= 0 && fp <= 100;
            }), "Demo history should include valid fanPct (0..100) for every 10-minute bucket");
            assertTrue(demoLog.stream().map(Json::asObject).allMatch(e -> {
                Integer co2 = Json.asInt(e.get("co2Ppm"));
                return co2 != null && co2 >= 250 && co2 <= 10_000;
            }), "Demo history should include valid co2Ppm (250..10000) for every 10-minute bucket");
            boolean hasBypassHeatingOverlap = demoLog.stream()
                    .map(Json::asObject)
                    .anyMatch(e -> Boolean.TRUE.equals(e.get("cellBypass"))
                            && Boolean.TRUE.equals(e.get("valloxHeating")));
            assertTrue(hasBypassHeatingOverlap,
                    "Demo history should contain at least one overlapping Cell Bypass & Vallox Heating bucket");

            // Demo cooling timers and demo cellBypass history overlap in local time
            List<Object> demoCoolingTimers = Json.asList(demoSnap.get("coolingTimers"));
            assertEquals(2, demoCoolingTimers.size());
            boolean hasOverlap = demoLog.stream()
                    .map(Json::asObject)
                    .anyMatch(sample -> {
                        if (!Boolean.TRUE.equals(sample.get("cellBypass"))) return false;
                        long ts = ((Number) sample.get("ts")).longValue();
                        var zdt = Instant.ofEpochSecond(ts).atZone(java.time.ZoneId.systemDefault());
                        int min = zdt.getHour() * 60 + zdt.getMinute();
                        return (min >= 8 * 60 + 30 && min < 9 * 60)
                                || (min >= 21 * 60 + 30 && min < 21 * 60 + 55);
                    });
            assertTrue(hasOverlap, "Demo history should include cellBypass overlapping scheduled cooling");

            var zone = java.time.ZoneId.systemDefault();
            var fullBypassDay = Instant.now().atZone(zone).toLocalDate().minusDays(2);
            List<JsonMap> fullDaySamples = demoLog.stream()
                    .map(Json::asObject)
                    .filter(s -> Instant.ofEpochSecond(((Number) s.get("ts")).longValue())
                            .atZone(zone).toLocalDate().equals(fullBypassDay))
                    .toList();
            assertFalse(fullDaySamples.isEmpty());
            assertTrue(fullDaySamples.stream().allMatch(s -> Boolean.TRUE.equals(s.get("cellBypass"))),
                    "Demo history should include one full day where Cell is in bypass mode all day");
        }

        // Live mode logs inbound KNX temperatures and restores across restart
        Path stateFile = Files.createTempFile("knx-state-templog-", ".json");
        Path tempLogFile = null;
        try {
            Files.deleteIfExists(stateFile);
            AppConfig liveCfg = new AppConfig(
                    "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"), stateFile,
                    "127.0.0.1", 0, 30, false
            );
            tempLogFile = liveCfg.tempLogFile();
            PhysicalAddress pa = PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x01);

            try (SseHub sse = new SseHub();
                 ApartmentController ctrl1 = new ApartmentController(liveCfg, sse)) {
                ctrl1.onKnxFrame(new CemiFrame(CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse("5/1/9"),
                        CemiFrame.APCI_GROUP_WRITE, 0, DptCodec.encodeDpt9(22.8)));
                ctrl1.onKnxFrame(new CemiFrame(CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse("5/1/6"),
                        CemiFrame.APCI_GROUP_WRITE, 0, DptCodec.encodeDpt9(25.6)));
                ctrl1.onKnxFrame(new CemiFrame(CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse("5/2/1"),
                        CemiFrame.APCI_GROUP_WRITE, 0, DptCodec.encodeDpt9(21.4)));
                ctrl1.onKnxFrame(new CemiFrame(CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse("5/3/1"),
                        CemiFrame.APCI_GROUP_WRITE, 0, DptCodec.encodeDpt9(19.9)));
            }

            try (SseHub sse = new SseHub();
                 ApartmentController ctrl2 = new ApartmentController(liveCfg, sse)) {
                ctrl2.loadPersistedState();
                List<Object> restored = Json.asList(ctrl2.snapshot().get("roomTempLog"));
                assertEquals(1, restored.size());
                Map<String, Object> sample = Json.asObject(restored.get(0));
                assertEquals(25.6, Json.asDouble(sample.get("vannituba")), 0.05);
                assertEquals(21.4, Json.asDouble(sample.get("elutuba")), 0.05);
                assertEquals(19.9, Json.asDouble(sample.get("magamistuba")), 0.05);
            }
        } finally {
            Files.deleteIfExists(stateFile);
            deleteTempLogFiles(tempLogFile);
        }
    }

    @Test
    void serializesConcurrentDiskWritesWithoutCorruptingFile() throws Exception {
        Path dir = Files.createTempDirectory("temp-log-concurrent-");
        Path logFile = dir.resolve("knx-temp-log.json");
        RoomTemperatureLogService svc = new RoomTemperatureLogService(logFile, true);
        Instant base = Instant.parse("2026-11-29T10:00:00Z");
        try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
            flusher.register("roomTempLog", svc);
            int threads = 4;
            int bucketsPerThread = 15;
            List<Thread> workers = new java.util.ArrayList<>();
            java.util.concurrent.atomic.AtomicReference<Throwable> err = new java.util.concurrent.atomic.AtomicReference<>();
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                Thread worker = new Thread(() -> {
                    try {
                        for (int i = 0; i < bucketsPerThread; i++) {
                            Instant ts = base.plusSeconds((tid * bucketsPerThread + i) * 600L);
                            svc.recordSample(TempSample.builder(ts)
                                    .vannituba(24.0 + (i % 3) * 0.1).elutuba(21.5).magamistuba(20.0).build());
                            flusher.flushAllDirty();
                        }
                    } catch (Throwable ex) {
                        err.compareAndSet(null, ex);
                    }
                });
                workers.add(worker);
                worker.start();
            }
            for (Thread w : workers) {
                w.join(5000);
            }
            assertNull(err.get(), () -> "Unexpected concurrent error: " + err.get());
        } finally {
            // Verify written daily NDJSON file has valid JSON lines and reloads all 60 buckets
            Path dailyFile = RoomTemperatureLogService.dailyFileFor(logFile, LocalDate.of(2026, 11, 29));
            assertTrue(Files.exists(dailyFile), "Daily NDJSON file must be written");
            List<String> lines = Files.readAllLines(dailyFile).stream().filter(l -> !l.isBlank()).toList();
            assertEquals(60, lines.size(), "Each of the 60 buckets should be appended once");
            for (String line : lines) {
                assertNotNull(Json.parseObject(line).get("ts"));
            }
            RoomTemperatureLogService reader = new RoomTemperatureLogService(logFile, true);
            reader.loadFromDisk(base.plusSeconds(60 * 600L));
            assertEquals(60, reader.size());
            try (var stream = Files.list(dir)) {
                assertTrue(stream.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")),
                        "No orphan .tmp files should remain after concurrent writes");
            }
            try (var stream = Files.list(dir)) {
                for (Path p : stream.toList()) {
                    Files.deleteIfExists(p);
                }
            }
            Files.deleteIfExists(dir);
        }
    }

    @Test
    void skipsMalformedDailyLinesIgnoresLegacyFileAndRejectsFarFutureTimestampsOnLoad() throws Exception {
        Path dir = Files.createTempDirectory("temp-log-corrupt-");
        Path logFile = dir.resolve("knx-temp-log.jsonl");
        Path legacyFile = dir.resolve("knx-temp-log.json");
        Path dailyFile = RoomTemperatureLogService.dailyFileFor(logFile, LocalDate.of(2026, 11, 29));
        try {
            // 1. Corrupt legacy knx-temp-log.json is ignored completely (not read, not backed up)
            //    and malformed lines in daily .jsonl files are skipped without blocking subsequent writes
            Files.writeString(legacyFile, "{corrupt json");
            Files.writeString(dailyFile, "{corrupt line\n");
            RoomTemperatureLogService svc = new RoomTemperatureLogService(logFile, true);
            Instant now = Instant.parse("2026-11-29T12:00:00Z");
            svc.loadFromDisk(now);
            assertEquals(0, svc.size());
            assertFalse(Files.exists(dir.resolve("knx-temp-log.json.corrupt")),
                    "Legacy knx-temp-log.json must be ignored rather than read or backed up");
            svc.recordSample(TempSample.builder(now).vannituba(24.1).elutuba(21.5).magamistuba(20.0).build());
            new PeriodicDiskFlusher().flushStore("roomTempLog", svc);

            // 2. Far-future timestamps (>1h ahead) in daily .jsonl are ignored when loading from disk
            long validTs = RoomTemperatureLogService.alignToBucket(now.getEpochSecond());
            long futureTs = validTs + 7200L; // +2 hours (exceeds 1h skew limit)
            Files.writeString(dailyFile, """
                    {"ts":%d,"vannituba":24.1,"elutuba":21.5,"magamistuba":20.0}
                    {"ts":%d,"vannituba":29.9,"elutuba":29.9,"magamistuba":29.9}
                    """.formatted(validTs, futureTs));
            RoomTemperatureLogService reader = new RoomTemperatureLogService(logFile, true);
            reader.loadFromDisk(now);
            assertEquals(1, reader.size(), "Far-future bucket must be filtered out on load");
            assertEquals(validTs, ((Number) reader.recentMaps(now).get(0).get("ts")).longValue());
        } finally {
            try (var stream = Files.list(dir)) {
                for (Path p : stream.toList()) {
                    Files.deleteIfExists(p);
                }
            }
            Files.deleteIfExists(dir);
        }
    }

    @Test
    void logsValloxCellBypassAndHeatingStateIn10MinuteBucketsAndPersistsAcrossRestart() throws Exception {
        Path logFile = Files.createTempFile("temp-log-cell-", ".json");
        try {
            Files.deleteIfExists(logFile);
            RoomTemperatureLogService writer = new RoomTemperatureLogService(logFile, true);

            Instant b0 = Instant.parse("2026-12-02T10:02:00Z"); // 10:00 bucket
            assertTrue(writer.recordSample(TempSample.builder(b0)
                    .vannituba(24.0).elutuba(21.5).magamistuba(20.0).cellBypass(false).valloxHeating(false).build()));
            assertEquals(Boolean.FALSE, writer.recentMaps(b0).get(0).get("cellBypass"));
            assertEquals(Boolean.FALSE, writer.recentMaps(b0).get(0).get("valloxHeating"));

            // Same 10-minute bucket: Cell enters Bypass (Cooling) -> upgrades bucket to true
            assertTrue(writer.recordSample(TempSample.builder(b0.plusSeconds(120))
                    .vannituba(24.0).elutuba(21.5).magamistuba(20.0).cellBypass(true).valloxHeating(false).build()));
            assertEquals(Boolean.TRUE, writer.recentMaps(b0.plusSeconds(120)).get(0).get("cellBypass"));

            // Still same 10-minute bucket: Cell returns to Heat Recovery -> Bypass remains sticky for that bucket
            assertFalse(writer.recordSample(TempSample.builder(b0.plusSeconds(300))
                    .vannituba(24.0).elutuba(21.5).magamistuba(20.0).cellBypass(false).valloxHeating(false).build()));
            assertEquals(Boolean.TRUE, writer.recentMaps(b0.plusSeconds(300)).get(0).get("cellBypass"));

            // Next 10-minute bucket (10:10): Heat Recovery + Vallox heater turns ON mid-bucket and stays sticky
            Instant b1 = Instant.parse("2026-12-02T10:11:00Z");
            assertTrue(writer.recordSample(TempSample.builder(b1)
                    .vannituba(24.0).elutuba(21.4).magamistuba(20.0).cellBypass(false).valloxHeating(false).build()));
            assertEquals(Boolean.FALSE, writer.recentMaps(b1).get(1).get("valloxHeating"));
            assertTrue(writer.recordSample(TempSample.builder(b1.plusSeconds(120))
                    .vannituba(24.0).elutuba(21.4).magamistuba(20.0).cellBypass(false).valloxHeating(true).build()));
            assertFalse(writer.recordSample(TempSample.builder(b1.plusSeconds(240))
                    .vannituba(24.0).elutuba(21.4).magamistuba(20.0).cellBypass(false).valloxHeating(false).build()));
            assertEquals(Boolean.FALSE, writer.recentMaps(b1.plusSeconds(240)).get(1).get("cellBypass"));
            assertEquals(Boolean.TRUE, writer.recentMaps(b1.plusSeconds(240)).get(1).get("valloxHeating"));

            // Vallox-only sample (no room temps yet) still creates a valid bucket
            Instant b2 = Instant.parse("2026-12-02T10:22:00Z");
            assertTrue(writer.recordSample(TempSample.builder(b2)
                    .cellBypass(true).valloxHeating(false).build()));
            new PeriodicDiskFlusher().flushStore("roomTempLog", writer);

            // Reload from disk and verify all 3 buckets preserved cellBypass and valloxHeating
            RoomTemperatureLogService reader = new RoomTemperatureLogService(logFile, true);
            reader.loadFromDisk(b2);
            List<JsonMap> restored = reader.recentMaps(b2);
            assertEquals(3, restored.size());
            assertEquals(Boolean.TRUE, restored.get(0).get("cellBypass"));
            assertEquals(Boolean.FALSE, restored.get(0).get("valloxHeating"));
            assertEquals(Boolean.FALSE, restored.get(1).get("cellBypass"));
            assertEquals(Boolean.TRUE, restored.get(1).get("valloxHeating"));
            assertEquals(Boolean.TRUE, restored.get(2).get("cellBypass"));
            assertEquals(Boolean.FALSE, restored.get(2).get("valloxHeating"));
        } finally {
            deleteTempLogFiles(logFile);
        }
    }

    @Test
    void recordsValloxCellBypassAndHeatingStateViaApartmentControllerOnPoll() throws Exception {
        ee.knx.vallox.DemoValloxClient vallox = new ee.knx.vallox.DemoValloxClient("127.0.0.1", 80);
        vallox.setCellState(ee.knx.vallox.ValloxProtocol.CELL_BYPASS);
        vallox.setIoHeater(100);

        Path stateFile = Files.createTempFile("knx-state-cell-", ".json");
        Path tempLogFile = null;
        try {
            Files.deleteIfExists(stateFile);
            AppConfig liveCfg = new AppConfig(
                    "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"), stateFile,
                    "127.0.0.1", 0, 30, false
            );
            tempLogFile = liveCfg.tempLogFile();
            try (SseHub sse = new SseHub();
                 ApartmentController ctrl = ApartmentController.builder(liveCfg, sse).valloxClient(vallox).build()) {
                ctrl.valloxService().pollQuietly();
                List<Object> logged = Json.asList(ctrl.snapshot().get("roomTempLog"));
                assertEquals(1, logged.size());
                assertEquals(Boolean.TRUE, Json.asObject(logged.get(0)).get("cellBypass"));
                assertEquals(Boolean.TRUE, Json.asObject(logged.get(0)).get("valloxHeating"));
            }
        } finally {
            Files.deleteIfExists(stateFile);
            deleteTempLogFiles(tempLogFile);
        }
    }

    @Test
    void returnsOnlyChangedBucketsInDeltaSince() {
        RoomTemperatureLogService svc = new RoomTemperatureLogService(null, false);
        Instant base = Instant.parse("2026-12-03T10:00:00Z");
        svc.initDemoHistory(base);
        long rev0 = svc.revision();

        assertNull(svc.deltaSince(rev0), "No delta expected when revision unchanged");

        // Update current 10-minute bucket -> delta contains strictly 1 bucket (not all 1,008)
        svc.recordSample(TempSample.builder(base.plusSeconds(120))
                .vannituba(25.9).elutuba(21.8).magamistuba(20.4).cellBypass(true).valloxHeating(false).build());
        RoomTemperatureLogService.Delta d1 = svc.deltaSince(rev0);
        assertNotNull(d1);
        assertFalse(d1.fullSnapshot());
        assertEquals(1, d1.samples().size());
        assertEquals(25.9, d1.samples().get(0).vannituba(), 0.01);
        assertEquals(Boolean.TRUE, d1.samples().get(0).cellBypass());

        // Roll over across 2 new buckets before next flush -> delta contains strictly those 2 buckets
        long rev1 = d1.revision();
        svc.recordSample(TempSample.builder(base.plusSeconds(600))
                .vannituba(25.7).elutuba(21.7).magamistuba(20.3).cellBypass(false).valloxHeating(false).build());
        svc.recordSample(TempSample.builder(base.plusSeconds(1200))
                .vannituba(25.6).elutuba(21.6).magamistuba(20.2).cellBypass(false).valloxHeating(true).build());
        RoomTemperatureLogService.Delta d2 = svc.deltaSince(rev1);
        assertNotNull(d2);
        assertFalse(d2.fullSnapshot());
        assertEquals(2, d2.samples().size());

        // Full reload marks fullSnapshot=true for older revisions
        long revBeforeReload = d2.revision();
        svc.initDemoHistory(base.plusSeconds(1800));
        RoomTemperatureLogService.Delta d3 = svc.deltaSince(revBeforeReload);
        assertNotNull(d3);
        assertTrue(d3.fullSnapshot());
        assertEquals(1008, d3.samples().size());
    }

    @Test
    void suppressesPostCoolingValloxHeatingSpikeInApartmentControllerAndKnxFrames() throws Exception {
        ee.knx.vallox.DemoValloxClient vallox = new ee.knx.vallox.DemoValloxClient("127.0.0.1", 80);
        Path stateFile = Files.createTempFile("knx-state-postcool-", ".json");
        Path tempLogFile = null;
        try {
            Files.deleteIfExists(stateFile);
            AppConfig liveCfg = new AppConfig(
                    "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"), stateFile,
                    "127.0.0.1", 0, 30, false
            );
            tempLogFile = liveCfg.tempLogFile();
            PhysicalAddress pa = PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x01);

            try (SseHub sse = new SseHub();
                 ApartmentController ctrl = ApartmentController.builder(liveCfg, sse).valloxClient(vallox).build()) {
                // Put Vallox in Cooling mode and poll so ValloxService observes extraTimerMinutes > 0
                vallox.writeRegisters(Map.of(ee.knx.vallox.ValloxProtocol.A_CYC_EXTRA_TIMER, 1));
                ctrl.valloxService().pollQuietly();
                assertTrue(ctrl.valloxService().isCoolingActive());

                // Cooling ends and electric heater briefly turns on
                vallox.tickMinute();
                vallox.setIoHeater(100);
                ctrl.valloxService().pollQuietly();
                assertFalse(ctrl.valloxService().isCoolingActive());
                assertTrue(ctrl.valloxService().latestData().isHeaterOn());

                // KNX room temperature broadcast also arrives during the 45s post-cooling window
                ctrl.onKnxFrame(new CemiFrame(CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse("5/1/6"),
                        CemiFrame.APCI_GROUP_WRITE, 0, DptCodec.encodeDpt9(25.1)));

                List<Object> logged = Json.asList(ctrl.snapshot().get("roomTempLog"));
                assertEquals(1, logged.size());
                assertEquals(Boolean.FALSE, Json.asObject(logged.get(0)).get("valloxHeating"),
                        "Post-cooling brief Vallox heater spike must not be logged into the 10-minute window");
            }
        } finally {
            Files.deleteIfExists(stateFile);
            deleteTempLogFiles(tempLogFile);
        }
    }

    @Test
    void logsAverageFanPctIn10MinuteBucketsAndPersistsAcrossRestart() throws Exception {
        Path logFile = Files.createTempFile("temp-log-fan-", ".json");
        try {
            Files.deleteIfExists(logFile);
            RoomTemperatureLogService writer = new RoomTemperatureLogService(logFile, true);

            Instant b0 = Instant.parse("2026-12-06T10:02:00Z"); // 10:00 bucket
            assertTrue(writer.recordSample(TempSample.builder(b0)
                    .vannituba(24.0).elutuba(21.5).magamistuba(20.0).cellBypass(false).valloxHeating(false).fanPct(48).build()));
            assertEquals(48, Json.asInt(writer.recentMaps(b0).get(0).get("fanPct")));

            // Later in the same 10-minute bucket, fanPct changes -> updated to latest reading (30%)
            assertTrue(writer.recordSample(TempSample.builder(b0.plusSeconds(120))
                    .vannituba(24.0).elutuba(21.5).magamistuba(20.0).cellBypass(false).valloxHeating(false).fanPct(30).build()));
            assertEquals(30, Json.asInt(writer.recentMaps(b0.plusSeconds(120)).get(0).get("fanPct")));

            // Next bucket with fan-only sample (no room temps) + out-of-range value rejected
            Instant b1 = Instant.parse("2026-12-06T10:12:00Z");
            assertTrue(writer.recordSample(TempSample.builder(b1).fanPct(65).build()));
            assertFalse(writer.recordSample(TempSample.builder(b1.plusSeconds(60)).fanPct(150).build()));
            new PeriodicDiskFlusher().flushStore("roomTempLog", writer);

            RoomTemperatureLogService reader = new RoomTemperatureLogService(logFile, true);
            reader.loadFromDisk(b1);
            List<JsonMap> restored = reader.recentMaps(b1);
            assertEquals(2, restored.size());
            assertEquals(30, Json.asInt(restored.get(0).get("fanPct")));
            assertEquals(65, Json.asInt(restored.get(1).get("fanPct")));
        } finally {
            deleteTempLogFiles(logFile);
        }

        // Verify ApartmentController logs Fireplace formula: (supply 60% - extract 0%) * 1.3 = 78%
        ee.knx.vallox.DemoValloxClient vallox = new ee.knx.vallox.DemoValloxClient("127.0.0.1", 80);
        vallox.writeRegisters(Map.of(
                ee.knx.vallox.ValloxProtocol.A_CYC_FIREPLACE_EXTR_FAN, 0,
                ee.knx.vallox.ValloxProtocol.A_CYC_FIREPLACE_SUPP_FAN, 60,
                ee.knx.vallox.ValloxProtocol.A_CYC_FIREPLACE_TIMER, 15
        ));
        Path stateFile = Files.createTempFile("knx-state-fan-", ".json");
        Path tempLogFile = null;
        try {
            Files.deleteIfExists(stateFile);
            AppConfig liveCfg = new AppConfig(
                    "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"), stateFile,
                    "127.0.0.1", 0, 30, false
            );
            tempLogFile = liveCfg.tempLogFile();
            try (SseHub sse = new SseHub();
                 ApartmentController ctrl = ApartmentController.builder(liveCfg, sse).valloxClient(vallox).build()) {
                ctrl.valloxService().pollQuietly();
                List<Object> logged = Json.asList(ctrl.snapshot().get("roomTempLog"));
                assertEquals(1, logged.size());
                assertEquals(78, Json.asInt(Json.asObject(logged.get(0)).get("fanPct")));
            }
        } finally {
            Files.deleteIfExists(stateFile);
            deleteTempLogFiles(tempLogFile);
        }
    }

    @Test
    void logsCo2PpmIn10MinuteBucketsAndPersistsAcrossRestart() throws Exception {
        Path logFile = Files.createTempFile("temp-log-co2-", ".json");
        try {
            Files.deleteIfExists(logFile);
            RoomTemperatureLogService writer = new RoomTemperatureLogService(logFile, true);

            Instant b0 = Instant.parse("2026-12-11T10:02:00Z"); // 10:00 bucket
            assertTrue(writer.recordSample(TempSample.builder(b0)
                    .vannituba(24.0).elutuba(21.5).magamistuba(20.0)
                    .cellBypass(false).valloxHeating(false).fanPct(48).co2Ppm(615).build()));
            assertEquals(615, Json.asInt(writer.recentMaps(b0).get(0).get("co2Ppm")));

            // Standalone CO2 update in the same bucket updates co2Ppm without erasing room temps or fanPct
            assertTrue(writer.recordCo2(b0.plusSeconds(180), 690).changed());
            Map<String, Object> merged = writer.recentMaps(b0.plusSeconds(180)).get(0);
            assertEquals(690, Json.asInt(merged.get("co2Ppm")));
            assertEquals(21.5, Json.asDouble(merged.get("elutuba")), 0.01);
            assertEquals(48, Json.asInt(merged.get("fanPct")));

            // Next bucket with CO2-only reading + out-of-range values (0 ppm / 20000 ppm) ignored
            Instant b1 = Instant.parse("2026-12-11T10:12:00Z");
            assertTrue(writer.recordCo2(b1, 745).changed());
            assertFalse(writer.recordCo2(b1.plusSeconds(60), 0).changed());
            assertFalse(writer.recordCo2(b1.plusSeconds(120), 20_000).changed());
            new PeriodicDiskFlusher().flushStore("roomTempLog", writer);

            RoomTemperatureLogService reader = new RoomTemperatureLogService(logFile, true);
            reader.loadFromDisk(b1);
            List<JsonMap> restored = reader.recentMaps(b1);
            assertEquals(2, restored.size());
            assertEquals(690, Json.asInt(restored.get(0).get("co2Ppm")));
            assertEquals(745, Json.asInt(restored.get(1).get("co2Ppm")));
        } finally {
            deleteTempLogFiles(logFile);
        }

        // Verify ApartmentController logs CO2 readings from Co2SensorClient into daily room temp log
        ee.knx.vallox.DemoValloxClient vallox = new ee.knx.vallox.DemoValloxClient("127.0.0.1", 80);
        ee.knx.co2.DemoCo2SensorClient co2 = new ee.knx.co2.DemoCo2SensorClient();
        co2.setReading(812.6, 22.1, 45.0);
        Path stateFile = Files.createTempFile("knx-state-co2-", ".json");
        Path tempLogFile = null;
        try {
            Files.deleteIfExists(stateFile);
            AppConfig liveCfg = new AppConfig(
                    "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"), stateFile,
                    "127.0.0.1", 0, 30, false
            );
            tempLogFile = liveCfg.tempLogFile();
            try (SseHub sse = new SseHub();
                 ApartmentController ctrl = ApartmentController.builder(liveCfg, sse)
                         .valloxClient(vallox).co2SensorClient(co2).build()) {
                assertTrue(ctrl.co2SensorService().pollQuietly());
                List<Object> logged = Json.asList(ctrl.snapshot().get("roomTempLog"));
                assertEquals(1, logged.size());
                assertEquals(813, Json.asInt(Json.asObject(logged.get(0)).get("co2Ppm")));

                Map<String, Object> logs = ctrl.logsSnapshot(0L, 0L, 0L, 0L);
                assertEquals(1L, ((Number) logs.get("co2Seq")).longValue());
                List<Object> co2Events = Json.asList(logs.get("co2Events"));
                assertEquals(1, co2Events.size());
                @SuppressWarnings("unchecked")
                var firstEv = (Co2EventLog.Co2EventRecord) co2Events.get(0);
                assertEquals("RX", firstEv.kind());
                assertEquals(812.6, firstEv.co2Ppm(), 0.01);
                assertEquals(22.1, firstEv.tempC(), 0.01);
                assertEquals(45.0, firstEv.rhPct(), 0.01);
            }
        } finally {
            Files.deleteIfExists(stateFile);
            deleteTempLogFiles(tempLogFile);
        }
    }

    @Test
    void optionBAppendsStrictlyOneLinePerFinalizedBucketAndFlushesActiveOnShutdown() throws Exception {
        Path dir = Files.createTempDirectory("temp-log-optionb-");
        Path logFile = dir.resolve("knx-temp-log.json");
        Path dailyFile = RoomTemperatureLogService.dailyFileFor(logFile, LocalDate.of(2026, 12, 14));
        try {
            RoomTemperatureLogService svc = new RoomTemperatureLogService(logFile, true);
            try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
                flusher.register("roomTempLog", svc);

                // First tick initializes 10:00 bucket; multiple updates inside 10:00..10:09 stay in memory
                Instant t0 = Instant.parse("2026-12-14T10:01:00Z");
                svc.recordSample(TempSample.builder(t0)
                        .vannituba(24.0).elutuba(21.0).magamistuba(20.0)
                        .cellBypass(false).valloxHeating(false).fanPct(40).co2Ppm(500).build());
                assertFalse(flusher.onTick(t0, false));
                svc.recordSample(TempSample.builder(Instant.parse("2026-12-14T10:05:00Z"))
                        .vannituba(24.5).elutuba(21.2).magamistuba(20.1)
                        .cellBypass(true).valloxHeating(false).fanPct(45).co2Ppm(550).build());
                assertFalse(flusher.onTick(Instant.parse("2026-12-14T10:09:00Z"), false));
                assertFalse(Files.exists(dailyFile), "No disk write before 10-minute rollover");

                // Rollover to 10:10: new active 10:10 bucket recorded first (like MinuteSampler), then flusher ticks
                Instant t1 = Instant.parse("2026-12-14T10:10:00Z");
                svc.recordSample(TempSample.builder(t1)
                        .vannituba(24.6).elutuba(21.3).magamistuba(20.1)
                        .cellBypass(false).valloxHeating(false).fanPct(48).co2Ppm(560).build());
                assertTrue(flusher.onTick(t1, false));

                // Strictly 1 line written: finalized 10:00 bucket ONLY (active 10:10 bucket stays in memory)
                List<String> linesAfterFirstRollover = Files.readAllLines(dailyFile);
                assertEquals(1, linesAfterFirstRollover.size(),
                        "Periodic flush must append only finalized bucket, not active in-progress bucket");
                Map<String, Object> line0 = Json.parseObject(linesAfterFirstRollover.get(0));
                assertEquals(Instant.parse("2026-12-14T10:00:00Z").getEpochSecond(),
                        ((Number) line0.get("ts")).longValue());
                assertEquals(24.5, Json.asDouble(line0.get("vannituba")), 0.01);
                assertEquals(Boolean.TRUE, line0.get("cellBypass"));
                assertEquals(550, Json.asInt(line0.get("co2Ppm")));

                // More updates during 10:10..10:19 update active bucket in memory only
                svc.recordSample(TempSample.builder(Instant.parse("2026-12-14T10:15:00Z"))
                        .vannituba(25.1).elutuba(21.6).magamistuba(20.3)
                        .cellBypass(false).valloxHeating(true).fanPct(52).co2Ppm(620).build());
                assertFalse(flusher.onTick(Instant.parse("2026-12-14T10:19:00Z"), false));
                assertEquals(1, Files.readAllLines(dailyFile).size());

                // Rollover to 10:20: appends finalized 10:10 bucket (strictly 1 line), holds 10:20 in memory
                Instant t2 = Instant.parse("2026-12-14T10:20:00Z");
                svc.recordSample(TempSample.builder(t2)
                        .vannituba(25.2).elutuba(21.7).magamistuba(20.4)
                        .cellBypass(false).valloxHeating(false).fanPct(50).co2Ppm(640).build());
                assertTrue(flusher.onTick(t2, false));

                List<String> linesAfterSecondRollover = Files.readAllLines(dailyFile);
                assertEquals(2, linesAfterSecondRollover.size());
                Map<String, Object> line1 = Json.parseObject(linesAfterSecondRollover.get(1));
                assertEquals(Instant.parse("2026-12-14T10:10:00Z").getEpochSecond(),
                        ((Number) line1.get("ts")).longValue());
                assertEquals(25.1, Json.asDouble(line1.get("vannituba")), 0.01);
                assertEquals(Boolean.TRUE, line1.get("valloxHeating"));
                assertEquals(620, Json.asInt(line1.get("co2Ppm")));

                // Update active 10:20 bucket at 10:24, then shutdown (try-with-resources close())
                svc.recordSample(TempSample.builder(Instant.parse("2026-12-14T10:24:00Z"))
                        .vannituba(25.4).elutuba(21.8).magamistuba(20.5)
                        .cellBypass(false).valloxHeating(false).fanPct(55).co2Ppm(680).build());
            }

            // Shutdown must flush the active in-progress 10:20 bucket as line 3
            List<String> linesAfterShutdown = Files.readAllLines(dailyFile);
            assertEquals(3, linesAfterShutdown.size(), "Shutdown must append the active in-progress bucket");
            Map<String, Object> line2 = Json.parseObject(linesAfterShutdown.get(2));
            assertEquals(Instant.parse("2026-12-14T10:20:00Z").getEpochSecond(),
                    ((Number) line2.get("ts")).longValue());
            assertEquals(25.4, Json.asDouble(line2.get("vannituba")), 0.01);
            assertEquals(680, Json.asInt(line2.get("co2Ppm")));

            // Fresh instance reloads all 3 buckets identically
            RoomTemperatureLogService reader = new RoomTemperatureLogService(logFile, true);
            reader.loadFromDisk(Instant.parse("2026-12-14T10:25:00Z"));
            assertEquals(3, reader.size());
            assertEquals(680, Json.asInt(reader.recentMaps(Instant.parse("2026-12-14T10:25:00Z")).get(2).get("co2Ppm")));
        } finally {
            try (var stream = Files.list(dir)) {
                for (Path p : stream.toList()) {
                    Files.deleteIfExists(p);
                }
            }
            Files.deleteIfExists(dir);
        }
    }

    @Test
    void rotatesDailyFilesAtMidnightAndDeletesOnlyExpiredKnxTempLogFiles() throws Exception {
        Path dir = Files.createTempDirectory("temp-log-daily-cleanup-");
        Path logFile = dir.resolve("knx-temp-log.json");
        Path expiredOld = dir.resolve("knx-temp-log-2026-12-06.jsonl");
        Path boundaryDay = dir.resolve("knx-temp-log-2026-12-07.jsonl");
        Path retainedDay = dir.resolve("knx-temp-log-2026-12-08.jsonl");
        Path day14File = dir.resolve("knx-temp-log-2026-12-14.jsonl");
        Path day15File = dir.resolve("knx-temp-log-2026-12-15.jsonl");

        // Unrelated files & similarly named non-daily files that MUST NEVER be deleted
        List<Path> protectedFiles = List.of(
                dir.resolve("knx-state.json"),
                dir.resolve("knx-bus-state.json"),
                dir.resolve("knx-heating-stats.json"),
                dir.resolve("knx-control.log"),
                dir.resolve("other-log-2020-01-01.jsonl"),
                dir.resolve("knx-temp-log.json.corrupt"),
                dir.resolve("knx-temp-log-notes.jsonl"),
                dir.resolve("knx-temp-log-2020-01-01.log")
        );
        Path protectedDir = dir.resolve("knx-temp-log-2020-01-01.jsonl");
        try {
            Files.writeString(expiredOld, "{\"ts\":1796515200,\"elutuba\":20.0}\n");
            Files.writeString(boundaryDay, "{\"ts\":1796601600,\"elutuba\":20.5}\n");
            Files.writeString(retainedDay, "{\"ts\":1796688600,\"elutuba\":21.0}\n");
            for (Path p : protectedFiles) {
                Files.writeString(p, "keep\n");
            }
            Files.createDirectory(protectedDir);

            RoomTemperatureLogService svc = new RoomTemperatureLogService(logFile, true);
            svc.loadFromDisk(Instant.parse("2026-12-14T23:45:00Z"));
            try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
                flusher.register("roomTempLog", svc);

                // 23:45Z -> initializes flusher bucket
                Instant t2345 = Instant.parse("2026-12-14T23:45:00Z");
                svc.recordSample(TempSample.builder(t2345).vannituba(24.0).elutuba(21.5).magamistuba(20.0).build());
                flusher.onTick(t2345, false);

                // 23:50Z rollover -> appends 23:40Z to Dec 14, deletes Dec 06 (< Dec 07), keeps Dec 07 & Dec 08
                Instant t2350 = Instant.parse("2026-12-14T23:50:00Z");
                svc.recordSample(TempSample.builder(t2350).vannituba(24.1).elutuba(21.5).magamistuba(20.0).build());
                flusher.onTick(t2350, false);

                assertTrue(Files.exists(day14File));
                assertEquals(1, Files.readAllLines(day14File).size());
                assertFalse(Files.exists(expiredOld), "8-day-old knx-temp-log file must be deleted");
                assertTrue(Files.exists(boundaryDay), "Dec 07 file must remain until midnight UTC");
                assertTrue(Files.exists(retainedDay), "Dec 08 file must remain");

                // 00:00Z midnight rollover -> appends 23:50Z to Dec 14, deletes Dec 07 (< Dec 08), holds 00:00Z in memory
                Instant t0000 = Instant.parse("2026-12-15T00:00:00Z");
                svc.recordSample(TempSample.builder(t0000).vannituba(24.2).elutuba(21.4).magamistuba(19.9).build());
                flusher.onTick(t0000, false);

                assertEquals(2, Files.readAllLines(day14File).size(),
                        "23:50Z bucket must be finalized into Dec 14 file at midnight");
                assertFalse(Files.exists(day15File), "00:00Z active bucket must wait until 00:10Z");
                assertFalse(Files.exists(boundaryDay), "Dec 07 file must be deleted on passing midnight");
                assertTrue(Files.exists(retainedDay), "Dec 08 file must still be retained");

                // 00:10Z rollover -> creates Dec 15 file with finalized 00:00Z bucket
                Instant t0010 = Instant.parse("2026-12-15T00:10:00Z");
                svc.recordSample(TempSample.builder(t0010).vannituba(24.3).elutuba(21.3).magamistuba(19.8).build());
                flusher.onTick(t0010, false);

                assertTrue(Files.exists(day15File), "New Dec 15 daily file must be created on 00:10Z rollover");
                assertEquals(1, Files.readAllLines(day15File).size());
            }

            // Every protected non-matching file and directory must still exist untouched
            for (Path p : protectedFiles) {
                assertTrue(Files.exists(p), "Must never delete non-matching file: " + p.getFileName());
            }
            assertTrue(Files.isDirectory(protectedDir), "Must never delete directories");
        } finally {
            try (var stream = Files.list(dir)) {
                for (Path p : stream.toList()) {
                    Files.deleteIfExists(p);
                }
            }
            Files.deleteIfExists(dir);
        }
    }

    @Test
    void recoversFromTornTrailingLineAndIgnoresLegacyJsonSnapshot() throws Exception {
        Path dir = Files.createTempDirectory("temp-log-recovery-");
        Path legacyFile = dir.resolve("knx-temp-log.json");
        Path dailyFile = RoomTemperatureLogService.dailyFileFor(legacyFile, LocalDate.of(2026, 12, 14));
        try {
            long legacyTs = Instant.parse("2026-12-13T18:00:00Z").getEpochSecond();
            long validDailyTs = Instant.parse("2026-12-14T09:00:00Z").getEpochSecond();
            long newTs = Instant.parse("2026-12-14T09:10:00Z").getEpochSecond();

            // Legacy snapshot present on disk must be ignored; only daily .jsonl files are read
            Files.writeString(legacyFile,
                    "{\"samples\":[{\"ts\":" + legacyTs + ",\"elutuba\":21.1}]}");
            // Daily file ends with a power-loss torn line missing trailing newline
            Files.writeString(dailyFile,
                    "{\"ts\":" + validDailyTs + ",\"elutuba\":21.5}\n{\"ts\":1797239400,\"elutu");

            RoomTemperatureLogService svc = new RoomTemperatureLogService(legacyFile, true);
            Instant now = Instant.parse("2026-12-14T09:15:00Z");
            svc.loadFromDisk(now);
            assertEquals(1, svc.size(), "Must load only valid daily line while ignoring legacy snapshot and torn line");
            assertEquals(validDailyTs, ((Number) svc.recentMaps(now).get(0).get("ts")).longValue());

            // Appending a new bucket must insert a leading newline so it does not glue onto the torn line
            svc.recordSample(TempSample.builder(newTs).vannituba(24.4).elutuba(21.8).magamistuba(20.2).build());
            new PeriodicDiskFlusher().flushStore("roomTempLog", svc);

            RoomTemperatureLogService reader = new RoomTemperatureLogService(legacyFile, true);
            reader.loadFromDisk(now);
            assertEquals(2, reader.size(), "Appended line after torn EOF must parse cleanly on next restart");
            assertEquals(21.8, Json.asDouble(reader.recentMaps(now).get(1).get("elutuba")), 0.01);
        } finally {
            try (var stream = Files.list(dir)) {
                for (Path p : stream.toList()) {
                    Files.deleteIfExists(p);
                }
            }
            Files.deleteIfExists(dir);
        }
    }

    @Test
    void retriesHydrationAfterTransientIoErrorAndHealsTornFileBeforeAppending() throws Exception {
        Path dir = Files.createTempDirectory("temp-log-io-retry-");
        Path baseFile = dir.resolve("knx-temp-log.jsonl");
        Path dailyFile = RoomTemperatureLogService.dailyFileFor(baseFile, LocalDate.of(2026, 12, 14));
        try {
            long priorTs = Instant.parse("2026-12-14T09:00:00Z").getEpochSecond();
            long newTs = Instant.parse("2026-12-14T09:10:00Z").getEpochSecond();
            String tornInitialContent = "{\"ts\":" + priorTs + ",\"elutuba\":21.5}\n{\"ts\":1797239400,\"elutu";
            Files.writeString(dailyFile, tornInitialContent);

            // Simulate transient IO_ERROR on the torn daily file during startup
            Files.setPosixFilePermissions(dailyFile, PosixFilePermissions.fromString("---------"));
            Assumptions.assumeFalse(Files.isReadable(dailyFile), "Test requires non-root POSIX permissions");

            Instant now = Instant.parse("2026-12-14T09:15:00Z");
            RoomTemperatureLogService svc = new RoomTemperatureLogService(baseFile, true);
            svc.loadFromDisk(now);
            assertEquals(0, svc.size());

            // Recording a new bucket and flushing while the file is still unreadable must defer without corrupting
            svc.recordSample(TempSample.builder(newTs).vannituba(24.4).elutuba(21.8).magamistuba(20.2).build());
            assertTrue(svc.isDirty());
            PeriodicDiskFlusher flusher = new PeriodicDiskFlusher();
            flusher.flushStore("roomTempLog", svc);
            assertTrue(svc.isDirty(), "Unreadable daily file must defer flush until hydration succeeds");

            // Restore read/write permissions: next flush must retry hydration, merge prior sample,
            // heal the missing trailing newline, and append the new bucket cleanly
            Files.setPosixFilePermissions(dailyFile, PosixFilePermissions.fromString("rw-r--r--"));
            assertEquals(tornInitialContent, Files.readString(dailyFile),
                    "Torn file must not have been appended while unreadable");

            flusher.flushStore("roomTempLog", svc);
            assertFalse(svc.isDirty());
            assertEquals(2, svc.size(), "Retry hydration must restore prior disk sample alongside in-memory sample");

            RoomTemperatureLogService reader = new RoomTemperatureLogService(baseFile, true);
            reader.loadFromDisk(now);
            assertEquals(2, reader.size(), "Healed NDJSON file must parse both prior and newly appended samples");
            assertEquals(21.5, Json.asDouble(reader.recentMaps(now).get(0).get("elutuba")), 0.01);
            assertEquals(21.8, Json.asDouble(reader.recentMaps(now).get(1).get("elutuba")), 0.01);

            // Also verify transient unreadable directory during startup retries cleanly once readable
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("---------"));
            RoomTemperatureLogService dirRetrySvc = new RoomTemperatureLogService(baseFile, true);
            dirRetrySvc.loadFromDisk(now);
            assertEquals(0, dirRetrySvc.size());
            long thirdTs = Instant.parse("2026-12-14T09:20:00Z").getEpochSecond();
            dirRetrySvc.recordSample(TempSample.builder(thirdTs).vannituba(24.5).elutuba(21.9).magamistuba(20.3).build());
            flusher.flushStore("roomTempLog", dirRetrySvc);
            assertTrue(dirRetrySvc.isDirty(), "Unreadable directory must defer flush");

            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"));
            flusher.flushStore("roomTempLog", dirRetrySvc);
            assertFalse(dirRetrySvc.isDirty());
            assertEquals(3, dirRetrySvc.size(), "Directory recovery must hydrate all prior samples");
        } finally {
            try {
                Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"));
            } catch (Exception ignored) {
            }
            try {
                if (Files.exists(dailyFile)) {
                    Files.setPosixFilePermissions(dailyFile, PosixFilePermissions.fromString("rw-r--r--"));
                }
            } catch (Exception ignored) {
            }
            try (var stream = Files.list(dir)) {
                for (Path p : stream.toList()) {
                    Files.deleteIfExists(p);
                }
            }
            Files.deleteIfExists(dir);
        }
    }
}
