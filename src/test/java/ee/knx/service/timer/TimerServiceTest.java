package ee.knx.service.timer;

import ee.knx.baos.BaosRestClient;
import ee.knx.http.InMemoryHttpClient;
import ee.knx.knx.GroupAddress;
import ee.knx.model.GroupAddressRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TimerServiceTest {

    @Test
    void validatesNameTimeDaysDatapointAndTemperatureBounds() {
        TimerService svc = TimerService.demo(Map.of(), () -> {});

        // Name validation
        assertThrows(IllegalArgumentException.class, () -> svc.createWeeklyTimer(null, 5, 22.0, List.of("mon"), 7, 0));
        assertThrows(IllegalArgumentException.class, () -> svc.createWeeklyTimer("   ", 5, 22.0, List.of("mon"), 7, 0));
        assertThrows(IllegalArgumentException.class, () -> svc.createWeeklyTimer("a".repeat(65), 5, 22.0, List.of("mon"), 7, 0));

        // Hour & minute bounds
        assertThrows(IllegalArgumentException.class, () -> svc.createWeeklyTimer("Bad Hr -1", 5, 22.0, List.of("mon"), -1, 0));
        assertThrows(IllegalArgumentException.class, () -> svc.createWeeklyTimer("Bad Hr 24", 5, 22.0, List.of("mon"), 24, 0));
        assertThrows(IllegalArgumentException.class, () -> svc.createWeeklyTimer("Bad Min -1", 5, 22.0, List.of("mon"), 7, -1));
        assertThrows(IllegalArgumentException.class, () -> svc.createWeeklyTimer("Bad Min 60", 5, 22.0, List.of("mon"), 7, 60));

        // Days validation
        assertThrows(IllegalArgumentException.class, () -> svc.createWeeklyTimer("Empty Days", 5, 22.0, List.of(), 7, 0));
        assertThrows(IllegalArgumentException.class, () -> svc.createWeeklyTimer("Bad Day", 5, 22.0, List.of("funday"), 7, 0));

        // Read-only or unknown BAOS datapoint
        assertThrows(IllegalArgumentException.class, () -> svc.createWeeklyTimer("ReadOnly DP", 6, 22.0, List.of("mon"), 7, 0));
        assertThrows(IllegalArgumentException.class, () -> svc.createWeeklyTimer("Unknown DP", 999, 22.0, List.of("mon"), 7, 0));

        // Target value type & temperature bounds (18.0..26.0 °C)
        assertThrows(IllegalArgumentException.class, () -> svc.createWeeklyTimer("Null Val", 5, null, List.of("mon"), 7, 0));
        assertThrows(IllegalArgumentException.class, () -> svc.createWeeklyTimer("Not A Temp", 5, "warm", List.of("mon"), 7, 0));
        assertThrows(IllegalArgumentException.class, () -> svc.createWeeklyTimer("Too Cold", 5, 17.5, List.of("mon"), 7, 0));
        assertThrows(IllegalArgumentException.class, () -> svc.createWeeklyTimer("Too Hot", 5, 26.5, List.of("mon"), 7, 0));
    }

    @Test
    void remapsTargetDatapointViaDiscoveredWriteDpAndPerformsDemoCrud() throws Exception {
        AtomicInteger changes = new AtomicInteger();
        Map<String, Integer> discovered = Map.of(GroupAddressRegistry.GA_VANNITUBA_SETPOINT, 42);
        TimerService svc = TimerService.demo(discovered, changes::incrementAndGet);

        // DP 5 corresponds to GA 5/1/7 (Vannituba Setpoint), remapped to discovered write DP 42
        int id = svc.createWeeklyTimer("  Bath Warm  ", 5, 24.5, List.of("fri", "mon", "MON"), 7, 15);
        assertEquals(0, id);
        assertEquals(1, changes.get());
        assertEquals(1, svc.timers().size());

        BaosRestClient.BaosTimer created = svc.timers().get(0);
        assertEquals("Bath Warm", created.description());
        assertNotNull(created.target());
        assertEquals(42, created.target().dpId());
        assertEquals(24.5, ((Number) created.target().value()).doubleValue(), 0.001);
        assertEquals(List.of("mon", "fri"), created.daysOfWeek());
        assertTrue(created.enabled());

        svc.setTimerEnabled(id, false);
        assertFalse(svc.timers().get(0).enabled());

        svc.updateWeeklyTimer(id, "Bath Cool", 5, 21.0, List.of("sat", "sun"), 22, 30);
        BaosRestClient.BaosTimer updated = svc.timers().get(0);
        assertEquals("Bath Cool", updated.description());
        assertNotNull(updated.target());
        assertEquals(42, updated.target().dpId());
        assertEquals(21.0, ((Number) updated.target().value()).doubleValue(), 0.001);
        assertEquals(List.of("sat", "sun"), updated.daysOfWeek());
        assertNotNull(updated.cronTime());
        assertEquals(22, updated.cronTime().hour());
        assertEquals(30, updated.cronTime().minute());
        assertFalse(updated.enabled(), "Updating weekly timer should preserve enabled flag");

        // Missing timer IDs fail cleanly
        assertThrows(IllegalArgumentException.class, () -> svc.setTimerEnabled(999, true));
        assertThrows(IllegalArgumentException.class, () -> svc.updateWeeklyTimer(999, "Missing", 5, 21.0, List.of("mon"), 7, 0));
        assertThrows(IllegalArgumentException.class, () -> svc.deleteTimer(999));

        svc.deleteTimer(id);
        assertTrue(svc.timers().isEmpty());
    }

    @Test
    void chooseTimerSecondHandlesMoreThan12CollidingTimersInSameMinuteAndExcludesSelf() {
        GroupAddress ga = GroupAddress.parse(GroupAddressRegistry.GA_VANNITUBA_SETPOINT);
        int base = TimerService.baseSecondForGroupAddress(ga);

        // Occupy all 12 5-second slots (0, 5, 10, ..., 55) at 07:00
        List<BaosRestClient.BaosTimer> crowded = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            int sec = i * 5;
            crowded.add(new BaosRestClient.BaosTimer(
                    i, "T" + i, true, "cron", "07:00", List.of("mon"),
                    new BaosRestClient.CronTime(7, 0, sec),
                    "2026-11-22 00:00:00",
                    new BaosRestClient.TimerTarget(5, 22.0)));
        }

        // With all 12 five-second slots occupied, fallback picks a second maximizing distance (distance >= 2)
        int picked = TimerService.chooseTimerSecond(ga, 7, 0, crowded);
        assertTrue(picked >= 0 && picked < 60);
        int minDistance = crowded.stream()
                .mapToInt(t -> Math.abs(picked - t.cronTime().second()))
                .min()
                .orElse(0);
        assertTrue(minDistance >= 2, "Fallback should pick a second >= 2s away from every 5s slot, got " + minDistance);

        // When editing an existing timer occupying `base`, excluding its own ID lets it keep `base`
        int selfId = base / 5;
        assertEquals(base, TimerService.chooseTimerSecondExcluding(ga, 7, 0, selfId, crowded));
    }

    @Test
    void liveModePropagatesBaosIoErrors(@TempDir Path dir) throws Exception {
        Path secret = dir.resolve("secret.json");
        Files.writeString(secret, "{\"username\":\"admin\",\"password\":\"pw\"}");
        InMemoryHttpClient failingHttp = new InMemoryHttpClient(req -> {
            throw new IOException("BAOS unreachable");
        });
        try (BaosRestClient client = new BaosRestClient("http://baos.test", secret, failingHttp)) {
            TimerService liveSvc = TimerService.live(client, Map.of(), () -> {});

            assertThrows(IOException.class, () -> liveSvc.createWeeklyTimer("Live", 5, 22.0, List.of("mon"), 7, 0));
            assertThrows(IOException.class, () -> liveSvc.updateWeeklyTimer(1, "Live", 5, 22.0, List.of("mon"), 7, 0));
            assertThrows(IOException.class, () -> liveSvc.setTimerEnabled(1, true));
            assertThrows(IOException.class, () -> liveSvc.deleteTimer(1));
        }
    }

    @Test
    void setTimersIfUnchangedPreventsStalePollFromOverwritingNewerMutation() throws Exception {
        TimerService svc = TimerService.demo(Map.of(), () -> {});
        long beforeVer = svc.mutationVersion();

        // A user creates a timer while a BAOS poll was in flight with version `beforeVer`
        svc.createWeeklyTimer("Morning", 5, 23.0, List.of("mon"), 7, 0);
        assertEquals(1, svc.timers().size());

        // Stale poll tries to install empty pre-mutation timer list -> rejected
        assertFalse(svc.setTimersIfUnchanged(List.of(), beforeVer));
        assertEquals(1, svc.timers().size());

        // Fresh poll with current version succeeds and reports whether list changed
        long currentVer = svc.mutationVersion();
        assertFalse(svc.setTimersIfUnchanged(svc.timers(), currentVer), "Identical list should report unchanged");
        assertTrue(svc.setTimersIfUnchanged(List.of(), currentVer), "Newer poll with matching version should apply");
        assertTrue(svc.timers().isEmpty());
    }
}
