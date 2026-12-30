package ee.knx.service;

import ee.knx.knx.GaValueState;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.model.RoomId;
import ee.knx.service.co2.Co2AutoControlService;
import ee.knx.service.finetune.HeatingFinetuneService;
import ee.knx.service.finetune.HeatingFinetuneStore;
import ee.knx.service.vallox.ValloxService;
import ee.knx.shelly.DemoSmartPlugClient;
import ee.knx.vallox.DemoValloxClient;
import ee.knx.logging.ValloxEventLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class VacationModeServiceTest {

    private static final ZoneId TEST_ZONE = ZoneId.of("Europe/Tallinn");

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;
        private final ZoneId zone;

        MutableClock(Instant initial, ZoneId zone) {
            this(new AtomicReference<>(initial), zone);
        }

        private MutableClock(AtomicReference<Instant> current, ZoneId zone) {
            this.current = current;
            this.zone = zone;
        }

        void set(Instant next) {
            current.set(next);
        }

        void advance(Duration delta) {
            current.updateAndGet(cur -> cur.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId nextZone) {
            return new MutableClock(current, nextZone);
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    private record WriteCall(RoomId room, boolean home, long nanoTime) {}

    private static final class Fixture {
        final Path settingsFile;
        final SettingsStore settingsStore;
        final Map<String, GaValueState> states = new LinkedHashMap<>();
        final MutableClock clock;
        final Co2AutoControlService co2Auto;
        final HeatingFinetuneService heatingFinetune;
        final List<WriteCall> writes = new ArrayList<>();
        final AtomicInteger stateChanges = new AtomicInteger(0);
        RoomId failNextRoom = null;
        final VacationModeService service;

        Fixture(Path dir, Instant initialInstant, long staggerMs) {
            this.settingsFile = dir.resolve("knx-settings.json");
            this.settingsStore = new SettingsStore(settingsFile, true);
            for (GroupAddressSpec spec : GroupAddressRegistry.all()) {
                states.put(spec.ga(), new GaValueState());
            }
            this.clock = new MutableClock(initialInstant, TEST_ZONE);
            DemoValloxClient valloxClient = new DemoValloxClient("127.0.0.1", 80);
            ValloxService valloxService = new ValloxService(
                    valloxClient,
                    new DemoSmartPlugClient("http://127.0.0.1"),
                    states,
                    Map.of(),
                    new ValloxEventLog(),
                    () -> {}
            );
            this.co2Auto = new Co2AutoControlService(settingsStore, valloxService, () -> {}, clock);
            HeatingFinetuneStore finetuneStore = new HeatingFinetuneStore(
                    dir.resolve("finetune-state.json"), dir.resolve("finetune-history.jsonl"), false);
            this.heatingFinetune = new HeatingFinetuneService(
                    settingsStore, finetuneStore, (today, z) -> null, states,
                    () -> null, List::of, () -> {}, clock, TEST_ZONE);
            this.service = new VacationModeService(
                    settingsStore,
                    states,
                    this::writeRoom,
                    co2Auto,
                    heatingFinetune,
                    stateChanges::incrementAndGet,
                    clock,
                    TEST_ZONE,
                    staggerMs
            );
        }

        void setRoomState(RoomId room, boolean home) {
            states.get(GroupAddressRegistry.roomHomeGa(room)).update(home, "1.1.11", "KNX_BUS");
        }

        Boolean roomState(RoomId room) {
            return GaValueState.boolVal(states, GroupAddressRegistry.roomHomeGa(room));
        }

        private void writeRoom(RoomId room, boolean home) throws IOException {
            if (failNextRoom == room) {
                failNextRoom = null;
                throw new IOException("Simulated KNX tunnel failure for " + room.id());
            }
            writes.add(new WriteCall(room, home, System.nanoTime()));
            states.get(GroupAddressRegistry.roomHomeGa(room)).update(home, "tunnel", "KNX_BUS");
        }
    }

    @Test
    void validatesFutureDatesAndActiveEditing(@TempDir Path dir) throws Exception {
        // 2026-12-20T10:00:00+02:00 in Europe/Tallinn
        Instant base = Instant.parse("2026-12-20T08:00:00Z");
        Fixture fx = new Fixture(dir, base, 0L);

        assertThrows(IllegalArgumentException.class,
                () -> fx.service.extendActiveEnd("2026-12-21T10:00"));
        assertThrows(IllegalArgumentException.class,
                () -> fx.service.schedule("2026-12-20T10:00", "2026-12-21T10:00"),
                "Start equal to now must be rejected");
        assertThrows(IllegalArgumentException.class,
                () -> fx.service.schedule("2026-12-20T09:59", "2026-12-21T10:00"),
                "Past start must be rejected");
        assertThrows(IllegalArgumentException.class,
                () -> fx.service.schedule("2026-12-20T12:00", "2026-12-20T12:00"),
                "End equal to start must be rejected");
        assertThrows(IllegalArgumentException.class,
                () -> fx.service.schedule("2026-12-20T12:00", "2026-12-20T11:00"),
                "End before start must be rejected");
        assertThrows(IllegalArgumentException.class,
                () -> fx.service.schedule("2026-12-20T12:00:30", "2026-12-21T12:00"),
                "Non-zero seconds must be rejected");

        VacationModeService.VacationStatus scheduled =
                fx.service.schedule("2026-12-20T11:00", "2026-12-22T18:00");
        assertTrue(scheduled.enabled());
        assertEquals(VacationModeService.Phase.SCHEDULED, scheduled.phase());
        assertEquals("2026-12-20T11:00", scheduled.startAt());
        assertEquals("2026-12-22T18:00", scheduled.endAt());
        assertFalse(scheduled.startTriggered());

        // Start vacation
        fx.clock.advance(Duration.ofHours(1));
        assertTrue(fx.service.checkAndRun());
        assertEquals(VacationModeService.Phase.ACTIVE, fx.service.status().phase());

        // While active: changing startAt is rejected, past endAt is rejected, future endAt succeeds
        assertThrows(IllegalArgumentException.class,
                () -> fx.service.schedule("2026-12-20T12:00", "2026-12-23T18:00"));
        assertThrows(IllegalArgumentException.class,
                () -> fx.service.extendActiveEnd("2026-12-20T11:00"));

        VacationModeService.VacationStatus extended =
                fx.service.schedule("2026-12-20T11:00", "2026-12-25T16:30");
        assertEquals(VacationModeService.Phase.ACTIVE, extended.phase());
        assertEquals("2026-12-20T11:00", extended.startAt());
        assertEquals("2026-12-25T16:30", extended.endAt());

        VacationModeService.VacationStatus extendedDirect =
                fx.service.extendActiveEnd("2026-12-26T16:30");
        assertEquals("2026-12-26T16:30", extendedDirect.endAt());
    }

    @Test
    void switchesAllRoomsAwayEnablesCo2AndSetsVannitubaAndElutubaHomeAtEnd(@TempDir Path dir) throws Exception {
        Instant base = Instant.parse("2026-12-20T08:00:00Z"); // 10:00 Tallinn
        Fixture fx = new Fixture(dir, base, 0L);

        fx.setRoomState(RoomId.VANNITUBA, true);
        fx.setRoomState(RoomId.ELUTUBA, false); // Away before vacation — will still be set Home at end
        fx.setRoomState(RoomId.MAGAMISTUBA, true); // Home before vacation — stays Away at end
        fx.heatingFinetune.applySettings(
                new HeatingFinetuneService.SettingsPatch(true, null, 21.2, null));
        assertFalse(fx.co2Auto.isEnabled());
        assertTrue(fx.heatingFinetune.isEnabled());

        fx.service.schedule("2026-12-20T10:30", "2026-12-22T18:00");

        // Before start: nothing happens
        fx.clock.advance(Duration.ofMinutes(29));
        assertFalse(fx.service.checkAndRun());
        assertTrue(fx.writes.isEmpty());
        assertTrue(fx.heatingFinetune.isEnabled(), "Heating Finetune stays ON until vacation starts");

        // At start: all non-Away rooms switched Away, Auto CO2 turned ON, Heating Finetune turned OFF
        fx.clock.advance(Duration.ofMinutes(1));
        assertTrue(fx.service.checkAndRun());
        assertEquals(2, fx.writes.size());
        assertEquals(RoomId.VANNITUBA, fx.writes.get(0).room());
        assertFalse(fx.writes.get(0).home());
        assertEquals(RoomId.MAGAMISTUBA, fx.writes.get(1).room());
        assertFalse(fx.writes.get(1).home());
        assertEquals(Boolean.FALSE, fx.roomState(RoomId.VANNITUBA));
        assertEquals(Boolean.FALSE, fx.roomState(RoomId.ELUTUBA));
        assertEquals(Boolean.FALSE, fx.roomState(RoomId.MAGAMISTUBA));
        assertTrue(fx.co2Auto.isEnabled(), "Auto CO2 must be enabled at vacation start");
        assertFalse(fx.heatingFinetune.isEnabled(), "Heating Finetune must be turned OFF at vacation start");
        assertEquals(21.2, fx.heatingFinetune.targetTempC(), 1e-6, "Heating Finetune target temp must be preserved");
        assertEquals(VacationModeService.Phase.ACTIVE, fx.service.status().phase());
        assertFalse(Files.readString(fx.settingsFile).contains("savedHomeRooms"),
                "Pre-vacation room states must not be persisted");

        // One-time trigger: manually turning Vannituba Home mid-vacation is NOT overwritten
        fx.setRoomState(RoomId.VANNITUBA, true);
        fx.clock.advance(Duration.ofHours(5));
        assertFalse(fx.service.checkAndRun());
        assertEquals(2, fx.writes.size());
        assertEquals(Boolean.TRUE, fx.roomState(RoomId.VANNITUBA));

        // Put Vannituba back to Away to test full end switch
        fx.setRoomState(RoomId.VANNITUBA, false);

        // At end: Vannituba & Elutuba are set Home; Magamistuba stays Away; Auto CO2 OFF; Heating Finetune ON
        fx.clock.set(Instant.parse("2026-12-22T16:00:00Z")); // 18:00 Tallinn
        assertTrue(fx.service.checkAndRun());
        assertEquals(4, fx.writes.size());
        assertEquals(RoomId.VANNITUBA, fx.writes.get(2).room());
        assertTrue(fx.writes.get(2).home());
        assertEquals(RoomId.ELUTUBA, fx.writes.get(3).room());
        assertTrue(fx.writes.get(3).home());
        assertEquals(Boolean.TRUE, fx.roomState(RoomId.VANNITUBA));
        assertEquals(Boolean.TRUE, fx.roomState(RoomId.ELUTUBA));
        assertEquals(Boolean.FALSE, fx.roomState(RoomId.MAGAMISTUBA));
        assertFalse(fx.co2Auto.isEnabled(), "Auto CO2 must be restored to OFF because it was OFF before vacation");
        assertTrue(fx.heatingFinetune.isEnabled(),
                "Heating Finetune must be restored to ON because it was ON before vacation");
        assertEquals(21.2, fx.heatingFinetune.targetTempC(), 1e-6);

        VacationModeService.VacationStatus ended = fx.service.status();
        assertFalse(ended.enabled());
        assertFalse(ended.startTriggered());
        assertEquals(VacationModeService.Phase.OFF, ended.phase());
    }

    @Test
    void switchesUnknownRoomsToAwayAtStart(@TempDir Path dir) throws Exception {
        Instant base = Instant.parse("2026-12-20T08:00:00Z"); // 10:00 Tallinn
        Fixture fx = new Fixture(dir, base, 0L);

        // All rooms start with unknown (null) state
        assertNull(fx.roomState(RoomId.VANNITUBA));
        assertNull(fx.roomState(RoomId.ELUTUBA));
        assertNull(fx.roomState(RoomId.MAGAMISTUBA));

        fx.service.schedule("2026-12-20T10:10", "2026-12-20T11:10");
        fx.clock.advance(Duration.ofMinutes(10));
        assertTrue(fx.service.checkAndRun());

        assertEquals(3, fx.writes.size());
        assertEquals(Boolean.FALSE, fx.roomState(RoomId.VANNITUBA));
        assertEquals(Boolean.FALSE, fx.roomState(RoomId.ELUTUBA));
        assertEquals(Boolean.FALSE, fx.roomState(RoomId.MAGAMISTUBA));
    }

    @Test
    void preservesAutoCo2OnIfAlreadyEnabledBeforeVacationAndSetsHomeRoomsOnManualDisable(@TempDir Path dir)
            throws Exception {
        Instant base = Instant.parse("2026-12-20T08:00:00Z"); // 10:00 Tallinn
        Fixture fx = new Fixture(dir, base, 0L);

        fx.co2Auto.setEnabled(true);
        assertFalse(fx.heatingFinetune.isEnabled());
        fx.setRoomState(RoomId.VANNITUBA, false);
        fx.setRoomState(RoomId.ELUTUBA, false);
        fx.setRoomState(RoomId.MAGAMISTUBA, true);

        fx.service.schedule("2026-12-20T10:15", "2026-12-21T10:15");
        fx.clock.advance(Duration.ofMinutes(15));
        assertTrue(fx.service.checkAndRun());
        assertEquals(VacationModeService.Phase.ACTIVE, fx.service.status().phase());
        assertEquals(Boolean.FALSE, fx.roomState(RoomId.VANNITUBA));
        assertEquals(Boolean.FALSE, fx.roomState(RoomId.ELUTUBA));
        assertEquals(Boolean.FALSE, fx.roomState(RoomId.MAGAMISTUBA));
        assertTrue(fx.co2Auto.isEnabled());
        assertFalse(fx.heatingFinetune.isEnabled());

        // Manually disable while active -> sets Vannituba & Elutuba Home, keeps Magamistuba Away,
        // keeps Auto CO2 ON, keeps Heating Finetune OFF (was OFF before vacation)
        VacationModeService.VacationStatus off = fx.service.disable();
        assertFalse(off.enabled());
        assertEquals(VacationModeService.Phase.OFF, off.phase());
        assertEquals(Boolean.TRUE, fx.roomState(RoomId.VANNITUBA));
        assertEquals(Boolean.TRUE, fx.roomState(RoomId.ELUTUBA));
        assertEquals(Boolean.FALSE, fx.roomState(RoomId.MAGAMISTUBA));
        assertTrue(fx.co2Auto.isEnabled(), "Auto CO2 was ON before vacation so it must stay ON");
        assertFalse(fx.heatingFinetune.isEnabled(), "Heating Finetune was OFF before vacation so it must stay OFF");
    }

    @Test
    void restoresHeatingFinetuneOnManualDisableWhenItWasEnabledBeforeVacation(@TempDir Path dir) throws Exception {
        Instant base = Instant.parse("2026-12-20T08:00:00Z"); // 10:00 Tallinn
        Fixture fx = new Fixture(dir, base, 0L);

        fx.heatingFinetune.setEnabled(true);
        fx.setRoomState(RoomId.VANNITUBA, true);
        fx.setRoomState(RoomId.ELUTUBA, true);
        fx.setRoomState(RoomId.MAGAMISTUBA, false);

        fx.service.schedule("2026-12-20T10:10", "2026-12-21T10:10");
        fx.clock.advance(Duration.ofMinutes(10));
        assertTrue(fx.service.checkAndRun());
        assertFalse(fx.heatingFinetune.isEnabled());

        fx.service.disable();
        assertTrue(fx.heatingFinetune.isEnabled(),
                "Manual disable while active must restore Heating Finetune ON");
    }

    @Test
    void retriesPartialStartFailureAndSurvivesRestart(@TempDir Path dir) throws Exception {
        Instant base = Instant.parse("2026-12-20T08:00:00Z"); // 10:00 Tallinn
        Fixture fx = new Fixture(dir, base, 0L);

        fx.heatingFinetune.setEnabled(true);
        fx.setRoomState(RoomId.VANNITUBA, true);
        fx.setRoomState(RoomId.ELUTUBA, true);
        fx.setRoomState(RoomId.MAGAMISTUBA, false);

        fx.service.schedule("2026-12-20T10:10", "2026-12-21T10:10");
        fx.clock.advance(Duration.ofMinutes(10));

        // Fail second room on first attempt
        fx.failNextRoom = RoomId.ELUTUBA;
        assertFalse(fx.service.checkAndRun());
        assertEquals(VacationModeService.Phase.SCHEDULED, fx.service.status().phase(),
                "Must not mark active while a write failed");
        assertEquals(Boolean.FALSE, fx.roomState(RoomId.VANNITUBA));
        assertEquals(Boolean.TRUE, fx.roomState(RoomId.ELUTUBA));

        // Inside 60s backoff window -> skipped
        fx.clock.advance(Duration.ofSeconds(30));
        assertFalse(fx.service.checkAndRun());
        assertEquals(1, fx.writes.size());

        // After 60s backoff -> retries only remaining room and completes
        fx.clock.advance(Duration.ofSeconds(31));
        assertTrue(fx.service.checkAndRun());
        assertEquals(VacationModeService.Phase.ACTIVE, fx.service.status().phase());
        assertEquals(2, fx.writes.size());
        assertEquals(RoomId.ELUTUBA, fx.writes.get(1).room());
        assertFalse(fx.writes.get(1).home());
        assertFalse(fx.heatingFinetune.isEnabled());

        // Simulate Pi restart while active -> loads persisted state from knx-settings.json
        Fixture restarted = new Fixture(dir, fx.clock.instant().plus(Duration.ofHours(2)), 0L);
        restarted.setRoomState(RoomId.VANNITUBA, false);
        restarted.setRoomState(RoomId.ELUTUBA, false);
        restarted.setRoomState(RoomId.MAGAMISTUBA, false);
        restarted.co2Auto.loadFromStore();
        restarted.heatingFinetune.loadFromStore();
        restarted.service.loadFromStore();

        assertEquals(VacationModeService.Phase.ACTIVE, restarted.service.status().phase());
        assertFalse(restarted.heatingFinetune.isEnabled());
        assertFalse(restarted.service.checkAndRun(), "Must not re-trigger start after restart");
        assertTrue(restarted.writes.isEmpty());

        // Advance past end date -> sets Vannituba and Elutuba Home, leaves Magamistuba Away,
        // restores Auto CO2 OFF and Heating Finetune ON
        restarted.clock.set(Instant.parse("2026-12-21T08:15:00Z")); // 10:15 Tallinn
        assertTrue(restarted.service.checkAndRun());
        assertEquals(Boolean.TRUE, restarted.roomState(RoomId.VANNITUBA));
        assertEquals(Boolean.TRUE, restarted.roomState(RoomId.ELUTUBA));
        assertEquals(Boolean.FALSE, restarted.roomState(RoomId.MAGAMISTUBA));
        assertFalse(restarted.co2Auto.isEnabled());
        assertTrue(restarted.heatingFinetune.isEnabled(),
                "Saved Heating Finetune ON state must survive restart and be restored at end");
        assertEquals(VacationModeService.Phase.OFF, restarted.service.status().phase());
    }

    @Test
    void expiresUnstartedWindowSilentlyIfMissedWhileOffline(@TempDir Path dir) throws Exception {
        Instant base = Instant.parse("2026-12-20T08:00:00Z"); // 10:00 Tallinn
        Fixture fx = new Fixture(dir, base, 0L);
        fx.setRoomState(RoomId.VANNITUBA, true);
        fx.service.schedule("2026-12-20T11:00", "2026-12-20T12:00");

        // Jump straight past endAt without ever running during the window
        fx.clock.set(Instant.parse("2026-12-20T11:00:00Z")); // 13:00 Tallinn
        assertTrue(fx.service.checkAndRun());
        assertTrue(fx.writes.isEmpty());
        assertEquals(Boolean.TRUE, fx.roomState(RoomId.VANNITUBA));
        assertFalse(fx.co2Auto.isEnabled());
        assertEquals(VacationModeService.Phase.OFF, fx.service.status().phase());
    }

    @Test
    void staggersMultipleRoomWritesForBusReliability(@TempDir Path dir) throws Exception {
        Instant base = Instant.parse("2026-12-20T08:00:00Z"); // 10:00 Tallinn
        Fixture fx = new Fixture(dir, base, 40L);
        fx.setRoomState(RoomId.VANNITUBA, true);
        fx.setRoomState(RoomId.ELUTUBA, true);
        fx.setRoomState(RoomId.MAGAMISTUBA, true);

        fx.service.schedule("2026-12-20T10:05", "2026-12-20T11:05");
        fx.clock.advance(Duration.ofMinutes(5));
        assertTrue(fx.service.checkAndRun());
        assertEquals(3, fx.writes.size());
        long gap1Ms = (fx.writes.get(1).nanoTime() - fx.writes.get(0).nanoTime()) / 1_000_000L;
        long gap2Ms = (fx.writes.get(2).nanoTime() - fx.writes.get(1).nanoTime()) / 1_000_000L;
        assertTrue(gap1Ms >= 30L, "Expected stagger between room 1 and 2, got " + gap1Ms + " ms");
        assertTrue(gap2Ms >= 30L, "Expected stagger between room 2 and 3, got " + gap2Ms + " ms");
    }

    @Test
    void disablesHeatingFinetuneBeforeWritingRoomsAway(@TempDir Path dir) throws Exception {
        Instant base = Instant.parse("2026-12-20T08:00:00Z"); // 10:00 Tallinn
        Fixture fx = new Fixture(dir, base, 0L);

        fx.heatingFinetune.setEnabled(true);
        fx.setRoomState(RoomId.VANNITUBA, true);
        fx.setRoomState(RoomId.ELUTUBA, true);
        fx.setRoomState(RoomId.MAGAMISTUBA, true);

        List<Boolean> finetuneEnabledAtWrite = new ArrayList<>();
        VacationModeService observed = new VacationModeService(
                fx.settingsStore,
                fx.states,
                (room, home) -> {
                    finetuneEnabledAtWrite.add(fx.heatingFinetune.isEnabled());
                    fx.setRoomState(room, home);
                },
                fx.co2Auto,
                fx.heatingFinetune,
                fx.stateChanges::incrementAndGet,
                fx.clock,
                TEST_ZONE,
                0L
        );

        observed.schedule("2026-12-20T10:10", "2026-12-21T10:10");
        fx.clock.advance(Duration.ofMinutes(10));
        assertTrue(observed.checkAndRun());

        assertEquals(List.of(false, false, false), finetuneEnabledAtWrite,
                "Heating Finetune must already be disabled before any room Away write runs");
    }

    @Test
    void reschedulingDuringPartialStartRestoresAutomationAndRooms(@TempDir Path dir) throws Exception {
        Instant base = Instant.parse("2026-12-20T08:00:00Z"); // 10:00 Tallinn
        Fixture fx = new Fixture(dir, base, 0L);

        fx.heatingFinetune.setEnabled(true);
        fx.setRoomState(RoomId.VANNITUBA, true);
        fx.setRoomState(RoomId.ELUTUBA, true);
        fx.setRoomState(RoomId.MAGAMISTUBA, false);

        fx.service.schedule("2026-12-20T10:10", "2026-12-21T10:10");
        fx.clock.advance(Duration.ofMinutes(10));

        // Fail second room -> enters Starting state with Heating Finetune disabled and Vannituba Away
        fx.failNextRoom = RoomId.ELUTUBA;
        assertFalse(fx.service.checkAndRun());
        assertEquals(VacationModeService.Phase.SCHEDULED, fx.service.status().phase());
        assertFalse(fx.heatingFinetune.isEnabled());
        assertEquals(Boolean.FALSE, fx.roomState(RoomId.VANNITUBA));
        assertEquals(Boolean.TRUE, fx.roomState(RoomId.ELUTUBA));

        // Rescheduling while in Starting must restore Vannituba Home and Heating Finetune ON
        // before applying the new future schedule
        VacationModeService.VacationStatus rescheduled =
                fx.service.schedule("2026-12-22T10:00", "2026-12-24T10:00");
        assertEquals(VacationModeService.Phase.SCHEDULED, rescheduled.phase());
        assertEquals("2026-12-22T10:00", rescheduled.startAt());
        assertEquals("2026-12-24T10:00", rescheduled.endAt());
        assertEquals(Boolean.TRUE, fx.roomState(RoomId.VANNITUBA),
                "Partially started Away room must be restored Home on reschedule");
        assertEquals(Boolean.TRUE, fx.roomState(RoomId.ELUTUBA));
        assertTrue(fx.heatingFinetune.isEnabled(),
                "Saved Heating Finetune ON state must be restored on reschedule");

        // Persisted settings must no longer carry stale saved automation flags
        SettingsStore.VacationModeData persisted = fx.settingsStore.loadVacationMode();
        assertTrue(persisted.enabled());
        assertFalse(persisted.startTriggered());
        assertNull(persisted.savedAutomation());
    }

    @Test
    void failedRescheduleCleanupDuringPartialStartPreservesStartingState(@TempDir Path dir) throws Exception {
        Instant base = Instant.parse("2026-12-20T08:00:00Z"); // 10:00 Tallinn
        Fixture fx = new Fixture(dir, base, 0L);

        fx.heatingFinetune.setEnabled(true);
        fx.setRoomState(RoomId.VANNITUBA, true);
        fx.setRoomState(RoomId.ELUTUBA, true);
        fx.setRoomState(RoomId.MAGAMISTUBA, false);

        fx.service.schedule("2026-12-20T10:10", "2026-12-21T10:10");
        fx.clock.advance(Duration.ofMinutes(10));

        // Partial start: Vannituba switched Away, Elutuba fails
        fx.failNextRoom = RoomId.ELUTUBA;
        assertFalse(fx.service.checkAndRun());
        assertFalse(fx.heatingFinetune.isEnabled());
        assertEquals(Boolean.FALSE, fx.roomState(RoomId.VANNITUBA));

        // Reschedule cleanup fails to restore Vannituba -> throws IOException and keeps Starting state intact
        fx.failNextRoom = RoomId.VANNITUBA;
        assertThrows(IOException.class,
                () -> fx.service.schedule("2026-12-22T10:00", "2026-12-24T10:00"));
        assertEquals("2026-12-20T10:10", fx.service.status().startAt());
        assertEquals("2026-12-21T10:10", fx.service.status().endAt());

        // Subsequent manual disable still has saved automation state and restores Heating Finetune + rooms
        VacationModeService.VacationStatus disabled = fx.service.disable();
        assertEquals(VacationModeService.Phase.OFF, disabled.phase());
        assertEquals(Boolean.TRUE, fx.roomState(RoomId.VANNITUBA));
        assertTrue(fx.heatingFinetune.isEnabled(),
                "Saved Heating Finetune state must still be intact after failed reschedule cleanup");
    }

    @Test
    void partiallyStartedStateSurvivesRestartAndRestoresOnExpiry(@TempDir Path dir) throws Exception {
        Instant base = Instant.parse("2026-12-20T08:00:00Z"); // 10:00 Tallinn
        Fixture fx = new Fixture(dir, base, 0L);

        fx.heatingFinetune.setEnabled(true);
        fx.setRoomState(RoomId.VANNITUBA, true);
        fx.setRoomState(RoomId.ELUTUBA, true);
        fx.setRoomState(RoomId.MAGAMISTUBA, false);

        fx.service.schedule("2026-12-20T10:10", "2026-12-20T11:10");
        fx.clock.advance(Duration.ofMinutes(10));

        // Partial start fails on Elutuba
        fx.failNextRoom = RoomId.ELUTUBA;
        assertFalse(fx.service.checkAndRun());
        assertFalse(fx.heatingFinetune.isEnabled());

        // Restart past endAt -> loadFromStore restores ModeState.Starting, checkAndRun restores rooms & Finetune
        Fixture restarted = new Fixture(dir, Instant.parse("2026-12-20T10:00:00Z"), 0L); // 12:00 Tallinn
        restarted.setRoomState(RoomId.VANNITUBA, false);
        restarted.setRoomState(RoomId.ELUTUBA, true);
        restarted.setRoomState(RoomId.MAGAMISTUBA, false);
        restarted.co2Auto.loadFromStore();
        restarted.heatingFinetune.loadFromStore();
        restarted.service.loadFromStore();

        assertEquals(VacationModeService.Phase.SCHEDULED, restarted.service.status().phase());
        assertTrue(restarted.service.checkAndRun());
        assertEquals(VacationModeService.Phase.OFF, restarted.service.status().phase());
        assertEquals(Boolean.TRUE, restarted.roomState(RoomId.VANNITUBA));
        assertTrue(restarted.heatingFinetune.isEnabled());
    }
}
