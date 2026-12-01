package ee.knx.service;

import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class StateStoreTest {

    private static Map<String, GaValueState> emptyStates() {
        Map<String, GaValueState> map = new LinkedHashMap<>();
        for (GroupAddressSpec spec : GroupAddressRegistry.all()) {
            map.put(spec.ga(), new GaValueState());
        }
        return map;
    }

    @Test
    void savesAndRestoresOnlyBusOnlyStatesAtomically(@TempDir Path dir) {
        Path stateFile = dir.resolve("nested/knx-state.json");
        StateStore store = new StateStore(stateFile, true);

        Map<String, GaValueState> initial = emptyStates();
        initial.get("5/1/5").update(true, "1.1.11", "KNX_BUS");
        initial.get("5/2/3").update(false, "1.1.12", "KNX_BUS");
        // BAOS-exposed GA must NOT be written into busOnlyStates
        initial.get("5/0/2").update(true, "BAOS", "BAOS_REST");

        store.save(initial);

        assertTrue(Files.exists(stateFile));
        assertFalse(Files.exists(stateFile.resolveSibling("knx-state.json.tmp")));

        Map<String, GaValueState> restored = emptyStates();
        // Existing live value must not be overwritten by cache
        restored.get("5/2/3").update(true, "live", "KNX_BUS");

        store.loadInto(restored);

        assertEquals(Boolean.TRUE, restored.get("5/1/5").value());
        assertEquals("CACHE", restored.get("5/1/5").channel());
        assertEquals("1.1.11", restored.get("5/1/5").lastSource());
        assertEquals(Boolean.TRUE, restored.get("5/2/3").value(), "Live value should not be overwritten by cache");
        assertNull(restored.get("5/0/2").value(), "BAOS-exposed GAs must not be persisted or restored");
    }

    @Test
    void toleratesCorruptEmptyAndDisabledStateFiles(@TempDir Path dir) throws Exception {
        Path corruptFile = dir.resolve("corrupt.json");
        Files.writeString(corruptFile, "{not valid json");
        StateStore corruptStore = new StateStore(corruptFile, true);
        Map<String, GaValueState> states = emptyStates();
        assertDoesNotThrow(() -> corruptStore.loadInto(states));
        assertNull(states.get("5/1/5").value());

        Path disabledFile = dir.resolve("disabled.json");
        StateStore disabledStore = new StateStore(disabledFile, false);
        states.get("5/1/5").restore(true, Instant.now(), "1.1.11", "KNX_BUS");
        disabledStore.save(states);
        assertFalse(Files.exists(disabledFile), "Disabled StateStore must not write to disk");

        // Writing over a corrupt file backs it up to .corrupt first and leaves no temp files behind
        corruptStore.save(states);
        assertTrue(Files.exists(dir.resolve("corrupt.json.corrupt")), "Corrupt file must be backed up before rewrite");
        try (var stream = Files.list(dir)) {
            assertTrue(stream.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")),
                    "No orphan .tmp files should remain");
        }
        corruptStore.close();
        disabledStore.close();
    }

    @Test
    void coalescesAsyncSavesAndFlushesSynchronouslyOnClose(@TempDir Path dir) {
        Path stateFile = dir.resolve("debounced-state.json");
        Map<String, GaValueState> states = emptyStates();
        try (StateStore store = new StateStore(stateFile, true, 60_000L)) {
            states.get("5/1/5").update(true, "1.1.11", "KNX_BUS");
            store.saveAsync(states);
            states.get("5/2/3").update(false, "1.1.12", "KNX_BUS");
            store.saveAsync(states);
            // Debounce window (60s) has not elapsed yet -> file not written on every rapid change
            assertFalse(Files.exists(stateFile));
        }
        // close() flushes pending coalesced save synchronously
        assertTrue(Files.exists(stateFile));

        Map<String, GaValueState> restored = emptyStates();
        try (StateStore reader = new StateStore(stateFile, true)) {
            reader.loadInto(restored);
        }
        assertEquals(Boolean.TRUE, restored.get("5/1/5").value());
        assertEquals(Boolean.FALSE, restored.get("5/2/3").value());
    }
}
