package ee.knx.service.co2;

import ee.knx.co2.Co2SensorClient;
import ee.knx.co2.DemoCo2SensorClient;
import ee.knx.config.AppConfig;
import ee.knx.json.Json;
import ee.knx.knx.CemiFrame;
import ee.knx.knx.GroupAddress;
import ee.knx.knx.PhysicalAddress;
import ee.knx.logging.AppLog;
import ee.knx.service.ApartmentController;
import ee.knx.service.SettingsStore;
import ee.knx.service.vallox.ValloxService;
import ee.knx.shelly.DemoSmartPlugClient;
import ee.knx.vallox.DemoValloxClient;
import ee.knx.vallox.ValloxClient;
import ee.knx.vallox.ValloxProtocol;
import ee.knx.web.SseHub;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class Co2AutoControlServiceTest {

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advanceSeconds(long seconds) {
            this.current = this.current.plusSeconds(seconds);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }

    private static AppConfig demoConfig(Path stateFile) {
        return new AppConfig(
                "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"), stateFile,
                "127.0.0.1", 0, 300, "127.0.0.1", 80, 60,
                "http://127.0.0.1", 1, 300, true
        );
    }

    private static AppConfig liveConfig(Path stateFile) {
        return new AppConfig(
                "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"), stateFile,
                "127.0.0.1", 0, 300, "127.0.0.1", 80, 60,
                "http://127.0.0.1", 1, 300, false
        );
    }

    private static final class ThreadLocalLogCapture implements AutoCloseable {
        private final Logger logger;
        private final AppLog appLog = new AppLog();
        private final Handler handler;

        ThreadLocalLogCapture(Class<?> sourceClass) {
            this.logger = Logger.getLogger(sourceClass.getName());
            long ownerThreadId = Thread.currentThread().threadId();
            Handler delegate = appLog.createHandler();
            this.handler = new Handler() {
                @Override
                public void publish(LogRecord r) {
                    if (Thread.currentThread().threadId() == ownerThreadId) {
                        delegate.publish(r);
                    }
                }

                @Override
                public void flush() {
                    delegate.flush();
                }

                @Override
                public void close() {
                    delegate.close();
                }
            };
            this.logger.addHandler(this.handler);
        }

        long latestSeq() {
            return appLog.latestSeq();
        }

        List<AppLog.AppLogRecord> recentSince(long sinceSeq) {
            return appLog.recentSince(sinceSeq);
        }

        @Override
        public void close() {
            logger.removeHandler(handler);
            handler.close();
        }
    }

    @Test
    void entryExtendAndEarlyExitWorkAcrossHomeAndAwayAndLogToServerLog() throws Exception {
        Path stateFile = Files.createTempFile("co2-auto-core-", ".json");
        try (ThreadLocalLogCapture logs = new ThreadLocalLogCapture(Co2AutoControlService.class)) {
            Files.deleteIfExists(stateFile);
            MutableClock clock = new MutableClock(Instant.parse("2026-12-11T18:00:00Z"));
            DemoValloxClient vallox = new DemoValloxClient("127.0.0.1", 80);
            DemoSmartPlugClient plug = new DemoSmartPlugClient("http://127.0.0.1");
            DemoCo2SensorClient co2 = new DemoCo2SensorClient();
            co2.setReading(600.0, 22.0, 45.0);

            try (SseHub sse = new SseHub();
                 ApartmentController ctrl = ApartmentController.builder(demoConfig(stateFile), sse)
                         .valloxClient(vallox).smartPlugClient(plug).co2SensorClient(co2).clock(clock).build()) {
                ctrl.start();

                // Disabled by default -> > 822 ppm does nothing
                assertFalse(ctrl.co2AutoControlService().isEnabled());
                Co2AutoControlService.AutoStatus offStatus = ctrl.co2AutoControlService().evaluate();
                assertFalse(offStatus.enabled());
                assertFalse(offStatus.paused());
                assertNull(offStatus.pillLabel());

                co2.setReading(850.0, 22.0, 45.0);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(0, vallox.readTables().boostTimerMinutes());

                // Enable Auto CO2
                Co2AutoControlService.AutoStatus onStatus = ctrl.co2AutoControlService().setEnabled(true);
                assertTrue(onStatus.enabled());
                assertFalse(onStatus.paused());
                assertEquals("Auto", onStatus.pillLabel());

                // Boundary 822.0 ppm does NOT enter Boost (must be > 822)
                co2.setReading(822.0, 22.0, 45.0);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(0, vallox.readTables().boostTimerMinutes());

                // > 822 ppm enters Boost for 27 minutes
                long appSeqBeforeEntry = logs.latestSeq();
                co2.setReading(825.0, 22.0, 45.0);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(27, vallox.readTables().boostTimerMinutes());
                assertEquals(ValloxProtocol.STATE_HOME, vallox.readTables().state());
                assertTrue(logs.recentSince(appSeqBeforeEntry).stream()
                        .anyMatch(r -> r.message().contains("Home -> Boost") && r.message().contains("27 min")));

                // Tick down to 5 minutes left: 5 is NOT < 5, so do not extend yet
                for (int i = 0; i < 22; i++) {
                    vallox.tickMinute();
                }
                ctrl.valloxService().pollQuietly();
                assertEquals(5, vallox.readTables().boostTimerMinutes());
                co2.setReading(780.0, 22.0, 45.0);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(5, vallox.readTables().boostTimerMinutes());

                // Tick down 1 more minute -> 4 min left (< 5) and CO2 == 770.0 (>= 770) -> extend +25 min (4 -> 29)
                long appSeqBeforeExtend = logs.latestSeq();
                vallox.tickMinute();
                ctrl.valloxService().pollQuietly();
                assertEquals(4, vallox.readTables().boostTimerMinutes());
                co2.setReading(770.0, 22.0, 45.0);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(29, vallox.readTables().boostTimerMinutes());
                assertTrue(logs.recentSince(appSeqBeforeExtend).stream()
                        .anyMatch(r -> r.message().contains("Extended Boost +25 min (4 -> 29 min")));

                // Still at 770.0 ppm with 29 min left -> stays in Boost
                ctrl.co2SensorService().pollQuietly();
                assertEquals(29, vallox.readTables().boostTimerMinutes());

                // CO2 drops < 770 ppm -> early exit back to Home mode
                long appSeqBeforeExit = logs.latestSeq();
                co2.setReading(769.4, 22.0, 45.0);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(0, vallox.readTables().boostTimerMinutes());
                assertEquals(ValloxProtocol.STATE_HOME, vallox.readTables().state());
                assertTrue(logs.recentSince(appSeqBeforeExit).stream()
                        .anyMatch(r -> r.message().contains("Boost -> Home")));

                // Works from Away mode too (stays Away while CO2 < 480)
                ctrl.co2AutoControlService().setEnabled(false);
                ctrl.writeRouter().setVentilation(false);
                assertEquals(ValloxProtocol.STATE_AWAY, vallox.readTables().state());
                ctrl.co2AutoControlService().setEnabled(true);

                // CO2 below 480 ppm while in Away does not exit Away
                co2.setReading(479.4, 22.0, 45.0);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(0, vallox.readTables().boostTimerMinutes());
                assertEquals(ValloxProtocol.STATE_AWAY, vallox.readTables().state());

                // CO2 > 822 while in Away enters Boost for 27 min and switches base profile to Home
                co2.setReading(840.0, 22.0, 45.0);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(27, vallox.readTables().boostTimerMinutes());
                assertEquals(ValloxProtocol.STATE_HOME, vallox.readTables().state());

                // CO2 < 770 returns to Home and snapshot reports ventilationHome == true
                Thread.sleep(5);
                co2.setReading(710.0, 22.0, 45.0);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(0, vallox.readTables().boostTimerMinutes());
                assertEquals(ValloxProtocol.STATE_HOME, vallox.readTables().state());
                Map<String, Object> apt = Json.asObject(ctrl.snapshot().get("apartment"));
                assertEquals(Boolean.TRUE, apt.get("ventilationHome"));

                // User manually selects Away afterwards -> Vallox syncs back to Away & pauses Auto
                ctrl.writeRouter().setVentilation(false);
                assertEquals(ValloxProtocol.STATE_AWAY, vallox.readTables().state());
                Map<String, Object> aptAfterAway = Json.asObject(ctrl.snapshot().get("apartment"));
                assertEquals(Boolean.FALSE, aptAfterAway.get("ventilationHome"));
                Map<String, Object> autoAfterAway = Json.asObject(aptAfterAway.get("co2Auto"));
                assertEquals(Boolean.TRUE, autoAfterAway.get("paused"));
                assertEquals("Auto (Paused)", autoAfterAway.get("pillLabel"));
            }
        } finally {
            Files.deleteIfExists(stateFile);
        }
    }

    @Test
    void manualOverridePausesAutoFor30MinutesThenResumes() throws Exception {
        Path stateFile = Files.createTempFile("co2-auto-manual-", ".json");
        try {
            Files.deleteIfExists(stateFile);
            MutableClock clock = new MutableClock(Instant.parse("2026-12-11T19:00:00Z"));
            DemoValloxClient vallox = new DemoValloxClient("127.0.0.1", 80);
            DemoSmartPlugClient plug = new DemoSmartPlugClient("http://127.0.0.1");
            DemoCo2SensorClient co2 = new DemoCo2SensorClient();
            co2.setReading(600.0, 22.0, 45.0);

            try (SseHub sse = new SseHub();
                 ApartmentController ctrl = ApartmentController.builder(demoConfig(stateFile), sse)
                         .valloxClient(vallox).smartPlugClient(plug).co2SensorClient(co2).clock(clock).build()) {
                ctrl.start();
                ctrl.co2AutoControlService().setEnabled(true);

                // Auto switches to Boost when CO2 > 822
                co2.setReading(860.0, 22.0, 45.0);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(27, vallox.readTables().boostTimerMinutes());

                // User manually clicks Home -> stops Boost and pauses Auto for 30 min
                ctrl.writeRouter().setVentilation(true);
                assertEquals(0, vallox.readTables().boostTimerMinutes());
                Co2AutoControlService.AutoStatus paused = ctrl.co2AutoControlService().evaluate();
                assertTrue(paused.enabled());
                assertTrue(paused.paused());
                assertEquals(Co2AutoControlService.PauseReason.MANUAL, paused.pauseReason());
                assertEquals("Auto (Paused)", paused.pillLabel());
                assertEquals(30, paused.manualPauseRemainingMinutes());

                // At 29 min 59 s, high CO2 still must NOT trigger Boost
                clock.advanceSeconds(29 * 60L + 59L);
                assertFalse(ctrl.co2AutoControlService().clearExpiredManualPause());
                co2.setReading(920.0, 22.0, 45.0);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(0, vallox.readTables().boostTimerMinutes());
                assertTrue(ctrl.co2AutoControlService().evaluate().paused());

                // At exactly 30 min, pause expires -> pill flips back to Auto and next CO2 reading switches to Boost
                clock.advanceSeconds(1L);
                assertTrue(ctrl.co2AutoControlService().clearExpiredManualPause());
                Co2AutoControlService.AutoStatus resumed = ctrl.co2AutoControlService().evaluate();
                assertFalse(resumed.paused());
                assertEquals("Auto", resumed.pillLabel());

                ctrl.co2SensorService().pollQuietly();
                assertEquals(27, vallox.readTables().boostTimerMinutes());

                // Manual Boost extend also pauses Auto for 30 min so low CO2 keeps manual Boost running
                ctrl.valloxService().extendBoost();
                assertEquals(42, vallox.readTables().boostTimerMinutes());
                assertTrue(ctrl.co2AutoControlService().evaluate().paused());
                co2.setReading(500.0, 22.0, 45.0);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(42, vallox.readTables().boostTimerMinutes());

                // After 30 min pass, low CO2 returns Boost -> Home
                clock.advanceSeconds(30 * 60L);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(0, vallox.readTables().boostTimerMinutes());
                assertFalse(ctrl.co2AutoControlService().evaluate().paused());
            }
        } finally {
            Files.deleteIfExists(stateFile);
        }
    }

    @Test
    void fireplaceAndCoolingOverridesPauseAutoCompletelyAndResumeImmediatelyWhenEnded() throws Exception {
        Path stateFile = Files.createTempFile("co2-auto-override-", ".json");
        try {
            Files.deleteIfExists(stateFile);
            MutableClock clock = new MutableClock(Instant.parse("2026-12-11T20:00:00Z"));
            DemoValloxClient vallox = new DemoValloxClient("127.0.0.1", 80);
            DemoSmartPlugClient plug = new DemoSmartPlugClient("http://127.0.0.1");
            DemoCo2SensorClient co2 = new DemoCo2SensorClient();
            co2.setReading(600.0, 22.0, 45.0);

            try (SseHub sse = new SseHub();
                 ApartmentController ctrl = ApartmentController.builder(liveConfig(stateFile), sse)
                         .valloxClient(vallox).smartPlugClient(plug).co2SensorClient(co2).clock(clock).build()) {
                PhysicalAddress pa = PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x01);
                // Populate room temps/setpoints so Cooling is eligible
                ctrl.onKnxFrame(new CemiFrame(CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse("5/0/3"),
                        CemiFrame.APCI_GROUP_WRITE, 1, new byte[0]));
                for (String hGa : List.of("5/1/8", "5/2/0", "5/3/0")) {
                    ctrl.onKnxFrame(new CemiFrame(CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse(hGa),
                            CemiFrame.APCI_GROUP_WRITE, 0, new byte[0]));
                }
                for (var entry : Map.of(
                        "5/1/7", 21.0, "5/1/9", 23.0, "5/1/6", 22.5,
                        "5/2/2", 20.0, "5/2/1", 21.5,
                        "5/3/2", 19.0, "5/3/1", 20.5).entrySet()) {
                    ctrl.onKnxFrame(new CemiFrame(CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse(entry.getKey()),
                            CemiFrame.APCI_GROUP_WRITE, 0, ee.knx.knx.DptCodec.encodeDpt9(entry.getValue())));
                }
                ctrl.valloxService().pollQuietly();
                ctrl.co2AutoControlService().setEnabled(true);

                // 1. Fireplace ON via API -> pauses Auto completely
                ctrl.valloxService().handleFireplaceApiCommand(true);
                Co2AutoControlService.AutoStatus fpStatus = ctrl.co2AutoControlService().evaluate();
                assertTrue(fpStatus.paused());
                assertEquals(Co2AutoControlService.PauseReason.FIREPLACE, fpStatus.pauseReason());
                assertEquals("Auto (Paused)", fpStatus.pillLabel());

                // High CO2 must NOT interrupt Fireplace
                co2.setReading(980.0, 22.0, 45.0);
                ctrl.co2SensorService().pollQuietly();
                assertTrue(vallox.readTables().isFireplaceActive());
                assertEquals(0, vallox.readTables().boostTimerMinutes());

                // Fireplace OFF via API -> back to Home and Auto resumes immediately (no 30 min pause)
                ctrl.valloxService().handleFireplaceApiCommand(false);
                assertFalse(vallox.readTables().isFireplaceActive());
                assertEquals(ValloxProtocol.STATE_HOME, vallox.readTables().state());
                Co2AutoControlService.AutoStatus afterFp = ctrl.co2AutoControlService().evaluate();
                assertFalse(afterFp.paused());
                assertEquals("Auto", afterFp.pillLabel());

                // Next CO2 tick switches to Boost
                ctrl.co2SensorService().pollQuietly();
                assertEquals(27, vallox.readTables().boostTimerMinutes());

                // Return to Home first
                co2.setReading(650.0, 22.0, 45.0);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(0, vallox.readTables().boostTimerMinutes());

                // 2. Cooling ON -> pauses Auto completely until Cooling timer ends
                ctrl.valloxService().startCooling();
                Co2AutoControlService.AutoStatus coolStatus = ctrl.co2AutoControlService().evaluate();
                assertTrue(coolStatus.paused());
                assertEquals(Co2AutoControlService.PauseReason.COOLING, coolStatus.pauseReason());
                assertEquals("Auto (Paused)", coolStatus.pillLabel());

                // High CO2 must NOT interrupt Cooling
                co2.setReading(950.0, 22.0, 45.0);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(25, vallox.readTables().extraTimerMinutes());
                assertEquals(0, vallox.readTables().boostTimerMinutes());

                // Cooling timer counts down to 0 -> Auto resumes immediately
                for (int i = 0; i < 25; i++) {
                    vallox.tickMinute();
                }
                ctrl.valloxService().pollQuietly();
                assertEquals(0, vallox.readTables().extraTimerMinutes());
                Co2AutoControlService.AutoStatus afterCool = ctrl.co2AutoControlService().evaluate();
                assertFalse(afterCool.paused());
                assertEquals("Auto", afterCool.pillLabel());

                // Next CO2 tick switches to Boost
                ctrl.co2SensorService().pollQuietly();
                assertEquals(27, vallox.readTables().boostTimerMinutes());
            }
        } finally {
            Files.deleteIfExists(stateFile);
            Files.deleteIfExists(stateFile.resolveSibling(stateFile.getFileName() + ".tmp"));
        }
    }

    @Test
    void persistsAndRestoresCo2AutoEnabledSettingInStateStore() throws Exception {
        Path stateFile = Files.createTempFile("co2-auto-persist-", ".json");
        try {
            Files.deleteIfExists(stateFile);
            DemoValloxClient vallox1 = new DemoValloxClient("127.0.0.1", 80);
            try (SseHub sse = new SseHub();
                 ApartmentController ctrl1 = ApartmentController.builder(liveConfig(stateFile), sse).valloxClient(vallox1).build()) {
                ctrl1.loadPersistedState();
                assertFalse(ctrl1.co2AutoControlService().isEnabled());

                ctrl1.co2AutoControlService().setEnabled(true);
                assertTrue(ctrl1.co2AutoControlService().isEnabled());
            }

            // Reload in a fresh controller instance
            DemoValloxClient vallox2 = new DemoValloxClient("127.0.0.1", 80);
            try (SseHub sse = new SseHub();
                 ApartmentController ctrl2 = ApartmentController.builder(liveConfig(stateFile), sse).valloxClient(vallox2).build()) {
                ctrl2.loadPersistedState();
                assertTrue(ctrl2.co2AutoControlService().isEnabled());
                assertEquals("Auto", ctrl2.co2AutoControlService().evaluate().pillLabel());

                ctrl2.co2AutoControlService().setEnabled(false);
            }

            DemoValloxClient vallox3 = new DemoValloxClient("127.0.0.1", 80);
            try (SseHub sse = new SseHub();
                 ApartmentController ctrl3 = ApartmentController.builder(liveConfig(stateFile), sse).valloxClient(vallox3).build()) {
                ctrl3.loadPersistedState();
                assertFalse(ctrl3.co2AutoControlService().isEnabled());
            }
        } finally {
            Files.deleteIfExists(stateFile);
            Files.deleteIfExists(stateFile.resolveSibling(stateFile.getFileName() + ".tmp"));
        }
    }

    @Test
    void pausesAutoCo2AndClearsStaleApartmentHeaterWhenValloxIsOffline() throws Exception {
        Path stateFile = Files.createTempFile("co2-auto-offline-", ".json");
        try {
            Files.deleteIfExists(stateFile);
            MutableClock clock = new MutableClock(Instant.parse("2026-12-11T21:00:00Z"));
            DemoValloxClient vallox = new DemoValloxClient("127.0.0.1", 80);
            vallox.setIoHeater(100);
            DemoSmartPlugClient plug = new DemoSmartPlugClient("http://127.0.0.1");
            DemoCo2SensorClient co2 = new DemoCo2SensorClient();
            co2.setReading(600.0, 22.0, 45.0);

            try (SseHub sse = new SseHub();
                 ApartmentController ctrl = ApartmentController.builder(liveConfig(stateFile), sse)
                         .valloxClient(vallox).smartPlugClient(plug).co2SensorClient(co2).clock(clock).build()) {
                ctrl.valloxService().pollQuietly();
                ctrl.co2AutoControlService().setEnabled(true);

                Co2AutoControlService.AutoStatus online = ctrl.co2AutoControlService().evaluate();
                assertTrue(online.enabled());
                assertFalse(online.paused());
                assertEquals("Auto", online.pillLabel());

                Map<String, Object> aptOnline = Json.asObject(ctrl.snapshot().get("apartment"));
                assertEquals(Boolean.TRUE, aptOnline.get("valloxConnected"));
                assertEquals(Boolean.TRUE, aptOnline.get("ventilationHeating"));

                // Vallox goes offline -> Auto CO2 transitions to Auto (Paused) with reason "offline"
                vallox.setConnected(false, "Connect timed out");
                Co2AutoControlService.AutoStatus offline = ctrl.co2AutoControlService().evaluate();
                assertTrue(offline.enabled());
                assertTrue(offline.paused());
                assertEquals(Co2AutoControlService.PauseReason.OFFLINE, offline.pauseReason());
                assertEquals("Auto (Paused)", offline.pillLabel());

                Map<String, Object> aptOffline = Json.asObject(ctrl.snapshot().get("apartment"));
                assertEquals(Boolean.FALSE, aptOffline.get("valloxConnected"));
                assertNull(aptOffline.get("ventilationHeating"),
                        "Stale Vallox heater status must not stay ON while Vallox is offline");

                // Reconnect -> Auto CO2 immediately resumes active "Auto"
                vallox.setConnected(true, null);
                Co2AutoControlService.AutoStatus resumed = ctrl.co2AutoControlService().evaluate();
                assertFalse(resumed.paused());
                assertNull(resumed.pauseReason());
                assertEquals("Auto", resumed.pillLabel());
            }
        } finally {
            Files.deleteIfExists(stateFile);
            Files.deleteIfExists(stateFile.resolveSibling(stateFile.getFileName() + ".tmp"));
        }
    }

    @Test
    void switchesBetweenHomeAndAwayAround450And480PpmAndHandlesBoostToAway() throws Exception {
        Path stateFile = Files.createTempFile("co2-auto-away-", ".json");
        try (ThreadLocalLogCapture logs = new ThreadLocalLogCapture(Co2AutoControlService.class)) {
            Files.deleteIfExists(stateFile);
            MutableClock clock = new MutableClock(Instant.parse("2026-12-12T10:00:00Z"));
            DemoValloxClient vallox = new DemoValloxClient("127.0.0.1", 80);
            DemoSmartPlugClient plug = new DemoSmartPlugClient("http://127.0.0.1");
            DemoCo2SensorClient co2 = new DemoCo2SensorClient();
            co2.setReading(600.0, 22.0, 45.0);

            try (SseHub sse = new SseHub();
                 ApartmentController ctrl = ApartmentController.builder(demoConfig(stateFile), sse)
                         .valloxClient(vallox).smartPlugClient(plug).co2SensorClient(co2).clock(clock).build()) {
                ctrl.start();

                // Disabled by default -> < 450 ppm does nothing
                co2.setReading(400.0, 22.0, 45.0);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(ValloxProtocol.STATE_HOME, vallox.readTables().state());

                ctrl.co2AutoControlService().setEnabled(true);

                // Boundary 450.0 ppm does NOT switch to Away (must be < 450)
                co2.setReading(450.0, 22.0, 45.0);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(ValloxProtocol.STATE_HOME, vallox.readTables().state());

                // < 450 ppm switches Home -> Away and updates snapshot ventilationHome == false
                Thread.sleep(5);
                long seqBeforeAway = logs.latestSeq();
                co2.setReading(449.4, 22.0, 45.0);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(ValloxProtocol.STATE_AWAY, vallox.readTables().state());
                assertEquals(0, vallox.readTables().boostTimerMinutes());
                assertTrue(logs.recentSince(seqBeforeAway).stream()
                        .anyMatch(r -> r.message().contains("Home -> Away")));
                Map<String, Object> aptAway = Json.asObject(ctrl.snapshot().get("apartment"));
                assertEquals(Boolean.FALSE, aptAway.get("ventilationHome"));

                // Inside hysteresis band (< 480 ppm) -> stays Away
                for (double ppm : List.of(430.0, 450.0, 479.9)) {
                    co2.setReading(ppm, 22.0, 45.0);
                    ctrl.co2SensorService().pollQuietly();
                    assertEquals(ValloxProtocol.STATE_AWAY, vallox.readTables().state(),
                            "Expected Away to hold at " + ppm + " ppm");
                }

                // Reaching 480.0 ppm switches Away -> Home and updates snapshot ventilationHome == true
                Thread.sleep(5);
                long seqBeforeHome = logs.latestSeq();
                co2.setReading(480.0, 22.0, 45.0);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(ValloxProtocol.STATE_HOME, vallox.readTables().state());
                assertEquals(0, vallox.readTables().boostTimerMinutes());
                assertTrue(logs.recentSince(seqBeforeHome).stream()
                        .anyMatch(r -> r.message().contains("Away -> Home")));
                Map<String, Object> aptHome = Json.asObject(ctrl.snapshot().get("apartment"));
                assertEquals(Boolean.TRUE, aptHome.get("ventilationHome"));

                // Inside hysteresis band (450..480) while in Home -> stays Home
                co2.setReading(465.0, 22.0, 45.0);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(ValloxProtocol.STATE_HOME, vallox.readTables().state());

                // Manual Home override pauses Auto for 30 min so < 450 ppm does not immediately revert to Away
                ctrl.writeRouter().setVentilation(true);
                assertTrue(ctrl.co2AutoControlService().evaluate().paused());
                co2.setReading(420.0, 22.0, 45.0);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(ValloxProtocol.STATE_HOME, vallox.readTables().state());

                // After 30 min pause expires, < 450 ppm switches Home -> Away
                clock.advanceSeconds(30 * 60L);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(ValloxProtocol.STATE_AWAY, vallox.readTables().state());

                // Boost -> Away directly when CO2 drops below 450 ppm while Boost is active
                co2.setReading(850.0, 22.0, 45.0);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(27, vallox.readTables().boostTimerMinutes());

                long seqBeforeBoostAway = logs.latestSeq();
                co2.setReading(440.0, 22.0, 45.0);
                ctrl.co2SensorService().pollQuietly();
                assertEquals(0, vallox.readTables().boostTimerMinutes());
                assertEquals(ValloxProtocol.STATE_AWAY, vallox.readTables().state());
                assertTrue(logs.recentSince(seqBeforeBoostAway).stream()
                        .anyMatch(r -> r.message().contains("Boost -> Away")));
            }
        } finally {
            Files.deleteIfExists(stateFile);
            Files.deleteIfExists(stateFile.resolveSibling(stateFile.getFileName() + ".tmp"));
        }
    }

    @Test
    void setEnabledLeavesInMemoryStateUnchangedWhenSettingsPersistFails(@TempDir Path dir) throws Exception {
        Path blockedSettingsPath = dir.resolve("knx-settings.json");
        Files.createDirectory(blockedSettingsPath);

        DemoValloxClient vallox = new DemoValloxClient("127.0.0.1", 80);
        AtomicInteger stateChanges = new AtomicInteger(0);
        MutableClock clock = new MutableClock(Instant.parse("2026-12-15T00:00:00Z"));
        try (ValloxService valloxService = new ValloxService(vallox, Map.of(), Map.of(), () -> {})) {
            valloxService.pollQuietly();
            SettingsStore unhydratableStore = new SettingsStore(blockedSettingsPath, true);
            Co2AutoControlService svc = new Co2AutoControlService(
                    unhydratableStore, valloxService, stateChanges::incrementAndGet, clock);

            assertFalse(svc.isEnabled());
            assertThrows(UncheckedIOException.class, () -> svc.setEnabled(true));
            assertFalse(svc.isEnabled(), "Failed disk write must not flip in-memory enabled flag");
            assertEquals(0, stateChanges.get(), "Failed disk write must not trigger state broadcast");

            // Also verify failure after successful hydration preserves both enabled flag and active manual pause
            Path writableSettings = dir.resolve("writable-settings.json");
            SettingsStore writableStore = new SettingsStore(writableSettings, true);
            Co2AutoControlService svc2 = new Co2AutoControlService(
                    writableStore, valloxService, stateChanges::incrementAndGet, clock);
            svc2.setEnabled(true);
            assertTrue(svc2.isEnabled());
            assertTrue(svc2.pauseForManualOverride("manual"));
            assertTrue(svc2.evaluate().paused());
            int changesBeforeFailure = stateChanges.get();

            // Replace file with a non-empty directory so AtomicJsonFile.write fails during move
            Files.delete(writableSettings);
            Files.createDirectory(writableSettings);
            Files.writeString(writableSettings.resolve("blocker"), "x");

            assertThrows(UncheckedIOException.class, () -> svc2.setEnabled(false));
            assertTrue(svc2.isEnabled(), "Failed persist must leave enabled state intact");
            assertTrue(svc2.evaluate().paused(), "Failed persist must leave active manual pause intact");
            assertEquals(changesBeforeFailure, stateChanges.get(),
                    "Failed persist must not trigger state broadcast");
        }
    }

    @Test
    void concurrentCo2PollWaitingOnValloxLockCannotUndoManualBoostOrHomeAwayOverride(@TempDir Path dir) throws Exception {
        Path stateFile = dir.resolve("knx-state.json");
        MutableClock clock = new MutableClock(Instant.parse("2026-12-19T12:00:00Z"));
        DemoValloxClient delegate = new DemoValloxClient("127.0.0.1", 80);
        AtomicReference<@Nullable CountDownLatch> writeEnteredRef = new AtomicReference<>();
        AtomicReference<@Nullable CountDownLatch> releaseWriteRef = new AtomicReference<>();

        ValloxClient gatedVallox = new ValloxClient() {
            @Override public String host() { return delegate.host(); }
            @Override public int port() { return delegate.port(); }
            @Override public boolean isConnected() { return delegate.isConnected(); }
            @Override public String lastError() { return delegate.lastError(); }

            @Override
            public ValloxProtocol.ValloxData readTables() throws IOException {
                return delegate.readTables();
            }

            @Override
            public void writeRegisters(Map<Integer, Integer> registerValues) throws IOException {
                delegate.writeRegisters(registerValues);
                CountDownLatch entered = writeEnteredRef.getAndSet(null);
                CountDownLatch release = releaseWriteRef.get();
                if (entered != null) {
                    entered.countDown();
                    if (release != null) {
                        try {
                            release.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            }

            @Override
            public void close() {
                delegate.close();
            }
        };

        DemoSmartPlugClient plug = new DemoSmartPlugClient("http://127.0.0.1");
        DemoCo2SensorClient co2 = new DemoCo2SensorClient();
        co2.setReading(600.0, 22.0, 45.0);

        try (SseHub sse = new SseHub();
             ApartmentController ctrl = ApartmentController.builder(demoConfig(stateFile), sse)
                     .valloxClient(gatedVallox).smartPlugClient(plug).co2SensorClient(co2).clock(clock).build()) {
            ctrl.start();
            ctrl.co2AutoControlService().setEnabled(true);

            // 1. Manual startBoost() vs queued CO2 reading (420 ppm -> would switch Boost -> Away if race existed)
            runRaceAgainstManualOverride(
                    writeEnteredRef, releaseWriteRef,
                    () -> {
                        try {
                            ctrl.valloxService().startBoost();
                        } catch (IOException ex) {
                            throw new RuntimeException(ex);
                        }
                    },
                    () -> ctrl.co2AutoControlService().onCo2Reading(new Co2SensorClient.Co2Reading(420.0, 22.0, 45.0)));
            assertEquals(25, delegate.readTables().boostTimerMinutes(),
                    "Queued low-CO2 poll must not cancel manual startBoost()");
            assertEquals(ValloxProtocol.STATE_HOME, delegate.readTables().state());
            assertTrue(ctrl.co2AutoControlService().evaluate().paused());

            // Let pause expire, then test manual extendBoost() vs queued low-CO2 reading
            clock.advanceSeconds(30 * 60L);
            assertTrue(ctrl.co2AutoControlService().clearExpiredManualPause());

            runRaceAgainstManualOverride(
                    writeEnteredRef, releaseWriteRef,
                    () -> {
                        try {
                            ctrl.valloxService().extendBoost();
                        } catch (IOException ex) {
                            throw new RuntimeException(ex);
                        }
                    },
                    () -> ctrl.co2AutoControlService().onCo2Reading(new Co2SensorClient.Co2Reading(420.0, 22.0, 45.0)));
            assertEquals(40, delegate.readTables().boostTimerMinutes(),
                    "Queued low-CO2 poll must not cancel manual extendBoost()");
            assertTrue(ctrl.co2AutoControlService().evaluate().paused());

            // 2. Manual UI setVentilation(false) vs queued high-CO2 reading (920 ppm -> would switch Away -> Boost)
            clock.advanceSeconds(30 * 60L);
            assertTrue(ctrl.co2AutoControlService().clearExpiredManualPause());

            runRaceAgainstManualOverride(
                    writeEnteredRef, releaseWriteRef,
                    () -> {
                        try {
                            ctrl.writeRouter().setVentilation(false);
                        } catch (IOException ex) {
                            throw new RuntimeException(ex);
                        }
                    },
                    () -> ctrl.co2AutoControlService().onCo2Reading(new Co2SensorClient.Co2Reading(920.0, 22.0, 45.0)));
            assertEquals(0, delegate.readTables().boostTimerMinutes(),
                    "Queued high-CO2 poll must not cancel manual UI Away");
            assertEquals(ValloxProtocol.STATE_AWAY, delegate.readTables().state());
            assertTrue(ctrl.co2AutoControlService().evaluate().paused());

            // 3. KNX bus 5/0/3 Home indication vs queued low-CO2 reading (420 ppm -> would switch Home -> Away)
            clock.advanceSeconds(30 * 60L);
            assertTrue(ctrl.co2AutoControlService().clearExpiredManualPause());
            PhysicalAddress pa = PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x02);
            CemiFrame homeFrame = new CemiFrame(
                    CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse("5/0/3"),
                    CemiFrame.APCI_GROUP_WRITE, 1, new byte[0]);

            runRaceAgainstManualOverride(
                    writeEnteredRef, releaseWriteRef,
                    () -> ctrl.onKnxFrame(homeFrame),
                    () -> ctrl.co2AutoControlService().onCo2Reading(new Co2SensorClient.Co2Reading(420.0, 22.0, 45.0)));
            assertEquals(ValloxProtocol.STATE_HOME, delegate.readTables().state(),
                    "Queued low-CO2 poll must not cancel KNX 5/0/3 Home indication");
            assertTrue(ctrl.co2AutoControlService().evaluate().paused());
        }
    }

    private static void runRaceAgainstManualOverride(
            AtomicReference<@Nullable CountDownLatch> writeEnteredRef,
            AtomicReference<@Nullable CountDownLatch> releaseWriteRef,
            Runnable manualAction,
            Runnable co2Action
    ) throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        writeEnteredRef.set(entered);
        releaseWriteRef.set(release);

        AtomicReference<Throwable> manualErr = new AtomicReference<>();
        Thread manualThread = new Thread(() -> {
            try {
                manualAction.run();
            } catch (Throwable t) {
                manualErr.set(t);
            }
        }, "test-manual-override");
        manualThread.start();
        assertTrue(entered.await(3, TimeUnit.SECONDS), "Manual override should hold gateway.lock during write");

        AtomicBoolean co2Ran = new AtomicBoolean(false);
        Thread co2Thread = new Thread(() -> {
            co2Action.run();
            co2Ran.set(true);
        }, "test-queued-co2-poll");
        co2Thread.start();

        // Wait until the CO2 thread passes the unlocked check and blocks waiting on gateway.lock
        long waitDeadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (co2Thread.getState() != Thread.State.WAITING && waitDeadlineNs - System.nanoTime() > 0L) {
            Thread.sleep(5L);
        }
        assertEquals(Thread.State.WAITING, co2Thread.getState(),
                "CO2 thread should be queued waiting on ValloxGatewayService.lock");

        release.countDown();
        manualThread.join(3000L);
        co2Thread.join(3000L);
        assertNull(manualErr.get(), "Manual override threw unexpected error: " + manualErr.get());
        assertTrue(co2Ran.get(), "CO2 thread should have completed");
    }

    @Test
    void autoCo2BoostExcludesCurrentDayFromHeatingFinetuneTraining(@TempDir Path dir) throws Exception {
        AppConfig cfg = demoConfig(dir.resolve("state.json"));
        DemoValloxClient demoVallox = new DemoValloxClient("127.0.0.1", 80);
        java.time.ZoneId localZone = java.time.ZoneId.systemDefault();
        java.time.LocalDate today = java.time.LocalDate.of(2026, 12, 26);
        Instant daytime = java.time.ZonedDateTime.of(today, java.time.LocalTime.of(14, 0), localZone).toInstant();
        Instant morning = java.time.ZonedDateTime.of(today, java.time.LocalTime.of(5, 30), localZone).toInstant();
        try (ApartmentController ctrl = ApartmentController.builder(cfg, new SseHub())
                .valloxClient(demoVallox)
                .smartPlugClient(new DemoSmartPlugClient("http://127.0.0.1"))
                .co2SensorClient(new DemoCo2SensorClient())
                .clock(Clock.fixed(daytime, localZone))
                .build()) {
            ctrl.start();
            ctrl.valloxService().pollQuietly();
            ctrl.co2AutoControlService().setEnabled(true);

            // While Heating Finetune is OFF, Auto CO2 Boost does not mark excluded
            assertFalse(ctrl.heatingFinetuneService().isEnabled());
            assertTrue(ctrl.co2AutoControlService().onCo2Reading(
                    new Co2SensorClient.Co2Reading(Co2AutoControlService.ENTRY_CO2_PPM + 20.0, 22.0, 45.0)));
            assertFalse(ctrl.heatingFinetuneService().status().excludeCurrentDay());

            // Exit Boost back to Home, enable Heating Finetune, and start today's 05:30 active window
            assertTrue(ctrl.co2AutoControlService().onCo2Reading(new Co2SensorClient.Co2Reading(600.0, 22.0, 45.0)));
            ctrl.heatingFinetuneService().setEnabled(true);
            ctrl.heatingFinetuneService().onMinuteSample(morning, false);
            assertFalse(ctrl.heatingFinetuneService().status().excludeCurrentDay());

            // Home -> Away and Away -> Home transitions must NOT exclude today
            assertTrue(ctrl.co2AutoControlService().onCo2Reading(new Co2SensorClient.Co2Reading(420.0, 22.0, 45.0)));
            assertFalse(ctrl.heatingFinetuneService().status().excludeCurrentDay());
            assertTrue(ctrl.co2AutoControlService().onCo2Reading(new Co2SensorClient.Co2Reading(520.0, 22.0, 45.0)));
            assertFalse(ctrl.heatingFinetuneService().status().excludeCurrentDay());

            // Home -> Boost via Auto CO2 MUST mark today excluded from Heating Finetune training
            assertTrue(ctrl.co2AutoControlService().onCo2Reading(
                    new Co2SensorClient.Co2Reading(Co2AutoControlService.ENTRY_CO2_PPM + 30.0, 22.0, 45.0)));
            assertTrue(ctrl.heatingFinetuneService().status().excludeCurrentDay());
        }
    }
}
