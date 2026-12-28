package ee.knx.service.timer;

import ee.knx.knx.GaValueState;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.model.ValloxTempTimer;
import ee.knx.service.vallox.ValloxService;
import ee.knx.vallox.DemoValloxClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

class ValloxTempTimerServiceTest {

    private static Map<String, GaValueState> emptyStates() {
        Map<String, GaValueState> states = new ConcurrentHashMap<>();
        for (GroupAddressSpec spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }
        return states;
    }

    @Test
    void persistsAndRestoresValloxTempTimersInLocalTimerStore(@TempDir Path dir) {
        Path timersFile = dir.resolve("vallox-temp-timers.json");
        Map<String, GaValueState> states = emptyStates();
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);

        try (ValloxService cooling = new ValloxService(vallox, states, Map.of(), () -> {})) {
            ValloxTempTimerService vxSvc1 = new ValloxTempTimerService(
                    LocalTimerStore.valloxTempTimers(timersFile, true), cooling, () -> {});
            int id1 = vxSvc1.createTimer("Vallox Morning", 17.5, List.of("mon", "fri"), 7, 15);
            int id2 = vxSvc1.createTimer("Vallox Night", 16.0, List.of("sun"), 23, 0);
            vxSvc1.setTimerEnabled(id2, false);

            ValloxTempTimerService vxSvc2 = new ValloxTempTimerService(
                    LocalTimerStore.valloxTempTimers(timersFile, true), cooling, () -> {});
            vxSvc2.loadFromStore();

            assertEquals(2, vxSvc2.timers().size());

            ValloxTempTimer t1 = vxSvc2.timers().stream().filter(t -> t.id() == id1).findFirst().orElseThrow();
            assertEquals("Vallox Morning", t1.name());
            assertEquals(17.5, t1.targetTempC(), 0.01);
            assertTrue(t1.enabled());
            assertEquals(List.of("mon", "fri"), t1.daysOfWeek());
            assertEquals("07:15", t1.timeFormatted());

            ValloxTempTimer t2 = vxSvc2.timers().stream().filter(t -> t.id() == id2).findFirst().orElseThrow();
            assertEquals(16.0, t2.targetTempC(), 0.01);
            assertFalse(t2.enabled());
        }
    }

    @Test
    void enforcesTempBoundsAndTriggersHomeAwayTargetTempOncePerMinute(@TempDir Path dir) {
        Map<String, GaValueState> states = emptyStates();
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        try (ValloxService cooling = new ValloxService(vallox, states, Map.of(), () -> {})) {
            cooling.pollQuietly();

            LocalTimerStore<ValloxTempTimer> store =
                    LocalTimerStore.valloxTempTimers(dir.resolve("vallox-temp-timers.json"), true);
            ValloxTempTimerService svc = new ValloxTempTimerService(store, cooling, () -> {});

            // Validation: 5.0..18.0 °C allowed
            assertThrows(IllegalArgumentException.class, () -> svc.createTimer("Too Cold", 4.5, List.of("thu"), 7, 0));
            assertThrows(IllegalArgumentException.class, () -> svc.createTimer("Too Hot", 18.5, List.of("thu"), 7, 0));
            assertThrows(IllegalArgumentException.class, () -> svc.createTimer("", 18.0, List.of("thu"), 7, 0));
            assertThrows(IllegalArgumentException.class, () -> svc.createTimer("No Days", 18.0, List.of(), 7, 0));

            int id = svc.createTimer("Morning Warm", 16.0, List.of("thu"), 7, 30);
            svc.updateTimer(id, "Morning Warm", 17.0, List.of("thu"), 7, 30);
            assertEquals(17.0, svc.timers().get(0).targetTempC(), 0.01);

            // Max 2 Vallox Target Temp timers allowed; editing existing while at 2 still succeeds
            int id2 = svc.createTimer("Night Cool", 15.0, List.of("thu"), 22, 0);
            assertEquals(2, svc.timers().size());
            assertThrows(IllegalArgumentException.class,
                    () -> svc.createTimer("Third Timer", 16.5, List.of("thu"), 14, 0));
            svc.updateTimer(id2, "Night Cool Edited", 15.5, List.of("thu"), 22, 30);
            assertEquals(15.5, svc.timers().get(1).targetTempC(), 0.01);
            svc.deleteTimer(id2);
            assertEquals(1, svc.timers().size());

            // Wrong day -> does not fire (stays at default 18.0)
            svc.checkAndTriggerDueTimers(ZonedDateTime.of(2026, 11, 25, 7, 30, 0, 0, ZoneId.of("UTC")));
            assertEquals(18.0, vallox.readTables().homeTargetTempC(), 0.01);
            assertEquals(18.0, vallox.readTables().awayTargetTempC(), 0.01);

            // Thursday 07:30 -> sets both Home and Away target temp to 17.0 °C
            svc.checkAndTriggerDueTimers(ZonedDateTime.of(2026, 11, 26, 7, 30, 10, 0, ZoneId.of("UTC")));
            assertEquals(17.0, vallox.readTables().homeTargetTempC(), 0.01);
            assertEquals(17.0, vallox.readTables().awayTargetTempC(), 0.01);
            assertTrue(svc.lastTriggerResult(id).applied());

            // Manual change within same minute -> deduplicated second check does NOT overwrite
            vallox.writeRegisters(Map.of(ee.knx.vallox.ValloxProtocol.A_CYC_HOME_AIR_TEMP_TARGET,
                    ee.knx.vallox.ValloxProtocol.celsiusToCentiKelvin(15.0)));
            svc.checkAndTriggerDueTimers(ZonedDateTime.of(2026, 11, 26, 7, 30, 45, 0, ZoneId.of("UTC")));
            assertEquals(15.0, vallox.readTables().homeTargetTempC(), 0.01);

            svc.deleteTimer(id);
            assertTrue(svc.timers().isEmpty());
        }
    }

    @Test
    void localTimerStoreRefusesToOverwriteAfterIoErrorOrUnreadNonEmptyFile(@TempDir Path dir) throws Exception {
        Path timersFile = dir.resolve("vallox-temp-timers.json");
        ValloxTempTimer existing = new ValloxTempTimer(1, "Morning", true, 17.5, List.of("mon"), 7, 15);
        ValloxTempTimer replacement = new ValloxTempTimer(2, "Evening", true, 16.0, List.of("tue"), 22, 0);

        LocalTimerStore<ValloxTempTimer> writer = LocalTimerStore.valloxTempTimers(timersFile, true);
        writer.save(List.of(existing));
        String originalJson = Files.readString(timersFile);

        // 1. A fresh store that never called load() must refuse to clobber a non-empty file on disk
        LocalTimerStore<ValloxTempTimer> unhydrated = LocalTimerStore.valloxTempTimers(timersFile, true);
        assertThrows(UncheckedIOException.class, () -> unhydrated.save(List.of(replacement)));
        assertEquals(originalJson, Files.readString(timersFile));

        // 2. After IO_ERROR on load() (directory instead of file), save() must refuse to overwrite
        Path dirAsFile = dir.resolve("unreadable-timers.json");
        Files.createDirectory(dirAsFile);
        LocalTimerStore<ValloxTempTimer> ioErrStore = LocalTimerStore.valloxTempTimers(dirAsFile, true);
        assertTrue(ioErrStore.load().isEmpty());
        assertThrows(UncheckedIOException.class, () -> ioErrStore.save(List.of(replacement)));
        assertTrue(Files.isDirectory(dirAsFile));

        // 3. Even if the real non-empty file reappears later, the unhydrated store still refuses to clobber it
        Files.delete(dirAsFile);
        Files.writeString(dirAsFile, originalJson);
        assertThrows(UncheckedIOException.class, () -> ioErrStore.save(List.of(replacement)));
        assertEquals(originalJson, Files.readString(dirAsFile));

        // 4. Once load() succeeds, save() is allowed again
        List<ValloxTempTimer> loaded = ioErrStore.load();
        assertEquals(1, loaded.size());
        assertEquals("Morning", loaded.get(0).name());
        ioErrStore.save(List.of(existing, replacement));
        assertEquals(2, LocalTimerStore.valloxTempTimers(dirAsFile, true).load().size());
    }
}
