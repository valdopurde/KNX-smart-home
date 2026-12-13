package ee.knx.service.timer;

import ee.knx.knx.GaValueState;
import ee.knx.model.CoolingTimer;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.service.StateStore;
import ee.knx.service.vallox.ValloxService;
import ee.knx.vallox.DemoValloxClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

class CoolingTimerServiceTest {

    private static Map<String, GaValueState> eligibleStates() {
        Map<String, GaValueState> states = new ConcurrentHashMap<>();
        for (GroupAddressSpec spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }
        states.get(GroupAddressRegistry.GA_VANNITUBA_HEATING).update(false, "1.1.1", "KNX_BUS");
        states.get(GroupAddressRegistry.GA_ELUTUBA_HEATING).update(false, "1.1.12", "KNX_BUS");
        states.get(GroupAddressRegistry.GA_MAGAMISTUBA_HEATING).update(false, "1.1.13", "KNX_BUS");

        states.get(GroupAddressRegistry.GA_VANNITUBA_SETPOINT).update(21.0, "1.1.11", "BAOS_REST");
        states.get(GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP).update(22.5, "1.1.11", "BAOS_REST");
        states.get(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP).update(22.2, "1.1.1", "KNX_BUS");

        states.get(GroupAddressRegistry.GA_ELUTUBA_SETPOINT).update(20.0, "1.1.12", "BAOS_REST");
        states.get(GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP).update(21.5, "1.1.12", "BAOS_REST");

        states.get(GroupAddressRegistry.GA_MAGAMISTUBA_SETPOINT).update(19.0, "1.1.13", "BAOS_REST");
        states.get(GroupAddressRegistry.GA_MAGAMISTUBA_AIR_TEMP).update(20.5, "1.1.13", "BAOS_REST");
        states.get(GroupAddressRegistry.GA_VENTILATION).update(true, "1.1.2", "BAOS_REST");
        return states;
    }

    @Test
    void persistsCoolingTimersAlongsideBusOnlyStatesInKnxStateJson(@TempDir Path dir) {
        Path stateFile = dir.resolve("knx-state.json");
        Map<String, GaValueState> states = eligibleStates();
        states.get("5/1/5").update(true, "1.1.11", "KNX_BUS");

        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        StateStore store1 = new StateStore(stateFile, true);
        store1.save(states);

        try (ValloxService cooling = new ValloxService(vallox, states, Map.of(), () -> {})) {
            CoolingTimerService svc1 = new CoolingTimerService(store1, cooling, () -> {});
            int id1 = svc1.createTimer("Evening Cool", 35, List.of("mon", "wed", "fri"), 21, 30);
            int id2 = svc1.createTimer("Short Burst", 1, List.of("sun"), 14, 5);
            svc1.setTimerEnabled(id2, false);

            // Saving bus-only states again must NOT wipe coolingTimers
            states.get("5/2/3").update(false, "1.1.12", "KNX_BUS");
            store1.save(states);

            // Fresh StateStore + CoolingTimerService restores BOTH bus-only states and cooling timers
            StateStore store2 = new StateStore(stateFile, true);
            Map<String, GaValueState> restoredStates = new ConcurrentHashMap<>();
            for (GroupAddressSpec spec : GroupAddressRegistry.all()) {
                restoredStates.put(spec.ga(), new GaValueState());
            }
            store2.loadInto(restoredStates);
            CoolingTimerService svc2 = new CoolingTimerService(store2, cooling, () -> {});
            svc2.loadFromStore();

            assertEquals(Boolean.TRUE, restoredStates.get("5/1/5").value());
            assertEquals(Boolean.FALSE, restoredStates.get("5/2/3").value());
            assertEquals(2, svc2.timers().size());

            CoolingTimer t1 = svc2.timers().stream().filter(t -> t.id() == id1).findFirst().orElseThrow();
            assertEquals("Evening Cool", t1.name());
            assertEquals(35, t1.durationMinutes());
            assertTrue(t1.enabled());
            assertEquals(List.of("mon", "wed", "fri"), t1.daysOfWeek());
            assertEquals(21, t1.hour());
            assertEquals(30, t1.minute());

            CoolingTimer t2 = svc2.timers().stream().filter(t -> t.id() == id2).findFirst().orElseThrow();
            assertEquals(1, t2.durationMinutes());
            assertFalse(t2.enabled());
        }
    }

