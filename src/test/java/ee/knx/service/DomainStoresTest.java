package ee.knx.service;

import ee.knx.config.AppConfig;
import ee.knx.knx.CemiFrame;
import ee.knx.knx.GaValueState;
import ee.knx.knx.GroupAddress;
import ee.knx.knx.PhysicalAddress;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.service.history.HeatingStatsStore;
import ee.knx.service.knx.KnxBusStateStore;
import ee.knx.web.SseHub;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DomainStoresTest {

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
        Map<String, GaValueState> initial = emptyStates();
        KnxBusStateStore store = new KnxBusStateStore(busFile, true, initial);
        try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
            flusher.register("knx-bus-state", store);
            initial.get("5/1/5").update(true, "1.1.11", "KNX_BUS");
            initial.get("5/2/3").update(false, "1.1.12", "KNX_BUS");
            // BAOS-exposed GA must NOT be written into busOnlyStates
            initial.get("5/0/2").update(true, "BAOS", "BAOS_REST");

            store.markDirty();
            flusher.flushAllDirty();
            assertTrue(Files.exists(busFile));
            assertFalse(store.isDirty());
            String firstContent = Files.readString(busFile);

            Thread.sleep(15);
            store.markDirty();
            flusher.flushAllDirty();
            assertFalse(store.isDirty());
            assertEquals(firstContent, Files.readString(busFile),
                    "Identical flush should not rewrite unchanged bus state file");

            Map<String, GaValueState> restored = emptyStates();
            restored.get("5/2/3").update(true, "live", "KNX_BUS");
            new KnxBusStateStore(busFile, true, restored).loadInto();

            assertEquals(Boolean.TRUE, restored.get("5/1/5").value());
            assertEquals("CACHE", restored.get("5/1/5").channel());
            assertEquals("1.1.11", restored.get("5/1/5").lastSource());
            assertEquals(Boolean.TRUE, restored.get("5/2/3").value(), "Live value must not be overwritten");
            assertNull(restored.get("5/0/2").value(), "BAOS-exposed GAs must not be persisted");
        }
    }

    @Test
    void busStateStoreToleratesCorruptDisabledAndCoalescesWrites(@TempDir Path dir) throws Exception {
        Path corruptFile = dir.resolve("corrupt.json");
        Files.writeString(corruptFile, "{not valid json");
        Map<String, GaValueState> states = emptyStates();
        KnxBusStateStore corruptStore = new KnxBusStateStore(corruptFile, true, states);
        assertDoesNotThrow(corruptStore::loadInto);
        assertTrue(Files.exists(dir.resolve("corrupt.json.corrupt")), "Corrupt file must be backed up");

        Path disabledFile = dir.resolve("disabled.json");
        KnxBusStateStore disabledStore = new KnxBusStateStore(disabledFile, false, states);
        try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
            flusher.register("disabled", disabledStore);
            states.get("5/1/5").restore(true, Instant.now(), "1.1.11", "KNX_BUS");
            disabledStore.markDirty();
            flusher.flushAllDirty();
            assertFalse(Files.exists(disabledFile), "Disabled store must not write to disk");
        }

        Path pendingFile = dir.resolve("pending-bus.json");
        Map<String, GaValueState> pendingStates = emptyStates();
        KnxBusStateStore store = new KnxBusStateStore(pendingFile, true, pendingStates);
        try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
            flusher.register("pending-bus", store);
            pendingStates.get("5/1/5").update(true, "1.1.11", "KNX_BUS");
            store.markDirty();
            pendingStates.get("5/2/3").update(false, "1.1.12", "KNX_BUS");
            store.markDirty();
            assertTrue(store.isDirty());
            assertFalse(Files.exists(pendingFile), "markDirty() must not write until flusher runs or closes");
        }
        assertTrue(Files.exists(pendingFile), "PeriodicDiskFlusher.close() must flush dirty bus state synchronously");

        Map<String, GaValueState> restored = emptyStates();
        KnxBusStateStore reader = new KnxBusStateStore(pendingFile, true, restored);
        reader.loadInto();
        assertEquals(Boolean.TRUE, restored.get("5/1/5").value());
        assertEquals(Boolean.FALSE, restored.get("5/2/3").value());
    }

    @Test
    void busStateFlushesOnTenMinuteBucketRolloverOnlyWhenDirty(@TempDir Path dir) {
        Path stateFile = dir.resolve("knx-state.json");
        AppConfig liveCfg = new AppConfig(
                "127.0.0.1", 3671, "http://127.0.0.1",
                dir.resolve("secret.json"), stateFile,
                "127.0.0.1", 0, 300, false);

        try (SseHub sse = new SseHub();
             ApartmentController ctrl = new ApartmentController(liveCfg, sse)) {
            Instant t0 = Instant.parse("2026-12-13T10:05:00Z");
            ctrl.sampleMinute(t0, false);

            // Rollover with no bus-only changes -> must NOT write knx-bus-state.json
            ctrl.sampleMinute(Instant.parse("2026-12-13T10:10:00Z"), false);
            assertFalse(Files.exists(liveCfg.busStateFile()),
                    "10-minute rollover must skip writing knx-bus-state.json when not dirty");

            // Bus-only frame marks store dirty without immediate disk write
            PhysicalAddress pa = PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x0B);
            ctrl.onKnxFrame(new CemiFrame(CemiFrame.L_DATA_IND, false, pa, GroupAddress.parse("5/1/5"),
                    CemiFrame.APCI_GROUP_WRITE, 1, new byte[0]));
            assertFalse(Files.exists(liveCfg.busStateFile()),
                    "Bus-only KNX frame must not write knx-bus-state.json immediately");

            // Still inside 10:10..10:19 bucket -> still not flushed
            ctrl.sampleMinute(Instant.parse("2026-12-13T10:15:00Z"), false);
            assertFalse(Files.exists(liveCfg.busStateFile()));

            // Rollover into 10:20 bucket -> flushes dirty bus state to knx-bus-state.json
            ctrl.sampleMinute(Instant.parse("2026-12-13T10:20:00Z"), false);
            assertTrue(Files.exists(liveCfg.busStateFile()),
                    "10-minute bucket rollover must flush dirty bus-only states to knx-bus-state.json");
        }
    }

    @Test
    void heatingStatsStoreAccumulatesFlushesAndRestoresKnxAndValloxCounters(@TempDir Path dir) {
        Path heatingFile = dir.resolve("knx-heating-stats.json");
        HeatingStatsStore store = new HeatingStatsStore(heatingFile, true);
        try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
            flusher.register("heating-stats", store);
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

            flusher.flushAllDirty();
            assertTrue(Files.exists(heatingFile));
            assertFalse(store.isDirty());

            store.recordHeatingMinutes(YearMonth.of(2026, 12), 2);
            store.recordValloxHeatingWattMinutes(YearMonth.of(2026, 12), 350);
            assertTrue(store.isDirty());
        }

        HeatingStatsStore reader = new HeatingStatsStore(heatingFile, true);
        reader.loadFromDisk();
        assertEquals(Map.of("2026-11", 3, "2026-12", 5), reader.heatingMinutesByMonth());
        assertEquals(Map.of("2026-11", 800, "2026-12", 1250), reader.valloxHeatingWattMinutesByMonth());
        assertFalse(reader.isDirty());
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
        assertTrue(Files.readString(settingsFile).contains("\"fireplaceAutoEnabled\":true"));

        SettingsStore reader2 = new SettingsStore(settingsFile, true);
        assertTrue(reader2.loadCo2AutoEnabled());
        assertTrue(reader2.loadFireplaceAutoEnabled());
    }

    @Test
    void busStateStoreBlocksOverwriteAfterIoErrorAndMergesLazilyOnceReadable(@TempDir Path dir) throws Exception {
        Path busFile = dir.resolve("knx-bus-state.json");
        // Seed a valid existing bus state file on disk containing GA 5/2/3 = false
        Map<String, GaValueState> seeded = emptyStates();
        seeded.get("5/2/3").update(false, "1.1.12", "KNX_BUS");
        KnxBusStateStore seeder = new KnxBusStateStore(busFile, true, seeded);
        try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
            flusher.register("seeder", seeder);
            seeder.markDirty();
            flusher.flushAllDirty();
        }
        byte[] savedBytes = Files.readAllBytes(busFile);

        // Simulate transient IO_ERROR at startup by temporarily replacing the file with a directory
        Files.delete(busFile);
        Files.createDirectory(busFile);

        Map<String, GaValueState> live = emptyStates();
        KnxBusStateStore store = new KnxBusStateStore(busFile, true, live);
        store.loadInto();
        assertNull(live.get("5/2/3").value());

        live.get("5/1/5").update(true, "1.1.11", "KNX_BUS");
        store.markDirty();

        try (PeriodicDiskFlusher flusher = new PeriodicDiskFlusher()) {
            flusher.register("knx-bus-state", store);
            // While unreadable (IO_ERROR), prepareWrite() must refuse to overwrite
            assertNull(store.prepareWrite());
            flusher.flushAllDirty();
            assertTrue(store.isDirty(), "Store must remain dirty until hydrated and flushed");
            assertTrue(Files.isDirectory(busFile));

            // Restore the real file on disk -> next flush lazily hydrates & merges 5/2/3 with live 5/1/5
            Files.delete(busFile);
            Files.write(busFile, savedBytes);

            flusher.flushAllDirty();
            assertFalse(store.isDirty());
        }

        assertEquals(Boolean.FALSE, live.get("5/2/3").value(), "Disk-cached GA must be merged into live state");
        assertEquals(Boolean.TRUE, live.get("5/1/5").value(), "Live GA must be preserved");

        Map<String, GaValueState> reloaded = emptyStates();
        new KnxBusStateStore(busFile, true, reloaded).loadInto();
        assertEquals(Boolean.FALSE, reloaded.get("5/2/3").value(), "Merged flush must preserve existing disk GA");
        assertEquals(Boolean.TRUE, reloaded.get("5/1/5").value(), "Merged flush must persist new live GA");
    }
}
