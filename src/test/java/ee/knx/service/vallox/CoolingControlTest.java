package ee.knx.service.vallox;

import ee.knx.config.AppConfig;
import ee.knx.json.Json;
import ee.knx.knx.CemiFrame;
import ee.knx.knx.DptCodec;
import ee.knx.knx.GaValueState;
import ee.knx.knx.GroupAddress;
import ee.knx.knx.PhysicalAddress;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.service.ApartmentController;
import ee.knx.vallox.DemoValloxClient;
import ee.knx.vallox.ValloxClient;
import ee.knx.vallox.ValloxProtocol;
import ee.knx.web.SseHub;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class CoolingControlTest {

    @Test
    void validatesHeatingLowerBathroomTempBypassAndMissingData() {
        Map<String, GaValueState> states = ValloxTestSupport.newStates();
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        try (ValloxService svc = new ValloxService(vallox, states, Map.of(), () -> {})) {

            // (d) Initially missing both Vallox poll and KNX room readings -> DISABLED
            ValloxService.CoolingStatus missingAll = svc.evaluateCooling();
            assertEquals(ValloxService.STATE_DISABLED, missingAll.state());
            assertFalse(missingAll.disabledReasons().isEmpty());

            svc.pollQuietly();
            ValloxTestSupport.setAllRoomsEligibleForCooling(states);
            assertEquals(ValloxService.STATE_ENABLED, svc.evaluateCooling().state());

            // (a) Any room in heating mode -> DISABLED
            states.get(GroupAddressRegistry.GA_MAGAMISTUBA_HEATING).update(true, "1.1.13", "KNX_BUS");
            ValloxService.CoolingStatus heatingFail = svc.evaluateCooling();
            assertEquals(ValloxService.STATE_DISABLED, heatingFail.state());
            assertTrue(heatingFail.disabledReasons().stream().anyMatch(r -> r.contains("Magamistuba is in heating mode")));
            states.get(GroupAddressRegistry.GA_MAGAMISTUBA_HEATING).update(false, "1.1.13", "KNX_BUS");

            // (b) Bathroom checks LOWER of airTemp and floorTemp:
            // Setpoint = 22.0 -> needs >= 23.0. Floor = 25.0 (ok), Air = 22.9 (too low) -> DISABLED
            states.get(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP).update(25.0, "1.1.1", "KNX_BUS");
            states.get(GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP).update(22.9, "1.1.11", "BAOS_REST");
            ValloxService.CoolingStatus bathAirLow = svc.evaluateCooling();
            assertEquals(ValloxService.STATE_DISABLED, bathAirLow.state());
            assertTrue(bathAirLow.disabledReasons().stream().anyMatch(r -> r.contains("Vannituba lower temp (22.9 °C)")));

            // Reverse: Air = 24.5 (ok), Floor = 22.8 (too low) -> DISABLED
            states.get(GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP).update(24.5, "1.1.11", "BAOS_REST");
            states.get(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP).update(22.8, "1.1.1", "KNX_BUS");
            ValloxService.CoolingStatus bathFloorLow = svc.evaluateCooling();
            assertEquals(ValloxService.STATE_DISABLED, bathFloorLow.state());
            assertTrue(bathFloorLow.disabledReasons().stream().anyMatch(r -> r.contains("Vannituba lower temp (22.8 °C)")));

            // Restore Bathroom floor to 23.0 -> ENABLED again
            states.get(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP).update(23.0, "1.1.1", "KNX_BUS");
            assertEquals(ValloxService.STATE_ENABLED, svc.evaluateCooling().state());

            // (c) Vallox already in bypass mode -> DISABLED
            vallox.setCellState(ValloxProtocol.CELL_BYPASS);
            svc.pollQuietly();
            ValloxService.CoolingStatus bypassFail = svc.evaluateCooling();
            assertEquals(ValloxService.STATE_DISABLED, bypassFail.state());
            assertTrue(bypassFail.disabledReasons().stream().anyMatch(r -> r.contains("bypass")));

            // Frost guard: outdoor temp < 1.5 °C -> DISABLED; exactly 1.5 °C -> ENABLED
            vallox.setCellState(ValloxProtocol.CELL_HEAT_RECOVERY);
            vallox.setOutdoorAirTempC(1.4);
            svc.pollQuietly();
            ValloxService.CoolingStatus outdoorTooCold = svc.evaluateCooling();
            assertEquals(ValloxService.STATE_DISABLED, outdoorTooCold.state());
            assertTrue(outdoorTooCold.disabledReasons().stream().anyMatch(r -> r.contains("Outdoor temp (1.4 °C)")));
            assertThrows(IllegalArgumentException.class, svc::startCooling);

            vallox.setOutdoorAirTempC(1.5);
            svc.pollQuietly();
            assertEquals(ValloxService.STATE_ENABLED, svc.evaluateCooling().state());

            // (d) Missing Bathroom floor temp -> DISABLED
            vallox.setOutdoorAirTempC(11.5);
            svc.pollQuietly();
            states.put(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP, new GaValueState());
            ValloxService.CoolingStatus missingFloor = svc.evaluateCooling();
            assertEquals(ValloxService.STATE_DISABLED, missingFloor.state());
            assertTrue(missingFloor.disabledReasons().stream().anyMatch(r -> r.contains("floor temperature is missing")));
        }
    }

    @Test
    void countsDownKeepsRunningWhenTempDropsAndNoOpsOnDuplicateClick() throws Exception {
        Map<String, GaValueState> states = ValloxTestSupport.newStates();
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        try (ValloxService svc = new ValloxService(vallox, states, Map.of(), () -> {})) {
            svc.pollQuietly();
            ValloxTestSupport.setAllRoomsEligibleForCooling(states);

            // Start cooling -> 25min, sets target temp 5.0 C (27815), extract 48%, supply 48%
            ValloxService.CoolingStatus started = svc.startCooling();
            assertEquals(ValloxService.STATE_RUNNING, started.state());
            assertEquals(25, started.remainingMinutes());
            assertTrue(started.canExtend());
            assertEquals(15, started.extendMinutes());
            assertEquals("Cooling 25min | +15", started.buttonLabel());
            ValloxProtocol.ValloxData afterStart = vallox.readTables();
            assertEquals(5.0, afterStart.extraTargetTempC(), 0.05);
            assertEquals(48, afterStart.extraExtractFanPct());
            assertEquals(48, afterStart.extraSupplyFanPct());
            assertTrue(afterStart.extraTimerEnabled());

            // Once Vallox already holds 5.0 C / 48% / 48% / timerEnabled=1, next start only sends 4614=25
            Map<Integer, Integer> secondPayload = ValloxService.buildStartCoolingWrites(afterStart);
            assertEquals(Map.of(ValloxProtocol.A_CYC_EXTRA_TIMER, 25), secondPayload);

            // Tick 1 minute -> 24min (conditions still met -> offers +15)
            vallox.tickMinute();
            svc.pollQuietly();
            assertEquals("Cooling 24min | +15", svc.evaluateCooling().buttonLabel());

            // Clicking startCooling while RUNNING does nothing (stays at 24min, does not reset to 25min)
            ValloxService.CoolingStatus duplicateClick = svc.startCooling();
            assertEquals(ValloxService.STATE_RUNNING, duplicateClick.state());
            assertEquals(24, duplicateClick.remainingMinutes());

            // Room temperature dropping below setpoint + 1.0 °C while RUNNING does NOT stop Cooling,
            // but disables extending and hides " | +15"
            states.get(GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP).update(20.5, "1.1.12", "BAOS_REST");
            svc.pollQuietly();
            ValloxService.CoolingStatus cooled = svc.evaluateCooling();
            assertEquals(ValloxService.STATE_RUNNING, cooled.state());
            assertEquals(24, cooled.remainingMinutes());
            assertFalse(cooled.canExtend());
            assertEquals(0, cooled.extendMinutes());
            assertEquals("Cooling 24min", cooled.buttonLabel());

            // Count down all the way to 1min, then 0 -> exits RUNNING into DISABLED (since Elutuba temp is 20.5)
            for (int i = 0; i < 23; i++) {
                vallox.tickMinute();
            }
            svc.pollQuietly();
            assertEquals(ValloxService.STATE_RUNNING, svc.evaluateCooling().state());
            assertEquals("Cooling 1min", svc.evaluateCooling().buttonLabel());

            vallox.tickMinute();
            svc.pollQuietly();
            assertEquals(ValloxService.STATE_DISABLED, svc.evaluateCooling().state());
            assertEquals("Cooling 25min", svc.evaluateCooling().buttonLabel());
        }
    }

    @Test
    void extendsActiveCoolingBy15UpTo59SkippingBypassCheckAndBlocksWhenConditionsFail() throws Exception {
        Map<String, GaValueState> states = ValloxTestSupport.newStates();
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        vallox.setBaseProfileHome(false); // Previous profile is Away
        try (ValloxService svc = new ValloxService(vallox, states, Map.of(), () -> {})) {
            svc.pollQuietly();
            ValloxTestSupport.setAllRoomsEligibleForCooling(states);

            // Cannot extend when not running
            assertThrows(IllegalArgumentException.class, svc::extendCooling);

            // Start cooling (25 min) -> Vallox is now in CELL_BYPASS, but extend skips bypass check!
            ValloxService.CoolingStatus started = svc.startCooling();
            assertTrue(vallox.readTables().isBypass());
            assertTrue(started.canExtend());
            assertEquals(15, started.extendMinutes());
            assertEquals("Cooling 25min | +15", started.buttonLabel());

            // Tick 1 min -> 24 min -> extend adds +15 -> 39 min
            vallox.tickMinute();
            svc.pollQuietly();
            assertEquals("Cooling 24min | +15", svc.evaluateCooling().buttonLabel());

            ValloxService.CoolingStatus ext1 = svc.extendCooling();
            assertEquals(39, ext1.remainingMinutes());
            assertEquals(39, vallox.readTables().extraTimerMinutes());
            assertTrue(ext1.canExtend());
            assertEquals(15, ext1.extendMinutes());
            assertEquals("Cooling 39min | +15", ext1.buttonLabel());

            // Extend again -> 54 min -> only +5 remains before 59 max
            ValloxService.CoolingStatus ext2 = svc.extendCooling();
            assertEquals(54, ext2.remainingMinutes());
            assertTrue(ext2.canExtend());
            assertEquals(5, ext2.extendMinutes());
            assertEquals("Cooling 54min | +5", ext2.buttonLabel());

            // Tick 1 min -> 53 min -> offers diff +6 -> pressing goes to 59 min
            vallox.tickMinute();
            svc.pollQuietly();
            ValloxService.CoolingStatus at53 = svc.evaluateCooling();
            assertEquals(53, at53.remainingMinutes());
            assertTrue(at53.canExtend());
            assertEquals(6, at53.extendMinutes());
            assertEquals("Cooling 53min | +6", at53.buttonLabel());

            ValloxService.CoolingStatus at59 = svc.extendCooling();
            assertEquals(59, at59.remainingMinutes());
            assertEquals(59, vallox.readTables().extraTimerMinutes());
            assertFalse(at59.canExtend());
            assertEquals(0, at59.extendMinutes());
            assertEquals("Cooling 59min", at59.buttonLabel());

            // Already at max 59 -> cannot extend further
            assertThrows(IllegalArgumentException.class, svc::extendCooling);
            assertEquals(59, vallox.readTables().extraTimerMinutes());

            // Tick down to 40 min, then fail room temp / outdoor temp / missing floor sensor conditions
            for (int i = 0; i < 19; i++) {
                vallox.tickMinute();
            }
            svc.pollQuietly();
            assertEquals("Cooling 40min | +15", svc.evaluateCooling().buttonLabel());

            // (a) Room temp drops below setpoint + 1.0 -> cannot extend, hides " | +15"
            states.get(GroupAddressRegistry.GA_MAGAMISTUBA_AIR_TEMP).update(20.5, "1.1.13", "BAOS_REST");
            ValloxService.CoolingStatus roomTooCool = svc.evaluateCooling();
            assertFalse(roomTooCool.canExtend());
            assertEquals(0, roomTooCool.extendMinutes());
            assertEquals("Cooling 40min", roomTooCool.buttonLabel());
            assertThrows(IllegalArgumentException.class, svc::extendCooling);
            states.get(GroupAddressRegistry.GA_MAGAMISTUBA_AIR_TEMP).update(21.0, "1.1.13", "BAOS_REST");

            // (b) Outdoor frost guard (< 1.5 °C) -> cannot extend
            vallox.setOutdoorAirTempC(1.4);
            svc.pollQuietly();
            assertFalse(svc.evaluateCooling().canExtend());
            assertEquals("Cooling 40min", svc.evaluateCooling().buttonLabel());
            assertThrows(IllegalArgumentException.class, svc::extendCooling);
            vallox.setOutdoorAirTempC(11.5);
            svc.pollQuietly();

            // (c) Missing Bathroom floor temp -> cannot extend
            states.put(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP, new GaValueState());
            assertFalse(svc.evaluateCooling().canExtend());
            assertEquals("Cooling 40min", svc.evaluateCooling().buttonLabel());
            assertThrows(IllegalArgumentException.class, svc::extendCooling);
            states.get(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP).update(23.0, "1.1.1", "KNX_BUS");

            // Conditions restored (still in CELL_BYPASS) -> extendable again -> 40 + 15 = 55 min
            assertEquals("Cooling 40min | +15", svc.evaluateCooling().buttonLabel());
            ValloxService.CoolingStatus ext3 = svc.extendCooling();
            assertEquals(55, ext3.remainingMinutes());
            assertEquals("Cooling 55min | +4", ext3.buttonLabel());

            // Safety stop still restores the original Away profile preserved before startCooling/extendCooling
            states.get(GroupAddressRegistry.GA_ELUTUBA_HEATING).update(true, "1.1.12", "KNX_BUS");
            assertTrue(svc.enforceSafetyStopIfHeating());
            assertEquals(0, vallox.readTables().extraTimerMinutes());
            assertEquals(ValloxProtocol.STATE_AWAY, vallox.readTables().state());
        }
    }

    @Test
    void stopsCoolingAndRestoresPreviousProfileWhenHeatingStartsOrUserChangesVentilation() throws Exception {
        Path stateFile = Files.createTempFile("cooling-ctrl-test-", ".json");
        try {
            Files.deleteIfExists(stateFile);
            AppConfig liveCfg = new AppConfig(
                    "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"), stateFile,
                    "127.0.0.1", 0, 300, "127.0.0.1", 80, 60, false
            );
            DemoValloxClient vallox = new DemoValloxClient("127.0.0.1", 80);
            vallox.setBaseProfileHome(false); // Previous Vallox profile is Away (1)

            try (SseHub sse = new SseHub();
                 ApartmentController ctrl = ApartmentController.builder(liveCfg, sse).valloxClient(vallox).build()) {

                PhysicalAddress pa = PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x01);
                // Populate room states via KNX frames so Cooling is ENABLED while Ventilation was Away
                ctrl.onKnxFrame(new CemiFrame(CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse("5/0/3"),
                        CemiFrame.APCI_GROUP_WRITE, 0, new byte[0]));
                for (String hGa : List.of("5/1/8", "5/2/0", "5/3/0")) {
                    ctrl.onKnxFrame(new CemiFrame(CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse(hGa),
                            CemiFrame.APCI_GROUP_WRITE, 0, new byte[0]));
                }
                for (var entry : Map.of(
                        "5/1/7", 21.0, "5/1/9", 23.0, "5/1/6", 22.5,
                        "5/2/2", 20.0, "5/2/1", 21.5,
                        "5/3/2", 19.0, "5/3/1", 20.5).entrySet()) {
                    ctrl.onKnxFrame(new CemiFrame(CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse(entry.getKey()),
                            CemiFrame.APCI_GROUP_WRITE, 0, DptCodec.encodeDpt9(entry.getValue())));
                }
                ctrl.valloxService().pollQuietly();

                // 1. Start Cooling (previous profile was Away)
                ValloxService.CoolingStatus running = ctrl.valloxService().startCooling();
                assertEquals("RUNNING", running.state());
                assertEquals(25, vallox.readTables().extraTimerMinutes());

                // 2. Living room enters Heating mode (5/2/0 = 1) -> Cooling stops & restores Vallox to Away!
                ctrl.onKnxFrame(new CemiFrame(CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse("5/2/0"),
                        CemiFrame.APCI_GROUP_WRITE, 1, new byte[0]));
                assertEquals(0, vallox.readTables().extraTimerMinutes());
                assertEquals(ValloxProtocol.STATE_AWAY, vallox.readTables().state());
                assertEquals("DISABLED", ctrl.valloxService().evaluateCooling().state());

                // 3. Living room stops heating -> start Cooling again, then user switches Ventilation to Home
                ctrl.onKnxFrame(new CemiFrame(CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse("5/2/0"),
                        CemiFrame.APCI_GROUP_WRITE, 0, new byte[0]));
                ctrl.valloxService().startCooling();
                assertEquals(25, vallox.readTables().extraTimerMinutes());

                // Simulate user/bus switching Ventilation 5/0/3 to Home -> cancels extra_timer & sets Home
                ctrl.onKnxFrame(new CemiFrame(CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse("5/0/3"),
                        CemiFrame.APCI_GROUP_WRITE, 1, new byte[0]));
                assertEquals(0, vallox.readTables().extraTimerMinutes());
                assertEquals(ValloxProtocol.STATE_HOME, vallox.readTables().state());
                assertEquals("ENABLED", ctrl.valloxService().evaluateCooling().state());

                // Verify Vallox post-heater state (A_CYC_IO_HEATER) propagates into snapshot apartment.ventilationHeating
                assertEquals(Boolean.FALSE, Json.asObject(ctrl.snapshot().get("apartment")).get("ventilationHeating"));
                vallox.setIoHeater(1);
                ctrl.valloxService().pollQuietly();
                assertEquals(Boolean.TRUE, Json.asObject(ctrl.snapshot().get("apartment")).get("ventilationHeating"));
                assertEquals(Boolean.TRUE, Json.asObject(Json.asObject(ctrl.snapshot().get("connections")).get("vallox")).get("heaterOn"));
                vallox.setIoHeater(0);
                ctrl.valloxService().pollQuietly();
                assertEquals(Boolean.FALSE, Json.asObject(ctrl.snapshot().get("apartment")).get("ventilationHeating"));

                // Verify Vallox WebSocket event log captured RX polls, TX cooling start, safety stop, and user cancel
                List<Object> vxEvents = Json.asList(ctrl.snapshot().get("valloxEvents"));
                assertNotNull(vxEvents);
                assertTrue(vxEvents.size() >= 6, "Expected poll + write events in valloxEvents");
                assertTrue(vxEvents.stream().map(Json::asObject)
                        .anyMatch(e -> "TX".equals(e.get("kind")) && Json.asString(e.get("summary")).contains("4614=25")));
                assertTrue(vxEvents.stream().map(Json::asObject)
                        .anyMatch(e -> "TX".equals(e.get("kind")) && Json.asString(e.get("details")).contains("Safety stop")));
                assertTrue(vxEvents.stream().map(Json::asObject)
                        .anyMatch(e -> "RX".equals(e.get("kind")) && "READ_TABLES".equals(e.get("command"))));
            }
        } finally {
            Files.deleteIfExists(stateFile);
            Files.deleteIfExists(stateFile.resolveSibling(stateFile.getFileName() + ".tmp"));
        }
    }

    @Test
    void enforcesSafetyStopWhenHeatingStartsMidCoolingActivationOrExternalPoll() throws Exception {
        Map<String, GaValueState> states = ValloxTestSupport.newStates();
        DemoValloxClient delegate = new DemoValloxClient("192.168.0.193", 80);
        delegate.setBaseProfileHome(false); // Previous profile is Away

        AtomicReference<CountDownLatch> writeEnteredRef = new AtomicReference<>();
        AtomicReference<CountDownLatch> releaseWriteRef = new AtomicReference<>();
        AtomicReference<CountDownLatch> readEnteredRef = new AtomicReference<>();
        AtomicReference<CountDownLatch> releaseReadRef = new AtomicReference<>();

        ValloxClient gatedVallox = new ValloxClient() {
            @Override public String host() { return delegate.host(); }
            @Override public int port() { return delegate.port(); }
            @Override public boolean isConnected() { return delegate.isConnected(); }
            @Override public String lastError() { return delegate.lastError(); }

            @Override
            public ValloxProtocol.ValloxData readTables() throws IOException {
                CountDownLatch entered = readEnteredRef.getAndSet(null);
                CountDownLatch release = releaseReadRef.get();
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

        try (ValloxService svc = new ValloxService(gatedVallox, states, Map.of(), () -> {})) {
            svc.pollQuietly();
            ValloxTestSupport.setAllRoomsEligibleForCooling(states);

            // Case 1: Heating turns ON mid-startCooling() write while cached extraTimerMinutes is still 0
            CountDownLatch writeEntered = new CountDownLatch(1);
            CountDownLatch releaseWrite = new CountDownLatch(1);
            writeEnteredRef.set(writeEntered);
            releaseWriteRef.set(releaseWrite);

            AtomicReference<Throwable> startErr = new AtomicReference<>();
            Thread startThread = new Thread(() -> {
                try {
                    svc.startCooling();
                } catch (Throwable t) {
                    startErr.set(t);
                }
            }, "test-cooling-start");
            startThread.start();
            assertTrue(writeEntered.await(3, TimeUnit.SECONDS), "startCooling should hold gateway.lock during write");
            assertFalse(svc.isCoolingActive(), "Cached extraTimerMinutes is still 0 mid-write");

            // Room heating activates while startCooling holds gateway.lock
            states.get(GroupAddressRegistry.GA_ELUTUBA_HEATING).update(true, "1.1.12", "KNX_BUS");
            AtomicBoolean safetyFinished = new AtomicBoolean(false);
            Thread safetyThread = new Thread(() -> {
                svc.enforceSafetyStopIfHeating();
                safetyFinished.set(true);
            }, "test-safety-stop");
            safetyThread.start();

            long waitDeadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (safetyThread.getState() != Thread.State.WAITING && waitDeadlineNs - System.nanoTime() > 0L) {
                Thread.sleep(5L);
            }
            assertEquals(Thread.State.WAITING, safetyThread.getState(),
                    "enforceSafetyStopIfHeating must wait on gateway.lock rather than fast-exiting on stale 0");

            releaseWrite.countDown();
            startThread.join(3000L);
            safetyThread.join(3000L);

            assertNull(startErr.get(), "startCooling threw unexpected error: " + startErr.get());
            assertTrue(safetyFinished.get());
            assertEquals(0, delegate.readTables().extraTimerMinutes(),
                    "Cooling must be stopped when heating activates mid-start");
            assertEquals(ValloxProtocol.STATE_AWAY, delegate.readTables().state(),
                    "Original Away profile must be restored");
            assertEquals(ValloxService.STATE_DISABLED, svc.evaluateCooling().state());

            // Case 2: Heating turns ON mid-pollQuietly() that discovers externally activated Cooling
            states.get(GroupAddressRegistry.GA_ELUTUBA_HEATING).update(false, "1.1.12", "KNX_BUS");
            delegate.writeRegisters(Map.of(ValloxProtocol.A_CYC_EXTRA_TIMER, 20));
            assertFalse(svc.isCoolingActive(), "Cached latestData still shows Cooling inactive before poll");

            CountDownLatch readEntered = new CountDownLatch(1);
            CountDownLatch releaseRead = new CountDownLatch(1);
            readEnteredRef.set(readEntered);
            releaseReadRef.set(releaseRead);

            Thread pollThread = new Thread(svc::pollQuietly, "test-vallox-poll");
            pollThread.start();
            assertTrue(readEntered.await(3, TimeUnit.SECONDS));

            states.get(GroupAddressRegistry.GA_ELUTUBA_HEATING).update(true, "1.1.12", "KNX_BUS");
            Thread safetyThread2 = new Thread(svc::enforceSafetyStopIfHeating, "test-safety-stop-2");
            safetyThread2.start();

            waitDeadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (safetyThread2.getState() != Thread.State.WAITING && waitDeadlineNs - System.nanoTime() > 0L) {
                Thread.sleep(5L);
            }
            assertEquals(Thread.State.WAITING, safetyThread2.getState(),
                    "enforceSafetyStopIfHeating must block on gateway.lock while poll is in flight");

            releaseRead.countDown();
            pollThread.join(3000L);
            safetyThread2.join(3000L);

            assertEquals(0, delegate.readTables().extraTimerMinutes(),
                    "Externally started Cooling must be stopped once poll + safety stop finish");
            assertEquals(ValloxProtocol.STATE_AWAY, delegate.readTables().state());
        }
    }
}
