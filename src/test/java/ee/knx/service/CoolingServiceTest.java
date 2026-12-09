package ee.knx.service;

import ee.knx.config.AppConfig;
import ee.knx.json.Json;
import ee.knx.knx.CemiFrame;
import ee.knx.knx.GroupAddress;
import ee.knx.knx.PhysicalAddress;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.RoomId;
import ee.knx.shelly.DemoSmartPlugClient;
import ee.knx.vallox.DemoValloxClient;
import ee.knx.vallox.ValloxClient;
import ee.knx.vallox.ValloxProtocol;
import ee.knx.web.SseHub;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CoolingServiceTest {

    private static void setAllRoomsEligibleForCooling(Map<String, GaValueState> states) {
        // No room heating
        states.get(GroupAddressRegistry.GA_VANNITUBA_HEATING).update(false, "1.1.1", "KNX_BUS");
        states.get(GroupAddressRegistry.GA_ELUTUBA_HEATING).update(false, "1.1.12", "KNX_BUS");
        states.get(GroupAddressRegistry.GA_MAGAMISTUBA_HEATING).update(false, "1.1.13", "KNX_BUS");

        // All room temps >= setpoint + 1.0 °C (Bathroom checks min(air, floor))
        states.get(GroupAddressRegistry.GA_VANNITUBA_SETPOINT).update(22.0, "1.1.11", "BAOS_REST");
        states.get(GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP).update(23.4, "1.1.11", "BAOS_REST");
        states.get(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP).update(23.0, "1.1.1", "KNX_BUS");

        states.get(GroupAddressRegistry.GA_ELUTUBA_SETPOINT).update(21.0, "1.1.12", "BAOS_REST");
        states.get(GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP).update(22.1, "1.1.12", "BAOS_REST");

        states.get(GroupAddressRegistry.GA_MAGAMISTUBA_SETPOINT).update(20.0, "1.1.13", "BAOS_REST");
        states.get(GroupAddressRegistry.GA_MAGAMISTUBA_AIR_TEMP).update(21.0, "1.1.13", "BAOS_REST");

        states.get(GroupAddressRegistry.GA_VENTILATION).update(true, "1.1.2", "BAOS_REST");
    }

    @Test
    void validatesHeatingLowerBathroomTempBypassAndMissingData() {
        Map<String, GaValueState> states = new java.util.concurrent.ConcurrentHashMap<>();
        for (var spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        try (CoolingService svc = new CoolingService(vallox, states, Map.of(), () -> {})) {

            // (d) Initially missing both Vallox poll and KNX room readings -> DISABLED
            CoolingService.CoolingStatus missingAll = svc.evaluate();
            assertEquals(CoolingService.STATE_DISABLED, missingAll.state());
            assertFalse(missingAll.disabledReasons().isEmpty());

            svc.pollQuietly();
            setAllRoomsEligibleForCooling(states);
            assertEquals(CoolingService.STATE_ENABLED, svc.evaluate().state());

            // (a) Any room in heating mode -> DISABLED
            states.get(GroupAddressRegistry.GA_MAGAMISTUBA_HEATING).update(true, "1.1.13", "KNX_BUS");
            CoolingService.CoolingStatus heatingFail = svc.evaluate();
            assertEquals(CoolingService.STATE_DISABLED, heatingFail.state());
            assertTrue(heatingFail.disabledReasons().stream().anyMatch(r -> r.contains("Magamistuba is in heating mode")));
            states.get(GroupAddressRegistry.GA_MAGAMISTUBA_HEATING).update(false, "1.1.13", "KNX_BUS");

            // (b) Bathroom checks LOWER of airTemp and floorTemp:
            // Setpoint = 22.0 -> needs >= 23.0. Floor = 25.0 (ok), Air = 22.9 (too low) -> DISABLED
            states.get(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP).update(25.0, "1.1.1", "KNX_BUS");
            states.get(GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP).update(22.9, "1.1.11", "BAOS_REST");
            CoolingService.CoolingStatus bathAirLow = svc.evaluate();
            assertEquals(CoolingService.STATE_DISABLED, bathAirLow.state());
            assertTrue(bathAirLow.disabledReasons().stream().anyMatch(r -> r.contains("Vannituba lower temp (22.9 °C)")));

            // Reverse: Air = 24.5 (ok), Floor = 22.8 (too low) -> DISABLED
            states.get(GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP).update(24.5, "1.1.11", "BAOS_REST");
            states.get(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP).update(22.8, "1.1.1", "KNX_BUS");
            CoolingService.CoolingStatus bathFloorLow = svc.evaluate();
            assertEquals(CoolingService.STATE_DISABLED, bathFloorLow.state());
            assertTrue(bathFloorLow.disabledReasons().stream().anyMatch(r -> r.contains("Vannituba lower temp (22.8 °C)")));

            // Restore Bathroom floor to 23.0 -> ENABLED again
            states.get(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP).update(23.0, "1.1.1", "KNX_BUS");
            assertEquals(CoolingService.STATE_ENABLED, svc.evaluate().state());

            // (c) Vallox already in bypass mode -> DISABLED
            vallox.setCellState(ValloxProtocol.CELL_BYPASS);
            svc.pollQuietly();
            CoolingService.CoolingStatus bypassFail = svc.evaluate();
            assertEquals(CoolingService.STATE_DISABLED, bypassFail.state());
            assertTrue(bypassFail.disabledReasons().stream().anyMatch(r -> r.contains("bypass")));

            // Frost guard: outdoor temp < 1.5 °C -> DISABLED; exactly 1.5 °C -> ENABLED
            vallox.setCellState(ValloxProtocol.CELL_HEAT_RECOVERY);
            vallox.setOutdoorAirTempC(1.4);
            svc.pollQuietly();
            CoolingService.CoolingStatus outdoorTooCold = svc.evaluate();
            assertEquals(CoolingService.STATE_DISABLED, outdoorTooCold.state());
            assertTrue(outdoorTooCold.disabledReasons().stream().anyMatch(r -> r.contains("Outdoor temp (1.4 °C)")));
            assertThrows(IllegalArgumentException.class, svc::startCooling);

            vallox.setOutdoorAirTempC(1.5);
            svc.pollQuietly();
            assertEquals(CoolingService.STATE_ENABLED, svc.evaluate().state());

            // (d) Missing Bathroom floor temp -> DISABLED
            vallox.setOutdoorAirTempC(11.5);
            svc.pollQuietly();
            states.put(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP, new GaValueState());
            CoolingService.CoolingStatus missingFloor = svc.evaluate();
            assertEquals(CoolingService.STATE_DISABLED, missingFloor.state());
            assertTrue(missingFloor.disabledReasons().stream().anyMatch(r -> r.contains("floor temperature is missing")));
        }
    }

    @Test
    void countsDownKeepsRunningWhenTempDropsAndNoOpsOnDuplicateClick() throws Exception {
        Map<String, GaValueState> states = new java.util.concurrent.ConcurrentHashMap<>();
        for (var spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        try (CoolingService svc = new CoolingService(vallox, states, Map.of(), () -> {})) {
            svc.pollQuietly();
            setAllRoomsEligibleForCooling(states);

            // Start cooling -> 25min, sets target temp 5.0 C (27815), extract 48%, supply 48%
            CoolingService.CoolingStatus started = svc.startCooling();
            assertEquals(CoolingService.STATE_RUNNING, started.state());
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
            Map<Integer, Integer> secondPayload = CoolingService.buildStartCoolingWrites(afterStart);
            assertEquals(Map.of(ValloxProtocol.A_CYC_EXTRA_TIMER, 25), secondPayload);

            // Tick 1 minute -> 24min (conditions still met -> offers +15)
            vallox.tickMinute();
            svc.pollQuietly();
            assertEquals("Cooling 24min | +15", svc.evaluate().buttonLabel());

            // Clicking startCooling while RUNNING does nothing (stays at 24min, does not reset to 25min)
            CoolingService.CoolingStatus duplicateClick = svc.startCooling();
            assertEquals(CoolingService.STATE_RUNNING, duplicateClick.state());
            assertEquals(24, duplicateClick.remainingMinutes());

            // Room temperature dropping below setpoint + 1.0 °C while RUNNING does NOT stop Cooling,
            // but disables extending and hides " | +15"
            states.get(GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP).update(20.5, "1.1.12", "BAOS_REST");
            svc.pollQuietly();
            CoolingService.CoolingStatus cooled = svc.evaluate();
            assertEquals(CoolingService.STATE_RUNNING, cooled.state());
            assertEquals(24, cooled.remainingMinutes());
            assertFalse(cooled.canExtend());
            assertEquals(0, cooled.extendMinutes());
            assertEquals("Cooling 24min", cooled.buttonLabel());

            // Count down all the way to 1min, then 0 -> exits RUNNING into DISABLED (since Elutuba temp is 20.5)
            for (int i = 0; i < 23; i++) {
                vallox.tickMinute();
            }
            svc.pollQuietly();
            assertEquals(CoolingService.STATE_RUNNING, svc.evaluate().state());
            assertEquals("Cooling 1min", svc.evaluate().buttonLabel());

            vallox.tickMinute();
            svc.pollQuietly();
            assertEquals(CoolingService.STATE_DISABLED, svc.evaluate().state());
            assertEquals("Cooling 25min", svc.evaluate().buttonLabel());
        }
    }

    @Test
    void extendsActiveCoolingBy15UpTo59SkippingBypassCheckAndBlocksWhenConditionsFail() throws Exception {
        Map<String, GaValueState> states = new java.util.concurrent.ConcurrentHashMap<>();
        for (var spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        vallox.setBaseProfileHome(false); // Previous profile is Away
        try (CoolingService svc = new CoolingService(vallox, states, Map.of(), () -> {})) {
            svc.pollQuietly();
            setAllRoomsEligibleForCooling(states);

            // Cannot extend when not running
            assertThrows(IllegalArgumentException.class, svc::extendCooling);

            // Start cooling (25 min) -> Vallox is now in CELL_BYPASS, but extend skips bypass check!
            CoolingService.CoolingStatus started = svc.startCooling();
            assertTrue(vallox.readTables().isBypass());
            assertTrue(started.canExtend());
            assertEquals(15, started.extendMinutes());
            assertEquals("Cooling 25min | +15", started.buttonLabel());

            // Tick 1 min -> 24 min -> extend adds +15 -> 39 min
            vallox.tickMinute();
            svc.pollQuietly();
            assertEquals("Cooling 24min | +15", svc.evaluate().buttonLabel());

            CoolingService.CoolingStatus ext1 = svc.extendCooling();
            assertEquals(39, ext1.remainingMinutes());
            assertEquals(39, vallox.readTables().extraTimerMinutes());
            assertTrue(ext1.canExtend());
            assertEquals(15, ext1.extendMinutes());
            assertEquals("Cooling 39min | +15", ext1.buttonLabel());

            // Extend again -> 54 min -> only +5 remains before 59 max
            CoolingService.CoolingStatus ext2 = svc.extendCooling();
            assertEquals(54, ext2.remainingMinutes());
            assertTrue(ext2.canExtend());
            assertEquals(5, ext2.extendMinutes());
            assertEquals("Cooling 54min | +5", ext2.buttonLabel());

            // Tick 1 min -> 53 min -> offers diff +6 -> pressing goes to 59 min
            vallox.tickMinute();
            svc.pollQuietly();
            CoolingService.CoolingStatus at53 = svc.evaluate();
            assertEquals(53, at53.remainingMinutes());
            assertTrue(at53.canExtend());
            assertEquals(6, at53.extendMinutes());
            assertEquals("Cooling 53min | +6", at53.buttonLabel());

            CoolingService.CoolingStatus at59 = svc.extendCooling();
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
            assertEquals("Cooling 40min | +15", svc.evaluate().buttonLabel());

            // (a) Room temp drops below setpoint + 1.0 -> cannot extend, hides " | +15"
            states.get(GroupAddressRegistry.GA_MAGAMISTUBA_AIR_TEMP).update(20.5, "1.1.13", "BAOS_REST");
            CoolingService.CoolingStatus roomTooCool = svc.evaluate();
            assertFalse(roomTooCool.canExtend());
            assertEquals(0, roomTooCool.extendMinutes());
            assertEquals("Cooling 40min", roomTooCool.buttonLabel());
            assertThrows(IllegalArgumentException.class, svc::extendCooling);
            states.get(GroupAddressRegistry.GA_MAGAMISTUBA_AIR_TEMP).update(21.0, "1.1.13", "BAOS_REST");

            // (b) Outdoor frost guard (< 1.5 °C) -> cannot extend
            vallox.setOutdoorAirTempC(1.4);
            svc.pollQuietly();
            assertFalse(svc.evaluate().canExtend());
            assertEquals("Cooling 40min", svc.evaluate().buttonLabel());
            assertThrows(IllegalArgumentException.class, svc::extendCooling);
            vallox.setOutdoorAirTempC(11.5);
            svc.pollQuietly();

            // (c) Missing Bathroom floor temp -> cannot extend
            states.put(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP, new GaValueState());
            assertFalse(svc.evaluate().canExtend());
            assertEquals("Cooling 40min", svc.evaluate().buttonLabel());
            assertThrows(IllegalArgumentException.class, svc::extendCooling);
            states.get(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP).update(23.0, "1.1.1", "KNX_BUS");

            // Conditions restored (still in CELL_BYPASS) -> extendable again -> 40 + 15 = 55 min
            assertEquals("Cooling 40min | +15", svc.evaluate().buttonLabel());
            CoolingService.CoolingStatus ext3 = svc.extendCooling();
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
                 ApartmentController ctrl = new ApartmentController(liveCfg, sse, vallox)) {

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
                            CemiFrame.APCI_GROUP_WRITE, 0, ee.knx.knx.DptCodec.encodeDpt9(entry.getValue())));
                }
                ctrl.coolingService().pollQuietly();

                // 1. Start Cooling (previous profile was Away)
                CoolingService.CoolingStatus running = ctrl.startVentilationCooling();
                assertEquals("RUNNING", running.state());
                assertEquals(25, vallox.readTables().extraTimerMinutes());

                // 2. Living room enters Heating mode (5/2/0 = 1) -> Cooling stops & restores Vallox to Away!
                ctrl.onKnxFrame(new CemiFrame(CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse("5/2/0"),
                        CemiFrame.APCI_GROUP_WRITE, 1, new byte[0]));
                assertEquals(0, vallox.readTables().extraTimerMinutes());
                assertEquals(ValloxProtocol.STATE_AWAY, vallox.readTables().state());
                assertEquals("DISABLED", ctrl.coolingService().evaluate().state());

                // 3. Living room stops heating -> start Cooling again, then user switches Ventilation to Home
                ctrl.onKnxFrame(new CemiFrame(CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse("5/2/0"),
                        CemiFrame.APCI_GROUP_WRITE, 0, new byte[0]));
                ctrl.startVentilationCooling();
                assertEquals(25, vallox.readTables().extraTimerMinutes());

                // Simulate user/bus switching Ventilation 5/0/3 to Home -> cancels extra_timer & sets Home
                ctrl.onKnxFrame(new CemiFrame(CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse("5/0/3"),
                        CemiFrame.APCI_GROUP_WRITE, 1, new byte[0]));
                assertEquals(0, vallox.readTables().extraTimerMinutes());
                assertEquals(ValloxProtocol.STATE_HOME, vallox.readTables().state());
                assertEquals("ENABLED", ctrl.coolingService().evaluate().state());

                // Verify Vallox post-heater state (A_CYC_IO_HEATER) propagates into snapshot apartment.ventilationHeating
                assertEquals(Boolean.FALSE, Json.asObject(ctrl.snapshot().get("apartment")).get("ventilationHeating"));
                vallox.setIoHeater(1);
                ctrl.coolingService().pollQuietly();
                assertEquals(Boolean.TRUE, Json.asObject(ctrl.snapshot().get("apartment")).get("ventilationHeating"));
                assertEquals(Boolean.TRUE, Json.asObject(Json.asObject(ctrl.snapshot().get("connections")).get("vallox")).get("heaterOn"));
                vallox.setIoHeater(0);
                ctrl.coolingService().pollQuietly();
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
    void supportsFireplaceModeIndependentlyOfHeatingAndCancelsOnHomeOrAway() throws Exception {
        Map<String, GaValueState> states = new java.util.concurrent.ConcurrentHashMap<>();
        for (var spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }
        // Cold winter + room heating: Cooling is DISABLED, but Fireplace MUST still be ENABLED
        states.get(GroupAddressRegistry.GA_ELUTUBA_HEATING).update(true, "1.1.12", "KNX_BUS");
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        vallox.setOutdoorAirTempC(-5.0);
        try (CoolingService svc = new CoolingService(vallox, states, Map.of(), () -> {})) {

            // Before first poll -> DISABLED
            assertEquals(CoolingService.STATE_DISABLED, svc.evaluateFireplace().state());

            svc.pollQuietly();
            assertEquals(CoolingService.STATE_DISABLED, svc.evaluate().state());
            CoolingService.FireplaceStatus ready = svc.evaluateFireplace();
            assertEquals(CoolingService.STATE_ENABLED, ready.state());
            assertEquals("Fireplace", ready.buttonLabel());

            // Start Fireplace -> 15 min countdown
            CoolingService.FireplaceStatus started = svc.startFireplace();
            assertEquals(CoolingService.STATE_RUNNING, started.state());
            assertEquals(15, started.remainingMinutes());
            assertEquals("Fireplace 15min", started.buttonLabel());
            assertEquals(15, vallox.readTables().fireplaceTimerMinutes());

            // Tick 1 min -> 14 min; duplicate click while running does not reset; room heating does NOT stop Fireplace
            vallox.tickMinute();
            svc.pollQuietly();
            assertEquals("Fireplace 14min", svc.evaluateFireplace().buttonLabel());
            assertEquals(14, svc.startFireplace().remainingMinutes());
            svc.enforceSafetyStopIfHeating();
            assertEquals(14, vallox.readTables().fireplaceTimerMinutes());

            // Switching Ventilation to Away stops Fireplace and sets Away profile
            svc.onVentilationProfileSelected(false);
            assertEquals(0, vallox.readTables().fireplaceTimerMinutes());
            assertEquals(ValloxProtocol.STATE_AWAY, vallox.readTables().state());
            assertEquals(CoolingService.STATE_ENABLED, svc.evaluateFireplace().state());

            // Starting Fireplace while Cooling is running stops Cooling (4614=0) and activates Fireplace (4613=15)
            vallox.setOutdoorAirTempC(11.5);
            setAllRoomsEligibleForCooling(states);
            svc.pollQuietly();
            svc.startCooling();
            assertEquals(25, vallox.readTables().extraTimerMinutes());
            svc.startFireplace();
            assertEquals(0, vallox.readTables().extraTimerMinutes());
            assertEquals(15, vallox.readTables().fireplaceTimerMinutes());
        }
    }

    @Test
    void apiFireplaceRuns59MinPollsSmartPlugRenewsOver100WAndExitsWhenUnder100W() throws Exception {
        Map<String, GaValueState> states = new java.util.concurrent.ConcurrentHashMap<>();
        for (var spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        vallox.setBaseProfileHome(false); // Previous profile is Away
        DemoSmartPlugClient plug = new DemoSmartPlugClient("http://192.168.0.190");
        plug.setPowerWatts(142.5);

        try (CoolingService svc = new CoolingService(vallox, plug, states, Map.of(), () -> {})) {
            svc.pollQuietly();

            // 1. Turning ON via API starts Fireplace for 59 minutes and enables 1-minute smart-plug polling
            CoolingService.FireplaceStatus started = svc.startFireplaceFromApi();
            assertEquals(CoolingService.STATE_RUNNING, started.state());
            assertEquals(59, started.remainingMinutes());
            assertEquals("Fireplace 59min", started.buttonLabel());
            assertTrue(started.isActive());
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());
            assertEquals(59, vallox.readTables().fireplaceTimerMinutes());

            // 2. Poll while > 100W and timer > 1 min -> stays in Fireplace mode without resetting timer
            vallox.tickMinute(); // 58 min left
            svc.pollSmartPlugForFireplace();
            assertEquals(58, vallox.readTables().fireplaceTimerMinutes());
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());
            assertEquals(142.5, svc.lastPlugWatts(), 0.01);

            // 3. Countdown reaches renewal threshold (<= 3 min) with plug > 100W -> renews to 59 min!
            for (int i = 0; i < 55; i++) {
                vallox.tickMinute();
            }
            assertEquals(3, vallox.readTables().fireplaceTimerMinutes());
            plug.setPowerWatts(105.0);
            svc.pollSmartPlugForFireplace();
            // Seamlessly renews to 59 minutes with drift/retry margin before reaching 0
            assertEquals(59, vallox.readTables().fireplaceTimerMinutes());
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());

            // 3b. If Fireplace timer hits 0 on Vallox while Shelly still reports > 100W -> turns Fireplace back ON!
            vallox.writeRegisters(Map.of(ValloxProtocol.A_CYC_FIREPLACE_TIMER, 0));
            assertEquals(0, vallox.readTables().fireplaceTimerMinutes());
            svc.pollSmartPlugForFireplace();
            assertEquals(59, vallox.readTables().fireplaceTimerMinutes());
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());

            // 4. Plug drops to <= 100W (e.g. 100.0W boundary) -> exits Fireplace and restores previous Away profile
            plug.setPowerWatts(100.0);
            svc.pollSmartPlugForFireplace();
            assertEquals(0, vallox.readTables().fireplaceTimerMinutes());
            assertEquals(ValloxProtocol.STATE_AWAY, vallox.readTables().state());
            assertFalse(svc.isFireplaceActive());
            assertFalse(svc.isPlugPollingActive());

            // 5. Explicit API OFF while running also stops Fireplace and restores previous Home profile
            vallox.setBaseProfileHome(true);
            svc.pollQuietly();
            plug.setPowerWatts(180.0);
            svc.startFireplaceFromApi();
            assertEquals(59, vallox.readTables().fireplaceTimerMinutes());
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());

            CoolingService.FireplaceStatus stopped = svc.stopFireplaceFromApi();
            assertEquals(CoolingService.STATE_ENABLED, stopped.state());
            assertFalse(stopped.isActive());
            assertFalse(svc.isFireplaceActive());
            assertFalse(svc.isPlugPollingActive());
            assertEquals(0, vallox.readTables().fireplaceTimerMinutes());
            assertEquals(ValloxProtocol.STATE_HOME, vallox.readTables().state());

            // 6. Unreachable smart plug: 1 failure stays active, a success resets counter, 2 consecutive failures exit Fireplace
            vallox.setBaseProfileHome(false);
            svc.pollQuietly();
            plug.setPowerWatts(160.0);
            svc.startFireplaceFromApi();
            assertEquals(59, vallox.readTables().fireplaceTimerMinutes());

            // 1st failure -> stays in Fireplace mode
            plug.setError(new java.io.IOException("Connection timed out"));
            svc.pollSmartPlugForFireplace();
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());
            assertEquals(59, vallox.readTables().fireplaceTimerMinutes());

            // Successful poll resets consecutive failure counter
            plug.setPowerWatts(155.0);
            svc.pollSmartPlugForFireplace();
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());
            assertNull(svc.lastPlugError());

            // Now 2 consecutive failures -> exits Fireplace and restores Away profile
            plug.setError(new java.io.IOException("No route to host"));
            svc.pollSmartPlugForFireplace(); // failure 1/2
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());
            assertEquals(59, vallox.readTables().fireplaceTimerMinutes());

            svc.pollSmartPlugForFireplace(); // failure 2/2 -> exit!
            assertFalse(svc.isFireplaceActive());
            assertFalse(svc.isPlugPollingActive());
            assertEquals(0, vallox.readTables().fireplaceTimerMinutes());
            assertEquals(ValloxProtocol.STATE_AWAY, vallox.readTables().state());
        }
    }

    @Test
    void generalFireplacePlugPollingTurnsOffAccidentalAppOrValloxFireplaceAfterFirstPoll() throws Exception {
        Map<String, GaValueState> states = new java.util.concurrent.ConcurrentHashMap<>();
        for (var spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        vallox.setBaseProfileHome(false); // Previous profile is Away
        DemoSmartPlugClient plug = new DemoSmartPlugClient("http://192.168.0.190");
        plug.setPowerWatts(2.5); // Appliance is OFF (<= 100W)

        try (CoolingService svc = new CoolingService(vallox, plug, states, Map.of(), () -> {})) {
            svc.pollQuietly();
            assertFalse(svc.isFireplaceActive());
            assertFalse(svc.isPlugPollingActive());

            // Case 1: Accidental Fireplace click from App Web UI -> starts 1-minute plug polling,
            // and exits Fireplace on the very first poll (<= 100W), restoring Away
            CoolingService.FireplaceStatus uiStarted = svc.startFireplace();
            assertEquals(CoolingService.STATE_RUNNING, uiStarted.state());
            assertEquals(15, uiStarted.remainingMinutes());
            assertTrue(uiStarted.isActive());
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());

            svc.pollSmartPlugForFireplace();
            assertFalse(svc.isFireplaceActive());
            assertFalse(svc.isPlugPollingActive());
            assertEquals(0, vallox.readTables().fireplaceTimerMinutes());
            assertEquals(ValloxProtocol.STATE_AWAY, vallox.readTables().state());

            // Case 2: Accidental Fireplace activation on Vallox controller / MyVallox Web UI ->
            // pollQuietly() detects active Fireplace, starts 1-minute plug polling, and first poll turns it off
            vallox.setBaseProfileHome(true); // Previous profile is Home
            svc.pollQuietly();
            vallox.writeRegisters(Map.of(ValloxProtocol.A_CYC_FIREPLACE_TIMER, 15));
            svc.pollQuietly();
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());
            assertEquals(15, vallox.readTables().fireplaceTimerMinutes());

            svc.pollSmartPlugForFireplace();
            assertFalse(svc.isFireplaceActive());
            assertFalse(svc.isPlugPollingActive());
            assertEquals(0, vallox.readTables().fireplaceTimerMinutes());
            assertEquals(ValloxProtocol.STATE_HOME, vallox.readTables().state());

            // Case 3: External Vallox activation while appliance IS running (> 100W) -> stays in Fireplace mode
            plug.setPowerWatts(145.0);
            vallox.writeRegisters(Map.of(ValloxProtocol.A_CYC_FIREPLACE_TIMER, 15));
            svc.pollQuietly();
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());

            svc.pollSmartPlugForFireplace();
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());
            assertEquals(15, vallox.readTables().fireplaceTimerMinutes());
        }
    }

    @Test
    void updatesValloxModeSettingsPreservingCustomCoolingProfileOnStart() throws Exception {
        Map<String, GaValueState> states = new java.util.concurrent.ConcurrentHashMap<>();
        for (var spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        try (CoolingService svc = new CoolingService(vallox, states, Map.of(), () -> {})) {
            svc.pollQuietly();
            setAllRoomsEligibleForCooling(states);

            // Home & Away modes
            ValloxProtocol.ValloxData afterHome = svc.updateModeSettings("home", 55, null, null, 17.0);
            assertEquals(55, afterHome.homeSpeedPct());
            assertEquals(17.0, afterHome.homeTargetTempC(), 0.05);

            ValloxProtocol.ValloxData afterAway = svc.updateModeSettings("away", 20, null, null, 16.0);
            assertEquals(20, afterAway.awaySpeedPct());
            assertEquals(16.0, afterAway.awayTargetTempC(), 0.05);

            // Cooling profile (merged fan speed updates both extract 20494 and supply 20495)
            ValloxProtocol.ValloxData afterCool = svc.updateModeSettings("cooling", 60, null, null, 8.0);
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

            // Fireplace mode (allows 0..100% fans)
            ValloxProtocol.ValloxData afterFp = svc.updateModeSettings("fireplace", null, 0, 80, null);
            assertEquals(0, afterFp.fireplaceExtractFanPct());
            assertEquals(80, afterFp.fireplaceSupplyFanPct());

            // Validation errors
            assertThrows(IllegalArgumentException.class, () -> svc.updateModeSettings("bogus", 50, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> svc.updateModeSettings("home", 5, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> svc.updateModeSettings("cooling", 101, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> svc.updateModeSettings("away", null, null, null, 19.0));
        }
    }

    @Test
    void serializesPollWithStartCoolingAndBroadcastsExternalProfileSpeedChanges() throws Exception {
        Map<String, GaValueState> states = new java.util.concurrent.ConcurrentHashMap<>();
        for (var spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }
        setAllRoomsEligibleForCooling(states);

        DemoValloxClient delegate = new DemoValloxClient("192.168.0.193", 80);
        java.util.concurrent.CountDownLatch pollStarted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowPollFinish = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean delayNextRead = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicInteger stateChangeCount = new java.util.concurrent.atomic.AtomicInteger(0);

        ee.knx.vallox.ValloxClient slowVallox = new ee.knx.vallox.ValloxClient() {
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
                        allowPollFinish.await(3, java.util.concurrent.TimeUnit.SECONDS);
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

        try (CoolingService svc = new CoolingService(slowVallox, states, Map.of(), stateChangeCount::incrementAndGet)) {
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
            assertTrue(pollStarted.await(2, java.util.concurrent.TimeUnit.SECONDS));

            java.util.concurrent.atomic.AtomicReference<Throwable> startErr = new java.util.concurrent.atomic.AtomicReference<>();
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
            assertTrue(svc.isRunning(), "Slow poll must never overwrite post-write RUNNING cooling state");
            assertEquals(25, svc.latestData().extraTimerMinutes());
        }
    }

    @Test
    void staleInFlightSmartPlugPollDoesNotKillRestartedFireplaceSession() throws Exception {
        Map<String, GaValueState> states = new java.util.concurrent.ConcurrentHashMap<>();
        for (var spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        vallox.setBaseProfileHome(false);

        java.util.concurrent.CountDownLatch pollInFlight = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releasePoll = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean blockNext = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicReference<ee.knx.shelly.SmartPlugClient.PlugStatus> nextStatus =
                new java.util.concurrent.atomic.AtomicReference<>(
                        new ee.knx.shelly.SmartPlugClient.PlugStatus(true, 0.0));

        ee.knx.shelly.SmartPlugClient blockingPlug = new ee.knx.shelly.SmartPlugClient() {
            @Override
            public String baseUrl() { return "http://192.168.0.190"; }
            @Override
            public PlugStatus readStatus() {
                if (blockNext.compareAndSet(true, false)) {
                    pollInFlight.countDown();
                    try {
                        releasePoll.await(3, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
                return nextStatus.get();
            }
        };

        try (CoolingService svc = new CoolingService(vallox, blockingPlug, states, Map.of(), () -> {})) {
            svc.pollQuietly();
            svc.startFireplaceFromApi();
            assertEquals(59, vallox.readTables().fireplaceTimerMinutes());

            // Launch a poll that will block in readStatus() and eventually return 0.0W (<= 100W)
            blockNext.set(true);
            Thread stalePollThread = new Thread(svc::pollSmartPlugForFireplace);
            stalePollThread.start();
            assertTrue(pollInFlight.await(2, java.util.concurrent.TimeUnit.SECONDS));

            // While that poll is in flight, Fireplace is stopped and restarted as a fresh session
            svc.stopFireplaceFromApi();
            svc.startFireplaceFromApi();
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());
            assertEquals(59, vallox.readTables().fireplaceTimerMinutes());

            // Release the stale 0.0W poll — it must be ignored and NOT kill the new Fireplace session
            releasePoll.countDown();
            stalePollThread.join(3000);

            assertTrue(svc.isFireplaceActive(), "Stale plug poll must not stop a restarted Fireplace session");
            assertTrue(svc.isPlugPollingActive(), "Stale plug poll must not cancel new plug polling");
            assertEquals(59, vallox.readTables().fireplaceTimerMinutes());
            assertNull(svc.lastPlugWatts(), "Stale plug poll must not overwrite new session telemetry");
        }
    }

    @Test
    void pollQuietlyBroadcastsStateChangeEvenWhenHeatingSafetyStopWriteFails() {
        Map<String, GaValueState> states = new java.util.concurrent.ConcurrentHashMap<>();
        for (var spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }
        setAllRoomsEligibleForCooling(states);
        DemoValloxClient delegate = new DemoValloxClient("192.168.0.193", 80);
        delegate.writeRegisters(Map.of(ValloxProtocol.A_CYC_EXTRA_TIMER, 15));
        // Room enters heating mode while Vallox extra timer is active, and writeRegisters throws IOException
        states.get(GroupAddressRegistry.GA_ELUTUBA_HEATING).update(true, "1.1.12", "KNX_BUS");

        ee.knx.vallox.ValloxClient failingWriteVallox = new ee.knx.vallox.ValloxClient() {
            @Override public String host() { return delegate.host(); }
            @Override public int port() { return delegate.port(); }
            @Override public boolean isConnected() { return true; }
            @Override public String lastError() { return null; }
            @Override public ValloxProtocol.ValloxData readTables() { return delegate.readTables(); }
            @Override public void writeRegisters(Map<Integer, Integer> registerValues) throws java.io.IOException {
                throw new java.io.IOException("Vallox write timeout");
            }
        };

        java.util.concurrent.atomic.AtomicInteger stateChanges = new java.util.concurrent.atomic.AtomicInteger();
        try (CoolingService svc = new CoolingService(failingWriteVallox, states, Map.of(), stateChanges::incrementAndGet)) {
            svc.pollQuietly();
            assertEquals(1, stateChanges.get(),
                    "pollQuietly must notify state listeners even if safety-stop write fails");
        }
    }

    @Test
    void smartPlugPingTracksConnectedStateWithoutAffectingFireplace() throws Exception {
        Map<String, GaValueState> states = new java.util.concurrent.ConcurrentHashMap<>();
        for (var spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        ee.knx.shelly.DemoSmartPlugClient plug = new ee.knx.shelly.DemoSmartPlugClient("http://192.168.0.190");
        plug.setPowerWatts(2.4);

        java.util.concurrent.atomic.AtomicInteger stateChanges = new java.util.concurrent.atomic.AtomicInteger();
        try (CoolingService svc = new CoolingService(vallox, plug, states, Map.of(), stateChanges::incrementAndGet)) {
            svc.pollQuietly();
            assertFalse(svc.isPlugConnected(), "Initially disconnected before first ping");

            // Successful ping marks connected, updates power & timestamp, and leaves Fireplace untouched
            svc.pingSmartPlug();
            assertTrue(svc.isPlugConnected());
            assertEquals(2.4, svc.lastPlugWatts(), 0.01);
            assertNull(svc.lastPlugError());
            assertNotNull(svc.evaluateFireplace().lastPlugPollAt());
            assertFalse(svc.isFireplaceActive());

            // Failed ping flips connected to false and records error
            plug.setError(new java.io.IOException("Connection timed out"));
            svc.pingSmartPlug();
            assertFalse(svc.isPlugConnected());
            assertEquals("Connection timed out", svc.lastPlugError());

            // Subsequent successful ping recovers connected state and clears error
            plug.setPowerWatts(0.0);
            svc.pingSmartPlug();
            assertTrue(svc.isPlugConnected());
            assertNull(svc.lastPlugError());

            // Starting Fireplace via API (/api/fireplace/on) after a failed ping marks Shelly connected immediately
            plug.setError(new java.io.IOException("Brief Wi-Fi hiccup"));
            svc.pingSmartPlug();
            assertFalse(svc.isPlugConnected());
            assertNotNull(svc.lastPlugError());

            svc.startFireplaceFromApi();
            assertTrue(svc.isPlugConnected(), "API Fireplace trigger from Shelly must immediately mark Shelly connected");
            assertNull(svc.lastPlugError());
            assertTrue(svc.isFireplaceActive());
            svc.stopFireplaceFromApi();

            // Startup/external Fireplace while disconnected: passive ping still probes and marks connected without stopping Fireplace
            plug.setError(new java.io.IOException("Offline before start"));
            svc.pingSmartPlug();
            assertFalse(svc.isPlugConnected());
            plug.setPowerWatts(2.4); // below 100W, passive ping must NOT exit Fireplace
            vallox.writeRegisters(Map.of(ValloxProtocol.A_CYC_FIREPLACE_TIMER, 15));
            svc.pollQuietly();
            assertTrue(svc.isPlugPollingActive());
            assertFalse(svc.isPlugConnected());

            svc.pingSmartPlug();
            assertTrue(svc.isPlugConnected(), "Passive ping must still recover disconnected state during active polling");
            assertNull(svc.lastPlugError());
            assertTrue(svc.isFireplaceActive(), "Passive ping must not exit Fireplace");
        }
    }

    @Test
    void suppressesValloxHeatingLogFor45SecondsAfterExitingCoolingMode() throws Exception {
        Map<String, GaValueState> states = new java.util.concurrent.ConcurrentHashMap<>();
        for (var spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }
        setAllRoomsEligibleForCooling(states);

        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        java.util.concurrent.atomic.AtomicReference<java.time.Instant> nowRef =
                new java.util.concurrent.atomic.AtomicReference<>(java.time.Instant.parse("2026-12-04T14:00:00Z"));
        java.time.Clock mutableClock = new java.time.Clock() {
            @Override public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
            @Override public java.time.Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public java.time.Instant instant() { return nowRef.get(); }
        };

        RoomTemperatureLogService tempLog = new RoomTemperatureLogService(null, false);
        java.util.concurrent.atomic.AtomicInteger stateChanges = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<CoolingService> svcRef = new java.util.concurrent.atomic.AtomicReference<>();
        try (CoolingService svc = new CoolingService(
                vallox, null, states, Map.of(), new ValloxEventLog(), null,
                () -> {
                    stateChanges.incrementAndGet();
                    CoolingService s = svcRef.get();
                    if (s != null && s.latestData() != null) {
                        tempLog.recordFromStates(states, s.latestData().isBypass(), s.valloxHeatingForLog(), nowRef.get(), false);
                    }
                }, mutableClock)) {
            svcRef.set(svc);

            // 1. Normal Home mode: heating is logged immediately when not coming out of Cooling
            vallox.setIoHeater(100);
            svc.pollQuietly();
            assertEquals(Boolean.TRUE, svc.valloxHeatingForLog());
            assertEquals(Boolean.TRUE, tempLog.recentMaps(nowRef.get()).get(0).get("valloxHeating"));

            // Advance into a clean 10-minute bucket (14:10:00Z) with heater off and start Cooling
            nowRef.set(java.time.Instant.parse("2026-12-04T14:10:00Z"));
            vallox.setIoHeater(0);
            svc.pollQuietly();
            svc.startCooling();
            assertTrue(svc.isRunning());
            assertEquals(Boolean.FALSE, svc.valloxHeatingForLog());

            // 2. Cooling timer expires naturally at 14:11:00Z AND electric heater spikes immediately
            nowRef.set(java.time.Instant.parse("2026-12-04T14:11:00Z"));
            for (int i = 0; i < CoolingService.COOLING_DURATION_MINUTES; i++) {
                vallox.tickMinute();
            }
            vallox.setIoHeater(100);
            svc.pollQuietly();
            assertFalse(svc.isRunning(), "Cooling should have exited");
            assertTrue(svc.latestData().isHeaterOn(), "Live telemetry must still report real heater=ON");
            assertNull(svc.valloxHeatingForLog(), "Heating log must be suppressed right on cooling exit (t=0s)");
            assertEquals(0, svc.valloxHeaterWattsForLog(),
                    "Heater watts for monthly accumulation must be 0 during post-cooling suppression");

            // At t=+10s and t=+44s with heater still ON -> still suppressed
            nowRef.set(java.time.Instant.parse("2026-12-04T14:11:10Z"));
            svc.pollQuietly();
            assertNull(svc.valloxHeatingForLog(), "Heating log must be suppressed at t=+10s");

            nowRef.set(java.time.Instant.parse("2026-12-04T14:11:44Z"));
            svc.pollQuietly();
            assertNull(svc.valloxHeatingForLog(), "Heating log must be suppressed at t=+44s");

            // At t=+46s BEFORE a fresh Vallox poll runs: cached reading from t=+44s must STILL be suppressed
            nowRef.set(java.time.Instant.parse("2026-12-04T14:11:46Z"));
            assertNull(svc.valloxHeatingForLog(),
                    "Stale heater=ON reading captured during the 45s window must not leak after 45s without a fresh poll");

            // Simulate the 10-minute bucket check: still FALSE (never flipped to TRUE by the brief spike)
            Map<String, Object> bucket1410 = tempLog.recentMaps(nowRef.get()).stream()
                    .filter(m -> ((Number) m.get("ts")).longValue()
                            == java.time.Instant.parse("2026-12-04T14:10:00Z").getEpochSecond())
                    .findFirst().orElseThrow();
            assertEquals(Boolean.FALSE, bucket1410.get("valloxHeating"),
                    "10-min log bucket must not record brief post-cooling heating spike");

            // 3. Fresh poll at t=+46s while heater is STILL ON (sustained real heating, identical registers) -> logs TRUE!
            int changesBefore = stateChanges.get();
            svc.pollQuietly();
            assertEquals(Boolean.TRUE, svc.valloxHeatingForLog(),
                    "Fresh poll at/after 45s with heater still ON must record heating");
            assertTrue(svc.valloxHeaterWattsForLog() > 0,
                    "Fresh poll at/after 45s with heater still ON must report positive estimated watts");
            assertTrue(stateChanges.get() > changesBefore,
                    "Poll transitioning out of suppression while heater is ON must notify state listeners");
            Map<String, Object> bucket1410After = tempLog.recentMaps(nowRef.get()).stream()
                    .filter(m -> ((Number) m.get("ts")).longValue()
                            == java.time.Instant.parse("2026-12-04T14:10:00Z").getEpochSecond())
                    .findFirst().orElseThrow();
            assertEquals(Boolean.TRUE, bucket1410After.get("valloxHeating"));

            // 4. Manual exit via Home/Away selection in a fresh bucket (14:20:00Z) also starts a 45s suppression window
            nowRef.set(java.time.Instant.parse("2026-12-04T14:20:00Z"));
            vallox.setIoHeater(0);
            svc.pollQuietly();
            svc.startCooling();
            nowRef.set(java.time.Instant.parse("2026-12-04T14:21:00Z"));
            assertTrue(svc.onVentilationProfileSelected(true));

            // 10s later heater spikes briefly then turns off before 45s
            nowRef.set(java.time.Instant.parse("2026-12-04T14:21:10Z"));
            vallox.setIoHeater(100);
            svc.pollQuietly();
            assertNull(svc.valloxHeatingForLog(), "Heating spike 10s after manual stop must be suppressed");

            nowRef.set(java.time.Instant.parse("2026-12-04T14:21:45Z"));
            vallox.setIoHeater(0);
            svc.pollQuietly();
            assertEquals(Boolean.FALSE, svc.valloxHeatingForLog());
            Map<String, Object> bucket1420 = tempLog.recentMaps(nowRef.get()).stream()
                    .filter(m -> ((Number) m.get("ts")).longValue()
                            == java.time.Instant.parse("2026-12-04T14:20:00Z").getEpochSecond())
                    .findFirst().orElseThrow();
            assertEquals(Boolean.FALSE, bucket1420.get("valloxHeating"),
                    "Brief 10s post-cooling spike after manual stop must not appear in 10-min log");
        }
    }

    @Test
    void supportsBoostModeCountdownExtendSettingsAndCancelsOnHomeAwayOrOtherModes() throws Exception {
        Map<String, GaValueState> states = new java.util.concurrent.ConcurrentHashMap<>();
        for (var spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }
        // Boost works even in cold weather while rooms are heating (no Cooling blockers)
        states.get(GroupAddressRegistry.GA_ELUTUBA_HEATING).update(true, "1.1.12", "KNX_BUS");
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        vallox.setOutdoorAirTempC(-4.0);
        try (CoolingService svc = new CoolingService(vallox, states, Map.of(), () -> {})) {
            // Before first poll -> DISABLED
            assertEquals(CoolingService.STATE_DISABLED, svc.evaluateBoost().state());
            assertEquals("Boost 25min", svc.evaluateBoost().buttonLabel());

            svc.pollQuietly();
            CoolingService.BoostStatus ready = svc.evaluateBoost();
            assertEquals(CoolingService.STATE_ENABLED, ready.state());
            assertEquals("Boost 25min", ready.buttonLabel());

            // Update Boost settings (fan % and target temp)
            ValloxProtocol.ValloxData afterSettings = svc.updateModeSettings("boost", 80, null, null, 16.5);
            assertEquals(80, afterSettings.boostSpeedPct());
            assertEquals(16.5, afterSettings.boostTargetTempC(), 0.05);
            assertThrows(IllegalArgumentException.class, () -> svc.updateModeSettings("boost", 9, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> svc.updateModeSettings("boost", 101, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> svc.updateModeSettings("boost", null, null, null, 19.0));

            // Start Boost -> 25 min countdown, offers +15 extend
            CoolingService.BoostStatus started = svc.startBoost();
            assertEquals(CoolingService.STATE_RUNNING, started.state());
            assertEquals(25, started.remainingMinutes());
            assertTrue(started.canExtend());
            assertEquals(15, started.extendMinutes());
            assertEquals("Boost 25min | +15", started.buttonLabel());
            assertTrue(svc.isBoostActive());
            assertEquals(80, vallox.readTables().fanSpeedPct());

            // Tick 1 minute -> 24 min; duplicate startBoost does not reset; room heating does not stop Boost
            vallox.tickMinute();
            svc.pollQuietly();
            assertEquals("Boost 24min | +15", svc.evaluateBoost().buttonLabel());
            assertEquals(24, svc.startBoost().remainingMinutes());
            svc.enforceSafetyStopIfHeating();
            assertEquals(24, vallox.readTables().boostTimerMinutes());

            // Extend +15 -> 39, +15 -> 54 (+5 offered), +5 -> 59 (max, cannot extend further)
            CoolingService.BoostStatus ext39 = svc.extendBoost();
            assertEquals(39, ext39.remainingMinutes());
            assertEquals("Boost 39min | +15", ext39.buttonLabel());

            CoolingService.BoostStatus ext54 = svc.extendBoost();
            assertEquals(54, ext54.remainingMinutes());
            assertEquals(5, ext54.extendMinutes());
            assertEquals("Boost 54min | +5", ext54.buttonLabel());

            CoolingService.BoostStatus ext59 = svc.extendBoost();
            assertEquals(59, ext59.remainingMinutes());
            assertFalse(ext59.canExtend());
            assertEquals(0, ext59.extendMinutes());
            assertEquals("Boost 59min", ext59.buttonLabel());
            assertThrows(IllegalArgumentException.class, svc::extendBoost);

            // Switching to Away stops Boost and sets Away profile
            assertTrue(svc.onVentilationProfileSelected(false));
            assertEquals(0, vallox.readTables().boostTimerMinutes());
            assertEquals(ValloxProtocol.STATE_AWAY, vallox.readTables().state());
            assertEquals(CoolingService.STATE_ENABLED, svc.evaluateBoost().state());

            // Starting Boost clears active Fireplace and vice versa; starting Cooling clears Boost
            svc.startFireplace();
            assertEquals(15, vallox.readTables().fireplaceTimerMinutes());
            svc.startBoost();
            assertEquals(0, vallox.readTables().fireplaceTimerMinutes());
            assertEquals(25, vallox.readTables().boostTimerMinutes());

            vallox.setOutdoorAirTempC(12.0);
            setAllRoomsEligibleForCooling(states);
            svc.pollQuietly();
            svc.startCooling();
            assertEquals(0, vallox.readTables().boostTimerMinutes());
            assertEquals(25, vallox.readTables().extraTimerMinutes());

            svc.startBoost();
            assertEquals(0, vallox.readTables().extraTimerMinutes());
            assertEquals(25, vallox.readTables().boostTimerMinutes());
        }
    }

    @Test
    void fireplaceSmartPlugPollDoesNotClobberExternallyStartedBoost() throws Exception {
        Map<String, GaValueState> states = new java.util.concurrent.ConcurrentHashMap<>();
        for (var spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        DemoSmartPlugClient plug = new DemoSmartPlugClient("http://192.168.0.190");
        plug.setPowerWatts(450.0);

        try (CoolingService svc = new CoolingService(vallox, plug, states, Map.of(), () -> {})) {
            svc.pollQuietly();
            svc.startFireplaceFromApi();
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());

            // Externally replace Fireplace with Boost directly on Vallox (without CoolingService seeing it yet)
            vallox.writeRegisters(Map.of(
                    ValloxProtocol.A_CYC_FIREPLACE_TIMER, 0,
                    ValloxProtocol.A_CYC_BOOST_TIMER, 20
            ));

            // 1-minute Shelly poll reads >100W and inspects Vallox: must NOT overwrite Boost with Fireplace
            svc.pollSmartPlugForFireplace();

            ValloxProtocol.ValloxData after = vallox.readTables();
            assertEquals(20, after.boostTimerMinutes(), "Externally started Boost must not be clobbered");
            assertEquals(0, after.fireplaceTimerMinutes(), "Fireplace must not be renewed while Boost is active");
            assertFalse(svc.isPlugPollingActive(), "Plug polling must stop once Boost replaced Fireplace");
        }
    }

    @Test
    void plugPollingStatusAndPassivePingDoNotBlockWhileValloxPollHoldsGatewayLock() throws Exception {
        Map<String, GaValueState> states = new java.util.concurrent.ConcurrentHashMap<>();
        for (var spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }
        DemoValloxClient delegate = new DemoValloxClient("192.168.0.193", 80);
        java.util.concurrent.CountDownLatch readEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowReadFinish = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean blockNextRead = new java.util.concurrent.atomic.AtomicBoolean(false);

        ValloxClient blockingVallox = new ValloxClient() {
            @Override
            public String host() { return delegate.host(); }

            @Override
            public int port() { return delegate.port(); }

            @Override
            public boolean isConnected() { return delegate.isConnected(); }

            @Override
            public String lastError() { return delegate.lastError(); }

            @Override
            public ValloxProtocol.ValloxData readTables() throws java.io.IOException {
                if (blockNextRead.compareAndSet(true, false)) {
                    readEntered.countDown();
                    try {
                        allowReadFinish.await(5, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
                return delegate.readTables();
            }

            @Override
            public void writeRegisters(Map<Integer, Integer> registerValues) throws java.io.IOException {
                delegate.writeRegisters(registerValues);
            }

            @Override
            public void close() { delegate.close(); }
        };

        DemoSmartPlugClient plug = new DemoSmartPlugClient("http://192.168.0.190");
        plug.setPowerWatts(12.5);

        try (CoolingService svc = new CoolingService(blockingVallox, plug, states, Map.of(), () -> {})) {
            svc.pollQuietly();

            blockNextRead.set(true);
            Thread slowPoll = new Thread(svc::pollQuietly, "test-slow-vallox-poll");
            slowPoll.start();
            assertTrue(readEntered.await(2, java.util.concurrent.TimeUnit.SECONDS),
                    "Background Vallox poll should hold gateway lock inside readTables()");

            java.util.concurrent.CountDownLatch nonBlockingDone = new java.util.concurrent.CountDownLatch(1);
            Thread probe = new Thread(() -> {
                assertFalse(svc.isPlugPollingActive());
                svc.pingSmartPlug();
                assertTrue(svc.isPlugConnected());
                assertEquals(12.5, svc.lastPlugWatts(), 0.01);
                nonBlockingDone.countDown();
            }, "test-plug-probe");
            probe.start();

            try {
                assertTrue(nonBlockingDone.await(1, java.util.concurrent.TimeUnit.SECONDS),
                        "isPlugPollingActive() and pingSmartPlug() must not block on ValloxGatewayService.lock");
            } finally {
                allowReadFinish.countDown();
                slowPoll.join(2000);
                probe.join(2000);
            }
        }
    }
}
