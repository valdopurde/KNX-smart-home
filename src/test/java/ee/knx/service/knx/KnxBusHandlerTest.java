package ee.knx.service.knx;

import ee.knx.baos.BaosRestClient;
import ee.knx.config.AppConfig;
import ee.knx.demo.DemoSimulator;
import ee.knx.http.InMemoryHttpClient;
import ee.knx.http.InMemoryHttpClient.StubResponse;
import ee.knx.knx.CemiFrame;
import ee.knx.knx.GaValueState;
import ee.knx.knx.GroupAddress;
import ee.knx.knx.PhysicalAddress;
import ee.knx.logging.TelegramLog;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.service.SettingsStore;
import ee.knx.service.co2.Co2AutoControlService;
import ee.knx.service.history.RoomTemperatureLogService;
import ee.knx.service.timer.TimerService;
import ee.knx.service.vallox.ValloxService;
import ee.knx.vallox.DemoValloxClient;
import ee.knx.vallox.ValloxProtocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class KnxBusHandlerTest {

    @Test
    void suppressesSelfEchoFromLocalVentilationWriteWhilePreservingExternalFramesAndFailedWriteCleanup(
            @TempDir Path dir
    ) throws Exception {
        Path secret = dir.resolve("secret.json");
        Files.writeString(secret, "{\"username\":\"admin\",\"password\":\"pw\"}");
        Path stateFile = dir.resolve("knx-state.json");

        AtomicBoolean failBaosPut = new AtomicBoolean(false);
        InMemoryHttpClient http = new InMemoryHttpClient(req -> {
            String path = req.uri().getPath();
            if ("/rest/login".equals(path)) {
                return StubResponse.json(200, "\"tok-echo\"");
            }
            if ("/rest/logout".equals(path)) {
                return StubResponse.json(200, "");
            }
            if ("/rest/datapoints/values".equals(path) && "PUT".equals(req.method())) {
                if (failBaosPut.get()) {
                    return StubResponse.json(500, "{\"error\":\"offline\"}");
                }
                return StubResponse.json(200, "{}");
            }
            return StubResponse.json(404, "{}");
        });

        AppConfig liveCfg = new AppConfig(
                "127.0.0.1", 3671, "http://baos.test", secret, stateFile,
                "127.0.0.1", 0, 300, "127.0.0.1", 80, 60, false
        );

        Map<String, GaValueState> states = new ConcurrentHashMap<>();
        for (var spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }
        Map<String, Integer> discoveredWriteDp = new ConcurrentHashMap<>();
        Map<String, String> discoveredRoomNames = new ConcurrentHashMap<>();
        TelegramLog telegramLog = new TelegramLog();
        KnxBusStateStore busStateStore = KnxBusStateStore.disabled();
        RoomTemperatureLogService tempLog = RoomTemperatureLogService.inMemory();
        DemoSimulator demoSim = new DemoSimulator(states, telegramLog, () -> {});
        DemoValloxClient vallox = new DemoValloxClient("127.0.0.1", 80);
        TimerService timerService = new TimerService(false, discoveredWriteDp, () -> {});
        List<Runnable> queuedSideEffects = new ArrayList<>();

        try (ValloxService valloxService = new ValloxService(vallox, states, discoveredRoomNames, () -> {});
             BaosRestClient baosClient = new BaosRestClient("http://baos.test", secret, http);
             BaosPoller baosPoller = new BaosPoller(
                     states, discoveredWriteDp, discoveredRoomNames, timerService, tempLog, valloxService, () -> {})) {
            baosPoller.attachClient(baosClient);
            valloxService.pollQuietly();

            SettingsStore settingsStore = SettingsStore.disabled();
            Co2AutoControlService co2Auto = new Co2AutoControlService(
                    settingsStore, valloxService, () -> {}, Clock.systemUTC());
            KnxBusHandler busHandler = new KnxBusHandler(
                    states, telegramLog, busStateStore, tempLog, valloxService, co2Auto,
                    () -> null, () -> null, () -> null,
                    (name, task) -> queuedSideEffects.add(task),
                    () -> {}, () -> {}, () -> {});
            KnxWriteRouter writeRouter = new KnxWriteRouter(
                    liveCfg, states, discoveredWriteDp, telegramLog, busStateStore,
                    demoSim, vallox, valloxService, baosPoller, busHandler,
                    () -> null, rec -> {}, home -> {}, () -> {});

            PhysicalAddress baosAddr = PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x02);
            GroupAddress ventGa = GroupAddress.parse(GroupAddressRegistry.GA_VENTILATION);
            CemiFrame homeEcho = new CemiFrame(
                    CemiFrame.L_DATA_IND, false, baosAddr, ventGa, CemiFrame.APCI_GROUP_WRITE, 1, new byte[0]);
            CemiFrame awayFrame = new CemiFrame(
                    CemiFrame.L_DATA_IND, false, baosAddr, ventGa, CemiFrame.APCI_GROUP_WRITE, 0, new byte[0]);

            // 1. UI writes 5/0/3 = Home, then user immediately starts Boost before the bus self-echo arrives
            writeRouter.setVentilation(true);
            valloxService.startBoost();
            assertEquals(25, vallox.readTables().boostTimerMinutes());

            long tgBeforeEcho = telegramLog.latestSeq();
            busHandler.handleFrame(homeEcho, true);
            assertTrue(telegramLog.latestSeq() > tgBeforeEcho, "Bus echo must still be recorded in TelegramLog");
            assertTrue(queuedSideEffects.isEmpty(),
                    "Self-echo of local 5/0/3 write must not queue a redundant Vallox profile sync");
            assertEquals(25, vallox.readTables().boostTimerMinutes(),
                    "Newly started Boost must remain active after local 5/0/3 self-echo");

            // 2. Subsequent external 5/0/3 = Home (e.g. BAOS weekly timer, same value) MUST still cancel Boost
            busHandler.handleFrame(homeEcho, true);
            assertEquals(1, queuedSideEffects.size(), "External 5/0/3 frame must queue Vallox sync");
            queuedSideEffects.remove(0).run();
            assertEquals(0, vallox.readTables().boostTimerMinutes(),
                    "External 5/0/3 Home frame must cancel active Boost");

            // 3. Opposite-value external 5/0/3 = Away arriving right after local Home write MUST NOT be suppressed
            writeRouter.setVentilation(true);
            valloxService.startBoost();
            assertEquals(25, vallox.readTables().boostTimerMinutes());
            busHandler.handleFrame(awayFrame, true);
            assertEquals(1, queuedSideEffects.size(), "Opposite-value external 5/0/3 frame must not consume Home echo");
            queuedSideEffects.remove(0).run();
            assertEquals(0, vallox.readTables().boostTimerMinutes());
            assertEquals(ValloxProtocol.STATE_AWAY, vallox.readTables().state());
            // Consume the remaining Home self-echo cleanly
            busHandler.handleFrame(homeEcho, true);
            assertTrue(queuedSideEffects.isEmpty());

            // 4. Failed local write (BAOS 500 + no tunnel) must clear its expected echo token
            failBaosPut.set(true);
            assertThrows(IOException.class, () -> writeRouter.setVentilation(true));
            valloxService.startBoost();
            assertEquals(25, vallox.readTables().boostTimerMinutes());
            busHandler.handleFrame(homeEcho, true);
            assertEquals(1, queuedSideEffects.size(),
                    "Failed local write must not suppress a subsequent external 5/0/3 frame");
            queuedSideEffects.remove(0).run();
            assertEquals(0, vallox.readTables().boostTimerMinutes());
        }
    }

    @Test
    void broadcastsHeatingFlagChangesImmediatelyWhileKeepingNonHeatingFramesBatched() {
        Map<String, GaValueState> states = new ConcurrentHashMap<>();
        for (var spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }
        Map<String, String> discoveredRoomNames = new ConcurrentHashMap<>();
        TelegramLog telegramLog = new TelegramLog();
        KnxBusStateStore busStateStore = KnxBusStateStore.disabled();
        RoomTemperatureLogService tempLog = RoomTemperatureLogService.inMemory();
        DemoValloxClient vallox = new DemoValloxClient("127.0.0.1", 80);
        List<String> events = new ArrayList<>();
        List<Runnable> queuedSideEffects = new ArrayList<>();

        try (ValloxService valloxService = new ValloxService(vallox, states, discoveredRoomNames, () -> {})) {
            SettingsStore settingsStore = SettingsStore.disabled();
            Co2AutoControlService co2Auto = new Co2AutoControlService(
                    settingsStore, valloxService, () -> {}, Clock.systemUTC());
            KnxBusHandler busHandler = new KnxBusHandler(
                    states, telegramLog, busStateStore, tempLog, valloxService, co2Auto,
                    () -> null, () -> null, () -> null,
                    (name, task) -> {
                        events.add("queue:" + name);
                        queuedSideEffects.add(task);
                    },
                    () -> events.add("safetyStop"),
                    () -> events.add("dirty"),
                    () -> events.add("immediate"));

            PhysicalAddress pa = PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x0C);
            GroupAddress elutubaHeat = GroupAddress.parse(GroupAddressRegistry.GA_ELUTUBA_HEATING);
            GroupAddress floorTemp = GroupAddress.parse(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP);

            // Async mode: heating ON schedules safety stop, marks dirty fallback, and queues immediate broadcast
            busHandler.handleFrame(new CemiFrame(
                    CemiFrame.L_DATA_IND, false, pa, elutubaHeat, CemiFrame.APCI_GROUP_WRITE, 1, new byte[0]), true);
            assertEquals(List.of("safetyStop", "dirty", "queue:heating state broadcast"), events);
            assertEquals(1, queuedSideEffects.size());
            queuedSideEffects.remove(0).run();
            assertEquals("immediate", events.get(events.size() - 1));

            // Duplicate unchanged heating ON frame triggers neither dirty nor immediate broadcast
            events.clear();
            busHandler.handleFrame(new CemiFrame(
                    CemiFrame.L_DATA_IND, false, pa, elutubaHeat, CemiFrame.APCI_GROUP_WRITE, 1, new byte[0]), true);
            assertTrue(events.isEmpty(), "Unchanged heating frame must not trigger SSE broadcast");

            // Sync mode: heating OFF broadcasts immediately without running heating-ON safety stop
            busHandler.handleFrame(new CemiFrame(
                    CemiFrame.L_DATA_IND, false, pa, elutubaHeat, CemiFrame.APCI_GROUP_WRITE, 0, new byte[0]), false);
            assertEquals(List.of("immediate"), events);

            // Non-heating passive frame stays batched (dirty only)
            events.clear();
            busHandler.handleFrame(new CemiFrame(
                    CemiFrame.L_DATA_IND, false, pa, floorTemp, CemiFrame.APCI_GROUP_WRITE, 0,
                    ee.knx.knx.DptCodec.encodeDpt9(25.2)), true);
            assertEquals(List.of("dirty"), events);
            assertTrue(queuedSideEffects.isEmpty());
        }
    }
}
