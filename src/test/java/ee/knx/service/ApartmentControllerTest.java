package ee.knx.service;

import ee.knx.config.AppConfig;
import ee.knx.demo.DemoFireplaceHeater;
import ee.knx.json.Json;
import ee.knx.json.JsonMap;
import ee.knx.knx.CemiFrame;
import ee.knx.knx.DptCodec;
import ee.knx.knx.GroupAddress;
import ee.knx.knx.PhysicalAddress;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.RoomId;
import ee.knx.service.knx.KnxWriteRouter;
import ee.knx.service.timer.TimerService;
import ee.knx.service.vallox.ValloxModels;
import ee.knx.util.SystemMetricsReader;
import ee.knx.vallox.ValloxProtocol;
import ee.knx.web.SseHub;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ApartmentControllerTest {

    @Test
    void controlsRoomsBathroomDualTempVentilationComfortAndAllMode() throws Exception {
        AppConfig cfg = new AppConfig(
                "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"),
                "127.0.0.1", 0, 30, true
        );
        try (SseHub sse = new SseHub();
             ApartmentController ctrl = new ApartmentController(cfg, sse)) {

            ctrl.start();

            Map<String, Object> initial = ctrl.snapshot();
            assertEquals("demo", initial.get("mode"));
            assertEquals(18, Json.asList(initial.get("groupAddresses")).size());

            List<Object> rooms = Json.asList(initial.get("rooms"));
            assertEquals(3, rooms.size());
            Map<String, Object> bath = Json.asObject(rooms.get(0));
            assertEquals("vannituba", bath.get("id"));
            assertEquals(Boolean.TRUE, bath.get("hasFloorSensor"));
            assertEquals(23.1, Json.asDouble(bath.get("airTemp")), 0.01);
            assertEquals(25.3, Json.asDouble(bath.get("floorTemp")), 0.01);

            // Set bathroom setpoint -> updates setpoint & mirror 5/1/0
            ctrl.writeRouter().setRoomSetpoint(RoomId.VANNITUBA, 25.5);
            // Set all rooms + ventilation to Away
            List<String> written = ctrl.writeRouter().setAllMode(false, true, false);
            assertEquals(List.of("5/1/5", "5/2/3", "5/3/3", "5/0/3"), written);
            // Toggle comfort OFF
            ctrl.writeRouter().setComfortMode(false);

            Map<String, Object> after = ctrl.snapshot();
            Map<String, Object> apt = Json.asObject(after.get("apartment"));
            assertEquals(Boolean.TRUE, apt.get("allRoomsAway"));
            assertEquals(Boolean.FALSE, apt.get("ventilationHome"));
            assertEquals(Boolean.FALSE, apt.get("comfortMode"));

            Map<String, Object> bathAfter = Json.asObject(Json.asList(after.get("rooms")).get(0));
            assertEquals(25.5, Json.asDouble(bathAfter.get("setpoint")), 0.01);
            assertEquals(25.5, Json.asDouble(bathAfter.get("setpointMirror")), 0.01);
            assertEquals(Boolean.FALSE, bathAfter.get("home"));

            // Individual ventilation override to Home
            ctrl.writeRouter().setVentilation(true);
            Map<String, Object> afterVent = Json.asObject(ctrl.snapshot().get("apartment"));
            assertEquals(Boolean.TRUE, afterVent.get("ventilationHome"));

            // Validation guards (18.0..26.0 °C)
            assertThrows(IllegalArgumentException.class, () -> ctrl.writeRouter().setRoomSetpoint(RoomId.ELUTUBA, 17.5));
            assertThrows(IllegalArgumentException.class, () -> ctrl.writeRouter().setRoomSetpoint(RoomId.ELUTUBA, 26.5));
            assertThrows(IllegalArgumentException.class, () -> ctrl.writeRouter().writeGroupAddress("5/1/6", 25.0));
        }
    }

    @Test
    void blocksUnsafeBusReadsForBaosAndBathroomControlObjects() throws Exception {
        var comfort = ee.knx.model.GroupAddressRegistry.byGa("5/0/2");
        var vent = ee.knx.model.GroupAddressRegistry.byGa("5/0/3");
        var bathSetpoint = ee.knx.model.GroupAddressRegistry.byGa("5/1/7");
        var bathHome = ee.knx.model.GroupAddressRegistry.byGa("5/1/5");
        var bathStatus = ee.knx.model.GroupAddressRegistry.byGa("5/1/1");
        var livingHome = ee.knx.model.GroupAddressRegistry.byGa("5/2/3");

        assertFalse(KnxWriteRouter.isSafeForManualBusRead(comfort));
        assertFalse(KnxWriteRouter.isSafeForManualBusRead(vent));
        assertFalse(KnxWriteRouter.isSafeForManualBusRead(bathSetpoint));
        assertFalse(KnxWriteRouter.isSafeForManualBusRead(bathHome));
        assertFalse(KnxWriteRouter.isSafeForManualBusRead(bathStatus));
        assertTrue(KnxWriteRouter.isSafeForManualBusRead(livingHome));

        AppConfig cfg = new AppConfig(
                "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"),
                "127.0.0.1", 0, 30, true
        );
        try (SseHub sse = new SseHub();
             ApartmentController ctrl = new ApartmentController(cfg, sse)) {
            ctrl.start();
            assertThrows(IllegalArgumentException.class, () -> ctrl.writeRouter().readSingleGroupAddress("5/1/5"));
            assertThrows(IllegalArgumentException.class, () -> ctrl.writeRouter().readSingleGroupAddress("5/1/1"));
        }
    }

    @Test
    void persistsAndRestoresBusOnlyStatesAcrossRestarts() throws Exception {
        Path stateFile = java.nio.file.Files.createTempFile("knx-state-test-", ".json");
        AppConfig liveCfg = new AppConfig(
                "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"), stateFile,
                "127.0.0.1", 0, 30, false
        );
        Path busStateFile = liveCfg.busStateFile();
        try {
            java.nio.file.Files.writeString(busStateFile, """
                    {
                      "savedAt": "2026-11-23T09:00:00Z",
                      "busOnlyStates": {
                        "5/1/5": {"value": true, "lastSource": "1.1.11", "updatedAt": "2026-11-23T08:59:00Z"},
                        "5/2/3": {"value": false, "lastSource": "1.1.12", "updatedAt": "2026-11-23T08:59:00Z"},
                        "5/0/2": {"value": true, "lastSource": "1.1.2", "updatedAt": "2026-11-23T08:59:00Z"}
                      }
                    }
                    """);

            try (SseHub sse = new SseHub();
                 ApartmentController ctrl = new ApartmentController(liveCfg, sse)) {
                ctrl.loadPersistedState();
                Map<String, Object> snap = ctrl.snapshot();
                List<Object> rooms = Json.asList(snap.get("rooms"));
                assertEquals(Boolean.TRUE, Json.asObject(rooms.get(0)).get("home"));
                assertEquals(Boolean.FALSE, Json.asObject(rooms.get(1)).get("home"));
                // BAOS-exposed 5/0/2 is never loaded from bus-only cache
                assertNull(Json.asObject(snap.get("apartment")).get("comfortMode"));
            }
        } finally {
            java.nio.file.Files.deleteIfExists(stateFile);
            java.nio.file.Files.deleteIfExists(busStateFile);
        }
    }

    @Test
    void managesWeeklyTimersAndTargets() throws Exception {
        AppConfig cfg = new AppConfig(
                "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"),
                "127.0.0.1", 0, 30, true
        );
        try (SseHub sse = new SseHub();
             ApartmentController ctrl = new ApartmentController(cfg, sse)) {

            ctrl.start();

            // Rooms have 1 writable BAOS DP (Temperature Setpoint); Apartment has 2 (All Rooms 5/0/2, Ventilation 5/0/3)
            List<Object> timerTargets = Json.asList(ctrl.snapshot().get("timerTargets"));
            assertEquals(4, timerTargets.size());
            assertEquals(1, Json.asList(Json.asObject(timerTargets.get(0)).get("datapoints")).size());
            assertEquals(1, Json.asList(Json.asObject(timerTargets.get(1)).get("datapoints")).size());
            assertEquals(1, Json.asList(Json.asObject(timerTargets.get(2)).get("datapoints")).size());
            assertEquals(2, Json.asList(Json.asObject(timerTargets.get(3)).get("datapoints")).size());

            int initialCount = Json.asList(ctrl.snapshot().get("timers")).size();
            int newId = ctrl.timerService().createWeeklyTimer("Bedroom Evening", 11, 19.5, List.of("mon", "wed", "fri"), 21, 15);
            int earlyElutubaId = ctrl.timerService().createWeeklyTimer("Z_Elutuba_Early", 8, 21.5, List.of("mon"), 6, 15);

            List<Object> afterCreate = Json.asList(ctrl.snapshot().get("timers"));
            assertEquals(initialCount + 2, afterCreate.size());
            List<String> names = afterCreate.stream()
                    .map(Json::asObject)
                    .map(m -> Json.asString(m.get("description")))
                    .toList();
            assertEquals(List.of(
                    "Z_Elutuba_Early",
                    "Elutuba_Morning",
                    "Elutuba_Night",
                    "Bedroom Evening",
                    "Vannituba_Day",
                    "Vannituba_Night"
            ), names);
            ctrl.timerService().deleteTimer(earlyElutubaId);
            Map<String, Object> created = afterCreate.stream()
                    .map(Json::asObject)
                    .filter(m -> Json.asInt(m.get("id")) == newId)
                    .findFirst()
                    .orElseThrow();
            assertEquals("Bedroom Evening", created.get("description"));
            assertEquals(Boolean.TRUE, created.get("enabled"));
            assertEquals("21:15", created.get("timeFormatted"));
            assertEquals(0, Json.asInt(created.get("second")));
            assertEquals(List.of("mon", "wed", "fri"), Json.asList(created.get("daysOfWeek")));

            ctrl.timerService().setTimerEnabled(newId, false);
            Map<String, Object> disabled = Json.asList(ctrl.snapshot().get("timers")).stream()
                    .map(Json::asObject)
                    .filter(m -> Json.asInt(m.get("id")) == newId)
                    .findFirst()
                    .orElseThrow();
            assertEquals(Boolean.FALSE, disabled.get("enabled"));

            // Edit timer: updates name, target DP, value, days, time while preserving enabled=false
            ctrl.timerService().updateWeeklyTimer(newId, "Living Room Night", 8, 20.0, List.of("sat", "sun"), 22, 45);
            Map<String, Object> edited = Json.asList(ctrl.snapshot().get("timers")).stream()
                    .map(Json::asObject)
                    .filter(m -> Json.asInt(m.get("id")) == newId)
                    .findFirst()
                    .orElseThrow();
            assertEquals("Living Room Night", edited.get("description"));
            assertEquals(Boolean.FALSE, edited.get("enabled"));
            assertEquals(8, Json.asInt(edited.get("targetDpId")));
            assertEquals(20.0, Json.asDouble(edited.get("targetValue")), 0.01);
            assertEquals("22:45", edited.get("timeFormatted"));
            assertEquals(45, Json.asInt(edited.get("second")));
            assertEquals(List.of("sat", "sun"), Json.asList(edited.get("daysOfWeek")));

            assertThrows(IllegalArgumentException.class,
                    () -> ctrl.timerService().updateWeeklyTimer(9999, "Missing", 8, 20.0, List.of("mon"), 7, 0));

            ctrl.timerService().deleteTimer(newId);
            assertEquals(initialCount, Json.asList(ctrl.snapshot().get("timers")).size());

            // Validation errors
            assertThrows(IllegalArgumentException.class,
                    () -> ctrl.timerService().createWeeklyTimer("", 5, 22.0, List.of("mon"), 7, 0));
            assertThrows(IllegalArgumentException.class,
                    () -> ctrl.timerService().createWeeklyTimer("No Days", 5, 22.0, List.of(), 7, 0));
            assertThrows(IllegalArgumentException.class,
                    () -> ctrl.timerService().createWeeklyTimer("ReadOnly DP", 4, 22.0, List.of("mon"), 7, 0));
            assertThrows(IllegalArgumentException.class,
                    () -> ctrl.timerService().createWeeklyTimer("Too Cold", 5, 17.5, List.of("mon"), 7, 0));
            assertThrows(IllegalArgumentException.class,
                    () -> ctrl.timerService().createWeeklyTimer("Too Hot", 5, 26.5, List.of("mon"), 7, 0));
        }
    }

    @Test
    void staggersTimerSecondsByGroupAddressAndAvoidsCollisions() throws Exception {
        // All 5 writable BAOS group addresses produce distinct seconds separated by >= 5s
        List<String> writableGas = List.of("5/0/2", "5/0/3", "5/1/7", "5/2/2", "5/3/2");
        List<Integer> baseSeconds = writableGas.stream()
                .map(ee.knx.knx.GroupAddress::parse)
                .map(TimerService::baseSecondForGroupAddress)
                .toList();
        for (int i = 0; i < baseSeconds.size(); i++) {
            for (int j = i + 1; j < baseSeconds.size(); j++) {
                assertTrue(Math.abs(baseSeconds.get(i) - baseSeconds.get(j)) >= 5,
                        "Expected >= 5s gap between " + writableGas.get(i) + " and " + writableGas.get(j)
                                + ", got " + baseSeconds.get(i) + " and " + baseSeconds.get(j));
            }
        }

        // Two timers created at the same 08:00 (even for the same room) are separated by >= 5s
        AppConfig cfg = new AppConfig(
                "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"),
                "127.0.0.1", 0, 30, true
        );
        try (SseHub sse = new SseHub();
             ApartmentController ctrl = new ApartmentController(cfg, sse)) {
            ctrl.start();

            int id1 = ctrl.timerService().createWeeklyTimer("Bath Weekday", 5, 23.0, List.of("mon", "tue"), 8, 0);
            int id2 = ctrl.timerService().createWeeklyTimer("Bath Weekend", 5, 24.0, List.of("sat", "sun"), 8, 0);
            int id3 = ctrl.timerService().createWeeklyTimer("Living Morning", 8, 21.0, List.of("mon", "tue"), 8, 0);

            List<JsonMap> timers = Json.asList(ctrl.snapshot().get("timers")).stream()
                    .map(Json::asObject)
                    .toList();
            int sec1 = timers.stream().filter(m -> Json.asInt(m.get("id")) == id1)
                    .mapToInt(m -> Json.asInt(m.get("second"))).findFirst().orElseThrow();
            int sec2 = timers.stream().filter(m -> Json.asInt(m.get("id")) == id2)
                    .mapToInt(m -> Json.asInt(m.get("second"))).findFirst().orElseThrow();
            int sec3 = timers.stream().filter(m -> Json.asInt(m.get("id")) == id3)
                    .mapToInt(m -> Json.asInt(m.get("second"))).findFirst().orElseThrow();

            assertEquals(35, sec1); // 5/1/7 deterministic base slot
            assertEquals(40, sec2); // shifted +5s away from id1
            assertEquals(45, sec3); // 5/2/2 deterministic base slot

            // Editing id1 keeps its own slot (:35) rather than shifting away from itself
            ctrl.timerService().updateWeeklyTimer(id1, "Bath Weekday Updated", 5, 23.5, List.of("mon", "tue"), 8, 0);
            int sec1AfterEdit = Json.asList(ctrl.snapshot().get("timers")).stream()
                    .map(Json::asObject)
                    .filter(m -> Json.asInt(m.get("id")) == id1)
                    .mapToInt(m -> Json.asInt(m.get("second")))
                    .findFirst().orElseThrow();
            assertEquals(35, sec1AfterEdit);
        }
    }

    @Test
    void handlesInboundKnxFramesAndIgnoresErrorsAndReads() throws Exception {
        Path stateFile = java.nio.file.Files.createTempFile("knx-frame-test-", ".json");
        try {
            java.nio.file.Files.deleteIfExists(stateFile);
            AppConfig liveCfg = new AppConfig(
                    "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"), stateFile,
                    "127.0.0.1", 0, 30, false
            );
            try (SseHub sse = new SseHub();
                 ApartmentController ctrl = new ApartmentController(liveCfg, sse)) {
                PhysicalAddress bathPa = PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x0B);

                // 1. Valid GroupValueWrite sets Bathroom mode to Home (true)
                ctrl.onKnxFrame(new CemiFrame(
                        CemiFrame.L_DATA_IND, false, bathPa, GroupAddress.parse("5/1/5"),
                        CemiFrame.APCI_GROUP_WRITE, 1, new byte[0]));
                Map<String, Object> bath1 = Json.asObject(Json.asList(ctrl.snapshot().get("rooms")).get(0));
                assertEquals(Boolean.TRUE, bath1.get("home"));

                // 2. GroupValueRead does NOT mutate state, though it is logged
                ctrl.onKnxFrame(new CemiFrame(
                        CemiFrame.L_DATA_IND, false, bathPa, GroupAddress.parse("5/1/5"),
                        CemiFrame.APCI_GROUP_READ, 0, new byte[0]));
                Map<String, Object> bath2 = Json.asObject(Json.asList(ctrl.snapshot().get("rooms")).get(0));
                assertEquals(Boolean.TRUE, bath2.get("home"));

                // 3. Negative L_Data.con (confirmError=true) is ignored
                ctrl.onKnxFrame(new CemiFrame(
                        CemiFrame.L_DATA_CON, true, bathPa, GroupAddress.parse("5/1/5"),
                        CemiFrame.APCI_GROUP_WRITE, 0, new byte[0]));
                Map<String, Object> bath3 = Json.asObject(Json.asList(ctrl.snapshot().get("rooms")).get(0));
                assertEquals(Boolean.TRUE, bath3.get("home"));

                // 4. Positive GroupValueResponse updates DPT 9 air temperature (5/1/9)
                ctrl.onKnxFrame(new CemiFrame(
                        CemiFrame.L_DATA_IND, false, bathPa, GroupAddress.parse("5/1/9"),
                        CemiFrame.APCI_GROUP_RESPONSE, 0, DptCodec.encodeDpt9(23.8)));
                Map<String, Object> bath4 = Json.asObject(Json.asList(ctrl.snapshot().get("rooms")).get(0));
                assertEquals(23.8, Json.asDouble(bath4.get("airTemp")), 0.05);

                // 5. Telegram ring buffer captures all 5 frames newest-first (and unknown GA doesn't throw)
                ctrl.onKnxFrame(new CemiFrame(
                        CemiFrame.L_DATA_IND, false, bathPa, GroupAddress.parse("9/0/1"),
                        CemiFrame.APCI_GROUP_WRITE, 1, new byte[0]));
                List<Object> tgs = Json.asList(ctrl.snapshot().get("telegrams"));
                assertEquals(5, tgs.size());
                assertEquals("9/0/1", Json.asObject(tgs.get(0)).get("destination"));
            }
            Thread.sleep(50);
        } finally {
            java.nio.file.Files.deleteIfExists(stateFile);
            java.nio.file.Files.deleteIfExists(stateFile.resolveSibling(stateFile.getFileName() + ".tmp"));
        }
    }

    @Test
    void batchesPassiveBusUpdatesEmitsSingleBucketDeltaAndSkipsLiveLogStreaming() throws Exception {
        Path stateFile = java.nio.file.Files.createTempFile("knx-batch-test-", ".json");
        Path tempLogFile = null;
        try {
            java.nio.file.Files.deleteIfExists(stateFile);
            AppConfig liveCfg = new AppConfig(
                    "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"), stateFile,
                    "127.0.0.1", 0, 30, false
            );
            tempLogFile = liveCfg.tempLogFile();
            java.io.ByteArrayOutputStream sseOut = new java.io.ByteArrayOutputStream();
            try (SseHub sse = new SseHub();
                 ApartmentController ctrl = new ApartmentController(liveCfg, sse)) {
                SseHub.Client client = sse.register(sseOut);
                PhysicalAddress pa = PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x01);

                assertEquals(60L, ApartmentController.STATE_BROADCAST_INTERVAL_SECONDS);
                assertEquals(60L, SseHub.HEARTBEAT_INTERVAL_SECONDS);

                // Inbound passive KNX floor temp broadcast: buffered, NOT streamed immediately
                ctrl.onKnxFrame(new CemiFrame(
                        CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse("5/1/6"),
                        CemiFrame.APCI_GROUP_WRITE, 0, DptCodec.encodeDpt9(25.4)));
                Thread.sleep(60);
                assertEquals(0, sseOut.size(), "Passive KNX bus frame must not immediately stream state or telegrams");

                // 60-second scheduled flush emits one coalesced state + single-bucket roomTempLogDelta
                assertTrue(ctrl.flushPendingState());
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
                while (System.nanoTime() < deadline
                        && !sseOut.toString(java.nio.charset.StandardCharsets.UTF_8).contains("roomTempLogDelta")) {
                    Thread.sleep(10);
                }
                String delivered = sseOut.toString(java.nio.charset.StandardCharsets.UTF_8);
                assertTrue(delivered.contains("event: statePatch\n"), "Flushed batch must emit statePatch");
                assertTrue(delivered.contains("event: roomTempLogDelta\n"), "Must emit compact roomTempLogDelta");
                assertTrue(delivered.contains("\"sample\":{"), "Single changed bucket must use {sample:{...}} payload");
                assertFalse(delivered.contains("event: telegram\n"), "Telegrams must not stream over SSE");
                assertFalse(delivered.contains("event: appLog\n"), "App logs must not stream over SSE");

                // Subsequent flush with no new changes emits nothing
                assertFalse(ctrl.flushPendingState());

                // KNX heating flag change broadcasts immediately over SSE with ONLY changed sections
                int sizeBeforeHeating = sseOut.size();
                ctrl.onKnxFrame(new CemiFrame(
                        CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse(GroupAddressRegistry.GA_ELUTUBA_HEATING),
                        CemiFrame.APCI_GROUP_WRITE, 1, new byte[0]));
                long heatDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
                while (System.nanoTime() < heatDeadline && sseOut.size() == sizeBeforeHeating) {
                    Thread.sleep(10);
                }
                Thread.sleep(30);
                assertTrue(sseOut.size() > sizeBeforeHeating, "Heating flag change must broadcast immediately");
                byte[] sseBytes = sseOut.toByteArray();
                String afterHeating = new String(
                        sseBytes, sizeBeforeHeating, sseBytes.length - sizeBeforeHeating,
                        java.nio.charset.StandardCharsets.UTF_8);
                assertTrue(afterHeating.contains("event: statePatch\n"), "Immediate heating update must emit statePatch");
                assertTrue(afterHeating.contains("\"rooms\":["), "Heating update must include rooms patch");
                assertTrue(afterHeating.contains("\"apartment\":{"), "Heating update must include apartment patch");
                assertFalse(afterHeating.contains("\"timers\":["), "Heating update must not resend unchanged timers");
                assertFalse(afterHeating.contains("\"server\":{"), "Heating update must not resend unchanged server");
                assertFalse(afterHeating.contains("\"connections\":{"),
                        "Heating update must not resend unchanged connections");
                assertFalse(ctrl.flushPendingState(), "Immediate heating broadcast must clear dirty flag");

                // Duplicate unchanged heating flag frame must not broadcast again
                int sizeAfterHeating = sseOut.size();
                ctrl.onKnxFrame(new CemiFrame(
                        CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse(GroupAddressRegistry.GA_ELUTUBA_HEATING),
                        CemiFrame.APCI_GROUP_WRITE, 1, new byte[0]));
                Thread.sleep(60);
                assertEquals(sizeAfterHeating, sseOut.size(), "Unchanged heating frame must not broadcast");

                // Unified 60s tick: floor temp change flushes ONLY rooms patch without emitting a redundant ping
                ctrl.onKnxFrame(new CemiFrame(
                        CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse("5/1/6"),
                        CemiFrame.APCI_GROUP_WRITE, 0, DptCodec.encodeDpt9(25.6)));
                long tTick = System.nanoTime();
                assertTrue(ctrl.runPeriodicBroadcastAndHeartbeat(tTick));
                long stateDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
                while (System.nanoTime() < stateDeadline && sseOut.size() == sizeAfterHeating) {
                    Thread.sleep(10);
                }
                Thread.sleep(40);
                byte[] afterUnifiedStateBytes = sseOut.toByteArray();
                String afterUnifiedState = new String(
                        afterUnifiedStateBytes, sizeAfterHeating, afterUnifiedStateBytes.length - sizeAfterHeating,
                        java.nio.charset.StandardCharsets.UTF_8);
                assertTrue(afterUnifiedState.contains("event: statePatch\n"), "Unified tick must flush statePatch");
                assertTrue(afterUnifiedState.contains("\"rooms\":["), "Floor temp tick must include rooms patch");
                assertFalse(afterUnifiedState.contains("\"timers\":["), "Floor temp tick must omit unchanged timers");
                assertFalse(afterUnifiedState.contains("\"server\":{"), "Floor temp tick must omit unchanged server");
                assertFalse(afterUnifiedState.contains("event: ping\n"),
                        "Unified tick must not emit redundant ping when statePatch was just broadcast");

                // Unified 60s tick when idle past quiet window emits ping only (no state)
                int sizeBeforePing = sseOut.size();
                assertFalse(ctrl.runPeriodicBroadcastAndHeartbeat(
                        tTick + java.util.concurrent.TimeUnit.SECONDS.toNanos(60)));
                long pingDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
                while (System.nanoTime() < pingDeadline && sseOut.size() == sizeBeforePing) {
                    Thread.sleep(10);
                }
                byte[] afterPingBytes = sseOut.toByteArray();
                String afterPing = new String(
                        afterPingBytes, sizeBeforePing, afterPingBytes.length - sizeBeforePing,
                        java.nio.charset.StandardCharsets.UTF_8);
                assertEquals("event: ping\ndata: {}\n\n", afterPing,
                        "Idle unified 60s tick must send only a single ping");

                // Incremental logsSnapshot returns telegrams on initial call, then empty delta on same cursor
                Map<String, Object> logs1 = ctrl.logsSnapshot(0L, 0L, 0L);
                long tgSeq = ((Number) logs1.get("tgSeq")).longValue();
                long vxSeq = ((Number) logs1.get("vxSeq")).longValue();
                long appSeq = ((Number) logs1.get("appSeq")).longValue();
                assertEquals(4, Json.asList(logs1.get("telegrams")).size());

                Map<String, Object> logs2 = ctrl.logsSnapshot(tgSeq, vxSeq, appSeq);
                assertFalse(logs2.containsKey("telegrams"), "Unchanged logs poll must omit telegrams array");

                sse.unregister(client);
            }
        } finally {
            java.nio.file.Files.deleteIfExists(stateFile);
            java.nio.file.Files.deleteIfExists(stateFile.resolveSibling(stateFile.getFileName() + ".tmp"));
            deleteTempLogFiles(tempLogFile);
        }
    }

    @Test
    void countsFloorHeatingMinutesByActiveRoomsPerMonthAndFlushesOnTenMinuteBucket() throws Exception {
        Path stateFile = java.nio.file.Files.createTempFile("knx-heating-min-", ".json");
        Path tempLogFile = null;
        try {
            java.nio.file.Files.deleteIfExists(stateFile);
            AppConfig liveCfg = new AppConfig(
                    "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"), stateFile,
                    "127.0.0.1", 0, 30, false
            );
            tempLogFile = liveCfg.tempLogFile();
            java.time.ZoneId zone = java.time.ZoneId.systemDefault();
            try (SseHub sse = new SseHub();
                 ApartmentController ctrl = new ApartmentController(liveCfg, sse)) {
                PhysicalAddress pa = PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x01);

                // Minute 0 (2026-11-30 23:55): 0 rooms heating -> +0
                java.time.Instant t0 = java.time.ZonedDateTime.of(2026, 11, 30, 23, 55, 0, 0, zone).toInstant();
                ctrl.sampleMinute(t0, false);
                assertTrue(Json.asObject(Json.asObject(
                        Json.asObject(ctrl.snapshot().get("connections")).get("knxTunnel")).get("heatingMinutesByMonth")).isEmpty());

                // 1 room heating (Vannituba 5/1/8) at 23:56 -> +1 (Nov=1)
                ctrl.onKnxFrame(new CemiFrame(CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse("5/1/8"),
                        CemiFrame.APCI_GROUP_WRITE, 1, new byte[0]));
                ctrl.sampleMinute(t0.plusSeconds(60), false);

                // 2 rooms heating (Vannituba + Elutuba 5/2/0) at 23:57 -> +2 (Nov=3)
                ctrl.onKnxFrame(new CemiFrame(CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse("5/2/0"),
                        CemiFrame.APCI_GROUP_WRITE, 1, new byte[0]));
                ctrl.sampleMinute(t0.plusSeconds(120), false);

                // 3 rooms heating (+ Magamistuba 5/3/0) at 23:58 -> +3 (Nov=6)
                ctrl.onKnxFrame(new CemiFrame(CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse("5/3/0"),
                        CemiFrame.APCI_GROUP_WRITE, 1, new byte[0]));
                ctrl.sampleMinute(t0.plusSeconds(180), false);

                // Still inside the same 10-minute bucket (23:50..23:59): heating flush has not written heatingStatsFile yet
                assertFalse(java.nio.file.Files.exists(liveCfg.heatingStatsFile()),
                        "Heating minutes must not flush to disk every minute inside the same 10-minute bucket");

                // Roll into next 10-minute bucket AND next month (2026-12-01 00:00) with 2 rooms heating -> +2 (Dec=2) and flush!
                ctrl.onKnxFrame(new CemiFrame(CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse("5/3/0"),
                        CemiFrame.APCI_GROUP_WRITE, 0, new byte[0]));
                java.time.Instant tNextBucket = java.time.ZonedDateTime.of(2026, 12, 1, 0, 0, 0, 0, zone).toInstant();
                ctrl.sampleMinute(tNextBucket, false);

                assertTrue(java.nio.file.Files.exists(liveCfg.heatingStatsFile()),
                        "10-minute bucket rollover must flush dirty heating minutes to heatingStatsFile");

                Map<String, Object> tunnel = Json.asObject(
                        Json.asObject(ctrl.snapshot().get("connections")).get("knxTunnel"));
                assertNotNull(tunnel.get("heatingMinutesMonth"));
                assertNotNull(tunnel.get("heatingMinutesCurrentMonth"));
                Map<String, Object> byMonth = Json.asObject(tunnel.get("heatingMinutesByMonth"));
                assertEquals(6, Json.asInt(byMonth.get("2026-11")));
                assertEquals(2, Json.asInt(byMonth.get("2026-12")));
            }

            // Reload in a fresh controller instance and verify persisted totals appear in snapshot
            try (SseHub sse2 = new SseHub();
                 ApartmentController ctrl2 = new ApartmentController(liveCfg, sse2)) {
                ctrl2.loadPersistedState();
                Map<String, Object> tunnel2 = Json.asObject(
                        Json.asObject(ctrl2.snapshot().get("connections")).get("knxTunnel"));
                Map<String, Object> byMonth2 = Json.asObject(tunnel2.get("heatingMinutesByMonth"));
                assertEquals(6, Json.asInt(byMonth2.get("2026-11")));
                assertEquals(2, Json.asInt(byMonth2.get("2026-12")));
            }
        } finally {
            java.nio.file.Files.deleteIfExists(stateFile);
            java.nio.file.Files.deleteIfExists(stateFile.resolveSibling(stateFile.getFileName() + ".tmp"));
            deleteTempLogFiles(tempLogFile);
        }
    }

    @Test
    void demoModeEntersVentilationHeatingAfterUiFireplaceDelay() throws Exception {
        assertEquals(10L, DemoFireplaceHeater.DEFAULT_DELAY_SECONDS);

        AppConfig cfg = new AppConfig(
                "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"),
                "127.0.0.1", 0, 30, true
        );
        try (SseHub sse = new SseHub();
             ApartmentController ctrl = new ApartmentController(cfg, sse)) {

            ctrl.setDemoFireplaceHeatingDelayMs(80L);
            ctrl.start();

            // Initially idle (not heating, heating adjustment on Supply air)
            assertEquals(Boolean.FALSE, Json.asObject(ctrl.snapshot().get("apartment")).get("ventilationHeating"));
            Map<String, Object> initialVx = Json.asObject(Json.asObject(ctrl.snapshot().get("connections")).get("vallox"));
            assertEquals(ValloxProtocol.SUPPLY_HEATING_ADJUST_SUPPLY, Json.asInt(initialVx.get("supplyHeatingAdjustMode")));
            assertEquals("Supply air", initialVx.get("supplyHeatingAdjustModeLabel"));

            // Switch to Fireplace via UI -> immediately triggers Extract air adjustment mode (banner),
            // initially not heating, then enters heating after delay
            ctrl.valloxService().startFireplace();
            assertEquals(Boolean.FALSE, Json.asObject(ctrl.snapshot().get("apartment")).get("ventilationHeating"));
            Map<String, Object> fpVx = Json.asObject(Json.asObject(ctrl.snapshot().get("connections")).get("vallox"));
            assertEquals(ValloxProtocol.SUPPLY_HEATING_ADJUST_EXTRACT, Json.asInt(fpVx.get("supplyHeatingAdjustMode")));
            assertEquals("Extract air", fpVx.get("supplyHeatingAdjustModeLabel"));

            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
            while (!Boolean.TRUE.equals(Json.asObject(ctrl.snapshot().get("apartment")).get("ventilationHeating"))
                    && System.nanoTime() < deadline) {
                Thread.sleep(15);
            }
            Map<String, Object> heatingSnap = ctrl.snapshot();
            assertEquals(Boolean.TRUE, Json.asObject(heatingSnap.get("apartment")).get("ventilationHeating"),
                    "Demo ventilation should enter heating mode after Fireplace delay");
            assertEquals(Boolean.TRUE, Json.asObject(
                    Json.asObject(heatingSnap.get("connections")).get("vallox")).get("heaterOn"));

            // Leaving Fireplace back to Home immediately clears demo heating and restores Supply air adjustment
            ctrl.writeRouter().setVentilation(true);
            assertEquals(Boolean.FALSE, Json.asObject(ctrl.snapshot().get("apartment")).get("ventilationHeating"));
            Map<String, Object> restoredVx = Json.asObject(Json.asObject(ctrl.snapshot().get("connections")).get("vallox"));
            assertEquals(Boolean.FALSE, restoredVx.get("heaterOn"));
            assertEquals(ValloxProtocol.SUPPLY_HEATING_ADJUST_SUPPLY, Json.asInt(restoredVx.get("supplyHeatingAdjustMode")));
            assertEquals("Supply air", restoredVx.get("supplyHeatingAdjustModeLabel"));
        }
    }

    @Test
    void demoModeCancelledFireplaceBeforeDelayDoesNotActivateHeating() throws Exception {
        AppConfig cfg = new AppConfig(
                "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"),
                "127.0.0.1", 0, 30, true
        );
        try (SseHub sse = new SseHub();
             ApartmentController ctrl = new ApartmentController(cfg, sse)) {

            ctrl.setDemoFireplaceHeatingDelayMs(150L);
            ctrl.start();

            // Cancelling Fireplace before the delay expires prevents heating from activating
            ctrl.valloxService().startFireplace();
            ctrl.writeRouter().setVentilation(false);
            Thread.sleep(250);
            assertEquals(Boolean.FALSE, Json.asObject(ctrl.snapshot().get("apartment")).get("ventilationHeating"),
                    "Cancelled Fireplace session must not turn on heating after delay");
        }
    }

    @Test
    void demoModeEntersVentilationHeatingAfterApiFireplaceDelay() throws Exception {
        AppConfig cfg = new AppConfig(
                "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"),
                "127.0.0.1", 0, 30, true
        );
        try (SseHub sse = new SseHub();
             ApartmentController ctrl = new ApartmentController(cfg, sse)) {

            ctrl.setDemoFireplaceHeatingDelayMs(60L);
            ctrl.start();

            // API Fireplace trigger (/api/fireplace/on) activates heating after delay and /api/fireplace/off clears it
            ctrl.valloxService().handleFireplaceApiCommand(true);
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
            while (!Boolean.TRUE.equals(Json.asObject(ctrl.snapshot().get("apartment")).get("ventilationHeating"))
                    && System.nanoTime() < deadline) {
                Thread.sleep(15);
            }
            assertEquals(Boolean.TRUE, Json.asObject(ctrl.snapshot().get("apartment")).get("ventilationHeating"));
            ctrl.valloxService().handleFireplaceApiCommand(false);
            assertEquals(Boolean.FALSE, Json.asObject(ctrl.snapshot().get("apartment")).get("ventilationHeating"));
        }
    }

    @Test
    void sampleMinuteRecalculatesValloxWattMinutesAsCellCoolsAndPersistsOnRollover() throws Exception {
        Path stateFile = java.nio.file.Files.createTempFile("knx-vallox-wmin-", ".json");
        java.nio.file.Files.deleteIfExists(stateFile);
        Path tempLogFile = null;
        try {
            AppConfig liveCfg = new AppConfig(
                    "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"), stateFile,
                    "127.0.0.1", 0, 30, false
            );
            tempLogFile = liveCfg.tempLogFile();
            java.time.ZoneId zone = java.time.ZoneId.systemDefault();
            ee.knx.vallox.DemoValloxClient vallox = new ee.knx.vallox.DemoValloxClient("127.0.0.1", 80);
            // Fireplace mode: extract=0%, supply=70% (Q = 56.7 l/s)
            vallox.writeRegisters(Map.of(
                    ee.knx.vallox.ValloxProtocol.A_CYC_FIREPLACE_EXTR_FAN, 0,
                    ee.knx.vallox.ValloxProtocol.A_CYC_FIREPLACE_SUPP_FAN, 70,
                    ee.knx.vallox.ValloxProtocol.A_CYC_FIREPLACE_TIMER, 15
            ));

            try (SseHub sse = new SseHub();
                 ApartmentController ctrl = ApartmentController.builder(liveCfg, sse).valloxClient(vallox).build()) {
                java.time.Instant t0 = java.time.ZonedDateTime.of(2026, 11, 30, 23, 56, 0, 0, zone).toInstant();

                // Minute 0: Fireplace just started, cell still warm, heater still OFF -> +0 W·min
                vallox.setIoHeater(0);
                vallox.setSupplyCellAirTempC(19.0);
                vallox.setSupplyAirTempC(18.5);
                ctrl.valloxService().pollQuietly();
                ctrl.sampleMinute(t0, false);
                Map<String, Object> vx0 = Json.asObject(Json.asObject(ctrl.snapshot().get("connections")).get("vallox"));
                assertTrue(Json.asObject(vx0.get("heatingWattMinutesByMonth")).isEmpty());
                assertEquals(0, Json.asInt(vx0.get("estimatedHeaterWatts")));

                // Minute 1: Cell cooled to 14.0 °C, heater turns ON holding supply at 18.0 °C (ΔT=4.0 °C -> 277 W)
                vallox.setIoHeater(1);
                vallox.setSupplyCellAirTempC(14.0);
                vallox.setSupplyAirTempC(18.0);
                ctrl.valloxService().pollQuietly();
                ctrl.sampleMinute(t0.plusSeconds(60), false);

                // Minute 2: Cell cooled further to 10.0 °C, supply stays 18.0 °C (ΔT=8.0 °C -> 553 W; Nov=830)
                vallox.setSupplyCellAirTempC(10.0);
                ctrl.valloxService().pollQuietly();
                ctrl.sampleMinute(t0.plusSeconds(120), false);

                // Still inside 23:50..23:59 bucket: must not flush to disk yet
                assertFalse(java.nio.file.Files.exists(liveCfg.heatingStatsFile()),
                        "Vallox watt-minutes must not flush to disk before 10-minute bucket rollover");

                // Roll into next 10-minute bucket AND next month (2026-12-01 00:00): cell at 2.0 °C -> clamped 900 W
                vallox.setSupplyCellAirTempC(2.0);
                ctrl.valloxService().pollQuietly();
                java.time.Instant tNextBucket = java.time.ZonedDateTime.of(2026, 12, 1, 0, 0, 0, 0, zone).toInstant();
                ctrl.sampleMinute(tNextBucket, false);

                assertTrue(java.nio.file.Files.exists(liveCfg.heatingStatsFile()),
                        "10-minute bucket rollover must flush dirty Vallox watt-minutes to heatingStatsFile");

                Map<String, Object> vx = Json.asObject(Json.asObject(ctrl.snapshot().get("connections")).get("vallox"));
                assertNotNull(vx.get("heatingWattMinutesMonth"));
                assertNotNull(vx.get("heatingWattMinutesCurrentMonth"));
                assertEquals(900, Json.asInt(vx.get("estimatedHeaterWatts")));
                Map<String, Object> byMonth = Json.asObject(vx.get("heatingWattMinutesByMonth"));
                assertEquals(830, Json.asInt(byMonth.get("2026-11")));
                assertEquals(900, Json.asInt(byMonth.get("2026-12")));
            }

            // Reload in a fresh controller instance and verify persisted Vallox watt-minutes appear in snapshot
            try (SseHub sse2 = new SseHub();
                 ApartmentController ctrl2 = ApartmentController.builder(liveCfg, sse2).valloxClient(vallox).build()) {
                ctrl2.loadPersistedState();
                Map<String, Object> vx2 = Json.asObject(Json.asObject(ctrl2.snapshot().get("connections")).get("vallox"));
                Map<String, Object> byMonth2 = Json.asObject(vx2.get("heatingWattMinutesByMonth"));
                assertEquals(830, Json.asInt(byMonth2.get("2026-11")));
                assertEquals(900, Json.asInt(byMonth2.get("2026-12")));
            }
        } finally {
            java.nio.file.Files.deleteIfExists(stateFile);
            java.nio.file.Files.deleteIfExists(stateFile.resolveSibling(stateFile.getFileName() + ".tmp"));
            deleteTempLogFiles(tempLogFile);
        }
    }

    private static void deleteTempLogFiles(Path baseFile) throws Exception {
        if (baseFile == null) {
            return;
        }
        java.nio.file.Files.deleteIfExists(baseFile);
        java.nio.file.Files.deleteIfExists(baseFile.resolveSibling(baseFile.getFileName() + ".tmp"));
        Path dir = baseFile.toAbsolutePath().normalize().getParent();
        if (dir == null || !java.nio.file.Files.isDirectory(dir)) {
            return;
        }
        String prefix = ee.knx.service.history.RoomTemperatureLogService.dailyFilePrefix(baseFile);
        try (var stream = java.nio.file.Files.list(dir)) {
            for (Path p : stream.toList()) {
                String name = p.getFileName().toString();
                if (name.startsWith(prefix) && name.endsWith(".jsonl")) {
                    java.nio.file.Files.deleteIfExists(p);
                }
            }
        }
    }

    @Test
    void sideEffectRejectionPreservesFlaggedTasksAndResetsPendingFlagsOnDrop() throws Exception {
        java.util.concurrent.CountDownLatch workerStarted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseWorker = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ThreadPoolExecutor exec = new java.util.concurrent.ThreadPoolExecutor(
                1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(2),
                SideEffectExecutor::handleRejectedSideEffect
        );
        try {
            // Occupy the single worker thread so subsequent tasks sit in the 2-slot queue
            exec.execute(() -> {
                workerStarted.countDown();
                try {
                    releaseWorker.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(workerStarted.await(2, java.util.concurrent.TimeUnit.SECONDS));

            java.util.concurrent.atomic.AtomicBoolean safetyFlag = new java.util.concurrent.atomic.AtomicBoolean(true);
            java.util.concurrent.atomic.AtomicBoolean safetyRan = new java.util.concurrent.atomic.AtomicBoolean(false);
            java.util.concurrent.atomic.AtomicBoolean expendableRan = new java.util.concurrent.atomic.AtomicBoolean(false);
            java.util.concurrent.atomic.AtomicBoolean flushFlag = new java.util.concurrent.atomic.AtomicBoolean(true);
            java.util.concurrent.atomic.AtomicBoolean flushRan = new java.util.concurrent.atomic.AtomicBoolean(false);

            // Queue slot 1: flagged safety task; slot 2: expendable broadcast task
            exec.execute(new SideEffectExecutor.SideEffectTask("safety", () -> safetyRan.set(true), safetyFlag));
            exec.execute(new SideEffectExecutor.SideEffectTask("broadcast", () -> expendableRan.set(true), null));
            // 3rd queued task overflows capacity 2: must evict expendable broadcast, keeping flagged safety task
            exec.execute(new SideEffectExecutor.SideEffectTask("flush", () -> flushRan.set(true), flushFlag));

            assertEquals(2, exec.getQueue().size());
            assertTrue(safetyFlag.get(), "Flagged safety task must stay queued while an expendable task exists");

            // Now both slots hold flagged tasks; a 4th task must evict the oldest flagged task AND reset its flag
            java.util.concurrent.atomic.AtomicBoolean thirdFlag = new java.util.concurrent.atomic.AtomicBoolean(true);
            java.util.concurrent.CountDownLatch thirdDone = new java.util.concurrent.CountDownLatch(1);
            exec.execute(new SideEffectExecutor.SideEffectTask("third", thirdDone::countDown, thirdFlag));

            assertFalse(safetyFlag.get(), "Evicted flagged task must have its pending flag reset so it cannot wedge");

            releaseWorker.countDown();
            assertTrue(thirdDone.await(2, java.util.concurrent.TimeUnit.SECONDS));
            assertFalse(expendableRan.get());
            assertFalse(safetyRan.get());
            assertTrue(flushRan.get());
            assertFalse(flushFlag.get());
            assertFalse(thirdFlag.get());
        } finally {
            releaseWorker.countDown();
            exec.shutdownNow();
        }

        // Rejected submission after shutdown must also reset its pending flag
        java.util.concurrent.atomic.AtomicBoolean afterShutdownFlag = new java.util.concurrent.atomic.AtomicBoolean(true);
        exec.execute(new SideEffectExecutor.SideEffectTask("post-shutdown", () -> {}, afterShutdownFlag));
        assertFalse(afterShutdownFlag.get(), "Task rejected after shutdown must reset its pending flag");
    }

    @Test
    void automaticFireplaceSettingGatesApiCommandsAndPersistsAcrossRestarts() throws Exception {
        Path stateFile = java.nio.file.Files.createTempFile("knx-fp-auto-", ".json");
        try {
            java.nio.file.Files.deleteIfExists(stateFile);
            AppConfig demoCfg = new AppConfig(
                    "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"), stateFile,
                    "127.0.0.1", 0, 30, true
            );
            try (SseHub sse = new SseHub();
                 ApartmentController ctrl = new ApartmentController(demoCfg, sse)) {
                ctrl.start();
                assertTrue(ctrl.valloxService().isFireplaceAutoEnabled(), "Automatic Fireplace mode defaults to enabled");

                // Disable Automatic Fireplace mode
                assertFalse(ctrl.valloxService().setFireplaceAutoEnabled(false));
                assertFalse(ctrl.valloxService().isFireplaceAutoEnabled());

                // API ON command is ignored while disabled
                ValloxModels.FireplaceApiOutcome ignoredOn = ctrl.valloxService().handleFireplaceApiCommand(true);
                assertFalse(ignoredOn.isAccepted());
                assertFalse(ignoredOn.status().isActive());
                assertFalse(ctrl.valloxService().isFireplaceActive());

                // Manual UI Fireplace start still works
                ValloxModels.FireplaceStatus manualStarted = ctrl.valloxService().startFireplace();
                assertTrue(manualStarted.isActive());
                assertTrue(ctrl.valloxService().isFireplaceActive());

                // API OFF command is ignored while disabled, leaving manual Fireplace running
                ValloxModels.FireplaceApiOutcome ignoredOff = ctrl.valloxService().handleFireplaceApiCommand(false);
                assertFalse(ignoredOff.isAccepted());
                assertTrue(ignoredOff.status().isActive());
                assertTrue(ctrl.valloxService().isFireplaceActive());

                // Re-enabling allows API OFF and API ON commands again
                assertTrue(ctrl.valloxService().setFireplaceAutoEnabled(true));
                ValloxModels.FireplaceApiOutcome acceptedOff = ctrl.valloxService().handleFireplaceApiCommand(false);
                assertTrue(acceptedOff.isAccepted());
                assertFalse(acceptedOff.status().isActive());

                ValloxModels.FireplaceApiOutcome acceptedOn = ctrl.valloxService().handleFireplaceApiCommand(true);
                assertTrue(acceptedOn.isAccepted());
                assertTrue(acceptedOn.status().isActive());
                assertEquals(59, acceptedOn.status().remainingMinutes());
            }

            // Live mode persists disabled state across restarts
            AppConfig liveCfg = new AppConfig(
                    "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"), stateFile,
                    "127.0.0.1", 0, 30, false
            );
            try (SseHub sse = new SseHub();
                 ApartmentController ctrl = new ApartmentController(liveCfg, sse)) {
                ctrl.valloxService().setFireplaceAutoEnabled(false);
            }
            try (SseHub sse = new SseHub();
                 ApartmentController ctrl = new ApartmentController(liveCfg, sse)) {
                ctrl.loadPersistedState();
                assertFalse(ctrl.valloxService().isFireplaceAutoEnabled());
                Map<String, Object> apt = Json.asObject(ctrl.snapshot().get("apartment"));
                Map<String, Object> fpAuto = Json.asObject(apt.get("fireplaceAuto"));
                assertEquals(Boolean.FALSE, fpAuto.get("enabled"));
            }
        } finally {
            java.nio.file.Files.deleteIfExists(stateFile);
        }
    }

    @Test
    void cachesSystemMetricsAndRefreshesOnTenMinuteCycleOnlyWithClients() throws Exception {
        java.util.concurrent.atomic.AtomicReference<java.time.Instant> now =
                new java.util.concurrent.atomic.AtomicReference<>(java.time.Instant.parse("2026-12-12T10:00:00Z"));
        java.time.Clock mutableClock = new java.time.Clock() {
            @Override
            public java.time.ZoneOffset getZone() {
                return java.time.ZoneOffset.UTC;
            }

            @Override
            public java.time.Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public java.time.Instant instant() {
                return now.get();
            }
        };
        java.util.concurrent.atomic.AtomicInteger readCount = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.function.Supplier<SystemMetricsReader.SystemMetrics> reader = () -> {
            int n = readCount.incrementAndGet();
            return new SystemMetricsReader.SystemMetrics(45.0 + n, 1000L * n, 600L - n, 923L);
        };
        java.util.function.Supplier<String> endpointReader = () -> "192.168.0." + (100 + readCount.get());

        AppConfig cfg = new AppConfig(
                "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"),
                "127.0.0.1", 0, 30, true
        );
        try (SseHub sse = new SseHub();
             ApartmentController ctrl = ApartmentController.builder(cfg, sse)
                     .valloxClient(new ee.knx.vallox.DemoValloxClient("127.0.0.1", 80))
                     .clock(mutableClock)
                     .metricsReader(reader)
                     .serverEndpointReader(endpointReader)
                     .build()) {
            ctrl.start();
            assertEquals(1, readCount.get(), "Startup should populate initial system metrics once");

            // Repeated snapshots serve from memory without re-reading host metrics
            Map<String, Object> server1 = Json.asObject(ctrl.snapshot().get("server"));
            assertEquals("192.168.0.101", server1.get("endpoint"));
            assertEquals(46.0, Json.asDouble(server1.get("cpuTempC")), 0.001);
            assertEquals(1000, Json.asInt(server1.get("uptimeSeconds")));
            assertEquals(599, Json.asInt(server1.get("freeMemoryMb")));
            assertEquals(1, readCount.get());

            // 1-minute samples within the initial 10-minute bucket do not re-read metrics
            ctrl.sampleMinute(now.get(), false);
            now.set(java.time.Instant.parse("2026-12-12T10:05:00Z"));
            ctrl.sampleMinute(now.get(), false);
            assertEquals(1, readCount.get());

            // 10-minute bucket rollover with NO connected clients skips reading metrics
            now.set(java.time.Instant.parse("2026-12-12T10:10:00Z"));
            ctrl.sampleMinute(now.get(), false);
            assertEquals(1, readCount.get(), "10-minute tick without clients must not read system metrics");

            // Joining client refreshes stale cache once for the 10:10 bucket; subsequent reads serve from cache
            Map<String, Object> joinSnap = ctrl.sseInitialSnapshotForJoiningClient();
            assertEquals(2, readCount.get());
            assertEquals(47.0, Json.asDouble(Json.asObject(joinSnap.get("server")).get("cpuTempC")), 0.001);

            java.io.ByteArrayOutputStream sseOut = new java.io.ByteArrayOutputStream();
            SseHub.Client client = sse.register(sseOut);
            try {
                // Another snapshot in the same 10-minute bucket still serves from memory
                ctrl.sseInitialSnapshot();
                ctrl.snapshot();
                assertEquals(2, readCount.get());

                // 1-minute tick inside the 10:10 bucket does not re-read
                now.set(java.time.Instant.parse("2026-12-12T10:15:00Z"));
                ctrl.sampleMinute(now.get(), false);
                assertEquals(2, readCount.get());

                // Next 10-minute bucket rollover WITH a connected client refreshes cache in memory
                now.set(java.time.Instant.parse("2026-12-12T10:20:00Z"));
                ctrl.sampleMinute(now.get(), false);
                assertEquals(3, readCount.get(), "10-minute tick with clients must refresh cached system metrics");

                // 60-second web update cycle flushes updated metrics from memory without re-reading
                assertTrue(ctrl.flushPendingState());
                assertEquals(3, readCount.get(), "60-second broadcast must serve cached system metrics from memory");
                Map<String, Object> serverAfter = Json.asObject(ctrl.snapshot().get("server"));
                assertEquals("192.168.0.103", serverAfter.get("endpoint"));
                assertEquals(48.0, Json.asDouble(serverAfter.get("cpuTempC")), 0.001);
                assertEquals(3000, Json.asInt(serverAfter.get("uptimeSeconds")));
                assertEquals(597, Json.asInt(serverAfter.get("freeMemoryMb")));
                assertEquals(3, readCount.get());
            } finally {
                sse.unregister(client);
            }
        }
    }

    @Test
    void snapshotIncludesValloxFilterReminderAndFaultDiagnostics() {
        ee.knx.vallox.DemoValloxClient vallox = new ee.knx.vallox.DemoValloxClient("127.0.0.1", 80);
        vallox.setSupplyHeatingAdjustMode(ee.knx.vallox.ValloxProtocol.SUPPLY_HEATING_ADJUST_EXTRACT);
        vallox.setLimpMode(true);
        vallox.setFaults(List.of(new ee.knx.vallox.ValloxProtocol.ValloxFault(
                0, 2, ee.knx.vallox.ValloxProtocol.FAULT_SEVERITY_SEVERE,
                java.time.LocalDate.of(2026, 12, 10),
                java.time.LocalDate.of(2026, 12, 12),
                4,
                ee.knx.vallox.ValloxProtocol.FAULT_STATUS_ACTIVE
        )));

        AppConfig cfg = new AppConfig(
                "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"),
                "127.0.0.1", 0, 30, true
        );
        try (SseHub sse = new SseHub();
             ApartmentController ctrl = ApartmentController.builder(cfg, sse).valloxClient(vallox).build()) {
            ctrl.start();
            Map<String, Object> snap = ctrl.snapshot();
            assertEquals("demo", snap.get("mode"));
            Map<String, Object> conn = Json.asObject(snap.get("connections"));
            Map<String, Object> vx = Json.asObject(conn.get("vallox"));

            assertEquals(Boolean.TRUE, vx.get("filterChangeDue"));
            assertEquals(1, Json.asInt(vx.get("supplyHeatingAdjustMode")));
            assertEquals("Extract air", vx.get("supplyHeatingAdjustModeLabel"));
            assertNotNull(vx.get("filterChangedDate"));
            assertNotNull(vx.get("filterNextChangeDate"));
            assertEquals(0, Json.asInt(vx.get("remainingFilterDays")));
            assertEquals(Boolean.TRUE, vx.get("limpMode"));
            assertEquals(Boolean.TRUE, vx.get("hasActiveFault"));
            assertEquals(1, Json.asInt(vx.get("activeFaultCount")));
            assertEquals(1, Json.asInt(vx.get("totalFaultCount")));

            List<Object> faults = Json.asList(vx.get("faults"));
            assertEquals(1, faults.size());
            Map<String, Object> f0 = Json.asObject(faults.get(0));
            assertEquals(2, Json.asInt(f0.get("code")));
            assertEquals("Supply air fan", f0.get("message"));
            assertEquals("Severe", f0.get("severityLabel"));
            assertEquals("Active", f0.get("statusLabel"));
            assertEquals(Boolean.TRUE, f0.get("active"));
            assertEquals(4, Json.asInt(f0.get("count")));
            assertEquals("2026-12-10", f0.get("firstDate"));
            assertEquals("2026-12-12", f0.get("lastDate"));
        }
    }

    @Test
    void sseJoinReconcilesStatePatchesAndTempLogDeltasBroadcastDuringJoinWindow() throws Exception {
        AppConfig liveCfg = new AppConfig(
                "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"),
                "127.0.0.1", 0, 30, false
        );
        PhysicalAddress pa = PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x01);

        // Scenario 1: First client joins when 0 clients connected; state + tempLog mutate and flush while !hasClients()
        try (SseHub sse = new SseHub();
             ApartmentController ctrl = new ApartmentController(liveCfg, sse)) {
            ApartmentController.JoiningSseSnapshot joiningA = ctrl.prepareJoiningSseSnapshot(null, 0L);

            // Before client A activates, KNX frame updates rooms + tempLog and periodic flush runs while 0 clients
            ctrl.onKnxFrame(new CemiFrame(
                    CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse("5/2/1"),
                    CemiFrame.APCI_GROUP_WRITE, 0, DptCodec.encodeDpt9(22.7)));
            ctrl.flushPendingState();

            java.io.ByteArrayOutputStream outA = new java.io.ByteArrayOutputStream();
            SseHub.Client clientA;
            try (SseHub.Reservation rA = sse.tryReserve()) {
                assertNotNull(rA);
                clientA = rA.activate("client-a", outA,
                        new SseHub.InitialEvent("state", Json.stringify(joiningA.snapshot())));
            }
            assertNotNull(clientA);
            ctrl.reconcileJoinedSseClient(clientA, joiningA);

            long deadlineA = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < deadlineA) {
                String text = outA.toString(java.nio.charset.StandardCharsets.UTF_8);
                if (text.contains("event: statePatch\n") && text.contains("event: roomTempLogDelta\n")) {
                    break;
                }
                Thread.sleep(10);
            }
            String deliveredA = outA.toString(java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(deliveredA.startsWith("event: state\n"), "Initial state must arrive first");
            assertTrue(deliveredA.contains("event: statePatch\n") && deliveredA.contains("22.7"),
                    "First client must receive rooms statePatch missed before activation: " + deliveredA);
            assertTrue(deliveredA.contains("event: roomTempLogDelta\n"),
                    "First client must receive roomTempLogDelta missed before activation: " + deliveredA);

            // Scenario 2: Second client joins while Client A is connected; state + tempLog mutate and broadcast to A
            ApartmentController.JoiningSseSnapshot joiningB = ctrl.prepareJoiningSseSnapshot(null, 0L);

            ctrl.onKnxFrame(new CemiFrame(
                    CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse("5/2/1"),
                    CemiFrame.APCI_GROUP_WRITE, 0, DptCodec.encodeDpt9(23.4)));
            ctrl.flushPendingState();

            java.io.ByteArrayOutputStream outB = new java.io.ByteArrayOutputStream();
            SseHub.Client clientB;
            try (SseHub.Reservation rB = sse.tryReserve()) {
                assertNotNull(rB);
                clientB = rB.activate("client-b", outB,
                        new SseHub.InitialEvent("state", Json.stringify(joiningB.snapshot())));
            }
            assertNotNull(clientB);
            ctrl.reconcileJoinedSseClient(clientB, joiningB);

            long deadlineB = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < deadlineB) {
                String text = outB.toString(java.nio.charset.StandardCharsets.UTF_8);
                if (text.contains("23.4") && text.contains("event: roomTempLogDelta\n")) {
                    break;
                }
                Thread.sleep(10);
            }
            String deliveredB = outB.toString(java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(deliveredB.startsWith("event: state\n"), "Initial state must arrive first");
            assertTrue(deliveredB.contains("event: statePatch\n") && deliveredB.contains("23.4"),
                    "Second client must receive rooms statePatch broadcast before activation: " + deliveredB);
            assertTrue(deliveredB.contains("event: roomTempLogDelta\n"),
                    "Second client must receive roomTempLogDelta broadcast before activation: " + deliveredB);

            sse.unregister(clientB);
            sse.unregister(clientA);
        }
    }
}
