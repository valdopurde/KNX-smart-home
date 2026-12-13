package ee.knx.service;

import ee.knx.config.AppConfig;
import ee.knx.knx.GaValueState;
import ee.knx.model.CoolingTimer;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.model.ValloxTempTimer;
import ee.knx.service.history.HeatingStatsStore;
import ee.knx.service.knx.KnxBusStateStore;
import ee.knx.service.timer.LocalTimerStore;
import ee.knx.web.SseHub;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DomainStoresAndMigrationTest {

    private static Map<String, GaValueState> emptyStates() {
        Map<String, GaValueState> map = new LinkedHashMap<>();
        for (GroupAddressSpec spec : GroupAddressRegistry.all()) {
            map.put(spec.ga(), new GaValueState());
        }
        return map;
    }

    @Test
    void busStateStoreSavesRestoresOnlyBusOnlyStatesAndSkipsIdenticalRewrites(@TempDir Path dir) throws Exception {
        Path busFile = dir.resolve("nested/knx-bus-state.json");
        try (KnxBusStateStore store = new KnxBusStateStore(busFile, true)) {
            Map<String, GaValueState> initial = emptyStates();
            initial.get("5/1/5").update(true, "1.1.11", "KNX_BUS");
            initial.get("5/2/3").update(false, "1.1.12", "KNX_BUS");
            // BAOS-exposed GA must NOT be written into busOnlyStates
            initial.get("5/0/2").update(true, "BAOS", "BAOS_REST");

            store.save(initial);
            assertTrue(Files.exists(busFile));
            String firstContent = Files.readString(busFile);

            Thread.sleep(15);
            store.save(initial);
            assertEquals(firstContent, Files.readString(busFile),
                    "Identical save() should not rewrite unchanged bus state file");

            Map<String, GaValueState> restored = emptyStates();
            restored.get("5/2/3").update(true, "live", "KNX_BUS");
            store.loadInto(restored);

            assertEquals(Boolean.TRUE, restored.get("5/1/5").value());
            assertEquals("CACHE", restored.get("5/1/5").channel());
            assertEquals("1.1.11", restored.get("5/1/5").lastSource());
            assertEquals(Boolean.TRUE, restored.get("5/2/3").value(), "Live value must not be overwritten");
            assertNull(restored.get("5/0/2").value(), "BAOS-exposed GAs must not be persisted");
        }
    }

    @Test
    void busStateStoreToleratesCorruptDisabledAndCoalescesAsyncWrites(@TempDir Path dir) throws Exception {
        Path corruptFile = dir.resolve("corrupt.json");
        Files.writeString(corruptFile, "{not valid json");
        Map<String, GaValueState> states = emptyStates();
        try (KnxBusStateStore corruptStore = new KnxBusStateStore(corruptFile, true)) {
            assertDoesNotThrow(() -> corruptStore.loadInto(states));
            assertTrue(Files.exists(dir.resolve("corrupt.json.corrupt")), "Corrupt file must be backed up");
        }

        Path disabledFile = dir.resolve("disabled.json");
        try (KnxBusStateStore disabledStore = new KnxBusStateStore(disabledFile, false)) {
            states.get("5/1/5").restore(true, Instant.now(), "1.1.11", "KNX_BUS");
            disabledStore.save(states);
            assertFalse(Files.exists(disabledFile), "Disabled store must not write to disk");
        }

        Path debouncedFile = dir.resolve("debounced-bus.json");
        Map<String, GaValueState> asyncStates = emptyStates();
        try (KnxBusStateStore store = new KnxBusStateStore(debouncedFile, true, 60_000L)) {
            asyncStates.get("5/1/5").update(true, "1.1.11", "KNX_BUS");
            store.saveAsync(asyncStates);
            asyncStates.get("5/2/3").update(false, "1.1.12", "KNX_BUS");
            store.saveAsync(asyncStates);
            assertFalse(Files.exists(debouncedFile), "Debounce window has not elapsed yet");
        }
        assertTrue(Files.exists(debouncedFile), "close() must flush pending async write synchronously");

        Map<String, GaValueState> restored = emptyStates();
        try (KnxBusStateStore reader = new KnxBusStateStore(debouncedFile, true)) {
            reader.loadInto(restored);
        }
        assertEquals(Boolean.TRUE, restored.get("5/1/5").value());
        assertEquals(Boolean.FALSE, restored.get("5/2/3").value());
    }

    @Test
    void heatingStatsStoreAccumulatesFlushesAndRestoresKnxAndValloxCounters(@TempDir Path dir) throws Exception {
        Path heatingFile = dir.resolve("knx-heating-stats.json");
        try (HeatingStatsStore store = new HeatingStatsStore(heatingFile, true)) {
            store.recordHeatingMinutes(YearMonth.of(2026, 11), 1);
            store.recordHeatingMinutes(YearMonth.of(2026, 11), 2);
            store.recordHeatingMinutes(YearMonth.of(2026, 12), 3);
            store.recordValloxHeatingWattMinutes(YearMonth.of(2026, 11), 240);
            store.recordValloxHeatingWattMinutes(YearMonth.of(2026, 11), 560);
            store.recordValloxHeatingWattMinutes(YearMonth.of(2026, 12), 900);

            assertFalse(Files.exists(heatingFile));
            assertTrue(store.isDirty());
            assertEquals(Map.of("2026-11", 3, "2026-12", 3), store.heatingMinutesByMonth());
            assertEquals(Map.of("2026-11", 800, "2026-12", 900), store.valloxHeatingWattMinutesByMonth());

            store.flushIfDirty();
            assertTrue(Files.exists(heatingFile));
            assertFalse(store.isDirty());

            store.recordHeatingMinutes(YearMonth.of(2026, 12), 2);
            store.recordValloxHeatingWattMinutes(YearMonth.of(2026, 12), 350);
            assertTrue(store.isDirty());
        }

        try (HeatingStatsStore reader = new HeatingStatsStore(heatingFile, true)) {
            reader.loadFromDisk();
            assertEquals(Map.of("2026-11", 3, "2026-12", 5), reader.heatingMinutesByMonth());
            assertEquals(Map.of("2026-11", 800, "2026-12", 1250), reader.valloxHeatingWattMinutesByMonth());
            assertFalse(reader.isDirty());
        }
    }

    @Test
    void settingsStorePersistsAndRestoresCo2AndFireplaceToggles(@TempDir Path dir) throws Exception {
        Path settingsFile = dir.resolve("knx-settings.json");
        SettingsStore store = new SettingsStore(settingsFile, true);
        assertFalse(store.loadCo2AutoEnabled());
        assertTrue(store.loadFireplaceAutoEnabled(), "Fireplace auto must default to true");

        store.saveFireplaceAutoEnabled(false);
        assertTrue(Files.readString(settingsFile).contains("\"fireplaceAutoEnabled\":false"));
        store.saveCo2AutoEnabled(true);

        SettingsStore reader = new SettingsStore(settingsFile, true);
        assertTrue(reader.loadCo2AutoEnabled());
        assertFalse(reader.loadFireplaceAutoEnabled());

        reader.saveFireplaceAutoEnabled(true);
        assertFalse(Files.readString(settingsFile).contains("\"fireplaceAutoEnabled\":false"));

        SettingsStore reader2 = new SettingsStore(settingsFile, true);
        assertTrue(reader2.loadCo2AutoEnabled());
        assertTrue(reader2.loadFireplaceAutoEnabled());
    }

    @Test
    void legacyMigrationTransfersAllSectionsFromKnxStateJsonWithoutOverwritingExistingFiles(@TempDir Path dir)
            throws Exception {
        Path legacyFile = dir.resolve("knx-state.json");
        Files.writeString(legacyFile, """
                {
                  "savedAt": "2026-12-13T10:00:00Z",
                  "busOnlyStates": {
                    "5/1/5": { "value": true, "lastSource": "1.1.11", "updatedAt": "2026-12-13T09:55:00Z" },
                    "5/2/3": { "value": false, "lastSource": "1.1.12", "updatedAt": "2026-12-13T09:56:00Z" }
                  },
                  "coolingTimers": [
                    { "id": 1, "name": "Evening Cool", "enabled": true, "durationMinutes": 30, "daysOfWeek": ["mon","fri"], "hour": 21, "minute": 15 }
                  ],
                  "valloxTempTimers": [
                    { "id": 1, "name": "Night Temp", "enabled": true, "targetTempC": 16.0, "daysOfWeek": ["mon","tue"], "hour": 22, "minute": 0 }
                  ],
                  "co2AutoEnabled": true,
                  "fireplaceAutoEnabled": false,
                  "heatingMinutesByMonth": { "2026-12": 42 },
                  "valloxHeatingWattMinutesByMonth": { "2026-12": 1850 }
                }
                """);

        AppConfig cfg = new AppConfig(
                "127.0.0.1", 3671, "http://127.0.0.1",
                dir.resolve("secret.json"), legacyFile,
                "127.0.0.1", 0, 300, false);

        // End-to-end: ApartmentController.loadPersistedState() migrates from knx-state.json and restores everything
        try (SseHub sse = new SseHub();
             ApartmentController ctrl = new ApartmentController(cfg, sse)) {
            ctrl.loadPersistedState();

            assertTrue(Files.exists(cfg.busStateFile()));
            assertTrue(Files.exists(cfg.coolingTimersFile()));
            assertTrue(Files.exists(cfg.valloxTempTimersFile()));
            assertTrue(Files.exists(cfg.settingsFile()));
            assertTrue(Files.exists(cfg.heatingStatsFile()));

            assertTrue(ctrl.co2AutoControlService().isEnabled());
            assertFalse(ctrl.valloxService().isFireplaceAutoEnabled());
            assertEquals(1, ctrl.coolingTimerService().timers().size());
            assertEquals("Evening Cool", ctrl.coolingTimerService().timers().get(0).name());
            assertEquals(1, ctrl.valloxTempTimerService().timers().size());
            assertEquals(16.0, ctrl.valloxTempTimerService().timers().get(0).targetTempC(), 0.01);

            @SuppressWarnings("unchecked")
            Map<String, Object> snap = ctrl.snapshot();
            @SuppressWarnings("unchecked")
            Map<String, Object> conns = (Map<String, Object>) snap.get("connections");
            @SuppressWarnings("unchecked")
            Map<String, Object> tunnel = (Map<String, Object>) conns.get("knxTunnel");
            @SuppressWarnings("unchecked")
            Map<String, Object> vallox = (Map<String, Object>) conns.get("vallox");
            assertEquals(Map.of("2026-12", 42), tunnel.get("heatingMinutesByMonth"));
            assertEquals(Map.of("2026-12", 1850), vallox.get("heatingWattMinutesByMonth"));

            // Updating a new domain file must NOT be overwritten by legacy knx-state.json on next restart
            ctrl.co2AutoControlService().setEnabled(false);
        }

        // Second restart sees migrated files and preserves the updated CO2 auto=false setting
        try (SseHub sse2 = new SseHub();
             ApartmentController ctrl2 = new ApartmentController(cfg, sse2)) {
            ctrl2.loadPersistedState();
            assertFalse(ctrl2.co2AutoControlService().isEnabled(),
                    "Legacy knx-state.json must not overwrite already-migrated knx-settings.json");
            assertFalse(ctrl2.valloxService().isFireplaceAutoEnabled());

            List<CoolingTimer> cooling = LocalTimerStore.coolingTimers(cfg.coolingTimersFile(), true).load();
            List<ValloxTempTimer> tempTimers = LocalTimerStore.valloxTempTimers(cfg.valloxTempTimersFile(), true).load();
            assertEquals(1, cooling.size());
            assertEquals(1, tempTimers.size());
        }
    }
}
