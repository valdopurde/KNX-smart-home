package ee.knx.service.vallox;

import ee.knx.knx.GaValueState;
import ee.knx.logging.ValloxEventLog;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.service.SettingsStore;
import ee.knx.service.history.RoomTemperatureLogService;
import ee.knx.vallox.DemoValloxClient;
import ee.knx.vallox.ValloxClient;
import ee.knx.vallox.ValloxProtocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ValloxServiceTest {

    @Test
    void updatesValloxModeSettingsPreservingCustomCoolingProfileOnStart() throws Exception {
        Map<String, GaValueState> states = ValloxTestSupport.newStates();
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        try (ValloxService svc = new ValloxService(vallox, states, Map.of(), () -> {})) {
            svc.pollQuietly();
            ValloxTestSupport.setAllRoomsEligibleForCooling(states);

            // Home & Away modes
            ValloxProtocol.ValloxData afterHome = svc.updateModeSettings(
                    new ValloxModels.ModeSettingsUpdate.Home(55, 17.0));
            assertEquals(55, afterHome.homeSpeedPct());
            assertEquals(17.0, afterHome.homeTargetTempC(), 0.05);

            ValloxProtocol.ValloxData afterAway = svc.updateModeSettings(
                    new ValloxModels.ModeSettingsUpdate.Away(20, 16.0));
            assertEquals(20, afterAway.awaySpeedPct());
            assertEquals(16.0, afterAway.awayTargetTempC(), 0.05);

            // Cooling profile (merged fan speed updates both extract 20494 and supply 20495)
            ValloxProtocol.ValloxData afterCool = svc.updateModeSettings(
                    ValloxModels.ModeSettingsUpdate.Cooling.uniformFan(60, 8.0));
            assertEquals(60, afterCool.extraExtractFanPct());
            assertEquals(60, afterCool.extraSupplyFanPct());
            assertEquals(8.0, afterCool.extraTargetTempC(), 0.05);

            // Starting Cooling preserves the user's edited Cooling profile instead of overwriting it
            svc.startCooling();
            ValloxProtocol.ValloxData running = vallox.readTables();
            assertEquals(25, running.extraTimerMinutes());
            assertEquals(60, running.extraExtractFanPct());
            assertEquals(60, running.extraSupplyFanPct());
            assertEquals(8.0, running.extraTargetTempC(), 0.05);

            // Fireplace mode (requires supply > 0% and supply >= extract to avoid negative pressure)
            ValloxProtocol.ValloxData afterFp = svc.updateModeSettings(
                    new ValloxModels.ModeSettingsUpdate.Fireplace(0, 80));
            assertEquals(0, afterFp.fireplaceExtractFanPct());
            assertEquals(80, afterFp.fireplaceSupplyFanPct());

            // Negative-pressure and zero-supply Fireplace configs must be rejected (both full and partial updates)
            assertThrows(IllegalArgumentException.class,
                    () -> svc.updateModeSettings(new ValloxModels.ModeSettingsUpdate.Fireplace(80, 30)));
            assertThrows(IllegalArgumentException.class,
                    () -> svc.updateModeSettings(new ValloxModels.ModeSettingsUpdate.Fireplace(0, 0)));
            assertThrows(IllegalArgumentException.class,
                    () -> svc.updateModeSettings(new ValloxModels.ModeSettingsUpdate.Fireplace(90, null)));
            ValloxProtocol.ValloxData afterFpBalanced = svc.updateModeSettings(
                    new ValloxModels.ModeSettingsUpdate.Fireplace(50, 50));
            assertEquals(50, afterFpBalanced.fireplaceExtractFanPct());
            assertEquals(50, afterFpBalanced.fireplaceSupplyFanPct());
            assertThrows(IllegalArgumentException.class,
                    () -> svc.updateModeSettings(new ValloxModels.ModeSettingsUpdate.Fireplace(null, 40)));

            // Validation errors
            assertThrows(IllegalArgumentException.class,
                    () -> svc.updateModeSettings(new ValloxModels.ModeSettingsUpdate.Home(5, null)));
            assertThrows(IllegalArgumentException.class,
                    () -> svc.updateModeSettings(ValloxModels.ModeSettingsUpdate.Cooling.uniformFan(101, null)));
            assertThrows(IllegalArgumentException.class,
                    () -> svc.updateModeSettings(new ValloxModels.ModeSettingsUpdate.Away(null, 19.0)));
        }
    }

    @Test
    void serializesPollWithStartCoolingAndBroadcastsExternalProfileSpeedChanges() throws Exception {
        Map<String, GaValueState> states = ValloxTestSupport.newStates();
        ValloxTestSupport.setAllRoomsEligibleForCooling(states);

        DemoValloxClient delegate = new DemoValloxClient("192.168.0.193", 80);
        CountDownLatch pollStarted = new CountDownLatch(1);
        CountDownLatch allowPollFinish = new CountDownLatch(1);
        AtomicBoolean delayNextRead = new AtomicBoolean(false);
        AtomicInteger stateChangeCount = new AtomicInteger(0);

        ValloxClient slowVallox = new ValloxClient() {
            @Override
            public String host() { return delegate.host(); }
            @Override
            public int port() { return delegate.port(); }
            @Override
            public boolean isConnected() { return delegate.isConnected(); }
            @Override
            public String lastError() { return delegate.lastError(); }
            @Override
            public ValloxProtocol.ValloxData readTables() {
                if (delayNextRead.compareAndSet(true, false)) {
                    pollStarted.countDown();
                    try {
                        allowPollFinish.await(3, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
                return delegate.readTables();
            }
            @Override
            public void writeRegisters(Map<Integer, Integer> registerValues) {
                delegate.writeRegisters(registerValues);
            }
        };

        try (ValloxService svc = new ValloxService(slowVallox, states, Map.of(), stateChangeCount::incrementAndGet)) {
            svc.pollQuietly();
            int beforeExtChange = stateChangeCount.get();

            // External change to Home speed (20507) must be detected by hasMeaningfulChange() and broadcast
            delegate.writeRegisters(Map.of(ValloxProtocol.A_CYC_HOME_SPEED_SETTING, 52));
            svc.pollQuietly();
            assertEquals(52, svc.latestData().homeSpeedPct());
            assertTrue(stateChangeCount.get() > beforeExtChange, "External homeSpeedPct change must trigger onStateChanged");

            // Slow poll running concurrently with startCooling must serialize cleanly so latestData ends up RUNNING
            delayNextRead.set(true);
            Thread pollThread = new Thread(svc::pollQuietly);
            pollThread.start();
            assertTrue(pollStarted.await(2, TimeUnit.SECONDS));

            AtomicReference<Throwable> startErr = new AtomicReference<>();
            Thread startThread = new Thread(() -> {
                try {
                    svc.startCooling();
                } catch (Throwable t) {
                    startErr.set(t);
                }
            });
            startThread.start();
            Thread.sleep(30);
            allowPollFinish.countDown();

            pollThread.join(3000);
            startThread.join(3000);
            assertNull(startErr.get());
            assertTrue(svc.isCoolingActive(), "Slow poll must never overwrite post-write RUNNING cooling state");
            assertEquals(25, svc.latestData().extraTimerMinutes());
        }
    }

    @Test
    void pollQuietlyBroadcastsStateChangeEvenWhenHeatingSafetyStopWriteFails() {
        Map<String, GaValueState> states = ValloxTestSupport.newStates();
        ValloxTestSupport.setAllRoomsEligibleForCooling(states);
        DemoValloxClient delegate = new DemoValloxClient("192.168.0.193", 80);
        delegate.writeRegisters(Map.of(ValloxProtocol.A_CYC_EXTRA_TIMER, 15));
        // Room enters heating mode while Vallox extra timer is active, and writeRegisters throws IOException
        states.get(GroupAddressRegistry.GA_ELUTUBA_HEATING).update(true, "1.1.12", "KNX_BUS");

        ValloxClient failingWriteVallox = new ValloxClient() {
            @Override public String host() { return delegate.host(); }
            @Override public int port() { return delegate.port(); }
            @Override public boolean isConnected() { return true; }
            @Override public String lastError() { return null; }
            @Override public ValloxProtocol.ValloxData readTables() { return delegate.readTables(); }
            @Override public void writeRegisters(Map<Integer, Integer> registerValues) throws IOException {
                throw new IOException("Vallox write timeout");
            }
        };

        AtomicInteger stateChanges = new AtomicInteger();
        try (ValloxService svc = new ValloxService(failingWriteVallox, states, Map.of(), stateChanges::incrementAndGet)) {
            svc.pollQuietly();
            assertEquals(1, stateChanges.get(),
                    "pollQuietly must notify state listeners even if safety-stop write fails");
        }
    }

    @Test
    void suppressesValloxHeatingLogFor45SecondsAfterExitingCoolingMode() throws Exception {
        Map<String, GaValueState> states = ValloxTestSupport.newStates();
        ValloxTestSupport.setAllRoomsEligibleForCooling(states);

        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        AtomicReference<Instant> nowRef =
                new AtomicReference<>(Instant.parse("2026-12-04T14:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return nowRef.get(); }
        };

        RoomTemperatureLogService tempLog = RoomTemperatureLogService.inMemory();
        AtomicInteger stateChanges = new AtomicInteger();
        AtomicReference<ValloxService> svcRef = new AtomicReference<>();
        try (ValloxService svc = new ValloxService(
                vallox, null, states, Map.of(), new ValloxEventLog(),
                () -> {
                    stateChanges.incrementAndGet();
                    ValloxService s = svcRef.get();
                    if (s != null && s.latestData() != null) {
                        tempLog.recordFromStates(states, s.latestData().isBypass(),
                                s.valloxHeatingForLog().toLogBoolean(), null, nowRef.get());
                    }
                }, mutableClock)) {
            svcRef.set(svc);

            // 1. Normal Home mode: heating is logged immediately when not coming out of Cooling
            vallox.setIoHeater(100);
            svc.pollQuietly();
            assertEquals(ValloxModels.HeatingLogState.ON, svc.valloxHeatingForLog());
            assertEquals(Boolean.TRUE, tempLog.recentMaps(nowRef.get()).get(0).get("valloxHeating"));

            // Advance into a clean 10-minute bucket (14:10:00Z) with heater off and start Cooling
            nowRef.set(Instant.parse("2026-12-04T14:10:00Z"));
            vallox.setIoHeater(0);
            svc.pollQuietly();
            svc.startCooling();
            assertTrue(svc.isCoolingActive());
            assertEquals(ValloxModels.HeatingLogState.OFF, svc.valloxHeatingForLog());

            // 2. Cooling timer expires naturally at 14:11:00Z AND electric heater spikes immediately
            nowRef.set(Instant.parse("2026-12-04T14:11:00Z"));
            for (int i = 0; i < ValloxService.COOLING_DURATION_MINUTES; i++) {
                vallox.tickMinute();
            }
            vallox.setIoHeater(100);
            svc.pollQuietly();
            assertFalse(svc.isCoolingActive(), "Cooling should have exited");
            assertTrue(svc.latestData().isHeaterOn(), "Live telemetry must still report real heater=ON");
            assertEquals(ValloxModels.HeatingLogState.SUPPRESSED, svc.valloxHeatingForLog(),
                    "Heating log must be suppressed right on cooling exit (t=0s)");
            assertEquals(0, svc.valloxHeaterWattsForLog(),
                    "Heater watts for monthly accumulation must be 0 during post-cooling suppression");

            // At t=+10s and t=+44s with heater still ON -> still suppressed
            nowRef.set(Instant.parse("2026-12-04T14:11:10Z"));
            svc.pollQuietly();
            assertEquals(ValloxModels.HeatingLogState.SUPPRESSED, svc.valloxHeatingForLog(),
                    "Heating log must be suppressed at t=+10s");

            nowRef.set(Instant.parse("2026-12-04T14:11:44Z"));
            svc.pollQuietly();
            assertEquals(ValloxModels.HeatingLogState.SUPPRESSED, svc.valloxHeatingForLog(),
                    "Heating log must be suppressed at t=+44s");

            // At t=+46s BEFORE a fresh Vallox poll runs: cached reading from t=+44s must STILL be suppressed
            nowRef.set(Instant.parse("2026-12-04T14:11:46Z"));
            assertEquals(ValloxModels.HeatingLogState.SUPPRESSED, svc.valloxHeatingForLog(),
                    "Stale heater=ON reading captured during the 45s window must not leak after 45s without a fresh poll");

            // Simulate the 10-minute bucket check: still FALSE (never flipped to TRUE by the brief spike)
            Map<String, Object> bucket1410 = tempLog.recentMaps(nowRef.get()).stream()
                    .filter(m -> ((Number) m.get("ts")).longValue()
                            == Instant.parse("2026-12-04T14:10:00Z").getEpochSecond())
                    .findFirst().orElseThrow();
            assertEquals(Boolean.FALSE, bucket1410.get("valloxHeating"),
                    "10-min log bucket must not record brief post-cooling heating spike");

            // 3. Fresh poll at t=+46s while heater is STILL ON (sustained real heating, identical registers) -> logs TRUE!
            int changesBefore = stateChanges.get();
            svc.pollQuietly();
            assertEquals(ValloxModels.HeatingLogState.ON, svc.valloxHeatingForLog(),
                    "Fresh poll at/after 45s with heater still ON must record heating");
            assertTrue(svc.valloxHeaterWattsForLog() > 0,
                    "Fresh poll at/after 45s with heater still ON must report positive estimated watts");
            assertTrue(stateChanges.get() > changesBefore,
                    "Poll transitioning out of suppression while heater is ON must notify state listeners");
            Map<String, Object> bucket1410After = tempLog.recentMaps(nowRef.get()).stream()
                    .filter(m -> ((Number) m.get("ts")).longValue()
                            == Instant.parse("2026-12-04T14:10:00Z").getEpochSecond())
                    .findFirst().orElseThrow();
            assertEquals(Boolean.TRUE, bucket1410After.get("valloxHeating"));

            // 4. Manual exit via Home/Away selection in a fresh bucket (14:20:00Z) also starts a 45s suppression window
            nowRef.set(Instant.parse("2026-12-04T14:20:00Z"));
            vallox.setIoHeater(0);
            svc.pollQuietly();
            svc.startCooling();
            nowRef.set(Instant.parse("2026-12-04T14:21:00Z"));
            assertTrue(svc.onVentilationProfileSelected(true));

            // 10s later heater spikes briefly then turns off before 45s
            nowRef.set(Instant.parse("2026-12-04T14:21:10Z"));
            vallox.setIoHeater(100);
            svc.pollQuietly();
            assertEquals(ValloxModels.HeatingLogState.SUPPRESSED, svc.valloxHeatingForLog(),
                    "Heating spike 10s after manual stop must be suppressed");

            nowRef.set(Instant.parse("2026-12-04T14:21:45Z"));
            vallox.setIoHeater(0);
            svc.pollQuietly();
            assertEquals(ValloxModels.HeatingLogState.OFF, svc.valloxHeatingForLog());
            Map<String, Object> bucket1420 = tempLog.recentMaps(nowRef.get()).stream()
                    .filter(m -> ((Number) m.get("ts")).longValue()
                            == Instant.parse("2026-12-04T14:20:00Z").getEpochSecond())
                    .findFirst().orElseThrow();
            assertEquals(Boolean.FALSE, bucket1420.get("valloxHeating"),
                    "Brief 10s post-cooling spike after manual stop must not appear in 10-min log");
        }
    }

    @Test
    void skipsOfflineSafetyStopAndProfileSyncAndRefusesStaleNoOpWrites() throws Exception {
        Map<String, GaValueState> states = ValloxTestSupport.newStates();
        ValloxTestSupport.setAllRoomsEligibleForCooling(states);
        DemoValloxClient delegate = new DemoValloxClient("192.168.0.193", 80);
        AtomicBoolean offline = new AtomicBoolean(false);
        AtomicInteger offlineReadCalls = new AtomicInteger(0);
        AtomicInteger offlineWriteCalls = new AtomicInteger(0);

        ValloxClient flakyVallox = new ValloxClient() {
            private volatile boolean connected = false;
            private volatile String lastError = null;

            @Override public String host() { return delegate.host(); }
            @Override public int port() { return delegate.port(); }
            @Override public boolean isConnected() { return connected; }
            @Override public String lastError() { return lastError; }

            @Override
            public ValloxProtocol.ValloxData readTables() throws IOException {
                if (offline.get()) {
                    offlineReadCalls.incrementAndGet();
                    connected = false;
                    lastError = "Connect timed out";
                    throw new IOException("Connect timed out");
                }
                ValloxProtocol.ValloxData d = delegate.readTables();
                connected = true;
                lastError = null;
                return d;
            }

            @Override
            public void writeRegisters(Map<Integer, Integer> registerValues) throws IOException {
                if (offline.get()) {
                    offlineWriteCalls.incrementAndGet();
                    connected = false;
                    lastError = "Connect timed out";
                    throw new IOException("Connect timed out");
                }
                delegate.writeRegisters(registerValues);
                connected = true;
                lastError = null;
            }
        };

        try (ValloxService svc = new ValloxService(flakyVallox, states, Map.of(), () -> {})) {
            svc.pollQuietly();
            svc.startCooling();
            assertTrue(svc.isCoolingActive());

            // Take Vallox offline while Cooling is running
            offline.set(true);
            svc.pollQuietly();
            assertFalse(svc.isCoolingActive());
            offlineReadCalls.set(0);
            offlineWriteCalls.set(0);

            // 1. Heating turns on while Vallox is offline: enforceSafetyStopIfHeating must skip without blocking/writing
            states.get(GroupAddressRegistry.GA_ELUTUBA_HEATING).update(true, "1.1.12", "KNX_BUS");
            assertFalse(svc.enforceSafetyStopIfHeating());
            assertEquals(0, offlineWriteCalls.get(), "Must not attempt Vallox write during offline safety-stop check");

            // 2. KNX 5/0/3 profile sync while offline must skip Vallox write immediately and remember target profile (Away)
            assertFalse(svc.onVentilationProfileSelected(false));
            assertEquals(0, offlineWriteCalls.get(), "Must not block writing profile sync while Vallox is offline");

            // 3. setHomeAwayTargetTemp & updateModeSettings must NOT return stale NO_OP while offline
            assertThrows(IOException.class,
                    () -> svc.setHomeAwayTargetTemp(18.0, "Timer 'Vallox_Day'", false));
            assertThrows(IOException.class,
                    () -> svc.updateModeSettings(new ValloxModels.ModeSettingsUpdate.Home(49, 18.0)));
            assertTrue(offlineReadCalls.get() >= 2,
                    "ensureDataLocked must attempt live refresh when disconnected instead of trusting stale cache");

            // 4. When Vallox comes back online, pollQuietly() enforces heating safety-stop and restores remembered Away profile
            offline.set(false);
            svc.pollQuietly();
            assertEquals(0, delegate.readTables().extraTimerMinutes(),
                    "Reconnecting while room is heating must stop Cooling immediately");
            assertEquals(ValloxProtocol.STATE_AWAY, delegate.readTables().state(),
                    "Safety stop after reconnect must restore the Home/Away profile selected while offline");
        }
    }

    @Test
    void pollQuietlyBroadcastsFilterReminderAndFaultDiagnosticsChanges() {
        Map<String, GaValueState> states = ValloxTestSupport.newStates();
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        vallox.setFilterState(LocalDate.of(2026, 11, 9), 90, 57, ValloxProtocol.FILTER_REMINDER_ENABLED);
        vallox.setDeviceDate(LocalDate.of(2026, 12, 12));
        AtomicInteger changes = new AtomicInteger(0);

        try (ValloxService svc = new ValloxService(vallox, states, Map.of(), changes::incrementAndGet)) {
            svc.pollQuietly();
            int afterInitial = changes.get();
            assertFalse(svc.latestData().isFilterChangeDue());
            assertFalse(svc.latestData().hasActiveFault());

            // Unchanged poll does not trigger state change
            svc.pollQuietly();
            assertEquals(afterInitial, changes.get());

            // Filter becomes due -> triggers broadcast
            vallox.setFilterState(LocalDate.of(2026, 6, 1), 90, 0, ValloxProtocol.FILTER_REMINDER_ENABLED);
            svc.pollQuietly();
            assertTrue(svc.latestData().isFilterChangeDue());
            assertEquals(afterInitial + 1, changes.get());

            // Active fault appears -> triggers broadcast
            vallox.setFaults(List.of(new ValloxProtocol.ValloxFault(
                    0, 1, ValloxProtocol.FAULT_SEVERITY_SEVERE,
                    LocalDate.of(2026, 12, 12), LocalDate.of(2026, 12, 12),
                    1, ValloxProtocol.FAULT_STATUS_ACTIVE
            )));
            svc.pollQuietly();
            assertTrue(svc.latestData().hasActiveFault());
            assertEquals(1, svc.latestData().activeFaultCount());
            assertEquals(afterInitial + 2, changes.get());

            // Supply heating adjustment mode changes away from Supply air -> triggers broadcast
            vallox.setSupplyHeatingAdjustMode(ValloxProtocol.SUPPLY_HEATING_ADJUST_EXTRACT);
            svc.pollQuietly();
            assertFalse(svc.latestData().isSupplyHeatingAdjustSupplyAir());
            assertEquals("Extract air", svc.latestData().supplyHeatingAdjustModeLabel());
            assertEquals(afterInitial + 3, changes.get());
        }
    }

    @Test
    void setFireplaceAutoEnabledLeavesInMemoryStateUnchangedWhenSettingsPersistFails(@TempDir Path dir)
            throws Exception {
        Path blockedSettingsPath = dir.resolve("knx-settings.json");
        Files.createDirectory(blockedSettingsPath);

        Map<String, GaValueState> states = ValloxTestSupport.newStates();
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        AtomicInteger broadcasts = new AtomicInteger(0);
        SettingsStore unhydratableStore = new SettingsStore(blockedSettingsPath, true);
        try (ValloxService svc = new ValloxService(
                vallox, null, states, Map.of(), new ValloxEventLog(), unhydratableStore, () -> {})) {
            svc.configureAutomationHooks(reason -> {}, broadcasts::incrementAndGet);

            assertTrue(svc.isFireplaceAutoEnabled());
            assertThrows(UncheckedIOException.class, () -> svc.setFireplaceAutoEnabled(false));
            assertTrue(svc.isFireplaceAutoEnabled(),
                    "Failed disk write must not flip in-memory fireplaceAutoEnabled flag");
            assertEquals(0, broadcasts.get(), "Failed disk write must not broadcast state change");
        }

        // Also verify failure after successful hydration
        Path writableSettings = dir.resolve("writable-settings.json");
        SettingsStore writableStore = new SettingsStore(writableSettings, true);
        try (ValloxService svc = new ValloxService(
                vallox, null, states, Map.of(), new ValloxEventLog(), writableStore, () -> {})) {
            svc.configureAutomationHooks(reason -> {}, broadcasts::incrementAndGet);
            assertFalse(svc.setFireplaceAutoEnabled(false));
            assertEquals(1, broadcasts.get());

            Files.delete(writableSettings);
            Files.createDirectory(writableSettings);
            Files.writeString(writableSettings.resolve("blocker"), "x");

            assertThrows(UncheckedIOException.class, () -> svc.setFireplaceAutoEnabled(true));
            assertFalse(svc.isFireplaceAutoEnabled(),
                    "Failed disk write must keep previous fireplaceAutoEnabled value");
            assertEquals(1, broadcasts.get(), "Failed disk write must not broadcast state change");
        }
    }

    @Test
    void pollQuietlyTracksLastPollErrorUnderGatewayLockAcrossConcurrentPolls() throws Exception {
        Map<String, GaValueState> states = ValloxTestSupport.newStates();
        DemoValloxClient delegate = new DemoValloxClient("192.168.0.193", 80);
        AtomicInteger readCalls = new AtomicInteger(0);
        java.util.concurrent.CountDownLatch firstFailEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseFirstFail = new java.util.concurrent.CountDownLatch(1);

        ValloxClient scriptedClient = new ValloxClient() {
            private volatile boolean connected = true;

            @Override
            public String host() {
                return delegate.host();
            }

            @Override
            public int port() {
                return delegate.port();
            }

            @Override
            public boolean isConnected() {
                return connected;
            }

            @Override
            public String lastError() {
                return connected ? null : "Connection timed out";
            }

            @Override
            public ValloxProtocol.ValloxData readTables() throws IOException {
                int call = readCalls.incrementAndGet();
                if (call == 1) {
                    connected = true;
                    return delegate.readTables();
                }
                if (call == 2) {
                    connected = false;
                    firstFailEntered.countDown();
                    try {
                        assertTrue(releaseFirstFail.await(5, java.util.concurrent.TimeUnit.SECONDS));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    throw new IOException("Connection timed out");
                }
                if (call == 3) {
                    connected = true;
                    return delegate.readTables();
                }
                // Call 4 & 5: repeated identical disconnect errors after recovery
                connected = false;
                throw new IOException("Connection timed out");
            }

            @Override
            public void writeRegisters(Map<Integer, Integer> registerValues) throws IOException {
                delegate.writeRegisters(registerValues);
            }

            @Override
            public void close() {
                delegate.close();
            }
        };

        AtomicInteger broadcasts = new AtomicInteger(0);
        try (ValloxService svc = new ValloxService(scriptedClient, states, Map.of(), broadcasts::incrementAndGet)) {
            // Initial healthy poll
            svc.pollQuietly();
            assertEquals(1, broadcasts.get());

            // Thread A enters failing poll (call 2); Thread B queues right behind on gateway.lock (call 3)
            Thread failThread = new Thread(svc::pollQuietly, "poll-fail");
            failThread.start();
            assertTrue(firstFailEntered.await(5, java.util.concurrent.TimeUnit.SECONDS));

            Thread recoverThread = new Thread(svc::pollQuietly, "poll-recover");
            recoverThread.start();
            Thread.sleep(30);

            releaseFirstFail.countDown();
            failThread.join(5000);
            recoverThread.join(5000);

            // Both the disconnect (call 2) and recovery (call 3) must have been observed cleanly
            assertEquals(3, broadcasts.get());

            // Subsequent real disconnect with the exact same error string MUST broadcast (call 4)
            svc.pollQuietly();
            assertEquals(4, broadcasts.get(),
                    "Disconnect after recovery must broadcast even with identical error message");

            // Consecutive identical failure without recovery stays deduplicated (call 5)
            svc.pollQuietly();
            assertEquals(4, broadcasts.get());
        }
    }
}