    @Test
    void enforcesDurationBoundsAndTriggersOncePerScheduledMinute(@TempDir Path dir) {
        Map<String, GaValueState> states = eligibleStates();
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        try (ValloxService cooling = new ValloxService(vallox, states, Map.of(), () -> {})) {
            cooling.pollQuietly();

            StateStore store = new StateStore(dir.resolve("knx-state.json"), true);
            CoolingTimerService svc = new CoolingTimerService(store, cooling, () -> {});

            // Duration validation: 1..59 min allowed, 0 and 60 rejected
            assertThrows(IllegalArgumentException.class, () -> svc.createTimer("Too short", 0, List.of("thu"), 10, 0));
            assertThrows(IllegalArgumentException.class, () -> svc.createTimer("Too long", 60, List.of("thu"), 10, 0));
            assertThrows(IllegalArgumentException.class, () -> svc.createTimer("", 25, List.of("thu"), 10, 0));
            assertThrows(IllegalArgumentException.class, () -> svc.createTimer("No days", 25, List.of(), 10, 0));

            int id = svc.createTimer("Afternoon Cool", 42, List.of("thu"), 15, 20);
            // Max boundary 59 min accepted on update, then set to 42 min
            svc.updateTimer(id, "Afternoon Cool", 59, List.of("thu"), 15, 20);
            assertEquals(59, svc.timers().get(0).durationMinutes());
            svc.updateTimer(id, "Afternoon Cool", 42, List.of("thu"), 15, 20);

            // Wrong day (Wednesday) or wrong minute -> does not fire
            ZonedDateTime wed = ZonedDateTime.of(2026, 11, 25, 15, 20, 0, 0, ZoneId.of("UTC"));
            svc.checkAndTriggerDueTimers(wed);
            assertEquals(0, vallox.readTables().extraTimerMinutes());

            // Thursday 15:20:05 -> fires and starts Vallox cooling for 42 min
            ZonedDateTime thu1 = ZonedDateTime.of(2026, 11, 26, 15, 20, 5, 0, ZoneId.of("UTC"));
            svc.checkAndTriggerDueTimers(thu1);
            assertEquals(42, vallox.readTables().extraTimerMinutes());
            assertTrue(svc.lastTriggerResult(id).started());

            // Simulate 1 minute passing on Vallox (41 min) and second check within same minute -> deduplicated (stays 41)
            vallox.tickMinute();
            cooling.pollQuietly();
            ZonedDateTime thu2 = ZonedDateTime.of(2026, 11, 26, 15, 20, 35, 0, ZoneId.of("UTC"));
            svc.checkAndTriggerDueTimers(thu2);
            assertEquals(41, vallox.readTables().extraTimerMinutes());

            // Renaming the timer without changing schedule must NOT re-fire it in the same minute
            svc.updateTimer(id, "Afternoon Cool Renamed", 42, List.of("thu"), 15, 20);
            ZonedDateTime thu3 = ZonedDateTime.of(2026, 11, 26, 15, 20, 50, 0, ZoneId.of("UTC"));
            svc.checkAndTriggerDueTimers(thu3);
            assertEquals(41, vallox.readTables().extraTimerMinutes());

            // Safety guard: when a room is heating, a due timer skips safely and records reason
            vallox.writeRegisters(Map.of(ee.knx.vallox.ValloxProtocol.A_CYC_EXTRA_TIMER, 0));
            cooling.pollQuietly();
            states.get(GroupAddressRegistry.GA_ELUTUBA_HEATING).update(true, "1.1.12", "KNX_BUS");
            int id2 = svc.createTimer("Heating Guard", 15, List.of("thu"), 16, 0);
            svc.checkAndTriggerDueTimers(ZonedDateTime.of(2026, 11, 26, 16, 0, 10, 0, ZoneId.of("UTC")));
            assertEquals(0, vallox.readTables().extraTimerMinutes());
            assertFalse(svc.lastTriggerResult(id2).started());
            assertTrue(svc.lastTriggerResult(id2).message().contains("Elutuba is in heating mode"));

            svc.deleteTimer(id2);
            assertEquals(1, svc.timers().size());

            // Monotonic ID allocation: deleting the highest-ID timer must NOT reuse its ID
            int id3 = svc.createTimer("Fresh Timer", 15, List.of("thu"), 17, 0);
            assertTrue(id3 > id2, "Expected monotonic timer ID > " + id2 + " but got " + id3);
            assertNull(svc.lastTriggerResult(id3), "New timer must not inherit deleted timer's trigger record");

            // Indefinite Cooling status exposes indefinite=true and clean label
            states.get(GroupAddressRegistry.GA_ELUTUBA_HEATING).update(false, "1.1.12", "KNX_BUS");
            vallox.writeRegisters(Map.of(ee.knx.vallox.ValloxProtocol.A_CYC_EXTRA_TIMER,
                    ee.knx.vallox.ValloxProtocol.TIMER_INDEFINITE));
            cooling.pollQuietly();
            ValloxService.CoolingStatus indefStatus = cooling.evaluateCooling();
            assertTrue(indefStatus.indefinite());
            assertEquals("Cooling", indefStatus.buttonLabel());
            assertEquals(Boolean.TRUE, ee.knx.json.Json.toMap(indefStatus).get("indefinite"));
        }
    }
}
