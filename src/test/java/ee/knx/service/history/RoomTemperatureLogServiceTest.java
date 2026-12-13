package ee.knx.service.history;

import ee.knx.config.AppConfig;
import ee.knx.json.Json;
import ee.knx.knx.CemiFrame;
import ee.knx.knx.DptCodec;
import ee.knx.knx.GaValueState;
import ee.knx.knx.GroupAddress;
import ee.knx.knx.PhysicalAddress;
import ee.knx.logging.Co2EventLog;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.service.ApartmentController;
import ee.knx.service.PeriodicDiskFlusher;
import ee.knx.web.SseHub;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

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

            List<Map<String, Object>> maps = svc.recentMaps(t0.plusSeconds(10));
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

            List<Map<String, Object>> maps2 = svc.recentMaps(t1);
            assertEquals(2, maps2.size());
            assertEquals(24.6, Json.asDouble(maps2.get(1).get("vannituba")), 0.01);
        } finally {
            Files.deleteIfExists(logFile);
            Files.deleteIfExists(logFile.resolveSibling(logFile.getFileName() + ".tmp"));
        }
    }

    @Test
    void maintains7DayRollingBufferPersistsToDiskAndReadsFromMemory() throws Exception {
        Path logFile = Files.createTempFile("temp-log-rolling-", ".json");
        try {
            Files.deleteIfExists(logFile);
            RoomTemperatureLogService writer = new RoomTemperatureLogService(logFile, true);

            Instant base = Instant.parse("2026-11-22T08:00:00Z");
            // Write 1,020 samples spaced 10 minutes apart (170 hours total > 168h / 7 days).
            for (int i = 0; i < 1020; i++) {
                Instant ts = base.plusSeconds(i * 600L);
                writer.recordSampleInternal(ts, 24.0 + (i % 5) * 0.1, 21.5, 20.0, null, null, null, null);
            }
            new PeriodicDiskFlusher().flushStore("roomTempLog", writer);

            Instant latest = base.plusSeconds(1019 * 600L);
            // Rolling 7-day buffer holds strictly the previous 7 days = 1,008 10-minute buckets
            List<Map<String, Object>> inMem = writer.recentMaps(latest);
            assertEquals(1008, inMem.size());
            long oldestExpected = RoomTemperatureLogService.alignToBucket(latest.getEpochSecond())
                    - RoomTemperatureLogService.RETENTION_SECONDS
                    + RoomTemperatureLogService.BUCKET_SECONDS;
            assertEquals(oldestExpected, ((Number) inMem.get(0).get("ts")).longValue());
            assertTrue(Files.exists(logFile), "Disk cache file must be written");

            // Simulate app restart 2 hours later: loadFromDisk prunes entries now older than 7 days
            Instant restartTime = latest.plusSeconds(2 * 3600L);
            RoomTemperatureLogService reader = new RoomTemperatureLogService(logFile, true);
            reader.loadFromDisk(restartTime);
            assertEquals(996, reader.size(), "2 hours (12 buckets) expired during 2h downtime");

            // Delete disk file after startup -> runtime reads come strictly from memory cache
            Files.deleteIfExists(logFile);
            assertEquals(996, reader.recentMaps(restartTime).size());
        } finally {
            Files.deleteIfExists(logFile);
            Files.deleteIfExists(logFile.resolveSibling(logFile.getFileName() + ".tmp"));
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
            List<Map<String, Object>> fullDaySamples = demoLog.stream()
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
            if (tempLogFile != null) {
                Files.deleteIfExists(tempLogFile);
                Files.deleteIfExists(tempLogFile.resolveSibling(tempLogFile.getFileName() + ".tmp"));
            }
        }
    }

    @Test
    void serializesConcurrentDiskWritesWithoutCorruptingFile() throws Exception {
        Path dir = Files.createTempDirectory("temp-log-concurrent-");
        Path logFile = dir.resolve("knx-temp-log.json");
        RoomTemperatureLogService svc = new RoomTemperatureLogService(logFile, true);
        try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
            flusher.register("roomTempLog", svc);
            Instant base = Instant.parse("2026-11-29T10:00:00Z");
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
                            svc.recordSample(ts, 24.0 + (i % 3) * 0.1, 21.5, 20.0);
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
            // Verify written file is valid JSON and no orphan .tmp files remain
            if (Files.exists(logFile)) {
                Map<String, Object> parsed = Json.parseObject(Files.readString(logFile));
                assertEquals(60, Json.asList(parsed.get("samples")).size());
            }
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
    void backsUpCorruptLogAndRejectsFarFutureTimestampsOnLoad() throws Exception {
        Path dir = Files.createTempDirectory("temp-log-corrupt-");
        Path logFile = dir.resolve("knx-temp-log.json");
        try {
            // 1. Corrupt JSON is backed up to .corrupt and does not block subsequent writes
            Files.writeString(logFile, "{corrupt json");
            RoomTemperatureLogService svc = new RoomTemperatureLogService(logFile, true);
            Instant now = Instant.parse("2026-11-29T12:00:00Z");
            svc.loadFromDisk(now);
            assertTrue(Files.exists(dir.resolve("knx-temp-log.json.corrupt")),
                    "Corrupt room temperature log must be backed up");
            svc.recordSample(now, 24.1, 21.5, 20.0);
            new PeriodicDiskFlusher().flushStore("roomTempLog", svc);

            // 2. Far-future timestamps (>1h ahead) are ignored when loading from disk
            long validTs = RoomTemperatureLogService.alignToBucket(now.getEpochSecond());
            long futureTs = validTs + 7200L; // +2 hours (exceeds 1h skew limit)
            Files.writeString(logFile, """
                    {"samples":[
                      {"ts":%d,"vannituba":24.1,"elutuba":21.5,"magamistuba":20.0},
                      {"ts":%d,"vannituba":29.9,"elutuba":29.9,"magamistuba":29.9}
                    ]}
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
            assertTrue(writer.recordSample(b0, 24.0, 21.5, 20.0, false, false));
            assertEquals(Boolean.FALSE, writer.recentMaps(b0).get(0).get("cellBypass"));
            assertEquals(Boolean.FALSE, writer.recentMaps(b0).get(0).get("valloxHeating"));

            // Same 10-minute bucket: Cell enters Bypass (Cooling) -> upgrades bucket to true
            assertTrue(writer.recordSample(b0.plusSeconds(120), 24.0, 21.5, 20.0, true, false));
            assertEquals(Boolean.TRUE, writer.recentMaps(b0.plusSeconds(120)).get(0).get("cellBypass"));

            // Still same 10-minute bucket: Cell returns to Heat Recovery -> Bypass remains sticky for that bucket
            assertFalse(writer.recordSample(b0.plusSeconds(300), 24.0, 21.5, 20.0, false, false));
            assertEquals(Boolean.TRUE, writer.recentMaps(b0.plusSeconds(300)).get(0).get("cellBypass"));

            // Next 10-minute bucket (10:10): Heat Recovery + Vallox heater turns ON mid-bucket and stays sticky
            Instant b1 = Instant.parse("2026-12-02T10:11:00Z");
            assertTrue(writer.recordSample(b1, 24.0, 21.4, 20.0, false, false));
            assertEquals(Boolean.FALSE, writer.recentMaps(b1).get(1).get("valloxHeating"));
            assertTrue(writer.recordSample(b1.plusSeconds(120), 24.0, 21.4, 20.0, false, true));
            assertFalse(writer.recordSample(b1.plusSeconds(240), 24.0, 21.4, 20.0, false, false));
            assertEquals(Boolean.FALSE, writer.recentMaps(b1.plusSeconds(240)).get(1).get("cellBypass"));
            assertEquals(Boolean.TRUE, writer.recentMaps(b1.plusSeconds(240)).get(1).get("valloxHeating"));

            // Vallox-only sample (no room temps yet) still creates a valid bucket
            Instant b2 = Instant.parse("2026-12-02T10:22:00Z");
            assertTrue(writer.recordSample(b2, null, null, null, true, false));
            new PeriodicDiskFlusher().flushStore("roomTempLog", writer);

            // Reload from disk and verify all 3 buckets preserved cellBypass and valloxHeating
            RoomTemperatureLogService reader = new RoomTemperatureLogService(logFile, true);
            reader.loadFromDisk(b2);
            List<Map<String, Object>> restored = reader.recentMaps(b2);
            assertEquals(3, restored.size());
            assertEquals(Boolean.TRUE, restored.get(0).get("cellBypass"));
            assertEquals(Boolean.FALSE, restored.get(0).get("valloxHeating"));
            assertEquals(Boolean.FALSE, restored.get(1).get("cellBypass"));
            assertEquals(Boolean.TRUE, restored.get(1).get("valloxHeating"));
            assertEquals(Boolean.TRUE, restored.get(2).get("cellBypass"));
            assertEquals(Boolean.FALSE, restored.get(2).get("valloxHeating"));
        } finally {
            Files.deleteIfExists(logFile);
            Files.deleteIfExists(logFile.resolveSibling(logFile.getFileName() + ".tmp"));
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
            if (tempLogFile != null) {
                Files.deleteIfExists(tempLogFile);
                Files.deleteIfExists(tempLogFile.resolveSibling(tempLogFile.getFileName() + ".tmp"));
            }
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
        svc.recordSample(base.plusSeconds(120), 25.9, 21.8, 20.4, true, false);
        RoomTemperatureLogService.Delta d1 = svc.deltaSince(rev0);
        assertNotNull(d1);
        assertFalse(d1.fullSnapshot());
        assertEquals(1, d1.samples().size());
        assertEquals(25.9, d1.samples().get(0).vannituba(), 0.01);
        assertEquals(Boolean.TRUE, d1.samples().get(0).cellBypass());

        // Roll over across 2 new buckets before next flush -> delta contains strictly those 2 buckets
        long rev1 = d1.revision();
        svc.recordSample(base.plusSeconds(600), 25.7, 21.7, 20.3, false, false);
        svc.recordSample(base.plusSeconds(1200), 25.6, 21.6, 20.2, false, true);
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
            if (tempLogFile != null) {
                Files.deleteIfExists(tempLogFile);
                Files.deleteIfExists(tempLogFile.resolveSibling(tempLogFile.getFileName() + ".tmp"));
            }
        }
    }

    @Test
    void logsAverageFanPctIn10MinuteBucketsAndPersistsAcrossRestart() throws Exception {
        Path logFile = Files.createTempFile("temp-log-fan-", ".json");
        try {
            Files.deleteIfExists(logFile);
            RoomTemperatureLogService writer = new RoomTemperatureLogService(logFile, true);

            Instant b0 = Instant.parse("2026-12-06T10:02:00Z"); // 10:00 bucket
            assertTrue(writer.recordSample(b0, 24.0, 21.5, 20.0, false, false, 48));
            assertEquals(48, Json.asInt(writer.recentMaps(b0).get(0).get("fanPct")));

            // Later in the same 10-minute bucket, fanPct changes -> updated to latest reading (30%)
            assertTrue(writer.recordSample(b0.plusSeconds(120), 24.0, 21.5, 20.0, false, false, 30));
            assertEquals(30, Json.asInt(writer.recentMaps(b0.plusSeconds(120)).get(0).get("fanPct")));

            // Next bucket with fan-only sample (no room temps) + out-of-range value rejected
            Instant b1 = Instant.parse("2026-12-06T10:12:00Z");
            assertTrue(writer.recordSample(b1, null, null, null, null, null, 65));
            assertFalse(writer.recordSample(b1.plusSeconds(60), null, null, null, null, null, 150));
            new PeriodicDiskFlusher().flushStore("roomTempLog", writer);

            RoomTemperatureLogService reader = new RoomTemperatureLogService(logFile, true);
            reader.loadFromDisk(b1);
            List<Map<String, Object>> restored = reader.recentMaps(b1);
            assertEquals(2, restored.size());
            assertEquals(30, Json.asInt(restored.get(0).get("fanPct")));
            assertEquals(65, Json.asInt(restored.get(1).get("fanPct")));
        } finally {
            Files.deleteIfExists(logFile);
            Files.deleteIfExists(logFile.resolveSibling(logFile.getFileName() + ".tmp"));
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
            if (tempLogFile != null) {
                Files.deleteIfExists(tempLogFile);
                Files.deleteIfExists(tempLogFile.resolveSibling(tempLogFile.getFileName() + ".tmp"));
            }
        }
    }

    @Test
    void logsCo2PpmIn10MinuteBucketsAndPersistsAcrossRestart() throws Exception {
        Path logFile = Files.createTempFile("temp-log-co2-", ".json");
        try {
            Files.deleteIfExists(logFile);
            RoomTemperatureLogService writer = new RoomTemperatureLogService(logFile, true);

            Instant b0 = Instant.parse("2026-12-11T10:02:00Z"); // 10:00 bucket
            assertTrue(writer.recordSample(b0, 24.0, 21.5, 20.0, false, false, 48, 615));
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
            List<Map<String, Object>> restored = reader.recentMaps(b1);
            assertEquals(2, restored.size());
            assertEquals(690, Json.asInt(restored.get(0).get("co2Ppm")));
            assertEquals(745, Json.asInt(restored.get(1).get("co2Ppm")));
        } finally {
            Files.deleteIfExists(logFile);
            Files.deleteIfExists(logFile.resolveSibling(logFile.getFileName() + ".tmp"));
        }

        // Verify ApartmentController logs CO2 readings from Co2SensorClient into knx-temp-log.json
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
            if (tempLogFile != null) {
                Files.deleteIfExists(tempLogFile);
                Files.deleteIfExists(tempLogFile.resolveSibling(tempLogFile.getFileName() + ".tmp"));
            }
        }
    }
}
